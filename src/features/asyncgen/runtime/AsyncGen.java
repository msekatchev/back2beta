import java.io.File;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * asyncgen runtime: overworld terrain generation (yf.b(II): noise terrain, biome block replacement, caves, height map,
 * in-chunk sky light) runs on background worker threads, each owning a PRIVATE ChunkProviderGenerate (yf) and a
 * PRIVATE WorldChunkManager (xv) built from the same world seed. Generation in Beta 1.7.3 is a pure function of
 * (seed, x, z) (Random reseeded per chunk, noise scratch arrays fully overwritten, caves reseeded from the world seed),
 * so a worker chunk is bit-identical to the one the main thread would make (-Db2bperf.asyncgen.verify=true proves it
 * per chunk at run time).
 *
 * Main-thread contract (nothing else changes):
 *  - ok.c(II) reaches the generator only after the disk path returned null; only there is a prefetched result consumed
 *    (provide()). The world-touching tail of lm.c() (neighbour sky-light scheduling, isModified=true) is run on the main
 *    thread at that same point (b2bperf_asyncgenFinish). Populate (yf.a(cl,II)) is untouched and runs exactly as vanilla.
 *  - result ready -> used; job running -> wait for it (bounded by waitMs); queued -> cancelled; none -> vanilla gen.b().
 *  - prefetch scheduling runs once per world tick from ok.a()Z (tick()): not-loaded, not-on-disk chunks around the player,
 *    nearest-first around a point ahead of the player in the direction of motion, radius adapted to the observed
 *    generation radius (+extra), bounded in-flight and total jobs, far jobs cancelled/dropped.
 *  - World switch / dimension change (a new ok) retires the old context: queued jobs dropped, results discarded.
 *    Only an ok whose generator is exactly yf (overworld ChunkProviderGenerate) is accelerated (Nether/sky untouched).
 *    A context whose world has not ticked for 10 s (quit to title, pause menu) is retired by the idle workers (releases
 *    the world; the next tick re-attaches). Workers exit after ~30 s without a world and are restarted on attach.
 *    Only if the world's WorldChunkManager is exactly xv (what the worker rebuilds).
 *
 * Kill switch: -Db2bperf.asyncgen=false (hooks become the plain vanilla calls).
 * Tuning: -Db2bperf.asyncgen.threads=N (default 2 on >=6 cores, else 1), .waitMs=100, .inflight=32, .maxJobs=256,
 * .extra=3 (prefetch rings beyond the observed load radius), .stats=true (or b2bperf.verbose) prints counters,
 * .verify=true regenerates every consumed chunk on the main thread and compares all arrays/fields (debug only).
 */
