import b2bperf.patcher.Patch;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

/** Redirects every org/lwjgl/opengl/Display.sync(I)V call to B2BPace.sync(I) (precise frame limiter). */
public class PacePatch implements Patch {
    int sites;

    public String name() { return "pace"; }

    public boolean transform(String n, ClassNode cn) {
        if (n.startsWith("B2B")) return false;
        boolean mod = false;
        for (MethodNode m : cn.methods) {
            for (AbstractInsnNode in = m.instructions.getFirst(); in != null; in = in.getNext()) {
                if (in.getOpcode() == Opcodes.INVOKESTATIC) {
                    MethodInsnNode mi = (MethodInsnNode) in;
                    if (mi.owner.equals("org/lwjgl/opengl/Display") && mi.name.equals("sync") && mi.desc.equals("(I)V")) {
                        mi.owner = "B2BPace";
                        sites++;
                        mod = true;
                    }
                }
            }
        }
        return mod;
    }

    public void verifyComplete() {
        if (sites != 1) throw new IllegalStateException("pace: expected exactly 1 Display.sync call site, found " + sites);
    }
}
