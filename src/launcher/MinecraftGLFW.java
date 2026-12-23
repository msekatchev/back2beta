import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;

import net.minecraft.client.Minecraft;
import org.lwjgl.LWJGLException;
import org.lwjgl.PointerBuffer;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWScrollCallback;
import org.lwjgl.glfw.GLFWVidMode;
import org.lwjgl.opengl.Display;
import org.lwjgl.opengl.DisplayMode;
import org.lwjgl.system.JNI;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.macosx.ObjCRuntime;

/**
 * AWT-free replacement for Back2Beta's net.minecraft.client.MinecraftNoAWT.
 * Same behaviour (resizable window, resize handling, F11 fullscreen) but it never
 * touches java.awt.Frame, so it is safe with -XstartOnFirstThread + java.awt.headless=true.
 * Lives in the default package because it must reference obfuscated default-package classes.
 *
 * Fullscreen (F11 / options "Fullscreen" / -Db2b.fullscreen=true), all paths go through j():
 *  - macOS: native Cocoa fullscreen ([NSWindow toggleFullScreen:], own Space, Retina kept, no display-mode switch).
 *    GLFW's exclusive fullscreen (glfwSetWindowMonitor) cannot be used on macOS: GLFW's mode list lacks the scaled
 *    HiDPI desktop mode, so it switches the whole screen to the "closest" 1x mode (e.g. 1920x1200 on a 1470x956 pt
 *    M2 Air) and every other app's windows are rearranged.
 *  - Linux/Windows: glfwSetWindowMonitor on the monitor that contains most of the window, at that monitor's CURRENT
 *    video mode (no mode switch).
 *  - -Db2bperf.platform=false: the previous code path (Display.setFullscreen on the primary monitor's desktop mode).
 * Minecraft's own fullscreen flag (private field Q) is always false: the constructor passes false, and the vanilla
 * j() (the only other writer) is never called. Vanilla's run loop leaves fullscreen when the window loses focus
 * ("if (!Display.isActive() && Q) j()"); that would fight native fullscreen (Cmd-Tab / Mission Control) and, with the
 * old fullscreenNow/Q split, toggled every frame. Our state is fullscreenNow, also returned by isFullScreen().
 */
public class MinecraftGLFW extends Minecraft {
    private static final boolean APPLE_SRGB = Boolean.getBoolean("b2b.appleSrgb");
    private static final boolean RETINA = !"false".equalsIgnoreCase(System.getProperty("b2b.retina"));
    private static final long NS_FULLSCREEN_MASK = 1L << 14;      // NSWindowStyleMaskFullScreen
    private static final long NS_FS_PRIMARY = 1L << 7;            // NSWindowCollectionBehaviorFullScreenPrimary
    private static final long NS_FS_AUX_OR_NONE = (1L << 8) | (1L << 9); // ...FullScreenAuxiliary | ...FullScreenNone

    private final boolean startFullscreen;
    private boolean fullscreenNow;
    private final int[] savedPos = new int[2], savedSize = new int[2];
    private boolean haveSaved;
    private boolean srgbChecked;
    private int rawApplied = -1; // GLFW_RAW_MOUSE_MOTION state we last applied (-1 = not yet)
    private boolean rawSupported;
    volatile boolean crashed;

    // macOS native fullscreen (0 = not initialised / unavailable)
    private long nsWindow, objcSend, selStyleMask, selToggleFullScreen;
    private boolean macInitTried;
    private long macSettleUntil; // nanoTime until which a just-requested transition is not overridden by the tick sync

    public MinecraftGLFW(int width, int height, boolean fullscreen) {
        // null Canvas => Display.setParent is never called; fullscreen=false keeps vanilla's Q false (see class doc)
        super(null, null, null, width, height, false);
        this.startFullscreen = fullscreen;
    }

    /** displayUnexpectedThrowable: no AWT crash panel, log it (and show a native dialog via tinyfd). */
    @Override
    public void a(mh crash) {
        crashed = true;
        System.err.println("#@!@# Game crashed! " + crash.a);
        crash.b.printStackTrace();
        try {
            org.lwjgl.util.tinyfd.TinyFileDialogs.tinyfd_messageBox("Minecraft crashed",
                    (crash.a + "\n" + crash.b + "\n\nSee the Prism log for the full stack trace.").replace('"', '\'').replace('\'', ' '),
                    "ok", "error", true);
        } catch (Throwable ignored) {
        }
    }

