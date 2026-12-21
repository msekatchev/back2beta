import java.util.*;

import b2bperf.patcher.Patch;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

/**
 * glx: VBO-backed display-list emulator (runtime: B2BGLX, B2BGLXArena, B2BGLXList).
 *  (1) EVERY call of GL11.{glGenLists,glNewList,glEndList,glCallList,glCallLists,glDeleteLists,glListBase,glIsList}
 *      in every class -> B2BGLX.<same name+desc>.
 *  (2) Recording context: every method that calls glNewList ("root") plus same-class methods invoked between
 *      glNewList and glEndList: GL11 matrix/state calls -> B2BGLX wrappers (record while compiling, else passthrough).
 *      Every GL11 call inside a glNewList..glEndList range must be one we can record (asserted). Deeper callees were
 *      audited offline (tools/Audit.java): the only GL they reach is Tessellator.draw().
 *  (3) nw.a()V (Tessellator.draw): after "isDrawing = false", call B2BGLX.tessDraw(rawBuffer, vertexCount, drawMode,
 *      convertQuadsToTriangles, hasTexture, hasColor, hasNormals); if it returns true -> reset() and return.
 *  (4) GL11.glEnableClientState/glDisableClientState (only in nw.a()) -> B2BGLX shadow-tracking wrappers.
 *  (5) B2BGLX.frame() inserted before every Display.update() (frame counter for deferred arena reuse).
 * Kill switch: -Db2bperf.glx=false (runtime passthrough to real GL display lists).
 */
public class GlxPatch implements Patch, Opcodes {
    static final String RT = "B2BGLX";
    static final String GL11 = "org/lwjgl/opengl/GL11";

    static final Map<String, Set<String>> LIST_OPS = new HashMap<>();
    static final Map<String, String> REC_OPS = new HashMap<>();
    static {
        LIST_OPS.put("glGenLists", set("(I)I"));
        LIST_OPS.put("glNewList", set("(II)V"));
        LIST_OPS.put("glEndList", set("()V"));
        LIST_OPS.put("glCallList", set("(I)V"));
        LIST_OPS.put("glCallLists", set("(Ljava/nio/IntBuffer;)V", "(Ljava/nio/ByteBuffer;)V", "(Ljava/nio/ShortBuffer;)V"));
        LIST_OPS.put("glDeleteLists", set("(II)V"));
        LIST_OPS.put("glListBase", set("(I)V"));
        LIST_OPS.put("glIsList", set("(I)Z"));
        REC_OPS.put("glTranslatef", "(FFF)V");
        REC_OPS.put("glScalef", "(FFF)V");
        REC_OPS.put("glRotatef", "(FFFF)V");
        REC_OPS.put("glPushMatrix", "()V");
        REC_OPS.put("glPopMatrix", "()V");
        REC_OPS.put("glColor3f", "(FFF)V");
        REC_OPS.put("glColor4f", "(FFFF)V");
        REC_OPS.put("glNormal3f", "(FFF)V");
        REC_OPS.put("glEnable", "(I)V");
        REC_OPS.put("glDisable", "(I)V");
        REC_OPS.put("glBindTexture", "(II)V");
    }

    static Set<String> set(String... s) {
        return new HashSet<>(Arrays.asList(s));
    }

    /** sites that must be found (class.method -> list op names) */
    static final String[][] EXPECTED_LIST_SITES = {
            {"dk", "a()V", "glNewList", "glEndList"},
            {"dk", "a(III)V", "glNewList", "glEndList"},
            {"dk", "d()V", "glCallList"},
            {"ge", "a(I)I", "glGenLists"},
            {"ge", "b(I)V", "glDeleteLists"},
            {"ge", "a()V", "glDeleteLists"},
            {"n", "<init>(Lnet/minecraft/client/Minecraft;Lji;)V", "glNewList", "glEndList"},
            {"n", "a(F)V", "glCallList"},
            {"ps", "a(F)V", "glCallList"},
            {"ps", "b(F)V", "glCallList"},
            {"ps", "d(F)V", "glNewList", "glEndList"},
            {"sj", "<init>(Lkv;Li;Lji;)V", "glNewList", "glEndList"},
            {"sj", "a(Ljava/lang/String;IIIZ)V", "glCallLists"},
            {"tg", "a()V", "glCallLists"},
    };
    static final String[] EXPECTED_ROOTS = {
            "dk.a()V", "dk.a(III)V", "n.<init>(Lnet/minecraft/client/Minecraft;Lji;)V", "ps.d(F)V", "sj.<init>(Lkv;Li;Lji;)V"};

