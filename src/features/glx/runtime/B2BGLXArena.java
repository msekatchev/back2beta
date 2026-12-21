import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;

import org.lwjgl.opengl.GL15C;
import org.lwjgl.system.MemoryUtil;

/**
 * GPU vertex arena for the display-list emulator (b2bperf.glx).
 * Shared fixed-size pages (GL_ARRAY_BUFFER objects) + dedicated buffers for oversize lists.
 * Allocation unit = one vertex (32 bytes, the Tessellator layout). First-fit over pages, free ranges are
 * kept sorted and coalesced. Freed ranges are quarantined for DEFER_FRAMES frames before they can be reused,
 * so glBufferSubData never targets a range the GPU may still be reading (avoids implicit sync stalls).
 * Main (GL) thread only.
 */
final class B2BGLXArena {
    static final int STRIDE = 32;
    static final int PAGE_VERTS = Integer.getInteger("b2bperf.glx.pageMB", 16) * 1024 * 1024 / STRIDE;
    static final int DEDICATED_VERTS = PAGE_VERTS / 2;
    static final int DEFER_FRAMES = Integer.getInteger("b2bperf.glx.deferFrames", 3);
    static final int USAGE = GL15C.GL_STATIC_DRAW;

    // pages
    static int[] vbo = new int[16];
    static int[] size = new int[16];      // verts
    static boolean[] dedicated = new boolean[16];
    static boolean[] live = new boolean[16];
    static int[][] freeOff = new int[16][];
    static int[][] freeLen = new int[16][];
    static int[] freeCnt = new int[16];
    static int[] usedVerts = new int[16];
    static int pageCount;

    // deferred frees: page, off, len, frame
    static int[] dPage = new int[1024], dOff = new int[1024], dLen = new int[1024], dFrame = new int[1024];
    static int dHead, dCount; // ring buffer
    static long deferredVerts;

    // stats
    static long totalAllocVerts, totalPageVerts;
    static int liveDedicated;

    /** result of alloc() */
    static int resPage, resOff;

    private B2BGLXArena() {}

    /** Allocate n vertices; sets resPage/resOff. */
    static void alloc(int n) {
        if (n > DEDICATED_VERTS) {
            int p = newPage(n, true);
            freeCnt[p] = 0;
            usedVerts[p] = n;
            resPage = p;
            resOff = 0;
            totalAllocVerts += n;
            return;
        }
        for (int p = 0; p < pageCount; p++) {
            if (!live[p] || dedicated[p]) continue;
            if (tryAlloc(p, n)) return;
        }
        int p = newPage(PAGE_VERTS, false);
        if (!tryAlloc(p, n)) throw new IllegalStateException("glx arena: fresh page too small for " + n);
    }

    private static boolean tryAlloc(int p, int n) {
        int[] fo = freeOff[p], fl = freeLen[p];
        int c = freeCnt[p];
        for (int i = 0; i < c; i++) {
            if (fl[i] >= n) {
                resPage = p;
                resOff = fo[i];
                if (fl[i] == n) {
                    System.arraycopy(fo, i + 1, fo, i, c - i - 1);
                    System.arraycopy(fl, i + 1, fl, i, c - i - 1);
                    freeCnt[p] = c - 1;
                } else {
                    fo[i] += n;
                    fl[i] -= n;
                }
                usedVerts[p] += n;
                totalAllocVerts += n;
                return true;
            }
        }
        return false;
    }

