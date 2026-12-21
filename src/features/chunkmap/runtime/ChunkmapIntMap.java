import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * Replacement for ChunkProvider's (ok) {@code HashMap<Integer, Chunk> chunkMap}.
 *
 * Keys are the int produced by ChunkCoordIntPair.chunkXZ2Int (yy.a), exactly as vanilla, so key aliasing for far-out
 * coordinates is unchanged. That packing (x in the high half, z in the low half) defeats HashMap's h ^ (h >>> 16)
 * spreading: nearby chunks land in a handful of buckets, the bins get treeified and every lookup does
 * TreeNode.find + Integer.compareTo/equals + boxing (~7% of main-thread samples in the unpatched profile).
 *
 * This is an allocation-free open-addressing (linear probing, backward-shift deletion) int -> Object map with
 * Fibonacci hashing, plus a tiny 2x2 direct-mapped value cache. Null values are supported (stored as a sentinel) so the
 * java.util.Map contract used by ok (get/put/containsKey/remove/size) is preserved exactly. ok never iterates the
 * map, so iteration order is irrelevant (entrySet is provided only for Map-contract completeness).
 *
 * THREAD CONFINEMENT (enforced). ok and its map are main-thread only in Beta 1.7.3 (the integrated "server" is the
 * game loop thread; no vanilla/B2B thread and no b2bperf worker touches ok, fd or lm). An open-addressing table read
 * concurrently with a write can hand back the value of a DIFFERENT key (backward-shift deletion and rehash move
 * key and value in two separate stores), i.e. a wrong chunk that the next save would persist. To make that
 * impossible rather than merely unlikely, every data operation checks that it runs on the thread that created the
 * map and otherwise throws IllegalStateException BEFORE reading or writing any state, so the owner's view is never
 * disturbed. A future feature that touches ok off the main thread therefore fails loudly on its first access.
 * (The check is one load + compare of Thread.currentThread(), a JIT intrinsic.) Kill switch for the whole map:
 * -Db2bperf.chunkmap.map=false (plain java.util.HashMap, vanilla behaviour, no check).
 *
 * Value cache (2026-12-21). Instrumented 60 s fly (-Db2bperf.chunkmap.stats=true): the table itself is healthy (avg
 * probe 1.26-1.36, max 22, no tombstones - backward-shift deletion; Fibonacci hashing spreads the packed x<<16|z
 * lattice almost perfectly), but in new terrain populate + lighting do 15-18 MILLION lookups per second, bouncing
 * between the 2x2 chunks a populate touches (x..x+1, z..z+1). The old single-slot cache (a validated slot index) hit
 * ~65-94%, and every hit still went last -> keys[last] -> vals[last] -> vals[i] (dependent loads). Now four entries
 * indexed by (chunkX & 1, chunkZ & 1) - i.e. key bits 16 and 0 - hold (key, stored value) directly, so any 2x2
 * neighbourhood hits without touching the table, with no dependent load on mutable state. Exactness: the cache
 * holds only values that are in the map. putInt writes the new value into the entry of its key, removeInt
 * invalidates the entry of its key, clear() invalidates all; rehash and backward shifts move slots, not values, so
 * nothing else can change a key's value (the Map views are read-only). Misses are never cached.
 *
 * The static helpers are what the patched ok bytecode calls; with the feature disabled ok keeps a real HashMap and the
 * helpers perform exactly the vanilla boxed call.
 *
 * Map-contract notes (unreachable from ok, documented for future users): keys must be Integer; put() with any other
 * key (or a null key) throws ClassCastException / NullPointerException instead of storing it, and get/containsKey/
 * remove of a null or non-Integer key report "absent" (HashMap would support a null key).
 */
public final class ChunkmapIntMap extends AbstractMap<Object, Object> {
    private static final Object NULL = new Object();
    private static final int MIN_BITS = 10; // 1024 slots

    private final Thread owner = Thread.currentThread();
    private int[] keys;
    private Object[] vals; // null = empty slot
    private int mask, shift, size, resizeAt;
    private final int[] cKey = new int[4];
    private final Object[] cVal = new Object[4]; // stored value (NULL sentinel for a null value); null = empty entry

    // ---- dev-only instrumentation (-Db2bperf.chunkmap.stats=true); constant-folded away otherwise ----
    static final boolean STATS = Boolean.getBoolean("b2bperf.chunkmap.stats");
    private long sFind, sLastHit, sProbeHit, sProbeMiss, sMiss, sPrev, sPut, sRemove, sT0, sWin0;
    private int sMaxProbe, sMaxSize, sPrevKey;

