/**
 * Kill switches for the chunkmap feature (read once at class init).
 *   -Db2bperf.chunkmap=false        disables everything below (exact vanilla behaviour)
 *   -Db2bperf.chunkmap.map=false    keep java.util.HashMap<Integer,Chunk> in ChunkProvider (ok)
 *   -Db2bperf.chunkmap.light=false  no light-value memo in ChunkCache (ew)
 * Dev-only: -Db2bperf.chunkmap.stats=true prints ChunkmapIntMap lookup/cache/probe stats every 10 s (ChunkmapIntMap.STATS).
 */
public final class ChunkmapConfig {
    public static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("b2bperf.chunkmap"));
    public static final boolean MAP = ENABLED && !"false".equalsIgnoreCase(System.getProperty("b2bperf.chunkmap.map"));
    public static final boolean LIGHT = ENABLED && !"false".equalsIgnoreCase(System.getProperty("b2bperf.chunkmap.light"));

    static {
        if (Boolean.getBoolean("b2bperf.verbose")) {
            System.out.println("[b2bperf] chunkmap map=" + MAP + " light=" + LIGHT);
        }
    }

    private ChunkmapConfig() {}
}
