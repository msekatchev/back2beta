import b2bperf.patcher.Patch;
import java.util.*;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

/**
 * asyncgen: terrain generation (ChunkProviderGenerate yf.b(II) provideChunk) on background workers with prefetching.
 * Populate (yf.a(cl,II)) stays on the main thread exactly where vanilla runs it.
 *
 * Patched sites (all asserted, exact counts):
 *  yf.b(II)Llm;  and  yf.a([DIIIIII)[D : every  invokevirtual fd.a()Lxv;  (world.getWorldChunkManager())
 *        -> invokestatic AsyncGen.wcm(Lfd;)Lxv;   (2 + 2 sites; a worker gets its PRIVATE WorldChunkManager, the main
 *           thread gets world.a() as vanilla). populate's 2 fd.a() calls are left untouched.
 *  lm.c()V (generateSkylightMap): after  putfield lm.i:I  insert  "if (AsyncGen.deferLight()) return;"  in front of the
 *        tail  for(x)for(z) this.c(x,z); this.o = true;  which reads/writes WORLD state (fd.d(II) neighbour heights,
 *        fd.a(eb,...) scheduleLightingUpdate). The tail is cloned verbatim into a new method
 *        lm.b2bperf_asyncgenFinish()V (lm implements AsyncGenChunk), which the main thread runs at hand-over, i.e. at
 *        the same logical point vanilla runs it (inside the generator call, before ok puts the chunk in its map).
 *  ok.c(II)Llm; (loadChunk): the single  invokeinterface cl.b(II)Llm;  (the "generate" path, only reached after the
 *        disk path d(II) returned null) -> invokestatic AsyncGen.provide(Lcl;II)Llm;
 *  Minecraft.a(Lfd;Ljava/lang/String;Lgs;)V (changeWorld: load / quit to title (null) / dimension change): at entry
 *        AsyncGen.worldChanging(newWorld) -> the current context is retired, queued jobs dropped, results discarded.
 *  ok.a()Z (unload100OldestChunks, called once per world tick): at entry
 *        AsyncGen.tick(this, this.g world, this.c generator, this.d loader)  (prefetch scheduling, attach/detach).
 *
 * Build-time thread-safety audit (verifyComplete): every method reachable from yf.b(II) (with the deferred lm.c(II)
 * tail excluded and fd.a() redirected) is checked: no PUTSTATIC, no GETSTATIC of a field that is written outside a
 * static initializer anywhere in the jar, no access to World (fd) other than the seed getter fd.s()J and the
 * worldProvider field fd.t (+ xa.e hasNoSky), PUTFIELD only on per-worker-private types, no JDK call outside a whitelist.
 * The build fails if B2B (or another patch) ever changes that.
 */
public class AsyncgenPatch implements Patch, Opcodes {
    static final String RT = "AsyncGen";
    static final String IFACE = "AsyncGenChunk";
    static final String FINISH = "b2bperf_asyncgenFinish";

    boolean yfDone, lmDone, okDone, mcDone;
    static final String MC = "net/minecraft/client/Minecraft";
    /** Every game ClassNode as handed to us; patches mutate in place, so in verifyComplete these are POST-composition. */
    final Map<String, ClassNode> nodes = new HashMap<>();

    /** Snapshot of every game class (pre-patch) for the audit: name -> (super, methods). */
    static final class CInfo {
        String sup;
        Map<String, List<String[]>> methods = new HashMap<>(); // name+desc -> insns {op, owner, name, desc}
    }

