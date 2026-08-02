package skrib.gesture;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import skrib.settings.GestureProfile;

/**
 * Maps stabilised gesture events to actions using the active profile.
 *
 * <p>Called from the IPC reader thread. Discrete actions are posted to the UI executor with at
 * most one pending task per action (so a burst can never flood the FX queue) plus a minimum
 * interval guard. Continuous scroll goes to the {@link ScrollController}, which the UI polls once
 * per frame - no per-event UI tasks at all.
 */
public final class GestureDispatcher {
  public static final long MIN_ACTION_INTERVAL_NANOS = 150_000_000L;

  private final ActionHandler handler;
  private final Executor uiExecutor;
  private final ScrollController scroll;
  private final LongSupplier clock;
  private volatile GestureProfile profile;
  private volatile boolean paused;
  private final Map<GestureAction, AtomicBoolean> pending = new EnumMap<>(GestureAction.class);
  private final Map<GestureAction, Long> lastRun = new EnumMap<>(GestureAction.class);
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
    scroll.stop();
  }

  public void setPaused(boolean p) {
    paused = p;
    if (p) scroll.stop();
  }

  public boolean isPaused() { return paused; }
  public String lastGesture() { return lastGesture; }
  public long dispatchedCount() { return dispatched; }
  public long ignoredCount() { return ignored; }

  /** Stop any continuous action (hand lost, worker stopped, window lost focus...). */
  public void stopContinuous() {
    scroll.stop();
  }

  public void onEvent(GestureEvent e) {
    long now = clock.getAsLong();
    scroll.keepAlive(now);
    if (paused) {
      ignored++;
      return;
    }
    GestureProfile.Binding b = profile.binding(e.gesture());
    if (b == null || !b.enabled || b.action == null || b.action == GestureAction.NONE) {
      if (e.phase() == GestureEvent.Phase.END) scroll.stop();
      ignored++;
      return;
    }
    GestureAction action = b.action;
    if (action.kind() == GestureAction.Kind.CONTINUOUS) {
      switch (e.phase()) {
        case START, UPDATE -> {
          if (handler.isBlocked()) {
            scroll.stop();
            return;
          }
          double v = action == GestureAction.SCROLL_INVERTED ? -e.value() : e.value();
          scroll.setTarget(v, now);
          lastGesture = e.gesture();
        }
        case END, TRIGGER -> scroll.stop();
      }
      return;
    }
    if (e.phase() != GestureEvent.Phase.TRIGGER) return;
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
    uiExecutor.execute(() -> {
      flag.set(false);
      if (paused || handler.isBlocked()) {
        ignored++;
        return;
      }
      dispatched++;
      handler.perform(action, e.gesture());
    });
  }
}
