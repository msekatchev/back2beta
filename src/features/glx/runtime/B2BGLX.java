import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;

import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL14C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.MemoryUtil;

/**
 * b2bperf.glx: VBO-backed OpenGL display-list emulator.
 *
 * Every GL11 display-list entry point used by the game (glGenLists/glNewList/glEndList/glCallList/glCallLists/
 * glDeleteLists/glListBase/glIsList) is redirected here with an identical descriptor. While a list is being
 * "compiled", Tessellator.draw() (nw.a()) hands its vertex data to {@link #tessDraw} instead of drawing, and the
 * matrix/state calls that the static audit found inside list bodies are redirected to the recording wrappers below.
 * At glEndList the recorded stream is compiled:
 *  - matrix ops whose push/pop are balanced inside the list are evaluated on the CPU and BAKED into the vertex
 *    positions (translation + ~unit uniform scale only; anything else keeps an explicit glMultMatrix around the
 *    draw so normals/lighting stay identical); a remaining net transform (font glyph advance) is replayed after
 *    the draws as one glTranslatef/glMultMatrixf;
 *  - other state ops (glColor, glBindTexture, glEnable, ...) are kept in order as commands;
 *  - all vertex data of the list goes to one contiguous range of a shared GPU arena page (GL15 VBO).
 * glCallLists() replays lists in order and coalesces consecutive draws that share arena page, mode and vertex
 * format into one glMultiDrawArrays (GL14), so ordering (translucent pass) is preserved exactly.
 *
 * GL state hygiene: emulated draws bind GL_ARRAY_BUFFER and set client arrays only for the duration of one
 * glCallList(s) call; afterwards GL_ARRAY_BUFFER is unbound and the client-array enables are restored to what the
 * game had (tracked via the redirected glEnableClientState/glDisableClientState calls).
 *
 * Kill switch: -Db2bperf.glx=false -> every entry point is a plain passthrough to GL11 (real display lists).
 * Runtime is main-thread only (as is all GL in the game).
 */