    final Map<String, CInfo> classes = new HashMap<>();
    final Set<String> nonClinitPutstatic = new HashSet<>();
    /** owner.field -> methods (outside constructors / static initializers) that PUTFIELD it. */
    final Map<String, Set<String>> runtimePutfield = new HashMap<>();
    /** static array field -> methods (outside static initializers) that store into its elements (GETSTATIC F ... xASTORE). */
    final Map<String, Set<String>> staticArrayWriters = new HashMap<>();
    /**
     * Static array element writes the worker may race with, proven benign: Block.lightOpacity[] (uu.q) is filled by the
     * Block constructors / Block.setLightOpacity (uu.g(I)) only while blocks are registered in uu.<clinit>, long before
     * any world exists.
     */
    static final Set<String> STATIC_ARRAY_WRITE_OK = new HashSet<>(Arrays.asList("uu.q@uu.g(I)Luu;", "kd.x@kd.a()V"));
    /**
     * Run-time writers of state the worker reads, proven to run before any world exists / before the provider is used:
     * writer method -> the ONLY methods allowed to call it (checked against the whole jar at build time).
     *  kd.a()V  BiomeGenBase.generateBiomeLookup: fills kd.x lookup table, sets desert/iceDesert topBlock/fillerBlock
     *           (kd.p/kd.q); called only from kd.<clinit>.
     *  wd.a()V  WorldProviderHell.registerWorldChunkManager: sets hasNoSky (xa.e) on a NETHER provider while it is being
     *           registered (xa.a(fd)); the worker only reads the overworld provider (generator class == yf).
     */
    static final Map<String, String> WRITER_ONLY_CALLED_FROM = new HashMap<>();
    static {
        WRITER_ONLY_CALLED_FROM.put("kd.a()V", "kd.<clinit>()V");
        WRITER_ONLY_CALLED_FROM.put("wd.a()V", "xa.a(Lfd;)V");
        WRITER_ONLY_CALLED_FROM.put("uu.g(I)Luu;", null); // checked separately: Block registration (uu.<clinit> / Block constructors)
    }

    public String name() {
        return "asyncgen";
    }

    public boolean transform(String n, ClassNode cn) {
        if (!(n.startsWith("java/") || n.startsWith("org/") || n.startsWith("net/") && !n.equals(MC))) nodes.put(n, cn);
        switch (n) {
            case MC: patchMc(cn); mcDone = true; return true;
            case "yf": patchYf(cn); yfDone = true; return true;
            case "lm": patchLm(cn); lmDone = true; return true;
            case "ok": patchOk(cn); okDone = true; return true;
            default: return false;
        }
    }

    // ------------------------------------------------------------------ yf

    void patchYf(ClassNode cn) {
        int inB = 0, inNoise = 0, inPop = 0;
        for (MethodNode m : cn.methods) {
            String sig = m.name + m.desc;
            boolean redirect = sig.equals("b(II)Llm;") || sig.equals("a([DIIIIII)[D");
            for (AbstractInsnNode in = m.instructions.getFirst(); in != null; in = in.getNext()) {
                if (!(in instanceof MethodInsnNode)) continue;
                MethodInsnNode mi = (MethodInsnNode) in;
                if (!(mi.getOpcode() == INVOKEVIRTUAL && mi.owner.equals("fd") && mi.name.equals("a") && mi.desc.equals("()Lxv;"))) continue;
                if (redirect) {
                    MethodInsnNode r = new MethodInsnNode(INVOKESTATIC, RT, "wcm", "(Lfd;)Lxv;", false);
                    m.instructions.set(mi, r);
                    in = r;
                    if (sig.equals("b(II)Llm;")) inB++; else inNoise++;
                } else if (sig.equals("a(Lcl;II)V")) {
                    inPop++;
                } else {
                    throw new IllegalStateException("asyncgen: unexpected world.getWorldChunkManager() in yf." + sig);
                }
            }
        }
        if (inB != 2 || inNoise != 2 || inPop != 2)
            throw new IllegalStateException("asyncgen: yf fd.a() site counts b=" + inB + " noise=" + inNoise + " populate=" + inPop);
        // provideChunk must still be: seed rand, new lm(p,..), biomes, terrain, replace, caves, lm.c(), return
        MethodNode b = method(cn, "b", "(II)Llm;");
        int lmc = 0;
        for (AbstractInsnNode in = b.instructions.getFirst(); in != null; in = in.getNext())
            if (in instanceof MethodInsnNode && ((MethodInsnNode) in).owner.equals("lm") && ((MethodInsnNode) in).name.equals("c")
                    && ((MethodInsnNode) in).desc.equals("()V")) lmc++;
        if (lmc != 1) throw new IllegalStateException("asyncgen: yf.b(II) lm.c() calls = " + lmc);
        // the constructor must take the seed from its argument (worker builds new yf(world, world.s()) like xa.b())
        MethodNode init = method(cn, "<init>", "(Lfd;J)V");
        for (AbstractInsnNode in = init.instructions.getFirst(); in != null; in = in.getNext())
            if (in instanceof MethodInsnNode && ((MethodInsnNode) in).owner.equals("fd"))
                throw new IllegalStateException("asyncgen: yf.<init> calls World." + ((MethodInsnNode) in).name);
    }