    final Set<String> foundListSites = new HashSet<>(); // "cls.method.op"
    final Set<String> roots = new TreeSet<>();
    final Set<String> contexts = new TreeSet<>();
    final Map<String, Integer> listOpCounts = new TreeMap<>();
    int recRedirects, clientRedirects, frameHooks, frameHooksMc;
    boolean tessDone;

    @Override
    public String name() {
        return "glx";
    }

    @Override
    public boolean transform(String cls, ClassNode cn) {
        boolean changed = false;
        // (2) recording contexts first (needs the original GL11 owner of glNewList/glEndList)
        Set<String> ctx = new LinkedHashSet<>();
        for (MethodNode m : cn.methods) {
            boolean in = false, root = false;
            for (AbstractInsnNode x = m.instructions.getFirst(); x != null; x = x.getNext()) {
                if (!(x instanceof MethodInsnNode)) continue;
                MethodInsnNode mi = (MethodInsnNode) x;
                if (isGL(mi, "glNewList")) {
                    if (in) throw new IllegalStateException("glx: nested glNewList in " + cls + "." + m.name + m.desc);
                    in = true;
                    root = true;
                    continue;
                }
                if (isGL(mi, "glEndList")) {
                    in = false;
                    continue;
                }
                if (!in) continue;
                if (mi.owner.startsWith("org/lwjgl/")) {
                    if (!mi.owner.equals(GL11) || !(REC_OPS.containsKey(mi.name) && REC_OPS.get(mi.name).equals(mi.desc)
                            || isListOp(mi))) {
                        throw new IllegalStateException("glx: unsupported GL call inside display list body: " + cls + "." + m.name
                                + m.desc + " -> " + mi.owner + "." + mi.name + mi.desc);
                    }
                } else if (mi.owner.equals(cls)) {
                    ctx.add(mi.name + mi.desc);
                }
            }
            if (in) throw new IllegalStateException("glx: glNewList without glEndList in " + cls + "." + m.name + m.desc);
            if (root) {
                ctx.add(m.name + m.desc);
                roots.add(cls + "." + m.name + m.desc);
            }
        }
        for (MethodNode m : cn.methods) {
            if (!ctx.contains(m.name + m.desc)) continue;
            contexts.add(cls + "." + m.name + m.desc);
            for (AbstractInsnNode x = m.instructions.getFirst(); x != null; x = x.getNext()) {
                if (!(x instanceof MethodInsnNode)) continue;
                MethodInsnNode mi = (MethodInsnNode) x;
                if (mi.getOpcode() == INVOKESTATIC && mi.owner.equals(GL11) && REC_OPS.containsKey(mi.name)) {
                    if (!REC_OPS.get(mi.name).equals(mi.desc))
                        throw new IllegalStateException("glx: unexpected descriptor " + mi.name + mi.desc + " in " + cls + "." + m.name);
                    mi.owner = RT;
                    recRedirects++;
                    changed = true;
                } else if (mi.owner.equals(GL11) && !isListOp(mi)) {
                    // GL outside the list body of a context method: fine (runs while not recording), but report it
                    // only if it is inside a same-class callee (those run entirely inside the list body).
                    if (!roots.contains(cls + "." + m.name + m.desc))
                        throw new IllegalStateException("glx: non-recordable GL call in list-context method " + cls + "." + m.name
                                + m.desc + " -> " + mi.name + mi.desc);
                }
            }
        }
        // (1) list ops everywhere, (4) client state, (5) frame hook
        for (MethodNode m : cn.methods) {
            for (AbstractInsnNode x = m.instructions.getFirst(); x != null; x = x.getNext()) {
                if (!(x instanceof MethodInsnNode)) continue;
                MethodInsnNode mi = (MethodInsnNode) x;
                if (mi.owner.equals(GL11) && LIST_OPS.containsKey(mi.name)) {
                    if (mi.getOpcode() != INVOKESTATIC || !LIST_OPS.get(mi.name).contains(mi.desc))
                        throw new IllegalStateException("glx: unsupported display-list call " + mi.name + mi.desc + " in " + cls + "." + m.name + m.desc);
                    mi.owner = RT;
                    foundListSites.add(cls + "." + m.name + m.desc + "." + mi.name);
                    listOpCounts.merge(mi.name, 1, Integer::sum);
                    changed = true;
                } else if (mi.owner.equals(GL11) && (mi.name.equals("glEnableClientState") || mi.name.equals("glDisableClientState"))) {
                    if (!mi.desc.equals("(I)V")) throw new IllegalStateException("glx: unexpected " + mi.name + mi.desc);
                    mi.owner = RT;
                    clientRedirects++;
                    changed = true;
                } else if (mi.owner.equals("org/lwjgl/opengl/Display") && mi.name.equals("update") && mi.desc.equals("()V")) {
                    m.instructions.insertBefore(mi, new MethodInsnNode(INVOKESTATIC, RT, "frame", "()V", false));
                    frameHooks++;
                    if (cls.equals("net/minecraft/client/Minecraft") && m.name.equals("run")) frameHooksMc++;
                    changed = true;
                }
            }
        }
        // (3) Tessellator
        if (cls.equals("nw")) {
            patchTess(cn);
            tessDone = true;
            changed = true;
        }
        return changed;
    }