    /** startGame */
    @Override
    public void a() throws LWJGLException {
        Display.setResizable(true);
        super.a(); // Display.create() applies the icon Back2Beta set before creation (Display caches it).
                   // With options fullScreen:true, vanilla startGame calls j() here already (Q is false).
        Display.setTitle("Minecraft Back2Beta 1.7.9");
        if (B2BGLFWLaunch.MAC && !RETINA) disableRetina(); // explicit opt-in: honoured even with the kill switch
        if (B2BGLFWLaunch.MAC && B2BGLFWLaunch.PLATFORM) setDockIcon();
        try {
            rawSupported = GLFW.glfwRawMouseMotionSupported();
        } catch (Throwable ignored) {
        }
        if (B2BGLFWLaunch.MAC && B2BGLFWLaunch.PLATFORM) fixShiftScroll();
        syncSize(); // HiDPI: framebuffer is larger than the window size we asked for
        if (startFullscreen && !fullscreenNow) j(); // -Db2b.fullscreen=true
    }

    /** Strong reference: GLFW only keeps the native pointer, so the callback must not be garbage collected. */
    private GLFWScrollCallback shiftScroll;

    /**
     * macOS turns Shift + wheel into a horizontal scroll (y = 0), and legacy-lwjgl3 only reads y, so scrolling did
     * nothing while sneaking. While Shift is held, pass the horizontal amount on as the vertical one.
     */
    private void fixShiftScroll() {
        try {
            final long win = Display.getWindow();
            final GLFWScrollCallback[] prev = new GLFWScrollCallback[1];
            shiftScroll = GLFWScrollCallback.create((w, x, y) -> {
                if (y == 0 && x != 0 && (GLFW.glfwGetKey(w, GLFW.GLFW_KEY_LEFT_SHIFT) == GLFW.GLFW_PRESS
                        || GLFW.glfwGetKey(w, GLFW.GLFW_KEY_RIGHT_SHIFT) == GLFW.GLFW_PRESS)) {
                    y = x;
                }
                if (prev[0] != null) prev[0].invoke(w, x, y);
            });
            prev[0] = GLFW.glfwSetScrollCallback(win, shiftScroll);
        } catch (Throwable t) {
            System.err.println("[B2B] shift-scroll fix not installed: " + t);
        }
    }

    /**
     * shutdownMinecraftApplet, run()'s finally block: reached after the window close button, Cmd+Q / Dock "Quit"
     * (GLFW turns the quit request into a window close request), Alt+F4, logout, and "Quit Game".
     * Vanilla calls a((fd) null) here to save and unload the world, but running (J) is already false, so the
     * loading screen (mk.a -> mk.c) throws MinecraftError before fd.a(yb) saves anything; d() swallows it. Everything
     * since the last autosave was lost (Back2Beta autosaves every 1200 ticks = 60 s). The original Prism LWJGL2/applet
     * launch behaves exactly the same (tested on cloned worlds, see dist/README.md "Quitting"). Here we first do what
     * "Save and Quit to Title" does (oz button 1: a((fd) null)) with J briefly true, so the saving screen renders and
     * the world + level.dat (player) are written. Not after a crash (state may be inconsistent; same as before), not
     * in multiplayer (nothing local to save). Kill switch -Db2bperf.platform=false: vanilla behaviour.
     */
    @Override
    public void d() {
        if (B2BGLFWLaunch.PLATFORM && !crashed && this.f != null && !this.l()) {
            long t0 = System.nanoTime();
            try {
                this.J = true;
                a((fd) null);
                System.out.println("[B2B] world saved on exit (" + (System.nanoTime() - t0) / 1000000L + " ms)");
            } catch (Throwable t) {
                System.err.println("[B2B] saving the world on exit failed:");
                t.printStackTrace();
            } finally {
                this.J = false;
            }
        }
        super.d();
    }