    // ------------------------------------------------------------------ lm

    void patchLm(ClassNode cn) {
        if (cn.interfaces.contains(IFACE)) throw new IllegalStateException("asyncgen: lm already patched");
        MethodNode c = method(cn, "c", "()V");
        // locate: putfield lm.i:I  (exactly one), then the tail must be exactly the vanilla neighbour loop
        FieldInsnNode pi = null;
        for (AbstractInsnNode in = c.instructions.getFirst(); in != null; in = in.getNext())
            if (in.getOpcode() == PUTFIELD && ((FieldInsnNode) in).owner.equals("lm") && ((FieldInsnNode) in).name.equals("i")) {
                if (pi != null) throw new IllegalStateException("asyncgen: lm.c() several putfield i");
                pi = (FieldInsnNode) in;
            }
        if (pi == null) throw new IllegalStateException("asyncgen: lm.c() putfield i not found");
        // tail opcodes (real instructions only)
        int[] want = {ICONST_0, ISTORE, ILOAD, BIPUSH, IF_ICMPGE, ICONST_0, ISTORE, ILOAD, BIPUSH, IF_ICMPGE, ALOAD, ILOAD, ILOAD,
                INVOKESPECIAL, IINC, GOTO, IINC, GOTO, ALOAD, ICONST_1, PUTFIELD, RETURN};
        int k = 0;
        for (AbstractInsnNode in = pi.getNext(); in != null; in = in.getNext()) {
            if (in.getOpcode() < 0) continue;
            if (k >= want.length || in.getOpcode() != want[k]) throw new IllegalStateException("asyncgen: lm.c() tail differs at " + k);
            if (in.getOpcode() == INVOKESPECIAL) {
                MethodInsnNode mi = (MethodInsnNode) in;
                if (!mi.owner.equals("lm") || !mi.name.equals("c") || !mi.desc.equals("(II)V"))
                    throw new IllegalStateException("asyncgen: lm.c() tail calls " + mi.owner + "." + mi.name + mi.desc);
            }
            if (in.getOpcode() == PUTFIELD && !((FieldInsnNode) in).name.equals("o"))
                throw new IllegalStateException("asyncgen: lm.c() tail writes " + ((FieldInsnNode) in).name);
            k++;
        }
        if (k != want.length) throw new IllegalStateException("asyncgen: lm.c() tail too short " + k);
        // no try/catch in c()
        if (!c.tryCatchBlocks.isEmpty()) throw new IllegalStateException("asyncgen: lm.c() has try/catch");

        // clone the tail into the finish method (labels mapped)
        Map<LabelNode, LabelNode> lbl = new HashMap<>();
        for (AbstractInsnNode in = c.instructions.getFirst(); in != null; in = in.getNext())
            if (in instanceof LabelNode) lbl.put((LabelNode) in, new LabelNode());
        MethodNode fin = new MethodNode(ACC_PUBLIC, FINISH, "()V", null, null);
        for (AbstractInsnNode in = pi.getNext(); in != null; in = in.getNext()) {
            if (in instanceof LineNumberNode || in instanceof FrameNode) continue;
            fin.instructions.add(in.clone(lbl));
        }
        fin.maxLocals = Math.max(c.maxLocals, 4);
        fin.maxStack = c.maxStack;
        cn.methods.add(fin);
        cn.interfaces.add(IFACE);

        // early exit in c() on workers
        InsnList l = new InsnList();
        LabelNode cont = new LabelNode();
        l.add(new MethodInsnNode(INVOKESTATIC, RT, "deferLight", "()Z", false));
        l.add(new JumpInsnNode(IFEQ, cont));
        l.add(new InsnNode(RETURN));
        l.add(cont);
        c.instructions.insert(pi, l);
    }

