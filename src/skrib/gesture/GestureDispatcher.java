package skrib.gesture;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import skrib.settings.GestureProfile;

/**
 * Maps stabilised gesture events to actions using the active profile.
 *
 * <p>Called from the IPC reader thread. Discrete actions are posted to the UI executor with at
 * most one pending task per action (so a burst can never flood the FX queue) plus a minimum
 * interval guard. Continuous scroll and pan go to {@link ScrollController} / {@link PanController},
 * which the UI polls once per frame, so there are no per-event UI tasks for them.
 *
 * <p>Stopping: a scroll {@code update} with value 0 (sent by the worker the moment the pose is
 * released or the hand is lost) stops scrolling immediately; {@code end} follows later.
 * {@code pause_toggle} is the only gesture honoured while paused.
 */
public final class GestureDispatcher {
  public static final long MIN_ACTION_INTERVAL_NANOS = 150_000_000L;

  private final ActionHandler handler;
  private final Executor uiExecutor;
  private final ScrollController scroll;
  private final PanController pan = new PanController(3_000_000_000L);
  private final LatencyStats stats = new LatencyStats();
  private final LongSupplier clock;
  private volatile GestureProfile profile;
  private volatile boolean paused;
  private final Map<GestureAction, AtomicBoolean> pending = new EnumMap<>(GestureAction.class);
  private final Map<GestureAction, Long> lastRun = new EnumMap<>(GestureAction.class);
  private final AtomicLong scrollStartArrival = new AtomicLong();
  private final AtomicLong scrollStopArrival = new AtomicLong();
  private final AtomicLong panStartArrival = new AtomicLong();
  private volatile String lastGesture = "";
  private volatile long dispatched;
  private volatile long ignored;

  public GestureDispatcher(ActionHandler handler, Executor uiExecutor, ScrollController scroll, GestureProfile profile, LongSupplier clock) {
    this.handler = handler;
    this.uiExecutor = uiExecutor;
    this.scroll = scroll;
    this.profile = profile;
    this.clock = clock;
    for (GestureAction a : GestureAction.values()) pending.put(a, new AtomicBoolean());
  }

  public void setProfile(GestureProfile p) {
    profile = p;
    stopContinuous();
  }

  public void setPaused(boolean p) {
    paused = p;
    if (p) stopContinuous();
  }

  public boolean isPaused() { return paused; }
  public String lastGesture() { return lastGesture; }
  public long dispatchedCount() { return dispatched; }
  public long ignoredCount() { return ignored; }
  public PanController pan() { return pan; }
  public LatencyStats stats() { return stats; }

  /** Arrival time (nanoTime) of the event that started scrolling, consumed by the first moving frame. */
  public long takeScrollStartArrival() { return scrollStartArrival.getAndSet(0); }

  /** Arrival time of the event that stopped scrolling, consumed by the next frame. */
  public long takeScrollStopArrival() { return scrollStopArrival.getAndSet(0); }

  public long takePanStartArrival() { return panStartArrival.getAndSet(0); }

  /** Stop any continuous action (hand lost, worker stopped, window lost focus...). */
  public void stopContinuous() {
    scroll.stop();
    pan.stop();
  }

  public void onEvent(GestureEvent e) {
    long now = clock.getAsLong();
    scroll.keepAlive(now);
    pan.keepAlive(now);
    recordWorkerLatency(e);
    GestureProfile.Binding b = profile.binding(e.gesture());
    boolean bound = b != null && b.enabled && b.action != null && b.action != GestureAction.NONE;

    if (bound && b.action == GestureAction.PAUSE_TOGGLE) {
      if (e.phase() == GestureEvent.Phase.TRIGGER) runDiscrete(b.action, e, now, true);
      return;
    }
    if (paused) {
      ignored++;
      return;
    }
    if (!bound) {
      if (e.phase() == GestureEvent.Phase.END) stopContinuous();
      ignored++;
      return;
    }
    GestureAction action = b.action;
    if (action.kind() == GestureAction.Kind.CONTINUOUS) {
      if (action == GestureAction.PAN) onPan(e, now);
      else onScroll(action, e, now);
      return;
    }
    if (e.phase() != GestureEvent.Phase.TRIGGER) return;
    runDiscrete(action, e, now, false);
  }

  private void onScroll(GestureAction action, GestureEvent e, long now) {
    switch (e.phase()) {
      case START, UPDATE -> {
        if (handler.isBlocked()) {
          scroll.stop();
          return;
        }
        double v = action == GestureAction.SCROLL_INVERTED ? -e.value() : e.value();
        if (Math.abs(v) < ScrollController.DEAD_ZONE) {
          // the worker's "stop now" signal (release / hand lost): no deceleration ramp
          if (scroll.isActive()) {
            scroll.stop();
            scrollStopArrival.set(arrival(e, now));
          }
          return;
        }
        if (!scroll.isActive()) scrollStartArrival.set(arrival(e, now));
        scroll.setTarget(v, now);
        lastGesture = e.gesture();
      }
      case END, TRIGGER -> {
        if (scroll.isActive()) scrollStopArrival.set(arrival(e, now));
        scroll.stop();
      }
    }
  }

  private void onPan(GestureEvent e, long now) {
    switch (e.phase()) {
      case START, UPDATE -> {
        if (handler.isBlocked()) {
          pan.stop();
          return;
        }
        if (e.phase() == GestureEvent.Phase.START || !pan.isActive()) {
          pan.begin(e.dx(), e.dy(), now);
          panStartArrival.set(arrival(e, now));
        } else {
          pan.update(e.dx(), e.dy(), now);
        }
        lastGesture = e.gesture();
      }
      case END, TRIGGER -> pan.stop();
    }
  }

  private void runDiscrete(GestureAction action, GestureEvent e, long now, boolean pauseToggle) {
    synchronized (lastRun) {
      Long prev = lastRun.get(action);
      if (prev != null && now - prev < MIN_ACTION_INTERVAL_NANOS) {
        ignored++;
        return;
      }
      lastRun.put(action, now);
    }
    AtomicBoolean flag = pending.get(action);
    if (!flag.compareAndSet(false, true)) {
      ignored++;
      return; // identical action already queued
    }
    lastGesture = e.gesture();
    long arrived = arrival(e, now);
    uiExecutor.execute(() -> {
      flag.set(false);
      stats.recordNanos("app.queue_ms", arrived, System.nanoTime());
      if (pauseToggle) {
        // pausing is always safe; resuming must not happen behind a modal dialog or another app
        if (!paused || !handler.isBlocked()) {
          dispatched++;
          handler.togglePause(e.gesture());
        } else {
          ignored++;
        }
        return;
      }
      if (paused || handler.isBlocked()) {
        ignored++;
        return;
      }
      dispatched++;
      handler.perform(action, e.gesture());
      handler.performed(action, e);
    });
  }

  private static long arrival(GestureEvent e, long now) {
    return e.arrivalNanos() > 0 ? e.arrivalNanos() : now;
  }

  private void recordWorkerLatency(GestureEvent e) {
    if (e.phase() != GestureEvent.Phase.TRIGGER && e.phase() != GestureEvent.Phase.START) return;
    long d = e.workerDelayMs();
    if (d >= 0) stats.record("worker.frame_to_event_ms", d);
    GestureEvent.WorkerLatency l = e.lat();
    if (l == null) return;
    stats.record("worker.queue_ms", l.queueMs());
    stats.record("worker.detect_ms", l.detectMs());
    stats.record("worker.recog_ms", l.recogMs());
    stats.record("worker.policy_ms", l.policyMs());
    stats.record("worker.motion_ms", l.motionMs());
  }
}