    private static int newPage(int verts, boolean ded) {
        int p = -1;
        for (int i = 0; i < pageCount; i++) if (!live[i]) { p = i; break; }
        if (p < 0) {
            if (pageCount == vbo.length) grow();
            p = pageCount++;
        }
        int id = GL15C.glGenBuffers();
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, id);
        GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, (long) verts * STRIDE, USAGE);
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
        vbo[p] = id;
        size[p] = verts;
        dedicated[p] = ded;
        live[p] = true;
        freeOff[p] = new int[64];
        freeLen[p] = new int[64];
        freeOff[p][0] = 0;
        freeLen[p][0] = verts;
        freeCnt[p] = 1;
        usedVerts[p] = 0;
        totalPageVerts += verts;
        if (ded) liveDedicated++;
        if (B2BGLX.DEBUG) System.out.println("[glx] new " + (ded ? "dedicated buffer " : "arena page ") + p + " (" + (verts * (long) STRIDE >> 10) + " KiB)");
        return p;
    }

    private static void grow() {
        int n = vbo.length * 2;
        vbo = java.util.Arrays.copyOf(vbo, n);
        size = java.util.Arrays.copyOf(size, n);
        dedicated = java.util.Arrays.copyOf(dedicated, n);
        live = java.util.Arrays.copyOf(live, n);
        freeOff = java.util.Arrays.copyOf(freeOff, n);
        freeLen = java.util.Arrays.copyOf(freeLen, n);
        freeCnt = java.util.Arrays.copyOf(freeCnt, n);
        usedVerts = java.util.Arrays.copyOf(usedVerts, n);
    }

    /** Free a range (deferred until the GPU is surely done with it). */
    static void free(int p, int off, int n, int frame) {
        if (n <= 0) return;
        if (dCount == dPage.length) growDeferred();
        int i = (dHead + dCount) % dPage.length;
        dPage[i] = p;
        dOff[i] = off;
        dLen[i] = n;
        dFrame[i] = frame;
        dCount++;
        deferredVerts += n;
        totalAllocVerts -= n;
    }

    private static void growDeferred() {
        int n = dPage.length, m = n * 2;
        int[] a = new int[m], b = new int[m], c = new int[m], d = new int[m];
        for (int k = 0; k < dCount; k++) {
            int i = (dHead + k) % n;
            a[k] = dPage[i]; b[k] = dOff[i]; c[k] = dLen[i]; d[k] = dFrame[i];
        }
        dPage = a; dOff = b; dLen = c; dFrame = d;
        dHead = 0;
    }

    /** Called once per frame: release ranges freed at least DEFER_FRAMES frames ago. */
    static void frame(int frame, boolean force) {
        while (dCount > 0) {
            int i = dHead;
            if (!force && frame - dFrame[i] < DEFER_FRAMES) break;
            release(dPage[i], dOff[i], dLen[i]);
            deferredVerts -= dLen[i];
            dHead = (dHead + 1) % dPage.length;
            dCount--;
        }
    }

    private static void release(int p, int off, int n) {
        usedVerts[p] -= n;
        if (dedicated[p]) {
            deletePage(p);
            return;
        }
        int[] fo = freeOff[p], fl = freeLen[p];
        int c = freeCnt[p];
        // binary search insertion point
        int lo = 0, hi = c;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (fo[mid] < off) lo = mid + 1; else hi = mid;
        }
        boolean mergePrev = lo > 0 && fo[lo - 1] + fl[lo - 1] == off;
        boolean mergeNext = lo < c && off + n == fo[lo];
        if (mergePrev && mergeNext) {
            fl[lo - 1] += n + fl[lo];
            System.arraycopy(fo, lo + 1, fo, lo, c - lo - 1);
            System.arraycopy(fl, lo + 1, fl, lo, c - lo - 1);
            freeCnt[p] = c - 1;
        } else if (mergePrev) {
            fl[lo - 1] += n;
        } else if (mergeNext) {
            fo[lo] = off;
            fl[lo] += n;
        } else {
            if (c == fo.length) {
                freeOff[p] = fo = java.util.Arrays.copyOf(fo, c * 2);
                freeLen[p] = fl = java.util.Arrays.copyOf(fl, c * 2);
            }
            System.arraycopy(fo, lo, fo, lo + 1, c - lo);
            System.arraycopy(fl, lo, fl, lo + 1, c - lo);
            fo[lo] = off;
            fl[lo] = n;
            freeCnt[p] = c + 1;
        }
        if (usedVerts[p] == 0 && countLiveShared() > 1) deletePage(p); // give memory back (e.g. render distance change)
    }

    private static int countLiveShared() {
        int k = 0;
        for (int i = 0; i < pageCount; i++) if (live[i] && !dedicated[i]) k++;
        return k;
    }

    private static void deletePage(int p) {
        GL15C.glDeleteBuffers(vbo[p]);
        totalPageVerts -= size[p];
        if (dedicated[p]) liveDedicated--;
        live[p] = false;
        vbo[p] = 0;
        freeOff[p] = null;
        freeLen[p] = null;
        freeCnt[p] = 0;
        if (B2BGLX.DEBUG) System.out.println("[glx] released " + (dedicated[p] ? "dedicated buffer " : "arena page ") + p);
    }

    // ---- upload staging ----
    static ByteBuffer staging = ByteBuffer.allocateDirect(1 << 20).order(ByteOrder.nativeOrder());
    static IntBuffer stagingI = staging.asIntBuffer();

    /** Upload src[srcOff .. srcOff+nInts) to page p at vertex offset vOff. */
    static void upload(int p, int vOff, int[] src, int srcOff, int nInts) {
        long bytes = (long) nInts * 4;
        if (bytes > staging.capacity()) {
            int cap = staging.capacity();
            while (cap < bytes) cap *= 2;
            staging = ByteBuffer.allocateDirect(cap).order(ByteOrder.nativeOrder());
            stagingI = staging.asIntBuffer();
        }
        stagingI.clear();
        stagingI.put(src, srcOff, nInts);
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, vbo[p]);
        GL15C.nglBufferSubData(GL15C.GL_ARRAY_BUFFER, (long) vOff * STRIDE, bytes, MemoryUtil.memAddress(staging));
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
    }

    static String stats() {
        int pages = 0;
        for (int i = 0; i < pageCount; i++) if (live[i] && !dedicated[i]) pages++;
        return "pages=" + pages + " dedicated=" + liveDedicated + " gpuMB=" + (totalPageVerts * STRIDE >> 20)
                + " usedMB=" + (totalAllocVerts * STRIDE >> 20) + " deferredMB=" + (deferredVerts * STRIDE >> 20)
                + " deferredRanges=" + dCount;
    }
}