    // ------------------------------------------------------------------ ok

    void patchOk(ClassNode cn) {
        // Patch order: asyncgen must transform ok BEFORE chunkmap (Patcher sorts by name(); "asyncgen" < "chunkmap").
        // If that ever changes, ok would already reference chunkmap's runtime here -> fail the build instead of guessing.
        for (MethodNode m : cn.methods)
            for (AbstractInsnNode in = m.instructions.getFirst(); in != null; in = in.getNext())
                if (in instanceof MethodInsnNode && ((MethodInsnNode) in).owner.startsWith("Chunkmap"))
                    throw new IllegalStateException("asyncgen: ok already patched by chunkmap (" + ((MethodInsnNode) in).owner
                            + " in ok." + m.name + m.desc + "); asyncgen must run first");
        field(cn, "g", "Lfd;");
        field(cn, "c", "Lcl;");
        field(cn, "d", "Lbf;");
        int gen = 0;
        for (MethodNode m : cn.methods) {
            for (AbstractInsnNode in = m.instructions.getFirst(); in != null; in = in.getNext()) {
                if (in instanceof MethodInsnNode) {
                    MethodInsnNode mi = (MethodInsnNode) in;
                    if (mi.getOpcode() == INVOKEINTERFACE && mi.owner.equals("cl") && mi.name.equals("b") && mi.desc.equals("(II)Llm;")) {
                        if (!(m.name.equals("c") && m.desc.equals("(II)Llm;")))
                            throw new IllegalStateException("asyncgen: generator call outside ok.c(II): ok." + m.name + m.desc);
                        // the receiver must be this.c (generator)
                        AbstractInsnNode p = prevReal(prevReal(prevReal(mi)));
                        if (!(p instanceof FieldInsnNode && ((FieldInsnNode) p).name.equals("c") && ((FieldInsnNode) p).owner.equals("ok")))
                            throw new IllegalStateException("asyncgen: ok.c(II) generator receiver is not this.c");
                        MethodInsnNode r = new MethodInsnNode(INVOKESTATIC, RT, "provide", "(Lcl;II)Llm;", false);
                        m.instructions.set(mi, r);
                        in = r;
                        gen++;
                    }
                }
            }
        }
        if (gen != 1) throw new IllegalStateException("asyncgen: ok generator call sites = " + gen);
        MethodNode a = method(cn, "a", "()Z");
        InsnList l = new InsnList();
        l.add(new VarInsnNode(ALOAD, 0));
        l.add(new VarInsnNode(ALOAD, 0));
        l.add(new FieldInsnNode(GETFIELD, "ok", "g", "Lfd;"));
        l.add(new VarInsnNode(ALOAD, 0));
        l.add(new FieldInsnNode(GETFIELD, "ok", "c", "Lcl;"));
        l.add(new VarInsnNode(ALOAD, 0));
        l.add(new FieldInsnNode(GETFIELD, "ok", "d", "Lbf;"));
        l.add(new MethodInsnNode(INVOKESTATIC, RT, "tick", "(Lok;Lfd;Lcl;Lbf;)V", false));
        a.instructions.insert(l);
    }

    // ------------------------------------------------------------------ Minecraft
    /** changeWorld(World, String, EntityPlayer): every world load / quit (null) / dimension change goes through it. */
    void patchMc(ClassNode cn) {
        MethodNode m = method(cn, "a", "(Lfd;Ljava/lang/String;Lgs;)V");
        InsnList l = new InsnList();
        l.add(new VarInsnNode(ALOAD, 1));
        l.add(new MethodInsnNode(INVOKESTATIC, RT, "worldChanging", "(Lfd;)V", false));
        m.instructions.insert(l);
    }

