import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import net.minecraft.client.Minecraft;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWErrorCallback;
import org.lwjgl.system.Configuration;

/**
 * Prism main class (component sets "mainClass": "B2BGLFWLaunch" and trait "noapplet").
 * Args from b1.7.3's minecraftArguments: <user> <session> --gameDir <dir> --assetsDir <dir>
 *
 * System properties (all optional):
 *   b2b.width / b2b.height      initial window size in screen points (default 854x480)
 *   b2b.fullscreen=true         start fullscreen (same path as F11: native fullscreen on macOS, current mode elsewhere)
 *   b2b.retina=false            macOS: render at 1x on Retina displays (4x fewer pixels, for weak GPUs). Default: Retina (crisp)
 *   b2b.glfwPlatform=x11|wayland|auto   Linux GLFW backend (default x11 = XWayland on Wayland sessions; wayland is opt-in)
 *   b2b.monitorWaitSecs=15      how long to wait for a monitor (e.g. display asleep) before giving up with a message
 *   b2bperf.platform=false      kill switch for the in-game platform behaviour changes (raw mouse option mapping,
 *                               Dock icon, native/monitor-aware fullscreen -> old Display.setFullscreen path, which on
 *                               macOS switches the display mode)
 */
public final class B2BGLFWLaunch {
    static final String OS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    static final boolean MAC = OS.contains("mac"), LINUX = OS.contains("linux");
    static final boolean PLATFORM = !"false".equalsIgnoreCase(System.getProperty("b2bperf.platform"));

    public static void main(String[] args) throws Throwable {
        String user = args.length > 0 ? args[0] : "Player";
        String session = args.length > 1 ? args[1] : "-";
        File gameDir = new File(System.getProperty("user.dir"));
        for (int i = 0; i + 1 < args.length; i++) {
            if ("--gameDir".equals(args[i])) gameDir = new File(args[i + 1]);
        }
        int width = Integer.getInteger("b2b.width", 854);
        int height = Integer.getInteger("b2b.height", 480);
        boolean fullscreen = Boolean.getBoolean("b2b.fullscreen");

        // b1.7.3 comparators violate TimSort's contract -> "Comparison method violates its general contract!"
        System.setProperty("java.util.Arrays.useLegacyMergeSort", "true");
        // JDK 20+ CLDR date formats put U+202F before AM/PM -> renders as a missing glyph in the world list (as LaunchWrapper does)
        String spec = System.getProperty("java.specification.version", "1.8");
        int feature = spec.startsWith("1.") ? Integer.parseInt(spec.substring(2)) : Integer.parseInt(spec.split("\\.")[0]);
        if (feature < 17) {
            // Works (tested on Zulu 8), but this instance is tuned and tested for Java 21: its JVM args ask for
            // generational ZGC, which Java 8 silently ignores (-XX:+IgnoreUnrecognizedVMOptions). See dist/README.md "Java".
            System.err.println("[B2B] WARNING: running on Java " + spec + ". This instance is made for Java 21: in Prism,"
                    + " Edit Instance > Settings > Java, select a Java 21 (java-runtime-delta) or enable auto-download.");
        }
        if (feature >= 20 && System.getProperty("java.locale.providers") == null) {
            System.setProperty("java.locale.providers", "SPI");
        }

        if (MAC) {
            String pid = java.lang.management.ManagementFactory.getRuntimeMXBean().getName().split("@")[0];
            boolean onThread0 = "1".equals(System.getenv("JAVA_STARTED_ON_FIRST_THREAD_" + pid));
            if (!onThread0) {
                if (java.awt.GraphicsEnvironment.isHeadless()) {
                    fatal("macOS: start with -XstartOnFirstThread (Prism trait FirstThreadOnMacOS),"
                            + " or drop -Djava.awt.headless=true to use the glfw_async fallback", null);
                }
                // Fallback when -XstartOnFirstThread is missing: LWJGL's glfw_async dispatches Cocoa calls to the
                // AppKit thread. AWT must be initialised first (and must not be headless).
                java.awt.Toolkit.getDefaultToolkit();
                Configuration.GLFW_LIBRARY_NAME.set("glfw_async");
                Configuration.GLFW_CHECK_THREAD0.set(false);
            }
        }
        installErrorCallback();
        if (LINUX) {
            String p = System.getProperty("b2b.glfwPlatform", "x11").toLowerCase(Locale.ROOT);
            if ("wayland".equals(p)) {
                if (System.getenv("WAYLAND_DISPLAY") != null) GLFW.glfwInitHint(GLFW.GLFW_PLATFORM, GLFW.GLFW_PLATFORM_WAYLAND);
                else System.err.println("[B2B] b2b.glfwPlatform=wayland but WAYLAND_DISPLAY is not set; letting GLFW choose");
            } else if ("x11".equals(p)) {
                // x11 (XWayland on Wayland sessions) is the safe default: window icon, positioning and cursor warping work
                if (System.getenv("DISPLAY") != null) GLFW.glfwInitHint(GLFW.GLFW_PLATFORM, GLFW.GLFW_PLATFORM_X11);
            } // "auto": GLFW's own choice
        }
        initGlfwAndWaitForMonitor();

        // What Prism's LegacyLauncher normally does for the main class: Minecraft's private static File (af) = gameDir
        for (Field f : Minecraft.class.getDeclaredFields()) {
            int m = f.getModifiers();
            if (f.getType() == File.class && Modifier.isStatic(m) && Modifier.isPrivate(m) && !Modifier.isFinal(m)) {
                f.setAccessible(true);
                f.set(null, gameDir);
                break;
            }
        }

        MinecraftGLFW mc = new MinecraftGLFW(width, height, fullscreen);
        mc.k = new gr(user, session); // Session
        mc.l = "www.minecraft.net";
        Thread.currentThread().setName("Minecraft main thread");
        Thread.currentThread().setPriority(Thread.MAX_PRIORITY);
        mc.run(); // game loop on THIS thread (thread 0 on macOS with -XstartOnFirstThread)
        System.exit(mc.crashed ? 1 : 0);
    }