    private void stat(int k, boolean lastHit, int probes, boolean hit) {
        sFind++;
        if (k == sPrevKey) sPrev++;
        sPrevKey = k;
        if (lastHit) sLastHit++;
        else {
            if (hit) sProbeHit += probes; else { sProbeMiss += probes; sMiss++; }
            if (probes > sMaxProbe) sMaxProbe = probes;
        }
        if (size > sMaxSize) sMaxSize = size;
        long now = System.nanoTime();
        if (sT0 == 0) sT0 = sWin0 = now;
        if (now - sWin0 > 10_000_000_000L) {
            sWin0 = now;
            long slow = sFind - sLastHit;
            System.out.printf("[b2bperf] chunkmap stats t=%ds finds=%d cacheHit=%.1f%% repeatPrevKey=%.1f%% "
                    + "probedHits=%d avgProbeHit=%.3f misses=%d avgProbeMiss=%.3f maxProbe=%d "
                    + "size=%d maxSize=%d cap=%d puts=%d removes=%d tombstones=0%n",
                    (now - sT0) / 1_000_000_000L, sFind, 100.0 * sLastHit / sFind, 100.0 * sPrev / sFind,
                    slow - sMiss, (slow - sMiss) == 0 ? 0.0 : (double) sProbeHit / (slow - sMiss), sMiss,
                    sMiss == 0 ? 0.0 : (double) sProbeMiss / sMiss, sMaxProbe,
                    size, sMaxSize, vals.length, sPut, sRemove);
        }
    }

    public ChunkmapIntMap() {
        alloc(MIN_BITS);
    }

    // ---- hooks called from patched ok ----

    public static Map newMap() {
        return ChunkmapConfig.MAP ? new ChunkmapIntMap() : new java.util.HashMap();
    }

    public static Object get(Map m, int k) {
        if (m instanceof ChunkmapIntMap) return ((ChunkmapIntMap) m).getInt(k);
        return m.get(Integer.valueOf(k));
    }

    public static boolean containsKey(Map m, int k) {
        if (m instanceof ChunkmapIntMap) return ((ChunkmapIntMap) m).containsInt(k);
        return m.containsKey(Integer.valueOf(k));
    }

    public static Object put(Map m, int k, Object v) {
        if (m instanceof ChunkmapIntMap) return ((ChunkmapIntMap) m).putInt(k, v);
        return m.put(Integer.valueOf(k), v);
    }

    // ---- thread confinement ----

    private void own() {
        if (Thread.currentThread() != owner) wrongThread();
    }

    private void wrongThread() {
        throw new IllegalStateException("[b2bperf] chunkmap: chunk provider map accessed from thread '"
                + Thread.currentThread().getName() + "' but it is confined to '" + owner.getName()
                + "' (Beta 1.7.3 worlds are main-thread only). Refusing, to protect the save; "
                + "disable with -Db2bperf.chunkmap.map=false if this is intended.");
    }

    // ---- int API ----

    private void alloc(int bits) {
        int cap = 1 << bits;
        keys = new int[cap];
        vals = new Object[cap];
        mask = cap - 1;
        shift = 32 - bits;
        resizeAt = cap >> 1; // load factor 0.5
    }

    private int slot(int k) {
        return (k * 0x9E3779B9) >>> shift;
    }

    /** Value-cache entry of key k: (chunkX & 1, chunkZ & 1) = key bits 16 and 0. */
    private static int ci(int k) {
        return (k >>> 15 & 2) | (k & 1);
    }

    /** Slot holding key k, or -1 (table probe; callers check the value cache first). */
    private int find(int k) {
        int[] ks = keys;
        Object[] vs = vals;
        int m = mask;
        int p = 0;
        for (int i = slot(k);; i = (i + 1) & m) {
            p++;
            if (vs[i] == null) {
                if (STATS) stat(k, false, p, false);
                return -1;
            }
            if (ks[i] == k) {
                if (STATS) stat(k, false, p, true);
                return i;
            }
        }
    }

    public Object getInt(int k) {
        own();
        int c = ci(k);
        Object v = cVal[c];
        if (v == null || cKey[c] != k) {
            int i = find(k);
            if (i < 0) return null;
            v = vals[i];
            cKey[c] = k;
            cVal[c] = v;
        } else if (STATS) stat(k, true, 0, true);
        return v == NULL ? null : v;
    }

