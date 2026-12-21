import java.util.concurrent.locks.LockSupport;

/**
 * Precise frame limiter replacing LWJGL2-style Display.sync (Thread.sleep(1) loops that oversleep on macOS:
 * "Max FPS 100" measured ~64 fps). Fixed-deadline pacing: park until ~1 ms before the deadline, then yield-spin.
 * No catch-up bursts: if a frame overran, the next deadline restarts from now.
 * Kill switch: -Db2bperf.pace=false (original Display.sync).
 */
public final class B2BPace {
    private static final boolean ENABLED = !"false".equals(System.getProperty("b2bperf.pace"));
    private static final long SPIN_NS = 1_000_000L;
    private static long next;
    private static int lastFps;

    private B2BPace() {}

    public static void sync(int fps) {
        if (!ENABLED) {
            org.lwjgl.opengl.Display.sync(fps);
            return;
        }
        if (fps <= 0) return;
        long period = 1_000_000_000L / fps;
        long now = System.nanoTime();
        if (fps != lastFps || next == 0) {
            lastFps = fps;
            next = now + period;
        } else {
            next += period;
            if (next - now < 0) next = now; // overran: no catch-up burst
        }
        long rem;
        while ((rem = next - System.nanoTime()) > SPIN_NS + 200_000L) {
            LockSupport.parkNanos(rem - SPIN_NS);
        }
        while (next - System.nanoTime() > 0) {
            Thread.yield();
        }
    }
}