    /**
     * One line per error instead of LWJGL's stack-trace printer. GLFW_FEATURE_UNAVAILABLE (window icon / position on
     * macOS and Wayland, harmless) and GLFW_FORMAT_UNAVAILABLE (empty clipboard) are reported once per distinct message.
     */
    static void installErrorCallback() {
        final Set<String> seen = new HashSet<String>();
        GLFWErrorCallback.create((error, description) -> {
            String d = GLFWErrorCallback.getDescription(description);
            boolean benign = error == GLFW.GLFW_FEATURE_UNAVAILABLE || error == GLFW.GLFW_FORMAT_UNAVAILABLE;
            if (benign && !seen.add(d)) return;
            System.err.println("[GLFW] 0x" + Integer.toHexString(error).toUpperCase(Locale.ROOT) + ": " + d);
        }).set();
    }

    /**
     * legacy-lwjgl3's GLFWDisplay.<clinit> ignores a failed glfwInit and NPEs on glfwGetVideoMode(NULL) when there is no
     * monitor (display asleep, headless box, broken DISPLAY). Initialise GLFW here (glfwInit is idempotent) and explain.
     */
    static void initGlfwAndWaitForMonitor() {
        if (!GLFW.glfwInit()) {
            fatal("GLFW could not be initialised." + (LINUX ? " Is a graphical session running (DISPLAY / WAYLAND_DISPLAY set)?"
                    + " Try -Db2b.glfwPlatform=auto." : ""), null);
        }
        if (monitorReady()) return;
        int waitMs = Integer.getInteger("b2b.monitorWaitSecs", 15) * 1000;
        System.err.println("[B2B] no monitor/video mode reported by GLFW (display asleep or disconnected?), waiting up to " + waitMs / 1000 + " s");
        long until = System.currentTimeMillis() + waitMs;
        while (System.currentTimeMillis() < until) {
            GLFW.glfwPollEvents(); // monitor (re)configuration is delivered through the event loop
            if (monitorReady()) {
                System.err.println("[B2B] monitor available");
                return;
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                break;
            }
        }
        fatal("No display/monitor is available (the screen may be asleep or disconnected).\n"
                + "Wake or connect the display and launch again.", null);
    }

    /** GLFWDisplay.<clinit> needs both: a primary monitor AND its current video mode (else desktop_mode = null). */
    static boolean monitorReady() {
        long m = GLFW.glfwGetPrimaryMonitor();
        return m != 0L && GLFW.glfwGetVideoMode(m) != null;
    }

    static void fatal(String msg, Throwable t) {
        System.err.println("[B2B] " + msg);
        if (t != null) t.printStackTrace();
        try {
            org.lwjgl.util.tinyfd.TinyFileDialogs.tinyfd_messageBox("Minecraft Back2Beta", msg.replace('"', '\'').replace('\'', ' '),
                    "ok", "error", true);
        } catch (Throwable ignored) {
        }
        System.exit(1);
    }
}