    /** Count invocations of owner.name in cn (method filter m = name+desc, or null for all methods). */
    static int calls(ClassNode cn, String m, int op, String owner, String name, String desc) {
        int k = 0;
        for (MethodNode mn : cn.methods) {
            if (m != null && !(mn.name + mn.desc).equals(m)) continue;
            for (AbstractInsnNode in = mn.instructions.getFirst(); in != null; in = in.getNext())
                if (in instanceof MethodInsnNode && in.getOpcode() == op && ((MethodInsnNode) in).owner.equals(owner)
                        && ((MethodInsnNode) in).name.equals(name) && ((MethodInsnNode) in).desc.equals(desc)) k++;
        }
        return k;
    }

    /** After ALL patches (chunkmap, glx, ... run after asyncgen on the same ClassNodes): our hooks must still be intact. */
    void checkComposed() {
        List<String> e = new ArrayList<>();
        ClassNode yf = nodes.get("yf"), lm = nodes.get("lm"), ok = nodes.get("ok"), mc = nodes.get(MC);
        if (calls(yf, null, INVOKESTATIC, RT, "wcm", "(Lfd;)Lxv;") != 4) e.add("yf AsyncGen.wcm sites != 4");
        if (calls(yf, "b(II)Llm;", INVOKEVIRTUAL, "fd", "a", "()Lxv;") + calls(yf, "a([DIIIIII)[D", INVOKEVIRTUAL, "fd", "a", "()Lxv;") != 0)
            e.add("yf terrain path calls world.getWorldChunkManager() again");
        if (calls(yf, "b(II)Llm;", INVOKEVIRTUAL, "lm", "c", "()V") != 1) e.add("yf.b(II) lm.c() count changed");
        if (calls(lm, "c()V", INVOKESTATIC, RT, "deferLight", "()Z") != 1 || !lm.interfaces.contains(IFACE)) e.add("lm.c() defer hook missing");
        boolean fin = false;
        for (MethodNode m : lm.methods) fin |= m.name.equals(FINISH) && m.desc.equals("()V");
        if (!fin) e.add("lm finish method missing");
        if (calls(ok, "c(II)Llm;", INVOKESTATIC, RT, "provide", "(Lcl;II)Llm;") != 1 || calls(ok, null, INVOKESTATIC, RT, "provide", "(Lcl;II)Llm;") != 1)
            e.add("ok.c(II) provide hook != 1");
        if (calls(ok, null, INVOKEINTERFACE, "cl", "b", "(II)Llm;") != 0) e.add("ok calls the generator directly again (another patch?)");
        if (calls(ok, "a()Z", INVOKESTATIC, RT, "tick", "(Lok;Lfd;Lcl;Lbf;)V") != 1) e.add("ok.a()Z tick hook != 1");
        if (calls(mc, "a(Lfd;Ljava/lang/String;Lgs;)V", INVOKESTATIC, RT, "worldChanging", "(Lfd;)V") != 1) e.add("Minecraft changeWorld hook != 1");
        if (!e.isEmpty()) throw new IllegalStateException("asyncgen: composed bytecode check failed: " + e);
    }

    // ------------------------------------------------------------------ helpers

    static AbstractInsnNode prevReal(AbstractInsnNode in) {
        AbstractInsnNode x = in.getPrevious();
        while (x != null && x.getOpcode() < 0) x = x.getPrevious();
        return x;
    }

    static MethodNode method(ClassNode cn, String n, String d) {
        for (MethodNode m : cn.methods) if (m.name.equals(n) && m.desc.equals(d)) return m;
        throw new IllegalStateException("asyncgen: " + cn.name + "." + n + d + " not found");
    }

    static void field(ClassNode cn, String n, String d) {
        for (FieldNode f : cn.fields) if (f.name.equals(n) && f.desc.equals(d)) return;
        throw new IllegalStateException("asyncgen: field " + cn.name + "." + n + ":" + d + " not found");
    }

