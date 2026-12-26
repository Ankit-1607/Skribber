package skrib.gesture;

/**
 * Turns the worker's cumulative pinch_pan offsets into per-frame deltas. The IPC thread feeds
 * {@link #begin}/{@link #update}; the FX thread {@link #drain}s once per frame. Stops on
 * {@link #stop} and after {@code staleNanos} without any worker message (watchdog).
 * Thread-safe; state guarded by {@code this}.
 */
public final class PanController {
  private final long staleNanos;
  private boolean active;
  private double lastX;
  private double lastY;
  private double pendX;
  private double pendY;
  private long lastAliveNanos;

  public PanController(long staleNanos) {
    this.staleNanos = staleNanos;
  }

  public synchronized void begin(double dx, double dy, long now) {
    active = true;
    lastX = dx;
    lastY = dy;
    pendX = 0;
    pendY = 0;
    lastAliveNanos = now;
  }

  public synchronized void update(double dx, double dy, long now) {
    if (!active) {
      begin(dx, dy, now); // a missed start: never jump by the whole offset
      return;
    }
    pendX += dx - lastX;
    pendY += dy - lastY;
    lastX = dx;
    lastY = dy;
    lastAliveNanos = now;
  }

  public synchronized void keepAlive(long now) {
    lastAliveNanos = now;
  }

  public synchronized void stop() {
    active = false;
    pendX = 0;
    pendY = 0;
  }

  public synchronized boolean isActive() { return active; }

  /** Delta since the last drain in hand units {dx, dy}; null if none. */
  public synchronized double[] drain(long now) {
    if (!active) return null;
    if (now - lastAliveNanos > staleNanos) {
      stop();
      return null;
    }
    if (pendX == 0 && pendY == 0) return null;
    double[] d = {pendX, pendY};
    pendX = 0;
    pendY = 0;
    return d;
  }
}
