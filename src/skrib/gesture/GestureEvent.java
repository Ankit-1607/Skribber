package skrib.gesture;

/**
 * A stabilised gesture event from any input provider (camera worker, simulation, ...).
 *
 * @param dx           pinch_pan only: cumulative offset since the pan started (hand units, + = user's right)
 * @param dy           pinch_pan only: cumulative offset since the pan started (hand units, + = down)
 * @param tWorker      worker clock (ms) when the event was written; 0 if unknown
 * @param tFrame       worker clock (ms) of the camera frame that produced it; 0 if unknown
 * @param arrivalNanos app {@link System#nanoTime()} when the line was read; 0 if unknown
 * @param lat          worker-side latency breakdown, or null
 */
public record GestureEvent(String gesture, Phase phase, double value, double confidence, double dx, double dy,
                           long tWorker, long tFrame, long arrivalNanos, WorkerLatency lat) {
  public enum Phase { TRIGGER, START, UPDATE, END }

  /** Worker-side timings in ms; any field may be NaN when the worker did not report it. */
  public record WorkerLatency(double queueMs, double detectMs, double recogMs, double policyMs, double motionMs, double totalMs) {}

  public GestureEvent(String gesture, Phase phase, double value, double confidence) {
    this(gesture, phase, value, confidence, 0, 0, 0, 0, 0, null);
  }

  /** Worker-side delay (envelope t - t_frame) in ms, or -1 if unknown. */
  public long workerDelayMs() {
    return tWorker > 0 && tFrame > 0 && tWorker >= tFrame ? tWorker - tFrame : -1;
  }

  public static Phase phaseOf(String s) {
    return switch (s) {
      case "trigger" -> Phase.TRIGGER;
      case "start" -> Phase.START;
      case "update" -> Phase.UPDATE;
      case "end" -> Phase.END;
      default -> throw new IllegalArgumentException("unknown phase " + s);
    };
  }
}