    void snapshot(String n, ClassNode cn) {
        if (n.startsWith("java/") || n.startsWith("org/") || n.startsWith("net/")) return;
        CInfo ci = new CInfo();
        ci.sup = cn.superName;
        for (MethodNode m : cn.methods) {
            List<String[]> l = new ArrayList<>();
            for (AbstractInsnNode in = m.instructions.getFirst(); in != null; in = in.getNext()) {
                if (in instanceof MethodInsnNode) {
                    MethodInsnNode mi = (MethodInsnNode) in;
                    l.add(new String[]{String.valueOf(mi.getOpcode()), mi.owner, mi.name, mi.desc});
                } else if (in instanceof FieldInsnNode) {
                    FieldInsnNode fi = (FieldInsnNode) in;
                    l.add(new String[]{String.valueOf(fi.getOpcode()), fi.owner, fi.name, fi.desc});
                    if (fi.getOpcode() == PUTSTATIC && !m.name.equals("<clinit>")) nonClinitPutstatic.add(fi.owner + "." + fi.name);
                    if (fi.getOpcode() == PUTFIELD && !m.name.equals("<init>") && !m.name.equals("<clinit>"))
                        runtimePutfield.computeIfAbsent(fi.owner + "." + fi.name, k -> new TreeSet<>()).add(n + "." + m.name + m.desc);
                    if (fi.getOpcode() == GETSTATIC && fi.desc.startsWith("[") && !m.name.equals("<clinit>")) {
                        // element write "F[i] = v": the first array access after GETSTATIC F is a store, not a load
                        for (AbstractInsnNode x = in.getNext(); x != null; x = x.getNext()) {
                            int op = x.getOpcode();
                            if (op >= IALOAD && op <= SALOAD) break;
                            if (op >= IASTORE && op <= SASTORE) {
                                staticArrayWriters.computeIfAbsent(fi.owner + "." + fi.name, k -> new TreeSet<>()).add(n + "." + m.name + m.desc);
                                break;
                            }
                            if (x instanceof JumpInsnNode || op == ARETURN || op == RETURN) break;
                        }
                    }
                } else if (in instanceof InvokeDynamicInsnNode) {
                    l.add(new String[]{"indy", "?", ((InvokeDynamicInsnNode) in).name, ((InvokeDynamicInsnNode) in).desc});
                } else if (in.getOpcode() == MONITORENTER) {
                    l.add(new String[]{"monitor", "?", "?", "?"});
                }
            }
            ci.methods.put(m.name + m.desc, l);
        }
        classes.put(n, ci);
    }

    // ------------------------------------------------------------------ audit

    /** Types whose instances reached by the worker are private to that worker (fresh yf / xv and everything they own). */
    static final Set<String> PRIVATE_WRITE = new HashSet<>(Arrays.asList("yf", "lm", "wi", "xv", "fv", "sq", "uf", "ug", "am", "cc"));
    /** Receivers whose runtime class is exactly the static type on the worker (built with 'new' by yf/the worker). */
    static final Set<String> EXACT = new HashSet<>(Arrays.asList("yf", "xv", "lm", "wi", "uf", "ug", "am", "cc"));
    static final Set<String> JDK_OK = new HashSet<>(Arrays.asList(
            "java/lang/Object.<init>()V", "java/util/Random.<init>()V", "java/util/Random.<init>(J)V",
            "java/util/Random.setSeed(J)V", "java/util/Random.nextInt(I)I", "java/util/Random.nextLong()J",
            "java/util/Random.nextDouble()D", "java/util/Random.nextFloat()F", "java/util/Random.nextInt()I",
            "java/util/HashMap.<init>()V", "java/util/ArrayList.<init>()V",
            "java/lang/Math.sin(D)D", "java/lang/Math.cos(D)D", "java/lang/Math.sqrt(D)D", "java/lang/Math.abs(D)D",
            "java/lang/Math.floor(D)D", "java/lang/Math.atan2(DD)D", "java/lang/Math.abs(I)I"));