public final class AsyncGen {
    static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("b2bperf.asyncgen"));
    static final boolean STATS = Boolean.getBoolean("b2bperf.verbose") || Boolean.getBoolean("b2bperf.asyncgen.stats");
    static final boolean VERIFY = Boolean.getBoolean("b2bperf.asyncgen.verify");
    static final int THREADS = Math.max(1, Math.min(4, Integer.getInteger("b2bperf.asyncgen.threads",
            Runtime.getRuntime().availableProcessors() >= 6 ? 2 : 1)));
    static final long WAIT_NS = Math.max(0, Integer.getInteger("b2bperf.asyncgen.waitMs", 100)) * 1_000_000L;
    static final int MAX_INFLIGHT = Math.max(1, Integer.getInteger("b2bperf.asyncgen.inflight", 32));
    static final int MAX_JOBS = Math.max(MAX_INFLIGHT, Integer.getInteger("b2bperf.asyncgen.maxJobs", 256));
    static final int EXTRA = Math.max(0, Integer.getInteger("b2bperf.asyncgen.extra", 3));
    static final int MIN_R = 4, MAX_R = 32, DEFAULT_R = 10;
    static final long STALE_NS = 10_000_000_000L;

    static volatile Ctx current;
    static final LinkedBlockingQueue<Job> QUEUE = new LinkedBlockingQueue<Job>();
    private static Worker[] workers;
    /** Main thread only: verify mode generates the reference chunk with the lm.c() tail deferred. */
    static boolean forceDefer;

    // counters (main thread unless Atomic)
    static long nHit, nWaited, nMiss, nStolen, nTimeout, nError, nSubmitted, nDropped, nVerifyOk, nVerifyBad, syncNs, waitNs;
    static final AtomicLong workerNs = new AtomicLong(), workerChunks = new AtomicLong();
    private static long lastStats;

    static {
        if (ENABLED && STATS) {
            System.out.println("[b2bperf] asyncgen threads=" + THREADS + " waitMs=" + WAIT_NS / 1_000_000L + " inflight=" + MAX_INFLIGHT
                    + " maxJobs=" + MAX_JOBS + " extra=" + EXTRA + " verify=" + VERIFY);
            Runtime.getRuntime().addShutdownHook(new Thread("B2B-AsyncGen-stats") {
                public void run() { printStats("final"); }
            });
        }
    }

    private AsyncGen() {}

    // ------------------------------------------------------------------ hooks (called from patched bytecode)

    /** yf: replaces world.getWorldChunkManager() inside provideChunk / terrain noise. */
    public static xv wcm(fd w) {
        Thread t = Thread.currentThread();
        if (t instanceof Worker) {
            xv m = ((Worker) t).wcm;
            if (m == null) throw new IllegalStateException("asyncgen: worker without private WorldChunkManager");
            return m;
        }
        return w.a();
    }

    /** lm.c(): true -> skip the world-touching tail (done later on the main thread by b2bperf_asyncgenFinish). */
    public static boolean deferLight() {
        return Thread.currentThread() instanceof Worker || forceDefer;
    }

    /** ok.c(II): replaces this.c.b(x, z) on the generate path (chunk neither loaded nor on disk). */
    public static lm provide(cl gen, int x, int z) {
        Ctx c = current;
        if (c == null || c.gen != gen || c.retired) return gen.b(x, z);
        return c.provide(x, z);
    }

    /** Minecraft.changeWorld (main thread, before the switch): drop every job/result of the old world. */
    public static void worldChanging(fd next) {
        Ctx c = current;
        if (c != null && c.world != next) retire(c);
    }

    /** ok.a()Z (once per world tick): attach/detach and schedule prefetch. */
    public static void tick(ok o, fd w, cl gen, bf loader) {
        if (DEBUG_SAVE_TICK >= 0) debugSave(o, w);
        if (!ENABLED) return;
        Ctx c = current;
        if (c != null) c.waitLeft = WAIT_NS; // per-tick budget for main-thread waits (review finding: per-chunk waits could add up)
        if (c == null || c.ok != o || c.retired) {
            if (c != null && c.ok != o) retire(c);
            // only the overworld generator, with the plain WorldChunkManager the worker rebuilds (xa.a(): new xv(world))
            if (w == null || gen == null || gen.getClass() != yf.class || w.a() == null || w.a().getClass() != xv.class) return;
            c = attach(o, w, (yf) gen, loader);
        }
        c.tick();
    }

    /**
     * Test-only (-Db2bperf.asyncgen.debugSaveTick=N, also works with the feature disabled): full world save
     * (World.saveWorld(true, null), exactly what "Save and quit" does) on the main thread at the N-th tick of a world,
     * so a bench run's generated chunks reach the region files for mcrdiff (the bench quits with running=false, where
     * the vanilla shutdown save aborts in the loading screen with MinecraftError and generated chunks are never saved).
     */
    static final int DEBUG_SAVE_TICK = Integer.getInteger("b2bperf.asyncgen.debugSaveTick", -1);
    private static ok debugOk;
    private static int debugTicks;

    private static void debugSave(ok o, fd w) {
        if (o != debugOk) {
            debugOk = o;
            debugTicks = 0;
        }
        if (++debugTicks == DEBUG_SAVE_TICK && w != null) {
            long t0 = System.nanoTime();
            w.a(true, (yb) null);
            System.out.println("[asyncgen] debugSaveTick: saved world at tick " + debugTicks + " in " + (System.nanoTime() - t0) / 1_000_000L + " ms");
        }
    }

    // ------------------------------------------------------------------ lifecycle

    private static synchronized Ctx attach(ok o, fd w, yf gen, bf loader) {
        Ctx c = new Ctx(o, w, gen, w.s(), regionDir(loader));
        if (workers == null) workers = new Worker[THREADS];
        for (int i = 0; i < THREADS; i++)
            if (workers[i] == null) {
                workers[i] = new Worker(i + 1);
                workers[i].start();
            }
        current = c;
        if (STATS) System.out.println("[asyncgen] attach world seed=" + c.seed + " regionDir=" + c.regionDir);
        return c;
    }

    static synchronized void retire(Ctx c) {
        if (c.retired) return;
        c.retired = true;
        if (current == c) current = null;
        for (Iterator<Job> it = QUEUE.iterator(); it.hasNext();) if (it.next().ctx == c) it.remove();
        if (STATS) printStats("retire");
    }

    /** Worker exit after ~30 s without a world (quit to title): returns true if the worker may terminate. */
    static synchronized boolean exitWorker(Worker w) {
        if (current != null || !QUEUE.isEmpty() || workers == null) return false;
        boolean any = false;
        for (int i = 0; i < workers.length; i++) {
            if (workers[i] == w) workers[i] = null;
            else if (workers[i] != null) any = true;
        }
        if (!any) workers = null;
        return true;
    }

    static File regionDir(bf loader) {
        if (!(loader instanceof ld)) return null; // McRegion loader only; otherwise no disk pre-check (prefetch is still safe)
        try {
            for (Class<?> k = loader.getClass(); k != null; k = k.getSuperclass())
                for (Field f : k.getDeclaredFields())
                    if (f.getType() == File.class && !Modifier.isStatic(f.getModifiers())) {
                        f.setAccessible(true);
                        File d = (File) f.get(loader);
                        return d == null ? null : new File(d, "region");
                    }
        } catch (Throwable t) {
            if (STATS) System.out.println("[asyncgen] no region dir: " + t);
        }
        return null;
    }

    static void printStats(String why) {
        long wc = workerChunks.get();
        System.out.println("[asyncgen] " + why + ": hit=" + nHit + " (waited " + nWaited + ", " + (waitNs / 1_000_000L) + " ms) miss=" + nMiss
                + " stolen=" + nStolen + " timeout=" + nTimeout + " error=" + nError + " submitted=" + nSubmitted + " dropped=" + nDropped
                + " workerChunks=" + wc + " workerAvgMs=" + (wc == 0 ? 0 : workerNs.get() / wc / 1000) / 1000.0
                + " mainGenMs=" + syncNs / 1_000_000L + (VERIFY ? " verifyOk=" + nVerifyOk + " verifyBad=" + nVerifyBad : "")
                + (current != null ? " R=" + current.obsR : ""));
    }

    static long key(int x, int z) {
        return ((long) x << 32) | (z & 0xffffffffL);
    }

    // ------------------------------------------------------------------ per-world context (main thread)

    static final class Ctx {
        final ok ok;
        final fd world;
        final yf gen;
        final long seed;
        final File regionDir;
        final LongMap jobs = new LongMap();
        volatile boolean retired;
        volatile long lastTick = System.nanoTime();

        // player tracking
        int pcx, pcz;
        double lastX, lastZ, vx, vz;
        boolean havePos;
        // adaptive radius
        int obsR = DEFAULT_R, windowMax, windowTicks;
        // scan state
        int inflight, lastScanCx = Integer.MIN_VALUE, lastScanCz, lastScanFx, lastScanFz, idleScans;
        int ccx, ccz, needR = DEFAULT_R; // look-ahead point and need radius of the last tick
        private long[] evict = new long[64];
        // region headers (read-only, side-effect free)
        private final Region[] regions = new Region[16];
        private int regionNext;

        Ctx(ok o, fd w, yf g, long seed, File regionDir) {
            this.ok = o;
            this.world = w;
            this.gen = g;
            this.seed = seed;
            this.regionDir = regionDir;
        }

        /** Main-thread wait budget left in the current world tick; reset to WAIT_NS by tick(). */
        long waitLeft = WAIT_NS;

        lm provide(int x, int z) {
            if (havePos) {
                int d = cheb(x, z, pcx, pcz);
                if (d <= MAX_R) {
                    if (d > windowMax) windowMax = d;
                    if (d > obsR) obsR = d;
                }
            }
            Job j = jobs.remove(key(x, z));
            if (j != null) {
                long t0 = System.nanoTime();
                int st = j.stateForStats();
                lm ch = j.take(waitLeft);
                if (st == Job.RUNNING) waitLeft = Math.max(0L, waitLeft - (System.nanoTime() - t0));
                if (ch != null) {
                    if (st == Job.RUNNING) {
                        nWaited++;
                        waitNs += System.nanoTime() - t0;
                    }
                    if (VERIFY) verify(ch, x, z);
                    ((AsyncGenChunk) ch).b2bperf_asyncgenFinish();
                    nHit++;
                    return ch;
                }
                if (j.error != null) nError++;
                else if (st == Job.RUNNING) nTimeout++;
                else nStolen++;
            } else {
                nMiss++;
            }
            long t0 = System.nanoTime();
            lm r = gen.b(x, z);
            syncNs += System.nanoTime() - t0;
            return r;
        }

        void verify(lm a, int x, int z) {
            lm b;
            forceDefer = true;
            try {
                b = gen.b(x, z);
            } finally {
                forceDefer = false;
            }
            boolean same = Arrays.equals(a.b, b.b) && Arrays.equals(a.e.a, b.e.a) && Arrays.equals(a.f.a, b.f.a)
                    && Arrays.equals(a.g.a, b.g.a) && Arrays.equals(a.h, b.h) && a.i == b.i && a.j == b.j && a.k == b.k
                    && a.c == b.c && a.n == b.n && a.o == b.o && a.p == b.p && a.q == b.q && a.r == b.r && a.d == b.d
                    && a.l.isEmpty() && b.l.isEmpty() && emptyLists(a.m) && emptyLists(b.m);
            if (same) nVerifyOk++;
            else {
                nVerifyBad++;
                System.out.println("[asyncgen] VERIFY MISMATCH chunk " + x + "," + z + " blocks=" + Arrays.equals(a.b, b.b)
                        + " data=" + Arrays.equals(a.e.a, b.e.a) + " sky=" + Arrays.equals(a.f.a, b.f.a) + " height=" + Arrays.equals(a.h, b.h));
            }
        }

        static boolean emptyLists(List[] m) {
            for (List l : m) if (!l.isEmpty()) return false;
            return true;
        }

        void tick() {
            long now = System.nanoTime();
            lastTick = now;
            if (STATS && now - lastStats > 30_000_000_000L) {
                lastStats = now;
                printStats("periodic");
            }
            List pl = world.d;
            if (pl == null || pl.isEmpty()) return;
            Object po = pl.get(0);
            if (!(po instanceof sn)) return;
            sn p = (sn) po;
            double x = p.aM, z = p.aO;
            if (havePos) {
                double dx = x - lastX, dz = z - lastZ;
                if (dx * dx + dz * dz > 64 * 64) vx = vz = 0;
                else {
                    vx = vx * 0.75 + dx * 0.25;
                    vz = vz * 0.75 + dz * 0.25;
                }
            }
            lastX = x;
            lastZ = z;
            havePos = true;
            pcx = floor(x) >> 4;
            pcz = floor(z) >> 4;
            if (++windowTicks >= 200) { // 10 s window: shrink to what was actually requested
                if (windowMax > 0) obsR = Math.max(windowMax, MIN_R);
                windowMax = 0;
                windowTicks = 0;
            }
            // Need zone: chunks within n of the player now, or within n of where the player will be (~2 s ahead,
            // at least EXTRA chunks when moving). Anything else is never requested soon, so it is not prefetched,
            // and results that leave the zone (+2 hysteresis) are dropped.
            int n = clamp(obsR, MIN_R, MAX_R);
            double ox = vx * 40 / 16.0, oz = vz * 40 / 16.0, ol = Math.sqrt(ox * ox + oz * oz);
            if (ol > 0.05) { // moving (> 0.4 blocks/s): lead between EXTRA and n/2 chunks
                double lead = Math.max(Math.min(ol, n / 2.0), Math.min(EXTRA, n / 2.0));
                ox *= lead / ol;
                oz *= lead / ol;
            } else ox = oz = 0;
            ccx = pcx + (int) Math.round(ox);
            ccz = pcz + (int) Math.round(oz);
            needR = n;
            evictAndCount(n + 2);
            if (inflight >= MAX_INFLIGHT || jobs.size >= MAX_JOBS) return;
            // skip rescans that cannot find anything new: same chunks, last scan submitted nothing
            if (pcx == lastScanCx && pcz == lastScanCz && ccx == lastScanFx && ccz == lastScanFz && idleScans > 0 && (idleScans++ & 15) != 0) return;
            lastScanCx = pcx;
            lastScanCz = pcz;
            lastScanFx = ccx;
            lastScanFz = ccz;
            // nearest-first rings around the look-ahead point: the leading edge of the need zone comes first
            int maxD = n + Math.max(Math.abs(ccx - pcx), Math.abs(ccz - pcz));
            long before = nSubmitted;
            scan:
            for (int d = 0; d <= maxD; d++) {
                if (d == 0) {
                    if (consider(ccx, ccz)) break;
                    continue;
                }
                for (int i = -d; i <= d; i++)
                    if (consider(ccx + i, ccz - d) || consider(ccx + i, ccz + d)) break scan;
                for (int i = -d + 1; i < d; i++)
                    if (consider(ccx - d, ccz + i) || consider(ccx + d, ccz + i)) break scan;
            }
            idleScans = nSubmitted == before ? Math.max(idleScans, 1) : 0;
        }

        private boolean inZone(int x, int z, int r) {
            return cheb(x, z, pcx, pcz) <= r || cheb(x, z, ccx, ccz) <= r;
        }

        /** Drop jobs outside the need zone (+hysteresis), count in-flight ones. */
        private void evictAndCount(int keepR) {
            int n = 0, fl = 0;
            Job[] vals = jobs.vals;
            for (int i = 0; i < vals.length; i++) {
                Job j = vals[i];
                if (j == null) continue;
                if (!inZone(j.x, j.z, keepR)) {
                    if (n == evict.length) evict = Arrays.copyOf(evict, n * 2);
                    evict[n++] = jobs.keys[i];
                } else if (j.pending()) fl++;
            }
            for (int i = 0; i < n; i++) {
                Job j = jobs.remove(evict[i]);
                if (j != null) {
                    j.cancel();
                    nDropped++;
                }
            }
            inflight = fl;
        }

        /** @return true when the in-flight/total budget is exhausted (stop scanning). */
        private boolean consider(int x, int z) {
            if (!inZone(x, z, needR)) return false;
            long k = key(x, z);
            if (jobs.get(k) != null) return false;
            if (ok.a(x, z)) return false; // loaded
            if (onDisk(x, z)) return false; // will be loaded from disk, never generated
            Job j = new Job(this, x, z);
            jobs.put(k, j);
            QUEUE.offer(j);
            nSubmitted++;
            return ++inflight >= MAX_INFLIGHT || jobs.size >= MAX_JOBS;
        }

        private boolean onDisk(int cx, int cz) {
            if (regionDir == null) return false;
            int[] loc = region(cx >> 5, cz >> 5);
            return loc != null && loc[(cx & 31) + (cz & 31) * 32] != 0;
        }

        private int[] region(int rx, int rz) {
            long now = System.nanoTime();
            for (Region g : regions)
                if (g != null && g.rx == rx && g.rz == rz) {
                    if (now - g.readAt < 15_000_000_000L) return g.loc;
                    g.load(regionDir, now);
                    return g.loc;
                }
            Region g = new Region(rx, rz);
            g.load(regionDir, now);
            regions[regionNext] = g;
            regionNext = (regionNext + 1) & 15;
            return g.loc;
        }
    }

    /** McRegion header snapshot (4 KiB location table), read with a read-only RandomAccessFile. */
    static final class Region {
        final int rx, rz;
        int[] loc;
        long readAt;

        Region(int rx, int rz) {
            this.rx = rx;
            this.rz = rz;
        }

        void load(File dir, long now) {
            readAt = now;
            File f = new File(dir, "r." + rx + "." + rz + ".mcr");
            if (!f.isFile() || f.length() < 4096) {
                loc = null;
                return;
            }
            RandomAccessFile raf = null;
            try {
                raf = new RandomAccessFile(f, "r");
                byte[] h = new byte[4096];
                raf.readFully(h);
                int[] l = loc != null ? loc : new int[1024];
                for (int i = 0; i < 1024; i++)
                    l[i] = (h[i * 4] & 255) << 24 | (h[i * 4 + 1] & 255) << 16 | (h[i * 4 + 2] & 255) << 8 | (h[i * 4 + 3] & 255);
                loc = l;
            } catch (Throwable t) {
                loc = null;
            } finally {
                if (raf != null) try { raf.close(); } catch (Throwable ignored) {}
            }
        }
    }

    // ------------------------------------------------------------------ jobs and workers

    static final class Job {
        static final int QUEUED = 0, RUNNING = 1, DONE = 2, CANCELLED = 3;
        final Ctx ctx;
        final int x, z;
        private volatile int state;
        private lm chunk;
        volatile Throwable error;

        Job(Ctx ctx, int x, int z) {
            this.ctx = ctx;
            this.x = x;
            this.z = z;
        }

        boolean pending() {
            int s = state;
            return s == QUEUED || s == RUNNING;
        }

        int stateForStats() {
            return state;
        }

        synchronized boolean start() {
            if (state != QUEUED) return false;
            state = RUNNING;
            return true;
        }

        synchronized void finish(lm c, Throwable t) {
            if (state == RUNNING) {
                chunk = t == null ? c : null;
                error = t;
                state = DONE;
            }
            notifyAll();
        }

        synchronized void cancel() {
            state = CANCELLED;
            chunk = null;
        }

        /** Main thread: the generated chunk, or null (then the caller generates synchronously). */
        synchronized lm take(long waitNs) {
            if (state == RUNNING && waitNs > 0) {
                long end = System.nanoTime() + waitNs;
                try {
                    while (state == RUNNING) {
                        long rem = end - System.nanoTime();
                        if (rem <= 0) break;
                        TimeUnit.NANOSECONDS.timedWait(this, rem);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            lm c = state == DONE ? chunk : null;
            chunk = null;
            state = CANCELLED;
            return c;
        }
    }

    static final class Worker extends Thread {
        xv wcm; // read by AsyncGen.wcm() on this thread only
        private yf gen;
        private Ctx ctx;

        Worker(int i) {
            super("B2B-AsyncGen-" + i);
            setDaemon(true);
            setPriority(Thread.NORM_PRIORITY - 1);
        }

        public void run() {
            int idleRounds = 0;
            for (;;) {
                Job j;
                try {
                    j = QUEUE.poll(2, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    continue;
                }
                if (j == null) {
                    idle();
                    if (current == null && ++idleRounds >= 15 && exitWorker(this)) return; // no world for ~30 s
                    continue;
                }
                idleRounds = 0;
                Ctx c = j.ctx;
                if (c.retired || !j.start()) continue;
                Throwable err = null;
                lm r = null;
                long t0 = System.nanoTime();
                try {
                    if (ctx != c) {
                        ctx = null;
                        gen = null;
                        wcm = null;
                        gen = new yf(c.world, c.seed); // exactly what WorldProvider (xa.b()) builds
                        wcm = new xv(c.world);         // exactly what WorldProvider builds (seeded from world.s())
                        ctx = c;
                    }
                    r = gen.b(j.x, j.z);
                } catch (Throwable t) {
                    err = t;
                    ctx = null;
                    gen = null;
                    wcm = null;
                    System.err.println("[asyncgen] worker failed on chunk " + j.x + "," + j.z + " (falls back to main thread): " + t);
                }
                workerNs.addAndGet(System.nanoTime() - t0);
                workerChunks.incrementAndGet();
                j.finish(r, err);
            }
        }

        private void idle() {
            Ctx cur = current;
            if (ctx != null && (ctx.retired || ctx != cur)) { // release the old world
                ctx = null;
                gen = null;
                wcm = null;
            }
            if (cur != null && !cur.retired && System.nanoTime() - cur.lastTick > STALE_NS) retire(cur);
        }
    }

    /** Main-thread-only open-addressing long -> Job map (no boxing). */
    static final class LongMap {
        long[] keys = new long[1024];
        Job[] vals = new Job[1024];
        int size, mask = 1023;

        private int slot(long k) {
            return (int) ((k * 0x9E3779B97F4A7C15L) >>> 40) & mask;
        }

        Job get(long k) {
            for (int i = slot(k);; i = (i + 1) & mask) {
                Job v = vals[i];
                if (v == null) return null;
                if (keys[i] == k) return v;
            }
        }

        void put(long k, Job v) {
            if ((size + 1) * 2 > vals.length) grow();
            for (int i = slot(k);; i = (i + 1) & mask) {
                if (vals[i] == null) {
                    keys[i] = k;
                    vals[i] = v;
                    size++;
                    return;
                }
                if (keys[i] == k) {
                    vals[i] = v;
                    return;
                }
            }
        }

        Job remove(long k) {
            for (int i = slot(k);; i = (i + 1) & mask) {
                Job v = vals[i];
                if (v == null) return null;
                if (keys[i] == k) {
                    deleteAt(i);
                    return v;
                }
            }
        }

        private void deleteAt(int i) {
            int j = i;
            for (;;) {
                j = (j + 1) & mask;
                if (vals[j] == null) break;
                int h = slot(keys[j]);
                boolean stay = i <= j ? (i < h && h <= j) : (i < h || h <= j);
                if (!stay) {
                    keys[i] = keys[j];
                    vals[i] = vals[j];
                    i = j;
                }
            }
            vals[i] = null;
            size--;
        }

        private void grow() {
            long[] oldK = keys;
            Job[] ov = vals;
            keys = new long[oldK.length * 2];
            vals = new Job[ov.length * 2];
            mask = vals.length - 1;
            size = 0;
            for (int i = 0; i < ov.length; i++) if (ov[i] != null) put(oldK[i], ov[i]);
        }
    }

    static int cheb(int x, int z, int cx, int cz) {
        return Math.max(Math.abs(x - cx), Math.abs(z - cz));
    }

    static int floor(double d) {
        int i = (int) d;
        return d < i ? i - 1 : i;
    }

    static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : v > hi ? hi : v;
    }
}
