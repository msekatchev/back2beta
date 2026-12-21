import b2bperf.patcher.Patch;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

/**
 * chunkmap:
 *  (1) ok (ChunkProvider, the singleplayer chunk cache created by World.getChunkProvider):
 *      chunkMap field e = new HashMap()  ->  ChunkmapIntMap.newMap()
 *      Integer.valueOf(k); Map.containsKey  ->  ChunkmapIntMap.containsKey(Map,int)   [a(II)  chunkExists]
 *      Integer.valueOf(k); Map.get          ->  ChunkmapIntMap.get(Map,int)           [b(II) provideChunk, c(II) loadChunk]
 *      Integer.valueOf(k); aload v; Map.put ->  ChunkmapIntMap.put(Map,int,Object)    [c(II) loadChunk]
 *      (the boxed Map.get/remove in a() unload loop and Map.size in c() go through the java.util.Map interface)
 *  (2) ew (ChunkCache): new field memo set at the end of the constructor, and d(III) getLightValue routed through
 *      ChunkmapLightMemo.light(this, memo, x, y, z).
 * All matches are asserted (exact counts); kill switch -Db2bperf.chunkmap=false at runtime.
 */
public class ChunkmapPatch implements Patch, Opcodes {
    static final String MAP = "ChunkmapIntMap";
    static final String MEMO = "ChunkmapLightMemo";
    static final String MEMO_FIELD = "b2bperf_chunkmap_memo";

    boolean okDone, ewDone;

    @Override
    public String name() {
        return "chunkmap";
    }

    @Override
    public boolean transform(String n, ClassNode cn) {
        if (n.equals("ok")) {
            patchOk(cn);
            okDone = true;
            return true;
        }
        if (n.equals("ew")) {
            patchEw(cn);
            ewDone = true;
            return true;
        }
        return false;
    }

    @Override
    public void verifyComplete() {
        if (!okDone) throw new IllegalStateException("chunkmap: class ok not found");
        if (!ewDone) throw new IllegalStateException("chunkmap: class ew not found");
    }

    static boolean isMap(AbstractInsnNode in, String name, String desc) {
        if (!(in instanceof MethodInsnNode)) return false;
        MethodInsnNode m = (MethodInsnNode) in;
        return m.getOpcode() == INVOKEINTERFACE && m.owner.equals("java/util/Map") && m.name.equals(name) && m.desc.equals(desc);
    }

    static boolean isValueOf(AbstractInsnNode in) {
        if (!(in instanceof MethodInsnNode)) return false;
        MethodInsnNode m = (MethodInsnNode) in;
        return m.getOpcode() == INVOKESTATIC && m.owner.equals("java/lang/Integer") && m.name.equals("valueOf") && m.desc.equals("(I)Ljava/lang/Integer;");
    }

    static AbstractInsnNode next(AbstractInsnNode in) {
        AbstractInsnNode x = in.getNext();
        while (x != null && (x.getOpcode() < 0)) x = x.getNext(); // skip labels/line numbers/frames
        return x;
    }

    void patchOk(ClassNode cn) {
        // sanity: the field we replace
        FieldNode fe = null;
        for (FieldNode f : cn.fields) if (f.name.equals("e") && f.desc.equals("Ljava/util/Map;")) fe = f;
        if (fe == null) throw new IllegalStateException("chunkmap: ok.e:Ljava/util/Map; not found");
        int ctor = 0, contains = 0, get = 0, put = 0;
        for (MethodNode m : cn.methods) {
            InsnList il = m.instructions;
            for (AbstractInsnNode in = il.getFirst(); in != null; in = in.getNext()) {
                // new HashMap; dup; invokespecial <init>()V; putfield ok.e
                if (m.name.equals("<init>") && in.getOpcode() == NEW && ((TypeInsnNode) in).desc.equals("java/util/HashMap")) {
                    AbstractInsnNode d = next(in), init = next(d), pf = next(init);
                    if (d.getOpcode() == DUP && init instanceof MethodInsnNode && ((MethodInsnNode) init).owner.equals("java/util/HashMap")
                            && ((MethodInsnNode) init).name.equals("<init>") && ((MethodInsnNode) init).desc.equals("()V")
                            && pf instanceof FieldInsnNode && pf.getOpcode() == PUTFIELD && ((FieldInsnNode) pf).name.equals("e")
                            && ((FieldInsnNode) pf).owner.equals("ok")) {
                        MethodInsnNode call = new MethodInsnNode(INVOKESTATIC, MAP, "newMap", "()Ljava/util/Map;", false);
                        il.insertBefore(in, call);
                        il.remove(in);
                        il.remove(d);
                        il.remove(init);
                        in = call;
                        ctor++;
                        continue;
                    }
                }
                if (isValueOf(in)) {
                    AbstractInsnNode a = next(in);
                    if (isMap(a, "containsKey", "(Ljava/lang/Object;)Z")) {
                        il.set(a, new MethodInsnNode(INVOKESTATIC, MAP, "containsKey", "(Ljava/util/Map;I)Z", false));
                        AbstractInsnNode p = in.getPrevious();
                        il.remove(in);
                        in = p;
                        contains++;
                    } else if (isMap(a, "get", "(Ljava/lang/Object;)Ljava/lang/Object;")) {
                        il.set(a, new MethodInsnNode(INVOKESTATIC, MAP, "get", "(Ljava/util/Map;I)Ljava/lang/Object;", false));
                        AbstractInsnNode p = in.getPrevious();
                        il.remove(in);
                        in = p;
                        get++;
                    } else if (a instanceof VarInsnNode && a.getOpcode() == ALOAD
                            && isMap(next(a), "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;")) {
                        il.set(next(a), new MethodInsnNode(INVOKESTATIC, MAP, "put", "(Ljava/util/Map;ILjava/lang/Object;)Ljava/lang/Object;", false));
                        AbstractInsnNode p = in.getPrevious();
                        il.remove(in);
                        in = p;
                        put++;
                    }
                }
            }
        }
        if (ctor != 1 || contains != 1 || get != 2 || put != 1)
            throw new IllegalStateException("chunkmap: unexpected ok match counts ctor=" + ctor + " containsKey=" + contains + " get=" + get + " put=" + put);
        // every remaining Map call on ok.e must be one the Map implementation supports (get/remove(Object) in a(), size() in c())
        for (MethodNode m : cn.methods)
            for (AbstractInsnNode in = m.instructions.getFirst(); in != null; in = in.getNext())
                if (in instanceof MethodInsnNode && ((MethodInsnNode) in).owner.equals("java/util/Map")) {
                    String nm = ((MethodInsnNode) in).name;
                    if (!(nm.equals("get") || nm.equals("remove") || nm.equals("size")))
                        throw new IllegalStateException("chunkmap: unexpected Map." + nm + " in ok." + m.name);
                }
    }