public final class B2BGLX {
    static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("b2bperf.glx", "true"));
    static final boolean DEBUG = Boolean.getBoolean("b2bperf.glx.debug");
    static final boolean MULTIDRAW = !"false".equalsIgnoreCase(System.getProperty("b2bperf.glx.multidraw", "true"));

    // ops (recording stream and compiled code share opcodes; DRAW args differ)
    static final int OP_DRAW = 1;       // rec: vstart count mode flags | code: page first count mode flags
    static final int OP_TRANSLATE = 2;  // fx fy fz
    static final int OP_SCALE = 3;      // fx fy fz
    static final int OP_ROTATE = 4;     // fa fx fy fz
    static final int OP_MULT = 5;       // 16 floats (column major)
    static final int OP_PUSH = 6;
    static final int OP_POP = 7;
    static final int OP_COLOR3 = 8;     // r g b
    static final int OP_COLOR4 = 9;     // r g b a
    static final int OP_NORMAL = 10;    // x y z
    static final int OP_ENABLE = 11;    // cap
    static final int OP_DISABLE = 12;   // cap
    static final int OP_BIND = 13;      // target tex
    static final int OP_CALL = 14;      // id
    static final int OP_CALLREL = 15;   // n (list base applied at execution time)

    // vertex format flags (== client-array bits) ; vertex array bit is CA_VERTEX
    static final int F_TEX = 1, F_COLOR = 2, F_NORMAL = 4, CA_VERTEX = 8;

    private static final int GL_COMPILE = 0x1300, GL_COMPILE_AND_EXECUTE = 0x1301;
    private static final int GL_VERTEX_ARRAY = 0x8074, GL_NORMAL_ARRAY = 0x8075, GL_COLOR_ARRAY = 0x8076,
            GL_TEXTURE_COORD_ARRAY = 0x8078;
    private static final int GL_FLOAT = 0x1406, GL_UNSIGNED_BYTE = 0x1401, GL_BYTE = 0x1400;

    /** 0 = not initialised, 1 = emulating, 2 = passthrough */
    static int state;

    /** read by the Tessellator hook (nw.a()) */
    public static boolean recording;
    static boolean recExecute;
    static int recId;
    static int listBase;
    static int frame;

    // ---- list table ----
    static final B2BGLXList GENERATED = new B2BGLXList(); // shared marker for generated-but-never-compiled names
    static B2BGLXList[] lists = new B2BGLXList[8192];
    static int listCount;

    // ---- recording buffers ----
    static int[] rv = new int[1 << 16];  // raw vertex ints (8 per vertex)
    static int rvLen;
    static int[] rc = new int[256];      // recorded ops
    static int rcLen;
    // ---- compile scratch ----
    static int[] oc = new int[256];
    static int ocLen;
    static final double[] M = new double[16];
    static double[][] mstack = new double[32][16];
    static final float[] mf = new float[16];

    // client-array shadow (what the game has enabled)
    static int shadowMask;

    // ---- replay context ----
    static boolean ctxActive;
    static int ctxPage = -1, ctxPtr, ctxMask;
    static boolean ctxTexValid;
    static int ctxTexTarget, ctxTex;
    static int bPage = -1, bMode, bFlags, bN;
    static IntBuffer bFirst, bCount;
    static long bFirstAddr, bCountAddr;

    // stats
    static long sDraws, sFlushes, sMulti, sCalls, sCompiles, sBaked, sLiteral, sUploadBytes;
    static long lastStatNs;
    private static boolean warnedNested, warnedEnd, warnedBad, warnedDepth;

    private B2BGLX() {}

    static boolean active() {
        if (state == 0) init();
        return state == 1;
    }

    private static void init() {
        state = 2;
        if (!ENABLED) {
            System.out.println("[glx] disabled (-Db2bperf.glx=false): real GL display lists");
            return;
        }
        try {
            GLCapabilities c = GL.getCapabilities();
            if (!c.OpenGL15 || !c.OpenGL14) {
                System.out.println("[glx] OpenGL 1.5 (VBO) / 1.4 (glMultiDrawArrays) not available: real GL display lists");
                return;
            }
            allocBatch(4096);
            state = 1;
            System.out.println("[glx] display-list emulation active (VBO arena page " + (B2BGLXArena.PAGE_VERTS * 32 >> 20)
                    + " MiB, multidraw=" + MULTIDRAW + ", " + GL11.glGetString(GL11.GL_RENDERER) + ")");
        } catch (Throwable t) {
            System.out.println("[glx] init failed, using real GL display lists: " + t);
            state = 2;
        }
    }

    private static void allocBatch(int n) {
        bFirst = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asIntBuffer();
        bCount = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asIntBuffer();
        bFirstAddr = MemoryUtil.memAddress(bFirst);
        bCountAddr = MemoryUtil.memAddress(bCount);
    }

    // =====================================================================================================
    // display-list API (identical descriptors to org/lwjgl/opengl/GL11)
    // =====================================================================================================

    public static int glGenLists(int range) {
        int base = GL11.glGenLists(range); // reserve real names: ids stay unique w.r.t. any non-redirected user
        if (!active() || base == 0) return base;
        ensureTable(base + range);
        for (int i = 0; i < range; i++) {
            if (lists[base + i] == null) listCount++;
            lists[base + i] = GENERATED;
        }
        return base;
    }

    public static boolean glIsList(int list) {
        if (!active()) return GL11.glIsList(list);
        if (list > 0 && list < lists.length && lists[list] != null) return true;
        return GL11.glIsList(list);
    }

    public static void glListBase(int base) {
        if (active()) {
            if (recording) {
                warnBad("glListBase inside glNewList is not supported; applied immediately");
            }
            listBase = base;
        }
        GL11.glListBase(base);
    }

    public static void glDeleteLists(int list, int range) {
        if (active() && list > 0 && range > 0) {
            int end = Math.min(lists.length, list + range);
            for (int id = list; id < end; id++) {
                B2BGLXList l = lists[id];
                if (l == null) continue;
                freeAlloc(l);
                lists[id] = null;
                listCount--;
            }
        }
        GL11.glDeleteLists(list, range);
    }

    public static void glNewList(int list, int mode) {
        if (!active()) {
            GL11.glNewList(list, mode);
            return;
        }
        if (recording) {
            if (!warnedNested) {
                warnedNested = true;
                System.out.println("[glx] glNewList(" + list + ") while compiling list " + recId + " ignored (GL_INVALID_OPERATION)");
            }
            return;
        }
        if (list <= 0) {
            warnBad("glNewList(" + list + ") ignored (GL_INVALID_VALUE)");
            return;
        }
        if (mode != GL_COMPILE && mode != GL_COMPILE_AND_EXECUTE) {
            warnBad("glNewList mode " + mode + " ignored (GL_INVALID_ENUM)");
            return;
        }
        recording = true;
        recExecute = mode == GL_COMPILE_AND_EXECUTE;
        recId = list;
        rvLen = 0;
        rcLen = 0;
    }

    public static void glEndList() {
        if (!active()) {
            GL11.glEndList();
            return;
        }
        if (!recording) {
            if (!warnedEnd) {
                warnedEnd = true;
                System.out.println("[glx] glEndList without glNewList ignored (GL_INVALID_OPERATION)");
            }
            return;
        }
        recording = false;
        recExecute = false;
        if (DEBUG) {
            long t0 = System.nanoTime();
            compile(recId);
            fCompileNs += System.nanoTime() - t0;
            fCompiles++;
        } else {
            compile(recId);
        }
    }

    public static void glCallList(int list) {
        if (!active()) {
            if (PROBE) probeBefore();
            GL11.glCallList(list);
            if (PROBE) probeAfter(0);
            return;
        }
        if (recording) {
            recOp1(OP_CALL, list);
            if (!recExecute) return;
        }
        sCalls++;
        if (PROBE) probeBefore();
        begin();
        exec(list, 0);
        flush();
        end();
        if (PROBE) probeAfter(0);
    }

    public static void glCallLists(IntBuffer ids) {
        if (!active()) {
            if (PROBE) probeBefore();
            GL11.glCallLists(ids);
            if (PROBE) probeAfter(1);
            return;
        }
        int p = ids.position(), e = ids.limit();
        if (recording) {
            for (int i = p; i < e; i++) recOp1(OP_CALLREL, ids.get(i));
            if (!recExecute) return;
        }
        sCalls++;
        long t0 = DEBUG ? System.nanoTime() : 0;
        if (PROBE) probeBefore();
        begin();
        int base = listBase;
        for (int i = p; i < e; i++) exec(base + ids.get(i), 0);
        flush();
        end();
        if (PROBE) probeAfter(1);
        if (DEBUG) {
            long dt = System.nanoTime() - t0;
            fCallNs += dt;
            sCallNs += dt;
        }
    }

    public static void glCallLists(ByteBuffer ids) {
        if (!active()) {
            GL11.glCallLists(ids);
            return;
        }
        int p = ids.position(), e = ids.limit();
        if (recording) {
            for (int i = p; i < e; i++) recOp1(OP_CALLREL, ids.get(i) & 0xFF);
            if (!recExecute) return;
        }
        sCalls++;
        begin();
        int base = listBase;
        for (int i = p; i < e; i++) exec(base + (ids.get(i) & 0xFF), 0);
        flush();
        end();
    }

    public static void glCallLists(ShortBuffer ids) {
        if (!active()) {
            GL11.glCallLists(ids);
            return;
        }
        int p = ids.position(), e = ids.limit();
        if (recording) {
            for (int i = p; i < e; i++) recOp1(OP_CALLREL, ids.get(i) & 0xFFFF);
            if (!recExecute) return;
        }
        sCalls++;
        begin();
        int base = listBase;
        for (int i = p; i < e; i++) exec(base + (ids.get(i) & 0xFFFF), 0);
        flush();
        end();
    }

    // =====================================================================================================
    // recording wrappers (redirected only at call sites that can run between glNewList and glEndList)
    // =====================================================================================================

    public static void glTranslatef(float x, float y, float z) {
        if (recording) {
            recOp3f(OP_TRANSLATE, x, y, z);
            if (!recExecute) return;
        }
        GL11.glTranslatef(x, y, z);
    }

    public static void glScalef(float x, float y, float z) {
        if (recording) {
            recOp3f(OP_SCALE, x, y, z);
            if (!recExecute) return;
        }
        GL11.glScalef(x, y, z);
    }

    public static void glRotatef(float a, float x, float y, float z) {
        if (recording) {
            recOp4f(OP_ROTATE, a, x, y, z);
            if (!recExecute) return;
        }
        GL11.glRotatef(a, x, y, z);
    }

    public static void glPushMatrix() {
        if (recording) {
            recOp0(OP_PUSH);
            if (!recExecute) return;
        }
        GL11.glPushMatrix();
    }

    public static void glPopMatrix() {
        if (recording) {
            recOp0(OP_POP);
            if (!recExecute) return;
        }
        GL11.glPopMatrix();
    }

    public static void glColor3f(float r, float g, float b) {
        if (recording) {
            recOp3f(OP_COLOR3, r, g, b);
            if (!recExecute) return;
        }
        GL11.glColor3f(r, g, b);
    }

    public static void glColor4f(float r, float g, float b, float a) {
        if (recording) {
            recOp4f(OP_COLOR4, r, g, b, a);
            if (!recExecute) return;
        }
        GL11.glColor4f(r, g, b, a);
    }

    public static void glNormal3f(float x, float y, float z) {
        if (recording) {
            recOp3f(OP_NORMAL, x, y, z);
            if (!recExecute) return;
        }
        GL11.glNormal3f(x, y, z);
    }

    public static void glEnable(int cap) {
        if (recording) {
            recOp1(OP_ENABLE, cap);
            if (!recExecute) return;
        }
        GL11.glEnable(cap);
    }

    public static void glDisable(int cap) {
        if (recording) {
            recOp1(OP_DISABLE, cap);
            if (!recExecute) return;
        }
        GL11.glDisable(cap);
    }

    public static void glBindTexture(int target, int tex) {
        if (recording) {
            ensureRc(3);
            rc[rcLen++] = OP_BIND;
            rc[rcLen++] = target;
            rc[rcLen++] = tex;
            if (!recExecute) return;
        }
        GL11.glBindTexture(target, tex);
    }

    // client-array shadow (never compiled into lists in GL either)
    public static void glEnableClientState(int cap) {
        shadowMask |= caBit(cap);
        GL11.glEnableClientState(cap);
    }

    public static void glDisableClientState(int cap) {
        shadowMask &= ~caBit(cap);
        GL11.glDisableClientState(cap);
    }

    private static int caBit(int cap) {
        switch (cap) {
            case GL_VERTEX_ARRAY: return CA_VERTEX;
            case GL_TEXTURE_COORD_ARRAY: return F_TEX;
            case GL_COLOR_ARRAY: return F_COLOR;
            case GL_NORMAL_ARRAY: return F_NORMAL;
            default: return 0;
        }
    }

    // =====================================================================================================
    // Tessellator hook: called at the top of nw.a() (draw) after the "Not tesselating" check.
    // Returns true when the caller must skip its own draw (reset + return), false to draw normally.
    // =====================================================================================================
    public static boolean tessDraw(int[] data, int verts, int drawMode, boolean quadsAsTris, boolean tex, boolean color, boolean normal) {
        if (!recording) return false;
        if (verts > 0) {
            int mode = (drawMode == 7 && quadsAsTris) ? 4 : drawMode;
            int n = verts * 8;
            if (rvLen + n > rv.length) {
                int cap = rv.length;
                while (cap < rvLen + n) cap *= 2;
                rv = java.util.Arrays.copyOf(rv, cap);
            }
            System.arraycopy(data, 0, rv, rvLen, n);
            ensureRc(5);
            rc[rcLen++] = OP_DRAW;
            rc[rcLen++] = rvLen >> 3;
            rc[rcLen++] = verts;
            rc[rcLen++] = mode;
            rc[rcLen++] = (tex ? F_TEX : 0) | (color ? F_COLOR : 0) | (normal ? F_NORMAL : 0);
            rvLen += n;
        }
        return !recExecute;
    }

    /** Per-frame hook (inserted before Display.update()). */
    public static void frame() {
        if (state != 1) return;
        frame++;
        B2BGLXArena.frame(frame, B2BGLXArena.deferredVerts > (256L << 20) / 32);
        if (DEBUG) {
            long now = System.nanoTime();
            if (lastFrameNs != 0 && now - lastFrameNs > 50_000_000L) {
                System.out.println("[glx] slow frame " + frame + ": " + (now - lastFrameNs) / 1000000 + " ms; compiles=" + fCompiles
                        + " (" + fCompileNs / 1000000 + " ms) callLists=" + fCallNs / 1000000 + " ms pages=" + B2BGLXArena.pageCount);
            }
            lastFrameNs = now;
            fCompiles = 0;
            fCompileNs = fCallNs = 0;
            if (now - lastStatNs > 5_000_000_000L) {
                if (lastStatNs != 0) {
                    int fr = Math.max(1, statFrames);
                    System.out.println("[glx] frame " + frame + " lists=" + listCount + " compiles=" + sCompiles + " (baked " + sBaked
                            + ", literal " + sLiteral + ") uploadMB=" + (sUploadBytes >> 20) + " | per frame: calls=" + sCalls / fr
                            + " draws=" + sDraws / fr + " callListsMs=" + String.format("%.2f", sCallNs / 1e6 / fr) + " flushes=" + sFlushes / fr + " brkPage=" + sBrkPage / fr + " brkFmt=" + sBrkFmt / fr + " multi=" + sMulti / fr + " | "
                            + B2BGLXArena.stats());
                }
                sCalls = sDraws = sFlushes = sMulti = sCallNs = sBrkPage = sBrkFmt = 0;
                statFrames = 0;
                lastStatNs = now;
            }
            statFrames++;
        }
    }

    static int statFrames, fCompiles;

    // ---- dev-only GL state probe (-Db2bperf.glx.probe=true): compares GL state before/after list calls ----
    static final boolean PROBE = Boolean.getBoolean("b2bperf.glx.probe");
    static final float[] pc0 = new float[4], pc1 = new float[4], pn0 = new float[4], pn1 = new float[4];
    static final long[][] pStat = new long[2][5]; // [api][calls, colorChanged, normalChanged, vboBound, clientArrayMismatch]
    static long pLastNs;

    static void probeBefore() {
        org.lwjgl.opengl.GL11C.glGetFloatv(0x0B00, pc0);
        org.lwjgl.opengl.GL11C.glGetFloatv(0x0B02, pn0);
    }

    static void probeAfter(int api) {
        org.lwjgl.opengl.GL11C.glGetFloatv(0x0B00, pc1);
        org.lwjgl.opengl.GL11C.glGetFloatv(0x0B02, pn1);
        long[] st = pStat[api];
        st[0]++;
        if (!java.util.Arrays.equals(pc0, pc1)) st[1]++;
        if (!java.util.Arrays.equals(pn0, pn1)) st[2]++;
        if (org.lwjgl.opengl.GL11C.glGetInteger(0x8894) != 0) st[3]++;
        int m = (org.lwjgl.opengl.GL11C.glIsEnabled(GL_VERTEX_ARRAY) ? CA_VERTEX : 0)
                | (org.lwjgl.opengl.GL11C.glIsEnabled(GL_TEXTURE_COORD_ARRAY) ? F_TEX : 0)
                | (org.lwjgl.opengl.GL11C.glIsEnabled(GL_COLOR_ARRAY) ? F_COLOR : 0)
                | (org.lwjgl.opengl.GL11C.glIsEnabled(GL_NORMAL_ARRAY) ? F_NORMAL : 0);
        if (m != shadowMask) st[4]++;
        long now = System.nanoTime();
        if (now - pLastNs > 5_000_000_000L) {
            pLastNs = now;
            System.out.println("[glx-probe] emu=" + (state == 1) + " callList[calls,colorChg,normalChg,vboBound,caMismatch]="
                    + java.util.Arrays.toString(pStat[0]) + " callLists=" + java.util.Arrays.toString(pStat[1]));
        }
    }
    static long sBrkPage, sBrkFmt;
    static long lastFrameNs, fCompileNs, fCallNs, sCallNs;

    // =====================================================================================================
    // recording helpers
    // =====================================================================================================
    private static void ensureRc(int n) {
        if (rcLen + n > rc.length) rc = java.util.Arrays.copyOf(rc, Math.max(rc.length * 2, rcLen + n));
    }

    private static void recOp0(int op) {
        ensureRc(1);
        rc[rcLen++] = op;
    }

    private static void recOp1(int op, int a) {
        ensureRc(2);
        rc[rcLen++] = op;
        rc[rcLen++] = a;
    }

    private static void recOp3f(int op, float a, float b, float c) {
        ensureRc(4);
        rc[rcLen++] = op;
        rc[rcLen++] = Float.floatToRawIntBits(a);
        rc[rcLen++] = Float.floatToRawIntBits(b);
        rc[rcLen++] = Float.floatToRawIntBits(c);
    }

    private static void recOp4f(int op, float a, float b, float c, float d) {
        ensureRc(5);
        rc[rcLen++] = op;
        rc[rcLen++] = Float.floatToRawIntBits(a);
        rc[rcLen++] = Float.floatToRawIntBits(b);
        rc[rcLen++] = Float.floatToRawIntBits(c);
        rc[rcLen++] = Float.floatToRawIntBits(d);
    }

    static int opLen(int op) {
        switch (op) {
            case OP_DRAW: return 5;
            case OP_TRANSLATE: case OP_SCALE: case OP_COLOR3: case OP_NORMAL: return 4;
            case OP_ROTATE: case OP_COLOR4: return 5;
            case OP_MULT: return 17;
            case OP_PUSH: case OP_POP: return 1;
            case OP_ENABLE: case OP_DISABLE: case OP_CALL: case OP_CALLREL: return 2;
            case OP_BIND: return 3;
            default: throw new IllegalStateException("glx: bad op " + op);
        }
    }

    // =====================================================================================================
    // compile
    // =====================================================================================================
    private static void compile(int id) {
        sCompiles++;
        ensureTable(id + 1);
        B2BGLXList l = lists[id];
        if (l == null || l == GENERATED) {
            if (l == null) listCount++;
            l = new B2BGLXList();
            lists[id] = l;
        }
        // 1. decide baked vs literal: matrix stack must be balanced inside the list and no nested list calls
        boolean literal = false;
        int depth = 0, maxDepth = 0;
        for (int pc = 0; pc < rcLen; pc += opLen(rc[pc])) {
            int op = rc[pc];
            if (op == OP_PUSH) {
                depth++;
                if (depth > maxDepth) maxDepth = depth;
            } else if (op == OP_POP) {
                if (depth == 0) {
                    literal = true;
                    break;
                }
                depth--;
            } else if (op == OP_CALL || op == OP_CALLREL) {
                literal = true;
                break;
            }
        }
        if (depth != 0 || maxDepth > 30) literal = true;

        int vertsTotal = rvLen >> 3;
        int newPage = -1, newOff = 0;
        if (vertsTotal > 0) {
            B2BGLXArena.alloc(vertsTotal);
            newPage = B2BGLXArena.resPage;
            newOff = B2BGLXArena.resOff;
        }
        ocLen = 0;
        lastDrawAt = -1;
        if (literal) {
            sLiteral++;
            for (int pc = 0; pc < rcLen; ) {
                int op = rc[pc], n = opLen(op);
                if (op == OP_DRAW) emitDraw(newPage, newOff + rc[pc + 1], rc[pc + 2], rc[pc + 3], rc[pc + 4]);
                else emitRaw(pc, n);
                pc += n;
            }
        } else {
            sBaked++;
            identity(M);
            int sp = 0;
            for (int pc = 0; pc < rcLen; ) {
                int op = rc[pc], n = opLen(op);
                switch (op) {
                    case OP_TRANSLATE:
                        translate(M, f(pc + 1), f(pc + 2), f(pc + 3));
                        break;
                    case OP_SCALE:
                        scale(M, f(pc + 1), f(pc + 2), f(pc + 3));
                        break;
                    case OP_ROTATE:
                        rotate(M, f(pc + 1), f(pc + 2), f(pc + 3), f(pc + 4));
                        break;
                    case OP_PUSH:
                        System.arraycopy(M, 0, mstack[sp++], 0, 16);
                        break;
                    case OP_POP:
                        System.arraycopy(mstack[--sp], 0, M, 0, 16);
                        break;
                    case OP_DRAW: {
                        int vs = rc[pc + 1], cnt = rc[pc + 2], mode = rc[pc + 3], fl = rc[pc + 4];
                        if (isIdentity(M)) {
                            emitDraw(newPage, newOff + vs, cnt, mode, fl);
                        } else if (bakeable(M)) {
                            bake(vs, cnt);
                            emitDraw(newPage, newOff + vs, cnt, mode, fl);
                        } else {
                            emitOp0(OP_PUSH);
                            emitMult(M);
                            emitDraw(newPage, newOff + vs, cnt, mode, fl);
                            emitOp0(OP_POP);
                        }
                        break;
                    }
                    default:
                        emitRaw(pc, n);
                        break;
                }
                pc += n;
            }
            if (!isIdentity(M)) {
                if (M[0] == 1 && M[5] == 1 && M[10] == 1 && M[1] == 0 && M[2] == 0 && M[4] == 0 && M[6] == 0 && M[8] == 0 && M[9] == 0) {
                    ensureOc(4);
                    oc[ocLen++] = OP_TRANSLATE;
                    oc[ocLen++] = Float.floatToRawIntBits((float) M[12]);
                    oc[ocLen++] = Float.floatToRawIntBits((float) M[13]);
                    oc[ocLen++] = Float.floatToRawIntBits((float) M[14]);
                } else {
                    emitMult(M);
                }
            }
        }
        // upload (all draws of the list are one contiguous range, in recording order)
        if (vertsTotal > 0) {
            B2BGLXArena.upload(newPage, newOff, rv, 0, rvLen);
            sUploadBytes += (long) rvLen * 4;
        }
        freeAlloc(l);
        l.allocPage = newPage;
        l.allocOff = newOff;
        l.allocLen = vertsTotal;
        l.empty = ocLen == 0;
        l.pure = ocLen == 6 && oc[0] == OP_DRAW;
        if (l.pure) {
            l.page = oc[1];
            l.first = oc[2];
            l.count = oc[3];
            l.mode = oc[4];
            l.flags = oc[5];
            l.codeLen = 0;
        } else {
            if (l.code == null || l.code.length < ocLen) l.code = new int[Math.max(ocLen, 8)];
            System.arraycopy(oc, 0, l.code, 0, ocLen);
            l.codeLen = ocLen;
        }
        rvLen = 0;
        rcLen = 0;
    }

    private static void freeAlloc(B2BGLXList l) {
        if (l == GENERATED) return;
        if (l.allocPage >= 0 && l.allocLen > 0) B2BGLXArena.free(l.allocPage, l.allocOff, l.allocLen, frame);
        l.allocPage = -1;
        l.allocLen = 0;
        l.empty = true;
        l.pure = false;
        l.codeLen = 0;
    }

    private static float f(int i) {
        return Float.intBitsToFloat(rc[i]);
    }

    private static void ensureOc(int n) {
        if (ocLen + n > oc.length) oc = java.util.Arrays.copyOf(oc, Math.max(oc.length * 2, ocLen + n));
    }

    private static void emitOp0(int op) {
        ensureOc(1);
        oc[ocLen++] = op;
    }

    private static void emitRaw(int pc, int n) {
        ensureOc(n);
        System.arraycopy(rc, pc, oc, ocLen, n);
        ocLen += n;
    }

    private static void emitMult(double[] m) {
        ensureOc(17);
        oc[ocLen++] = OP_MULT;
        for (int i = 0; i < 16; i++) oc[ocLen++] = Float.floatToRawIntBits((float) m[i]);
    }

    private static int lastDrawAt = -1;

    private static boolean mergeable(int mode) {
        return mode == 0 /*POINTS*/ || mode == 1 /*LINES*/ || mode == 4 /*TRIANGLES*/ || mode == 7 /*QUADS*/;
    }

    private static void emitDraw(int page, int first, int count, int mode, int flags) {
        // merge with the immediately preceding draw if possible (same format, contiguous, independent primitives)
        if (ocLen >= 6 && oc[ocLen - 6] == OP_DRAW && lastDrawAt == ocLen - 6 && oc[ocLen - 5] == page
                && oc[ocLen - 4] + oc[ocLen - 3] == first && oc[ocLen - 2] == mode && oc[ocLen - 1] == flags && mergeable(mode)) {
            oc[ocLen - 3] += count;
            return;
        }
        ensureOc(6);
        lastDrawAt = ocLen;
        oc[ocLen++] = OP_DRAW;
        oc[ocLen++] = page;
        oc[ocLen++] = first;
        oc[ocLen++] = count;
        oc[ocLen++] = mode;
        oc[ocLen++] = flags;
    }

    // ---- matrix helpers (column-major, like GL) ----
    private static void identity(double[] m) {
        for (int i = 0; i < 16; i++) m[i] = (i % 5 == 0) ? 1 : 0;
    }

    private static boolean isIdentity(double[] m) {
        for (int i = 0; i < 16; i++) if (m[i] != ((i % 5 == 0) ? 1 : 0)) return false;
        return true;
    }

    /** translation + (near-)unit axis scale only: baking keeps normals/lighting identical */
    private static boolean bakeable(double[] m) {
        return m[1] == 0 && m[2] == 0 && m[4] == 0 && m[6] == 0 && m[8] == 0 && m[9] == 0
                && m[3] == 0 && m[7] == 0 && m[11] == 0 && m[15] == 1
                && Math.abs(m[0] - 1) < 1e-4 && Math.abs(m[5] - 1) < 1e-4 && Math.abs(m[10] - 1) < 1e-4;
    }

    private static void translate(double[] m, double x, double y, double z) {
        m[12] += m[0] * x + m[4] * y + m[8] * z;
        m[13] += m[1] * x + m[5] * y + m[9] * z;
        m[14] += m[2] * x + m[6] * y + m[10] * z;
        m[15] += m[3] * x + m[7] * y + m[11] * z;
    }

    private static void scale(double[] m, double x, double y, double z) {
        for (int i = 0; i < 4; i++) {
            m[i] *= x;
            m[4 + i] *= y;
            m[8 + i] *= z;
        }
    }

    private static final double[] R = new double[16], T = new double[16];

    private static void rotate(double[] m, double angleDeg, double x, double y, double z) {
        double len = Math.sqrt(x * x + y * y + z * z);
        if (len == 0) return;
        x /= len; y /= len; z /= len;
        double a = Math.toRadians(angleDeg), c = Math.cos(a), s = Math.sin(a), t = 1 - c;
        identity(R);
        R[0] = x * x * t + c;     R[4] = x * y * t - z * s; R[8] = x * z * t + y * s;
        R[1] = y * x * t + z * s; R[5] = y * y * t + c;     R[9] = y * z * t - x * s;
        R[2] = x * z * t - y * s; R[6] = y * z * t + x * s; R[10] = z * z * t + c;
        for (int col = 0; col < 4; col++) {
            for (int row = 0; row < 4; row++) {
                double v = 0;
                for (int k = 0; k < 4; k++) v += m[k * 4 + row] * R[col * 4 + k];
                T[col * 4 + row] = v;
            }
        }
        System.arraycopy(T, 0, m, 0, 16);
    }

    private static void bake(int vstart, int count) {
        double m0 = M[0], m5 = M[5], m10 = M[10], tx = M[12], ty = M[13], tz = M[14];
        int[] d = rv;
        for (int i = vstart * 8, e = (vstart + count) * 8; i < e; i += 8) {
            d[i] = Float.floatToRawIntBits((float) (m0 * Float.intBitsToFloat(d[i]) + tx));
            d[i + 1] = Float.floatToRawIntBits((float) (m5 * Float.intBitsToFloat(d[i + 1]) + ty));
            d[i + 2] = Float.floatToRawIntBits((float) (m10 * Float.intBitsToFloat(d[i + 2]) + tz));
        }
    }

    private static void ensureTable(int n) {
        if (n > lists.length) {
            int cap = lists.length;
            while (cap < n) cap *= 2;
            lists = java.util.Arrays.copyOf(lists, cap);
        }
    }

    private static void warnBad(String s) {
        if (!warnedBad) {
            warnedBad = true;
            System.out.println("[glx] " + s);
        }
    }

    // =====================================================================================================
    // replay
    // =====================================================================================================
    private static void begin() {
        ctxActive = false;
        ctxPage = -1;
        ctxPtr = 0;
        ctxTexValid = false;
        bN = 0;
        bPage = -1;
    }

    private static void exec(int id, int depth) {
        B2BGLXList l = id > 0 && id < lists.length ? lists[id] : null;
        if (l == null) {
            if (id > 0) {
                flush();
                ctxTexValid = false;
                GL11.glCallList(id); // not one of ours (or not a list: GL no-op)
            }
            return;
        }
        if (l.empty) return;
        if (l.pure) {
            addDraw(l.page, l.first, l.count, l.mode, l.flags);
            return;
        }
        if (depth >= 64) {
            if (!warnedDepth) {
                warnedDepth = true;
                System.out.println("[glx] display list nesting deeper than 64 ignored");
            }
            return;
        }
        int[] c = l.code;
        for (int pc = 0, e = l.codeLen; pc < e; ) {
            int op = c[pc];
            switch (op) {
                case OP_DRAW:
                    addDraw(c[pc + 1], c[pc + 2], c[pc + 3], c[pc + 4], c[pc + 5]);
                    pc += 6;
                    continue;
                case OP_TRANSLATE:
                    flush();
                    GL11.glTranslatef(cf(c, pc + 1), cf(c, pc + 2), cf(c, pc + 3));
                    break;
                case OP_SCALE:
                    flush();
                    GL11.glScalef(cf(c, pc + 1), cf(c, pc + 2), cf(c, pc + 3));
                    break;
                case OP_ROTATE:
                    flush();
                    GL11.glRotatef(cf(c, pc + 1), cf(c, pc + 2), cf(c, pc + 3), cf(c, pc + 4));
                    break;
                case OP_MULT:
                    flush();
                    for (int i = 0; i < 16; i++) mf[i] = cf(c, pc + 1 + i);
                    GL11.glMultMatrixf(mf);
                    break;
                case OP_PUSH:
                    flush();
                    GL11.glPushMatrix();
                    break;
                case OP_POP:
                    flush();
                    GL11.glPopMatrix();
                    break;
                case OP_COLOR3:
                    flush();
                    GL11.glColor3f(cf(c, pc + 1), cf(c, pc + 2), cf(c, pc + 3));
                    break;
                case OP_COLOR4:
                    flush();
                    GL11.glColor4f(cf(c, pc + 1), cf(c, pc + 2), cf(c, pc + 3), cf(c, pc + 4));
                    break;
                case OP_NORMAL:
                    flush();
                    GL11.glNormal3f(cf(c, pc + 1), cf(c, pc + 2), cf(c, pc + 3));
                    break;
                case OP_ENABLE:
                    flush();
                    GL11.glEnable(c[pc + 1]);
                    break;
                case OP_DISABLE:
                    flush();
                    GL11.glDisable(c[pc + 1]);
                    break;
                case OP_BIND: {
                    int target = c[pc + 1], tex = c[pc + 2];
                    if (!(ctxTexValid && ctxTexTarget == target && ctxTex == tex)) {
                        flush();
                        GL11.glBindTexture(target, tex);
                        ctxTexValid = true;
                        ctxTexTarget = target;
                        ctxTex = tex;
                    }
                    break;
                }
                case OP_CALL:
                    exec(c[pc + 1], depth + 1);
                    break;
                case OP_CALLREL:
                    exec(listBase + c[pc + 1], depth + 1);
                    break;
                default:
                    throw new IllegalStateException("glx: corrupt list code op=" + op);
            }
            pc += opLen(op);
        }
    }

    private static float cf(int[] c, int i) {
        return Float.intBitsToFloat(c[i]);
    }

    private static void addDraw(int page, int first, int count, int mode, int flags) {
        if (bN > 0) {
            if (page != bPage || mode != bMode || flags != bFlags) {
                if (DEBUG) { if (page != bPage) sBrkPage++; else sBrkFmt++; }
                flush();
            } else if (mergeable(mode)) {
                int last = bN - 1;
                if (bFirst.get(last) + bCount.get(last) == first) { // contiguous in the arena: extend
                    bCount.put(last, bCount.get(last) + count);
                    return;
                }
            }
        }
        if (bN == bFirst.capacity()) {
            IntBuffer of = bFirst, ocn = bCount;
            allocBatch(bN * 2);
            for (int i = 0; i < bN; i++) {
                bFirst.put(i, of.get(i));
                bCount.put(i, ocn.get(i));
            }
        }
        bFirst.put(bN, first);
        bCount.put(bN, count);
        bN++;
        bPage = page;
        bMode = mode;
        bFlags = flags;
        if (!MULTIDRAW) flush();
    }

    private static void flush() {
        int n = bN;
        if (n == 0) return;
        bN = 0;
        setupArrays(bPage, bFlags);
        sFlushes++;
        sDraws += n;
        if (n == 1) {
            GL11.glDrawArrays(bMode, bFirst.get(0), bCount.get(0));
        } else {
            sMulti++;
            GL14C.nglMultiDrawArrays(bMode, bFirstAddr, bCountAddr, n);
        }
    }

    private static void setupArrays(int page, int flags) {
        if (!ctxActive) {
            ctxActive = true;
            ctxMask = shadowMask;
        }
        if (page != ctxPage) {
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, B2BGLXArena.vbo[page]);
            ctxPage = page;
            ctxPtr = 0;
        }
        int want = CA_VERTEX | flags;
        int missing = want & ~ctxPtr;
        if (missing != 0) {
            if ((missing & CA_VERTEX) != 0) GL11.glVertexPointer(3, GL_FLOAT, 32, 0L);
            if ((missing & F_TEX) != 0) GL11.glTexCoordPointer(2, GL_FLOAT, 32, 12L);
            if ((missing & F_COLOR) != 0) GL11.glColorPointer(4, GL_UNSIGNED_BYTE, 32, 20L);
            if ((missing & F_NORMAL) != 0) GL11.glNormalPointer(GL_BYTE, 32, 24L);
            ctxPtr |= missing;
        }
        if (want != ctxMask) {
            applyMask(ctxMask, want);
            ctxMask = want;
        }
    }

    private static void applyMask(int from, int to) {
        int diff = from ^ to;
        if ((diff & CA_VERTEX) != 0) toggle(GL_VERTEX_ARRAY, (to & CA_VERTEX) != 0);
        if ((diff & F_TEX) != 0) toggle(GL_TEXTURE_COORD_ARRAY, (to & F_TEX) != 0);
        if ((diff & F_COLOR) != 0) toggle(GL_COLOR_ARRAY, (to & F_COLOR) != 0);
        if ((diff & F_NORMAL) != 0) toggle(GL_NORMAL_ARRAY, (to & F_NORMAL) != 0);
    }

    private static void toggle(int cap, boolean on) {
        if (on) GL11.glEnableClientState(cap); else GL11.glDisableClientState(cap);
    }

    private static void end() {
        if (!ctxActive) return;
        ctxActive = false;
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
        if (ctxMask != shadowMask) applyMask(ctxMask, shadowMask);
        ctxPage = -1;
        ctxPtr = 0;
    }
}