    /** runTick (20 Hz): same resize check MinecraftNoAWT does, plus the raw-mouse option mapping */
    @Override
    public void k() {
        if (APPLE_SRGB && !srgbChecked) {
            srgbChecked = true;
            if (String.valueOf(org.lwjgl.opengl.GL11.glGetString(0x1F01)).contains("Apple M")) {
                org.lwjgl.opengl.GL11.glEnable(0x8DB9); // GL_FRAMEBUFFER_SRGB, opt-in only (Back2Beta does this unconditionally)
            }
        }
        syncMacFullscreen();
        syncSize();
        syncRawMouse();
        super.k();
    }

    /** Back2Beta adds this getter for vanilla's Q; report our real state instead (Q stays false). */
    @Override
    public boolean isFullScreen() {
        return fullscreenNow;
    }

    /**
     * Back2Beta's "Raw Mouse Input" option reads a JInput mouse; when JInput has none (macOS without Input Monitoring
     * permission, Linux without /dev/input access) it falls back to LWJGL Mouse deltas. legacy-lwjgl3 always turns GLFW raw
     * motion on where supported (X11/Wayland/Windows); make it follow the option instead (off = OS pointer acceleration,
     * like LWJGL 2). No-op on macOS (unsupported). Kill switch: -Db2bperf.platform=false keeps legacy-lwjgl3's default.
     */
    private void syncRawMouse() {
        if (!rawSupported || !B2BGLFWLaunch.PLATFORM || this.z == null) return;
        int want = this.z.rawMouseInput ? GLFW.GLFW_TRUE : GLFW.GLFW_FALSE;
        if (want != rawApplied) {
            GLFW.glfwSetInputMode(Display.getWindow(), GLFW.GLFW_RAW_MOUSE_MOTION, want);
            rawApplied = want;
        }
    }

    /**
     * macOS -Db2b.retina=false: switch the window's NSView to a 1x OpenGL surface (what GLFW_COCOA_RETINA_FRAMEBUFFER=false
     * does at creation; legacy-lwjgl3 resets window hints right before glfwCreateWindow so the hint cannot be passed),
     * then feed the new framebuffer size to legacy-lwjgl3's GLFWDisplay as a framebuffer-size event.
     */
    private void disableRetina() {
        try {
            long win = Display.getWindow();
            long nsWindow = org.lwjgl.glfw.GLFWNativeCocoa.glfwGetCocoaWindow(win);
            long send = ObjCRuntime.getLibrary().getFunctionAddress("objc_msgSend");
            long view = JNI.invokePPP(nsWindow, ObjCRuntime.sel_getUid("contentView"), send);
            JNI.invokePPV(view, ObjCRuntime.sel_getUid("setWantsBestResolutionOpenGLSurface:"), false, send);
            long ctx = org.lwjgl.glfw.GLFWNativeNSGL.glfwGetNSGLContext(win);
            JNI.invokePPV(ctx, ObjCRuntime.sel_getUid("update"), send);
            int[] w = new int[1], h = new int[1];
            GLFW.glfwGetFramebufferSize(win, w, h);
            Field implF = Display.class.getDeclaredField("display_impl");
            implF.setAccessible(true);
            Object impl = implF.get(null);
            Method cb = impl.getClass().getDeclaredMethod("frameBufferResizeCallback", long.class, int.class, int.class);
            cb.setAccessible(true);
            cb.invoke(impl, win, w[0], h[0]);
            Display.update(); // picks up the new size (Display.getWidth/Height)
            System.out.println("[B2B] Retina off: framebuffer " + w[0] + "x" + h[0]);
        } catch (Throwable t) {
            System.err.println("[B2B] b2b.retina=false not applied: " + t);
        }
    }