    public void verifyComplete() {
        if (!yfDone || !lmDone || !okDone || !mcDone)
            throw new IllegalStateException("asyncgen: missing classes yf=" + yfDone + " lm=" + lmDone + " ok=" + okDone + " mc=" + mcDone);
        checkComposed();
        // the audit runs on the POST-composition bytecode of every class (later patches cannot slip shared state in)
        for (Map.Entry<String, ClassNode> e : nodes.entrySet()) snapshot(e.getKey(), e.getValue());
        Deque<String> work = new ArrayDeque<>();
        Set<String> seen = new TreeSet<>();
        work.add("yf.b(II)Llm;");
        work.add("yf.<init>(Lfd;J)V"); // built by the worker
        work.add("xv.<init>(Lfd;)V");  // built by the worker
        List<String> errors = new ArrayList<>();
        while (!work.isEmpty()) {
            String key = work.poll();
            if (!seen.add(key)) continue;
            int dot = key.indexOf('.');
            String cls = key.substring(0, dot), sig = key.substring(dot + 1);
            List<String[]> insns = resolve(cls, sig);
            if (insns == null) { errors.add("unresolved " + key); continue; }
            for (String[] x : insns) {
                String op = x[0], owner = x[1], nm = x[2], desc = x[3];
                String where = key + ": ";
                if (op.equals("indy") || op.equals("monitor")) { errors.add(where + op); continue; }
                int o = Integer.parseInt(op);
                if (o == GETFIELD || o == PUTFIELD || o == GETSTATIC || o == PUTSTATIC) {
                    if (o == PUTSTATIC) errors.add(where + "putstatic " + owner + "." + nm);
                    if (o == GETSTATIC && nonClinitPutstatic.contains(owner + "." + nm)) errors.add(where + "reads mutable static " + owner + "." + nm);
                    if (o == GETSTATIC && desc.startsWith("[")) {
                        Set<String> ws = staticArrayWriters.get(owner + "." + nm);
                        if (ws != null) for (String w : ws) {
                            String wc = w.substring(0, w.indexOf('.'));
                            boolean blockInit = w.startsWith(wc + ".<init>(") && isSub(wc, "uu"); // Block registration
                            if (!blockInit && !STATIC_ARRAY_WRITE_OK.contains(owner + "." + nm + "@" + w))
                                errors.add(where + "reads static array " + owner + "." + nm + " whose elements are written at run time by " + w);
                        }
                    }
                    if (o == GETFIELD && !PRIVATE_WRITE.contains(owner)) // shared object: its field must be immutable after construction
                        for (Map.Entry<String, Set<String>> e : runtimePutfield.entrySet()) {
                            String k = e.getKey();
                            String fo = k.substring(0, k.indexOf('.')), fn = k.substring(k.indexOf('.') + 1);
                            if (fn.equals(nm) && (isSub(fo, owner) || isSub(owner, fo)))
                                for (String w : e.getValue())
                                    if (!WRITER_ONLY_CALLED_FROM.containsKey(w))
                                        errors.add(where + "reads shared field " + owner + "." + nm + " that is written at run time by " + w);
                        }
                    if (o == PUTFIELD && !PRIVATE_WRITE.contains(owner)) errors.add(where + "writes shared field " + owner + "." + nm);
                    if (owner.equals("fd") && !(o == GETFIELD && nm.equals("t"))) errors.add(where + "world field " + nm);
                    if (owner.equals("xa") && !(o == GETFIELD && nm.equals("e"))) errors.add(where + "worldProvider field " + nm);
                    if (owner.equals("ok")) errors.add(where + "chunk provider field " + nm);
                    continue;
                }
                // method call
                String callee = owner + "." + nm + desc;
                if (owner.equals(RT)) { // our own hooks: wcm -> worker-private xv; deferLight -> pure ThreadLocal-free check
                    if (!(nm.equals("wcm") && desc.equals("(Lfd;)Lxv;") || nm.equals("deferLight") && desc.equals("()Z")))
                        errors.add(where + "unexpected hook " + callee);
                    continue;
                }
                if (owner.startsWith("java/")) {
                    if (!JDK_OK.contains(callee)) errors.add(where + "jdk call " + callee);
                    continue;
                }
                if (owner.equals("fd")) {
                    // (post-composition: the terrain path's fd.a() calls are already AsyncGen.wcm; any fd.a() left is an error)
                    if (nm.equals("s") && desc.equals("()J")) continue; // getRandomSeed: reads worldInfo seed only
                    errors.add(where + "world call " + callee);
                    continue;
                }
                if (key.equals("lm.c()V") && callee.equals("lm.c(II)V")) continue; // deferred to main thread (finish)
                if (!classes.containsKey(owner)) { errors.add(where + "unknown owner " + callee); continue; }
                work.add(owner + "." + nm + desc);
                // virtual dispatch: overrides in subclasses
                if ((o == INVOKEVIRTUAL || o == INVOKEINTERFACE) && !EXACT.contains(owner))
                    for (Map.Entry<String, CInfo> e : classes.entrySet())
                        if (!e.getKey().equals(owner) && isSub(e.getKey(), owner) && e.getValue().methods.containsKey(nm + desc))
                            work.add(e.getKey() + "." + nm + desc);
            }
        }
        // the redirected WorldChunkManager calls: every xv method the worker uses
        seen.remove("xv.<private>");
        // fd.s() reads: make sure it's a plain getter chain (World.getRandomSeed -> worldInfo.getRandomSeed)
        List<String[]> s = classes.get("fd").methods.get("s()J");
        if (s == null || s.size() != 2 || !s.get(0)[1].equals("fd") || !s.get(1)[2].equals("b"))
            errors.add("fd.s()J is not the plain worldInfo seed getter");
        if (!seen.contains("xv.a([Lkd;IIII)[Lkd;")) errors.add("audit did not reach xv.a([Lkd;IIII)");
        if (!seen.contains("sq.a(Lfd;IIII[B)V")) errors.add("audit did not reach the caves generator");
        // the allow-listed writers must still be called only from their initialisation sites
        for (Map.Entry<String, String> e : WRITER_ONLY_CALLED_FROM.entrySet()) {
            Set<String> callers = callersOf(e.getKey());
            for (String c : callers) {
                boolean ok = e.getValue() != null ? c.equals(e.getValue())
                        : (c.startsWith("uu.<clinit>(") || (c.contains(".<init>(") && isSub(c.substring(0, c.indexOf('.')), "uu")));
                if (!ok) errors.add("allow-listed writer " + e.getKey() + " is now also called from " + c);
            }
        }
        if (!errors.isEmpty()) throw new IllegalStateException("asyncgen: worker thread-safety audit failed:\n  " + String.join("\n  ", errors));
        System.out.println("[asyncgen] audit OK: " + seen.size() + " methods reachable from yf.b(II) are worker-safe: " + seen);
    }