    static boolean isGL(MethodInsnNode mi, String name) {
        return mi.owner.equals(GL11) && mi.name.equals(name);
    }

    static boolean isListOp(MethodInsnNode mi) {
        return LIST_OPS.containsKey(mi.name);
    }

    static void requireField(ClassNode cn, String name, String desc, boolean isStatic) {
        for (FieldNode f : cn.fields) {
            if (f.name.equals(name)) {
                if (!f.desc.equals(desc) || ((f.access & ACC_STATIC) != 0) != isStatic)
                    throw new IllegalStateException("glx: nw." + name + " has unexpected type " + f.desc);
                return;
            }
        }
        throw new IllegalStateException("glx: nw." + name + " not found");
    }

    void patchTess(ClassNode cn) {
        requireField(cn, "g", "[I", false);   // rawBuffer
        requireField(cn, "h", "I", false);    // vertexCount
        requireField(cn, "o", "I", false);    // rawBufferIndex
        requireField(cn, "r", "I", false);    // drawMode
        requireField(cn, "b", "Z", true);     // convertQuadsToTriangles
        requireField(cn, "m", "Z", false);    // hasTexture
        requireField(cn, "l", "Z", false);    // hasColor
        requireField(cn, "n", "Z", false);    // hasNormals
        requireField(cn, "w", "Z", false);    // isDrawing
        MethodNode draw = null;
        for (MethodNode m : cn.methods) if (m.name.equals("a") && m.desc.equals("()V")) draw = m;
        if (draw == null) throw new IllegalStateException("glx: nw.a()V not found");
        // expected prologue: aload0 getfield w; ifne L; new ISE; dup; ldc "Not tesselating!"; invokespecial; athrow; L: aload0 iconst0 putfield w
        AbstractInsnNode put = null;
        boolean sawMsg = false;
        for (AbstractInsnNode x = draw.instructions.getFirst(); x != null; x = x.getNext()) {
            if (x instanceof LdcInsnNode && "Not tesselating!".equals(((LdcInsnNode) x).cst)) sawMsg = true;
            if (x.getOpcode() == PUTFIELD) {
                FieldInsnNode f = (FieldInsnNode) x;
                if (f.owner.equals("nw") && f.name.equals("w") && f.desc.equals("Z")) {
                    AbstractInsnNode pv = prev(x);
                    if (pv.getOpcode() != ICONST_0) throw new IllegalStateException("glx: nw.a()V: isDrawing store is not 'false'");
                    put = x;
                }
                break;
            }
        }
        if (put == null || !sawMsg) throw new IllegalStateException("glx: nw.a()V prologue (Not tesselating!/isDrawing=false) not found");
        int draws = 0;
        for (AbstractInsnNode x = draw.instructions.getFirst(); x != null; x = x.getNext())
            if (x instanceof MethodInsnNode && ((MethodInsnNode) x).name.equals("glDrawArrays")) draws++;
        if (draws != 2) throw new IllegalStateException("glx: nw.a()V expected 2 glDrawArrays, found " + draws);
        boolean hasReset = false;
        for (MethodNode m : cn.methods) if (m.name.equals("d") && m.desc.equals("()V") && (m.access & ACC_PRIVATE) != 0) hasReset = true;
        if (!hasReset) throw new IllegalStateException("glx: nw.d()V (reset) not found");

        InsnList l = new InsnList();
        LabelNode cont = new LabelNode();
        l.add(new FieldInsnNode(GETSTATIC, RT, "recording", "Z"));
        l.add(new JumpInsnNode(IFEQ, cont));
        l.add(new VarInsnNode(ALOAD, 0));
        l.add(new FieldInsnNode(GETFIELD, "nw", "g", "[I"));
        l.add(new VarInsnNode(ALOAD, 0));
        l.add(new FieldInsnNode(GETFIELD, "nw", "h", "I"));
        l.add(new VarInsnNode(ALOAD, 0));
        l.add(new FieldInsnNode(GETFIELD, "nw", "r", "I"));
        l.add(new FieldInsnNode(GETSTATIC, "nw", "b", "Z"));
        l.add(new VarInsnNode(ALOAD, 0));
        l.add(new FieldInsnNode(GETFIELD, "nw", "m", "Z"));
        l.add(new VarInsnNode(ALOAD, 0));
        l.add(new FieldInsnNode(GETFIELD, "nw", "l", "Z"));
        l.add(new VarInsnNode(ALOAD, 0));
        l.add(new FieldInsnNode(GETFIELD, "nw", "n", "Z"));
        l.add(new MethodInsnNode(INVOKESTATIC, RT, "tessDraw", "([IIIZZZZ)Z", false));
        l.add(new JumpInsnNode(IFEQ, cont));
        l.add(new VarInsnNode(ALOAD, 0));
        l.add(new MethodInsnNode(INVOKESPECIAL, "nw", "d", "()V", false));
        l.add(new InsnNode(RETURN));
        l.add(cont);
        draw.instructions.insert(put, l);
    }

