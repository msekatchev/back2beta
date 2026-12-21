/**
 * Per-ChunkCache (ew) memo of getLightValue(x,y,z) (= ew.a(x,y,z,true)).
 *
 * WorldRenderer.updateRenderer (dk.a) builds a ChunkCache over the 18x18x18 (+1) region of one render chunk and, with
 * smooth lighting on, RenderBlocks queries the light of each position many times (AO samples every face/edge
 * neighbour; adjacent blocks share neighbours). ew.a(x,y,z,true) itself does bounds checks, a 2D chunk lookup, two
 * nibble-array reads (sky/block light) and, for slabs/stairs/farmland, five more neighbour lookups. The bench profile
 * shows ~19% of main-thread samples inside ew.a(IIIZ).
 *
 * The world cannot change while one ChunkCache is being used for a rebuild, so the first computed value per position
 * is the value every later call returns. Values are memoised in a per-thread int[] tagged with a per-cache stamp
 * (entry = stamp << 5 | value), so there is no per-rebuild allocation besides this small holder, no clearing, and an
 * entry can never be returned for the wrong cache (even if caches of the same thread interleave or a cache is read
 * from another thread: int reads/writes are atomic and each entry validates itself by its stamp). Stamps are unique
 * per (thread, array): when the 26-bit stamp wraps, the thread switches to a new array, so caches from before the
 * wrap (which keep their own array reference) can never collide with caches after it.
 *
 * Side effect preserved: Chunk.isLit (lm.a, static) is set by lm.c(...) during the first computation of a position;
 * WorldRenderer resets it before creating the cache and reads it after rendering, so replaying memoised values keeps
 * its final value identical.
 */
public final class ChunkmapLightMemo {
    private static final int MAX_VOLUME = 8192; // dk.a regions are 19x19x19 = 6859
    private static final int STAMP_LIMIT = 1 << 26;
    /** -Db2bperf.chunkmap.verify=true: recompute on every memo hit and report mismatches (debug only). */
    private static final boolean VERIFY = Boolean.getBoolean("b2bperf.chunkmap.verify");
    private static long hits, misses, mismatches;

    private static final class Slab {
        int[] arr = new int[MAX_VOLUME]; // replaced (never cleared) when the stamp wraps
        int stamp;
    }

    private static final ThreadLocal<Slab> SLAB = new ThreadLocal<Slab>() {
        @Override
        protected Slab initialValue() {
            return new Slab();
        }
    };

    private final int[] arr;
    private final int tag;
    private final int x0, y0, z0, sx, sy, sz;

    private ChunkmapLightMemo(int[] arr, int tag, int x0, int y0, int z0, int sx, int sy, int sz) {
        this.arr = arr;
        this.tag = tag;
        this.x0 = x0;
        this.y0 = y0;
        this.z0 = z0;
        this.sx = sx;
        this.sy = sy;
        this.sz = sz;
    }

    /** Called at the end of ew.<init>(fd, x0, y0, z0, x1, y1, z1). Returns null (= vanilla path) when disabled. */
    public static ChunkmapLightMemo create(int x0, int y0, int z0, int x1, int y1, int z1) {
        if (!ChunkmapConfig.LIGHT) return null;
        long sx = (long) x1 - x0 + 1, sy = (long) y1 - y0 + 1, sz = (long) z1 - z0 + 1;
        if (sx <= 0 || sy <= 0 || sz <= 0 || sx * sy * sz > MAX_VOLUME) return null;
        Slab s = SLAB.get();
        int st = ++s.stamp;
        if (st >= STAMP_LIMIT) {
            // Stamp wrap (once per 2^26 caches on this thread): start a FRESH array instead of clearing the shared one.
            // A memo created before the wrap keeps the old array, so a post-wrap cache reusing its stamp can never
            // write into (or read from) the same entries -> no stale cross-cache hits even for a long-lived ChunkCache.
            s.arr = new int[MAX_VOLUME];
            s.stamp = st = 1;
        }
        return new ChunkmapLightMemo(s.arr, st << 5, x0, y0, z0, (int) sx, (int) sy, (int) sz);
    }

    /** Replacement body of ew.d(III) (getLightValue). */
    public static int light(ew w, ChunkmapLightMemo m, int x, int y, int z) {
        if (m != null) {
            int ix = x - m.x0, iy = y - m.y0, iz = z - m.z0;
            if (ix >= 0 && iy >= 0 && iz >= 0 && ix < m.sx && iy < m.sy && iz < m.sz) {
                int i = (ix * m.sz + iz) * m.sy + iy;
                int[] a = m.arr;
                int e = a[i];
                if ((e & ~31) == m.tag) {
                    if (VERIFY) verify(w, x, y, z, e & 31);
                    return e & 31;
                }
                if (VERIFY) misses++;
                int v = w.a(x, y, z, true);
                if ((v & ~31) == 0) a[i] = m.tag | v;
                return v;
            }
        }
        return w.a(x, y, z, true);
    }

    private static void verify(ew w, int x, int y, int z, int memo) {
        int v = w.a(x, y, z, true);
        if (v != memo && mismatches++ < 20) System.out.println("[b2bperf] chunkmap light memo MISMATCH at " + x + "," + y + "," + z + " memo=" + memo + " real=" + v);
        if ((++hits & ((1 << 22) - 1)) == 0)
            System.out.println("[b2bperf] chunkmap light memo hits=" + hits + " misses=" + misses + " mismatches=" + mismatches);
    }
}