    /** Every method in the jar that invokes cls.name+desc (or the same method through a subclass/superclass reference). */
    Set<String> callersOf(String target) {
        int dot = target.indexOf('.'), par = target.indexOf('(');
        String tc = target.substring(0, dot), tn = target.substring(dot + 1, par), td = target.substring(par);
        Set<String> r = new TreeSet<>();
        for (Map.Entry<String, CInfo> ce : classes.entrySet())
            for (Map.Entry<String, List<String[]>> me : ce.getValue().methods.entrySet())
                for (String[] x : me.getValue())
                    if (x[2].equals(tn) && x[3].equals(td) && !x[0].equals("indy") && !x[0].equals("monitor")) {
                        int o = Integer.parseInt(x[0]);
                        if ((o == INVOKEVIRTUAL || o == INVOKESPECIAL || o == INVOKESTATIC || o == INVOKEINTERFACE)
                                && (isSub(x[1], tc) || isSub(tc, x[1])))
                            r.add(ce.getKey() + "." + me.getKey());
                    }
        return r;
    }

    boolean isSub(String c, String sup) {
        for (String x = c; x != null; ) {
            if (x.equals(sup)) return true;
            CInfo ci = classes.get(x);
            x = ci == null ? null : ci.sup;
        }
        return false;
    }

    List<String[]> resolve(String cls, String sig) {
        if (sig.equals("<private>")) {
            // all of xv's instance methods called on the private instance are reached through the method calls below
            return Collections.emptyList();
        }
        for (String c = cls; c != null; ) {
            CInfo ci = classes.get(c);
            if (ci == null) return c.equals("java/lang/Object") ? Collections.<String[]>emptyList() : null;
            List<String[]> l = ci.methods.get(sig);
            if (l != null) return l;
            c = ci.sup;
        }
        return null;
    }
}