    void patchEw(ClassNode cn) {
        for (FieldNode f : cn.fields) if (f.name.equals(MEMO_FIELD)) throw new IllegalStateException("chunkmap: ew already patched");
        cn.fields.add(new FieldNode(ACC_PRIVATE, MEMO_FIELD, "L" + MEMO + ";", null, null));
        boolean ctor = false, d = false;
        for (MethodNode m : cn.methods) {
            if (m.name.equals("<init>") && m.desc.equals("(Lfd;IIIIII)V")) {
                AbstractInsnNode ret = null;
                for (AbstractInsnNode in = m.instructions.getFirst(); in != null; in = in.getNext()) {
                    if (in.getOpcode() == RETURN) {
                        if (ret != null) throw new IllegalStateException("chunkmap: ew.<init> has several returns");
                        ret = in;
                    }
                    if (in instanceof VarInsnNode && in.getOpcode() == ISTORE && ((VarInsnNode) in).var <= 7)
                        throw new IllegalStateException("chunkmap: ew.<init> overwrites a parameter");
                    if (in instanceof IincInsnNode && ((IincInsnNode) in).var <= 7)
                        throw new IllegalStateException("chunkmap: ew.<init> increments a parameter");
                }
                if (ret == null) throw new IllegalStateException("chunkmap: ew.<init> return not found");
                InsnList l = new InsnList();
                l.add(new VarInsnNode(ALOAD, 0));
                for (int v = 2; v <= 7; v++) l.add(new VarInsnNode(ILOAD, v));
                l.add(new MethodInsnNode(INVOKESTATIC, MEMO, "create", "(IIIIII)L" + MEMO + ";", false));
                l.add(new FieldInsnNode(PUTFIELD, "ew", MEMO_FIELD, "L" + MEMO + ";"));
                m.instructions.insertBefore(ret, l);
                ctor = true;
            } else if (m.name.equals("d") && m.desc.equals("(III)I")) {
                // expect exactly: aload0 iload1 iload2 iload3 iconst_1 invokevirtual ew.a(IIIZ)I ireturn
                int[] ops = {ALOAD, ILOAD, ILOAD, ILOAD, ICONST_1, INVOKEVIRTUAL, IRETURN};
                int k = 0;
                for (AbstractInsnNode in = m.instructions.getFirst(); in != null; in = in.getNext()) {
                    if (in.getOpcode() < 0) continue;
                    if (k >= ops.length || in.getOpcode() != ops[k]) throw new IllegalStateException("chunkmap: ew.d(III) body differs at " + k);
                    if (in.getOpcode() == INVOKEVIRTUAL) {
                        MethodInsnNode mi = (MethodInsnNode) in;
                        if (!mi.owner.equals("ew") || !mi.name.equals("a") || !mi.desc.equals("(IIIZ)I"))
                            throw new IllegalStateException("chunkmap: ew.d(III) calls " + mi.owner + "." + mi.name + mi.desc);
                    }
                    if (in instanceof VarInsnNode && ((VarInsnNode) in).var != k)
                        throw new IllegalStateException("chunkmap: ew.d(III) unexpected local " + ((VarInsnNode) in).var);
                    k++;
                }
                if (k != ops.length) throw new IllegalStateException("chunkmap: ew.d(III) body too short");
                InsnList l = new InsnList();
                l.add(new VarInsnNode(ALOAD, 0));
                l.add(new VarInsnNode(ALOAD, 0));
                l.add(new FieldInsnNode(GETFIELD, "ew", MEMO_FIELD, "L" + MEMO + ";"));
                l.add(new VarInsnNode(ILOAD, 1));
                l.add(new VarInsnNode(ILOAD, 2));
                l.add(new VarInsnNode(ILOAD, 3));
                l.add(new MethodInsnNode(INVOKESTATIC, MEMO, "light", "(Lew;L" + MEMO + ";III)I", false));
                l.add(new InsnNode(IRETURN));
                m.instructions.clear();
                m.tryCatchBlocks.clear();
                if (m.localVariables != null) m.localVariables.clear();
                m.instructions.add(l);
                d = true;
            }
        }
        if (!ctor || !d) throw new IllegalStateException("chunkmap: ew hook sites missing ctor=" + ctor + " d=" + d);
    }
}
