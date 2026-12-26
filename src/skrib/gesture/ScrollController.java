package skrib.gesture;

/**
 * Converts the worker's continuous scroll signal into bounded per-frame pixel deltas.
 *
 * <ul>
 *   <li>{@link #setTarget} is called (from the IPC thread) on scroll start/update events with a
 *       value in [-1, 1]; values are clamped and a small dead zone suppresses jitter.</li>
 *   <li>{@link #step} is called once per rendered frame on the FX thread (AnimationTimer); it
 *       returns how many pixels to scroll. Speed is bounded by {@code maxSpeedPx}/s and changes
 *       are acceleration-limited unless reduced motion is on.</li>
 *   <li>{@link #stop} (scroll end, hand lost, pause, worker failure) stops immediately.</li>
 *   <li>Watchdog: if the worker has been silent longer than {@code staleNanos}, scrolling stops
 *       even if no end event arrived.</li>
 * </ul>
 * Thread-safe; all state is guarded by {@code this}.
 */
public final class ScrollController {
  public static final double DEAD_ZONE = 0.02;
  private static final double ACCEL_PER_SEC = 4.0; // full scale reached in 0.25 s

  private double maxSpeedPx;
  private boolean reducedMotion;
  private final long staleNanos;

  private double target;
  private double current;
  private boolean active;
  private long lastAliveNanos;
  private long lastStepNanos;
  private double remainder;

  public ScrollController(double maxSpeedPx, boolean reducedMotion, long staleNanos) {
    this.maxSpeedPx = maxSpeedPx;
    this.reducedMotion = reducedMotion;
    this.staleNanos = staleNanos;
  }

  public synchronized void configure(double maxSpeedPx, boolean reducedMotion) {
    this.maxSpeedPx = maxSpeedPx;
    this.reducedMotion = reducedMotion;
  }

  public synchronized void setTarget(double value, long nowNanos) {
    double v = Math.max(-1.0, Math.min(1.0, value));
    target = Math.abs(v) < DEAD_ZONE ? 0.0 : v;
    if (!active) {
      active = true;
      lastStepNanos = nowNanos;
    }
    lastAliveNanos = nowNanos;
  }

  /** Any message from the worker proves it is alive (keeps a steady scroll going). */
  public synchronized void keepAlive(long nowNanos) {
    lastAliveNanos = nowNanos;
  }

  public synchronized void stop() {
    active = false;
    target = 0.0;
    current = 0.0;
    remainder = 0.0;
  }

  public synchronized boolean isActive() { return active; }

  public synchronized double currentValue() { return current; }

  /** Pixels to scroll this frame (positive = up). */
  public synchronized double step(long nowNanos) {
    if (!active) return 0.0;
    if (nowNanos - lastAliveNanos > staleNanos) {
      stop();
      return 0.0;
    }
    double dt = Math.min(0.1, Math.max(0.0, (nowNanos - lastStepNanos) / 1e9)); // clamp long frames
    lastStepNanos = nowNanos;
    if (reducedMotion) {
      current = target;
    } else {
      double maxDelta = ACCEL_PER_SEC * dt;
      current += Math.max(-maxDelta, Math.min(maxDelta, target - current));
    }
    double px = current * maxSpeedPx * dt + remainder;
    double whole = px >= 0 ? Math.floor(px) : Math.ceil(px);
    remainder = px - whole;
    return whole;
  }
}