    /**
     * macOS: Prism passes -Xdock:icon=icon.png (relative to the game dir), which only AWT reads; AWT is headless here,
     * so the Dock showed the generic java icon. Apply it through NSApplication. Best effort, once at startup.
     */
    private void setDockIcon() {
        try {
            String path = null;
            for (String a : java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()) {
                if (a.startsWith("-Xdock:icon=")) path = a.substring("-Xdock:icon=".length());
            }
            if (path == null) return;
            File f = new File(path);
            if (!f.isAbsolute()) f = new File(System.getProperty("user.dir"), path);
            if (!f.isFile()) return;
            long send = ObjCRuntime.getLibrary().getFunctionAddress("objc_msgSend");
            ByteBuffer utf8 = MemoryUtil.memUTF8(f.getAbsolutePath());
            try {
                long str = JNI.invokePPP(ObjCRuntime.objc_getClass("NSString"), ObjCRuntime.sel_getUid("alloc"), send);
                str = JNI.invokePPPP(str, ObjCRuntime.sel_getUid("initWithUTF8String:"), MemoryUtil.memAddress(utf8), send);
                if (str == 0L) return;
                long img = JNI.invokePPP(ObjCRuntime.objc_getClass("NSImage"), ObjCRuntime.sel_getUid("alloc"), send);
                img = JNI.invokePPPP(img, ObjCRuntime.sel_getUid("initWithContentsOfFile:"), str, send);
                if (img == 0L) return;
                long app = JNI.invokePPP(ObjCRuntime.objc_getClass("NSApplication"), ObjCRuntime.sel_getUid("sharedApplication"), send);
                JNI.invokePPPV(app, ObjCRuntime.sel_getUid("setApplicationIconImage:"), img, send);
            } finally {
                MemoryUtil.memFree(utf8);
            }
        } catch (Throwable t) {
            System.err.println("[B2B] Dock icon not applied: " + t);
        }
    }

