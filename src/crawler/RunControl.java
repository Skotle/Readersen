package crawler;

/** Coordinates request starts across page and comment workers for one run. */
public final class RunControl {
    private static boolean paused;
    private static boolean rateLimited = true;
    private static long nextRequestNanos;
    private static final long INTERVAL_NANOS = 1_000_000_000L / 185;

    private RunControl() {}

    public static synchronized void reset() {
        paused = false;
        rateLimited = true;
        nextRequestNanos = 0;
        RunControl.class.notifyAll();
    }

    public static synchronized void setPaused(boolean value) {
        paused = value;
        RunControl.class.notifyAll();
    }

    public static synchronized void setRateLimited(boolean value) {
        rateLimited = value;
        nextRequestNanos = 0;
        RunControl.class.notifyAll();
    }

    public static synchronized void awaitRequest() {
        try {
            while (true) {
                while (paused) RunControl.class.wait();
                if (!rateLimited) return;
                long now = System.nanoTime();
                long remaining = nextRequestNanos - now;
                if (remaining <= 0) {
                    nextRequestNanos = now + INTERVAL_NANOS;
                    return;
                }
                long millis = remaining / 1_000_000L;
                int nanos = (int) (remaining % 1_000_000L);
                RunControl.class.wait(millis, nanos);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("요청 대기 중 중단되었습니다.", e);
        }
    }
}