    public boolean containsInt(int k) {
        own();
        int c = ci(k);
        if (cVal[c] != null && cKey[c] == k) {
            if (STATS) stat(k, true, 0, true);
            return true;
        }
        return find(k) >= 0;
    }

    public Object putInt(int k, Object v) {
        own();
        if (STATS) sPut++;
        Object sv = v == null ? NULL : v;
        int[] ks = keys;
        Object[] vs = vals;
        int m = mask;
        int i = slot(k);
        for (;; i = (i + 1) & m) {
            Object o = vs[i];
            if (o == null) break;
            if (ks[i] == k) {
                vs[i] = sv;
                int c = ci(k);
                cKey[c] = k;
                cVal[c] = sv;
                return o == NULL ? null : o;
            }
        }
        ks[i] = k;
        vs[i] = sv;
        int c = ci(k);
        cKey[c] = k;
        cVal[c] = sv;
        if (++size > resizeAt) rehash();
        return null;
    }

    public Object removeInt(int k) {
        own();
        int i = find(k);
        if (i < 0) return null;
        Object old = vals[i];
        if (STATS) sRemove++;
        int c = ci(k);
        if (cKey[c] == k) cVal[c] = null;
        int[] ks = keys;
        Object[] vs = vals;
        int m = mask;
        // backward-shift deletion: no tombstones, probe chains stay short
        int j = i;
        for (;;) {
            j = (j + 1) & m;
            Object o = vs[j];
            if (o == null) break;
            int h = slot(ks[j]);
            if (((j - h) & m) >= ((j - i) & m)) {
                ks[i] = ks[j];
                vs[i] = o;
                i = j;
            }
        }
        vs[i] = null;
        size--;
        return old == NULL ? null : old;
    }

    private void rehash() {
        int[] oks = keys;
        Object[] ovs = vals;
        alloc(Integer.numberOfTrailingZeros(oks.length) + 1);
        int[] ks = keys;
        Object[] vs = vals;
        int m = mask;
        for (int j = 0; j < oks.length; j++) {
            Object o = ovs[j];
            if (o == null) continue;
            int k = oks[j];
            int i = slot(k);
            while (vs[i] != null) i = (i + 1) & m;
            ks[i] = k;
            vs[i] = o;
        }
    }

    // ---- java.util.Map contract (Integer keys only, as used by ok) ----

    @Override
    public int size() {
        return size;
    }

    @Override
    public boolean isEmpty() {
        return size == 0;
    }

    @Override
    public Object get(Object key) {
        return key instanceof Integer ? getInt(((Integer) key).intValue()) : null;
    }

    @Override
    public boolean containsKey(Object key) {
        return key instanceof Integer && containsInt(((Integer) key).intValue());
    }

    @Override
    public Object put(Object key, Object value) {
        return putInt(((Integer) key).intValue(), value); // non-Integer key: ClassCastException (never happens in ok)
    }

    @Override
    public Object remove(Object key) {
        return key instanceof Integer ? removeInt(((Integer) key).intValue()) : null;
    }

    @Override
    public void clear() {
        own();
        alloc(MIN_BITS);
        size = 0;
        java.util.Arrays.fill(cVal, null);
    }

    @Override
    public Set<Map.Entry<Object, Object>> entrySet() {
        own();
        return new AbstractSet<Map.Entry<Object, Object>>() {
            @Override
            public int size() {
                return size;
            }

            @Override
            public Iterator<Map.Entry<Object, Object>> iterator() {
                own();
                return new Iterator<Map.Entry<Object, Object>>() {
                    final int[] ks = keys;
                    final Object[] vs = vals;
                    int i = advance(0);

                    int advance(int from) {
                        while (from < vs.length && vs[from] == null) from++;
                        return from;
                    }

                    public boolean hasNext() {
                        return i < vs.length;
                    }

                    public Map.Entry<Object, Object> next() {
                        own();
                        if (i >= vs.length) throw new NoSuchElementException();
                        Object v = vs[i];
                        Map.Entry<Object, Object> e = new AbstractMap.SimpleImmutableEntry<Object, Object>(
                                Integer.valueOf(ks[i]), v == NULL ? null : v);
                        i = advance(i + 1);
                        return e;
                    }

                    public void remove() {
                        throw new UnsupportedOperationException();
                    }
                };
            }
        };
    }
}