    static AbstractInsnNode prev(AbstractInsnNode x) {
        x = x.getPrevious();
        while (x != null && x.getOpcode() < 0) x = x.getPrevious();
        return x;
    }

    @Override
    public void verifyComplete() {
        for (String[] e : EXPECTED_LIST_SITES)
            for (int i = 2; i < e.length; i++)
                if (!foundListSites.contains(e[0] + "." + e[1] + "." + e[i]))
                    throw new IllegalStateException("glx: expected display-list call site not found: " + e[0] + "." + e[1] + " " + e[i]);
        for (String r : EXPECTED_ROOTS)
            if (!roots.contains(r)) throw new IllegalStateException("glx: expected list-compiling method not found: " + r);
        if (!tessDone) throw new IllegalStateException("glx: Tessellator nw not patched");
        if (clientRedirects < 8) throw new IllegalStateException("glx: expected >= 8 client-state call sites, found " + clientRedirects);
        if (frameHooksMc < 1) throw new IllegalStateException("glx: Display.update() not found in Minecraft.run");
        if (!contexts.contains("dk.g()V")) throw new IllegalStateException("glx: dk.g()V (setupGLTranslation) not detected as list context");
        System.out.println("[glx] list op sites " + listOpCounts + "; roots " + roots + "; contexts " + contexts
                + "; recording redirects " + recRedirects + "; client-state redirects " + clientRedirects + "; frame hooks " + frameHooks);
    }
}