    /** toggleFullscreen (F11, options screen, startup). See the class comment for the per-platform behaviour. */
    @Override
    public void j() {
        try {
            if (B2BGLFWLaunch.MAC && B2BGLFWLaunch.PLATFORM) {
                macToggle();
            } else if (B2BGLFWLaunch.PLATFORM) {
                glfwToggle();
            } else {
                legacyToggle();
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private boolean macInit() {
        if (!macInitTried) {
            macInitTried = true;
            try {
                long ns = org.lwjgl.glfw.GLFWNativeCocoa.glfwGetCocoaWindow(Display.getWindow());
                long send = ObjCRuntime.getLibrary().getFunctionAddress("objc_msgSend");
                selStyleMask = ObjCRuntime.sel_getUid("styleMask");
                selToggleFullScreen = ObjCRuntime.sel_getUid("toggleFullScreen:");
                // GLFW gives resizable windows FullScreenPrimary; make sure (Display.setResizable(false) would set None)
                long cb = JNI.invokePPP(ns, ObjCRuntime.sel_getUid("collectionBehavior"), send);
                long want = (cb & ~NS_FS_AUX_OR_NONE) | NS_FS_PRIMARY;
                if (want != cb) JNI.invokePPPV(ns, ObjCRuntime.sel_getUid("setCollectionBehavior:"), want, send);
                objcSend = send;
                nsWindow = ns;
            } catch (Throwable t) {
                System.err.println("[B2B] native macOS fullscreen unavailable: " + t);
            }
        }
        return nsWindow != 0L;
    }

    private boolean macIsFull() {
        return (JNI.invokePPP(nsWindow, selStyleMask, objcSend) & NS_FULLSCREEN_MASK) != 0L;
    }

    /**
     * Native fullscreen. The transition is animated and asynchronous: the new size reaches the game through the
     * framebuffer-size callback and syncSize() on the following ticks.
     */
    private void macToggle() {
        if (!macInit()) return; // never fall back to glfwSetWindowMonitor on macOS (display-mode switch)
        // mid-animation the style mask may still show the old state: use the state we asked for
        // (AppKit ignores a toggle during the animation; the tick sync then restores the real state)
        boolean goFull = System.nanoTime() < macSettleUntil ? !fullscreenNow : !macIsFull();
        JNI.invokePPPV(nsWindow, selToggleFullScreen, 0L, objcSend);
        macSettleUntil = System.nanoTime() + 1500000000L; // the animation takes ~0.5-1 s
        fullscreenNow = goFull;
        if (this.z != null) this.z.fullScreen = goFull;
    }

    /** 20 Hz: follow fullscreen changes made outside F11 (green title-bar button, Ctrl-Cmd-F, Mission Control). */
    private void syncMacFullscreen() {
        if (nsWindow == 0L || System.nanoTime() < macSettleUntil) return;
        boolean full = macIsFull();
        if (full != fullscreenNow) {
            fullscreenNow = full;
            if (this.z != null) this.z.fullScreen = full;
        }
    }

    /** Linux/Windows: fullscreen on the monitor holding most of the window, at its current mode (no mode switch). */
    private void glfwToggle() throws LWJGLException {
        long win = Display.getWindow();
        boolean goFull = !fullscreenNow;
        if (goFull) {
            int[] a = new int[1], b = new int[1];
            GLFW.glfwGetWindowPos(win, a, b);
            savedPos[0] = a[0];
            savedPos[1] = b[0];
            GLFW.glfwGetWindowSize(win, a, b);
            savedSize[0] = a[0];
            savedSize[1] = b[0];
            haveSaved = true;
            long mon = monitorForWindow(win);
            GLFWVidMode vm = mon == 0L ? null : GLFW.glfwGetVideoMode(mon);
            if (vm == null) return; // no monitor / no current mode
            GLFW.glfwSetWindowMonitor(win, mon, 0, 0, vm.width(), vm.height(), vm.refreshRate());
        } else {
            int w = haveSaved ? savedSize[0] : 854, h = haveSaved ? savedSize[1] : 480;
            int x = haveSaved ? savedPos[0] : 100, y = haveSaved ? savedPos[1] : 100;
            GLFW.glfwSetWindowMonitor(win, 0L, x, y, w, h, GLFW.GLFW_DONT_CARE);
        }
        Display.setVSyncEnabled(this.z.enableVsync); // some drivers reset the swap interval on a monitor change
        Display.update();
        fullscreenNow = goFull;
        this.z.fullScreen = goFull;
        syncSize();
    }

    /** The monitor with the largest overlap with the window rectangle; primary if none overlaps (e.g. Wayland: no position). */
    private static long monitorForWindow(long win) {
        long best = GLFW.glfwGetPrimaryMonitor();
        PointerBuffer mons = GLFW.glfwGetMonitors();
        if (mons == null || mons.remaining() < 2) return best;
        int[] a = new int[1], b = new int[1];
        GLFW.glfwGetWindowPos(win, a, b);
        int wx = a[0], wy = b[0];
        GLFW.glfwGetWindowSize(win, a, b);
        int ww = a[0], wh = b[0];
        long bestArea = 0;
        for (int i = mons.position(); i < mons.limit(); i++) {
            long m = mons.get(i);
            GLFWVidMode vm = GLFW.glfwGetVideoMode(m);
            if (vm == null) continue;
            GLFW.glfwGetMonitorPos(m, a, b);
            long ox = Math.max(0, Math.min(wx + ww, a[0] + vm.width()) - Math.max(wx, a[0]));
            long oy = Math.max(0, Math.min(wy + wh, b[0] + vm.height()) - Math.max(wy, b[0]));
            if (ox * oy > bestArea) {
                bestArea = ox * oy;
                best = m;
            }
        }
        return best;
    }

    /** -Db2bperf.platform=false: the previous implementation (Display.setFullscreen on the primary monitor). */
    private void legacyToggle() throws LWJGLException {
        long win = Display.getWindow();
        boolean goFull = !fullscreenNow;
        if (goFull) {
            int[] a = new int[1], b = new int[1];
            GLFW.glfwGetWindowPos(win, a, b);
            savedPos[0] = a[0];
            savedPos[1] = b[0];
            GLFW.glfwGetWindowSize(win, a, b);
            savedSize[0] = a[0];
            savedSize[1] = b[0];
            haveSaved = true;
            DisplayMode desktop = Display.getDesktopDisplayMode();
            if (desktop == null) return; // no monitor
            Display.setDisplayMode(desktop);
        } else {
            // window coordinates (points), not this.d/e (framebuffer pixels, 2x on Retina)
            Display.setDisplayMode(haveSaved ? new DisplayMode(savedSize[0], savedSize[1]) : new DisplayMode(854, 480));
        }
        Display.setFullscreen(goFull);
        Display.setResizable(!goFull);
        if (!goFull && haveSaved) GLFW.glfwSetWindowPos(win, savedPos[0], savedPos[1]);
        Display.setVSyncEnabled(this.z.enableVsync);
        Display.update();
        fullscreenNow = goFull;
        this.z.fullScreen = Display.isFullscreen();
        syncSize();
    }

    private void syncSize() {
        int w = Math.max(1, Display.getWidth());
        int h = Math.max(1, Display.getHeight());
        if (w != this.d || h != this.e) {
            this.d = w;
            this.e = h;
            if (this.r != null) {
                qq scaled = new qq(this.z, w, h);
                this.r.a(this, scaled.a(), scaled.b());
            }
        }
    }
}
