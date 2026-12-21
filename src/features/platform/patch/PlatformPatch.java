import b2bperf.patcher.Patch;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

/**
 * platform: make the AWT-only desktop integrations work with -Djava.awt.headless=true (GLFW launcher).
 *  (1) da.d()  GuiScreen.getClipboardString (static, AWT Toolkit clipboard; returns null when headless)
 *      prepend: if (B2BPlatform.enabled()) return B2BPlatform.getClipboard();   (original body kept for the kill switch)
 *      callers: gc (GuiChat) Ctrl+V, ro (GuiEditSign) Ctrl+V.
 *  (2) ft.a(ke)  GuiTexturePacks.actionPerformed, button 5 "Open texture pack folder":
 *      invokestatic org/lwjgl/Sys.openURL(String)Z  ->  B2BPlatform.openURL(String)Z
 *      (legacy-lwjgl3's Sys.openURL uses java.awt.Desktop.browse: fails headless, and "file://" + path with a
 *       space such as "Application Support" is a URISyntaxException even with AWT.)
 *  (3) GuiLanguagePacks.a(ke) button 5 "Open language pack folder":
 *      invokestatic java/awt/Desktop.getDesktop()  ->  aconst_null
 *      invokevirtual java/awt/Desktop.open(File)V   ->  B2BPlatform.desktopOpen(Object, File)V
 *      (Desktop.getDesktop() throws HeadlessException, which is NOT caught by the IOException handler -> the game crashed.)
 * Every site is asserted with an exact count. Kill switch -Db2bperf.platform=false restores the exact vanilla calls at runtime.
 */
public class PlatformPatch implements Patch, Opcodes {
    static final String RT = "B2BPlatform";
    boolean daDone, ftDone, langDone;

    @Override
    public String name() {
        return "platform";
    }

    @Override
    public boolean transform(String n, ClassNode cn) {
        if (n.equals("da")) {
            patchClipboard(cn);
            daDone = true;
            return true;
        }
        if (n.equals("ft")) {
            patchTexturePacks(cn);
            ftDone = true;
            return true;
        }
        if (n.equals("GuiLanguagePacks")) {
            patchLanguagePacks(cn);
            langDone = true;
            return true;
        }
        return false;
    }

    @Override
    public void verifyComplete() {
        if (!daDone) throw new IllegalStateException("platform: class da (GuiScreen) not found");
        if (!ftDone) throw new IllegalStateException("platform: class ft (GuiTexturePacks) not found");
        if (!langDone) throw new IllegalStateException("platform: class GuiLanguagePacks not found");
    }

    static MethodNode method(ClassNode cn, String name, String desc) {
        for (MethodNode m : cn.methods) if (m.name.equals(name) && m.desc.equals(desc)) return m;
        throw new IllegalStateException("platform: " + cn.name + "." + name + desc + " not found");
    }

    static boolean isCall(AbstractInsnNode in, int op, String owner, String name, String desc) {
        if (!(in instanceof MethodInsnNode)) return false;
        MethodInsnNode m = (MethodInsnNode) in;
        return m.getOpcode() == op && m.owner.equals(owner) && m.name.equals(name) && m.desc.equals(desc);
    }

    void patchClipboard(ClassNode cn) {
        MethodNode m = method(cn, "d", "()Ljava/lang/String;");
        if ((m.access & ACC_STATIC) == 0) throw new IllegalStateException("platform: da.d() is not static");
        int toolkit = 0, clip = 0;
        for (AbstractInsnNode in : m.instructions.toArray()) {
            if (isCall(in, INVOKESTATIC, "java/awt/Toolkit", "getDefaultToolkit", "()Ljava/awt/Toolkit;")) toolkit++;
            if (isCall(in, INVOKEVIRTUAL, "java/awt/Toolkit", "getSystemClipboard", "()Ljava/awt/datatransfer/Clipboard;")) clip++;
        }
        if (toolkit != 1 || clip != 1)
            throw new IllegalStateException("platform: da.d() is not the AWT clipboard getter (toolkit=" + toolkit + " clip=" + clip + ")");
        InsnList pre = new InsnList();
        LabelNode vanilla = new LabelNode();
        pre.add(new MethodInsnNode(INVOKESTATIC, RT, "enabled", "()Z", false));
        pre.add(new JumpInsnNode(IFEQ, vanilla));
        pre.add(new MethodInsnNode(INVOKESTATIC, RT, "getClipboard", "()Ljava/lang/String;", false));
        pre.add(new InsnNode(ARETURN));
        pre.add(vanilla);
        m.instructions.insert(pre);
    }

    void patchTexturePacks(ClassNode cn) {
        MethodNode m = method(cn, "a", "(Lke;)V");
        int n = 0;
        for (AbstractInsnNode in : m.instructions.toArray()) {
            if (isCall(in, INVOKESTATIC, "org/lwjgl/Sys", "openURL", "(Ljava/lang/String;)Z")) {
                ((MethodInsnNode) in).owner = RT;
                n++;
            }
        }
        if (n != 1) throw new IllegalStateException("platform: ft.a(ke) Sys.openURL count " + n + " != 1");
    }

    void patchLanguagePacks(ClassNode cn) {
        MethodNode m = method(cn, "a", "(Lke;)V");
        int get = 0, open = 0;
        for (AbstractInsnNode in : m.instructions.toArray()) {
            if (isCall(in, INVOKESTATIC, "java/awt/Desktop", "getDesktop", "()Ljava/awt/Desktop;")) {
                m.instructions.set(in, new InsnNode(ACONST_NULL));
                get++;
            } else if (isCall(in, INVOKEVIRTUAL, "java/awt/Desktop", "open", "(Ljava/io/File;)V")) {
                m.instructions.set(in, new MethodInsnNode(INVOKESTATIC, RT, "desktopOpen", "(Ljava/lang/Object;Ljava/io/File;)V", false));
                open++;
            }
        }
        if (get != 1 || open != 1)
            throw new IllegalStateException("platform: GuiLanguagePacks.a(ke) Desktop sites get=" + get + " open=" + open);
    }
}
