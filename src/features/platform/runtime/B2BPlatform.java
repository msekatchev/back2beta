import java.io.File;
import java.io.IOException;
import java.util.Locale;

/**
 * platform runtime hooks (see PlatformPatch). Java 8, no per-frame code here (all called from GUI actions / key presses).
 * Kill switch: -Db2bperf.platform=false -> every hook performs exactly the vanilla call.
 * Works with legacy-lwjgl3 (GLFW clipboard) and degrades to AWT when GLFW is absent (plain LWJGL2 instance).
 */
public final class B2BPlatform {
    private static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("b2bperf.platform"));
    private static final String OS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    private static int glfwState; // 0 unknown, 1 usable, -1 not available

    private B2BPlatform() {}

    public static boolean enabled() {
        return ENABLED;
    }

    /** GuiScreen.getClipboardString(): GLFW clipboard (main thread), AWT as fallback when AWT is usable. */
    public static String getClipboard() {
        if (glfwState >= 0) {
            try {
                String s = Glfw.get();
                glfwState = 1;
                return s;
            } catch (LinkageError e) { // plain LWJGL2 instance: no GLFW / Display.getWindow
                glfwState = -1;
            } catch (Throwable t) { // e.g. no window yet: fall through to AWT this time only
            }
        }
        return awtClipboard();
    }

    /** Separate class so B2BPlatform itself never links against LWJGL3-only API. */
    static final class Glfw {
        static String get() {
            if (!org.lwjgl.opengl.Display.isCreated()) throw new IllegalStateException("no window");
            return org.lwjgl.glfw.GLFW.glfwGetClipboardString(org.lwjgl.opengl.Display.getWindow());
        }
    }

    private static String awtClipboard() {
        try {
            if (java.awt.GraphicsEnvironment.isHeadless()) return null;
            java.awt.datatransfer.Transferable t = java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().getContents(null);
            if (t != null && t.isDataFlavorSupported(java.awt.datatransfer.DataFlavor.stringFlavor)) {
                return (String) t.getTransferData(java.awt.datatransfer.DataFlavor.stringFlavor);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** Replaces org.lwjgl.Sys.openURL in GuiTexturePacks ("file://" + texture pack dir). */
    public static boolean openURL(String url) {
        if (!ENABLED) {
            try {
                return org.lwjgl.Sys.openURL(url);
            } catch (RuntimeException e) { // vanilla call under -Djava.awt.headless=true: do nothing instead of crashing
                System.err.println("[B2B] Sys.openURL failed (b2bperf.platform=false): " + e);
                return false;
            }
        }
        String target = url;
        if (url.startsWith("file:")) {
            String p = url.substring(5);
            while (p.startsWith("//")) p = p.substring(1); // file:///x -> /x ; file://C:\x -> /C:\x handled below
            if (p.length() > 2 && p.charAt(0) == '/' && p.charAt(2) == ':') p = p.substring(1); // Windows drive
            File f = new File(p);
            f.mkdirs();
            target = f.getAbsolutePath();
        }
        return open(target);
    }

    /** Replaces java.awt.Desktop.getDesktop().open(file) in GuiLanguagePacks (desktop arg is always null when patched). */
    public static void desktopOpen(Object desktop, File f) throws IOException {
        if (!ENABLED) {
            // vanilla call. Under -Djava.awt.headless=true (always, with the GLFW launcher) getDesktop() throws
            // HeadlessException, a RuntimeException the caller does not catch -> it crashed the game. Report it as the
            // IOException the caller already handles (logged, button does nothing) instead.
            try {
                java.awt.Desktop.getDesktop().open(f);
            } catch (RuntimeException e) {
                throw new IOException("Desktop.open unavailable (b2bperf.platform=false): " + e, e);
            }
            return;
        }
        File a = f.getAbsoluteFile();
        a.mkdirs();
        if (!open(a.getPath())) throw new IOException("could not open " + a);
    }

    /** open (macOS) / xdg-open (Linux, BSD) / explorer (Windows); AWT Desktop only if those fail and AWT is usable. */
    static boolean open(String target) {
        String[] cmd;
        if (OS.contains("mac")) cmd = new String[] {"open", target};
        else if (OS.contains("win")) cmd = new String[] {"explorer", target};
        else cmd = new String[] {"xdg-open", target};
        try {
            new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.INHERIT).start();
            return true;
        } catch (Throwable t) {
            System.err.println("[B2B] " + cmd[0] + " failed: " + t);
        }
        try {
            if (!java.awt.GraphicsEnvironment.isHeadless() && java.awt.Desktop.isDesktopSupported()) {
                File f = new File(target);
                if (f.exists()) java.awt.Desktop.getDesktop().open(f);
                else java.awt.Desktop.getDesktop().browse(new java.net.URI(target));
                return true;
            }
        } catch (Throwable t) {
            System.err.println("[B2B] Desktop open failed: " + t);
        }
        return false;
    }
}
