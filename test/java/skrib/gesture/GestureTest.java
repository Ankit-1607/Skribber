package skrib.gesture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import skrib.settings.GestureProfile;
import skrib.settings.Settings;
import skrib.settings.SettingsValidator;
import skrib.worker.WorkerConfigFactory;

class GestureTest {
  private static final long MS = 1_000_000L;

  // ------------------------------------------------------------------ scroll controller
  @Test
  void scrollSpeedIsBoundedAndDirectionCorrect() {
    ScrollController sc = new ScrollController(1000, true, 3000 * MS);
    sc.setTarget(5.0, 0); // clamped to 1
    double total = 0;
    for (int i = 1; i <= 60; i++) total += sc.step(i * 16 * MS);
    // 60 frames * 16 ms = 0.96 s at 1000 px/s
    assertEquals(960, total, 2.0);
    sc.setTarget(-0.5, 961 * MS);
    double down = 0;
    for (int i = 61; i <= 121; i++) down += sc.step(i * 16 * MS);
    assertTrue(down < 0);
  }

  @Test
  void scrollStopsImmediately() {
    ScrollController sc = new ScrollController(1000, true, 3000 * MS);
    sc.setTarget(1.0, 0);
    sc.step(16 * MS);
    sc.stop();
    assertEquals(0.0, sc.step(32 * MS));
    assertFalse(sc.isActive());
  }

  @Test
  void watchdogStopsWhenWorkerGoesSilent() {
    ScrollController sc = new ScrollController(1000, true, 500 * MS);
    sc.setTarget(1.0, 0);
    assertTrue(sc.step(100 * MS) > 0);
    sc.keepAlive(400 * MS);
    assertTrue(sc.step(800 * MS) > 0);
    assertEquals(0.0, sc.step(1000 * MS)); // 600 ms since last sign of life
    assertFalse(sc.isActive());
  }

  @Test
  void accelerationIsLimitedWithoutReducedMotion() {
    ScrollController sc = new ScrollController(1000, false, 3000 * MS);
    sc.setTarget(1.0, 0);
    sc.step(16 * MS);
    assertTrue(sc.currentValue() < 0.1, "ramps up instead of jumping");
    for (int i = 2; i < 40; i++) sc.step(i * 16 * MS);
    assertEquals(1.0, sc.currentValue(), 1e-9);
  }

  @Test
  void deadZoneAndLongFrameClamp() {
    ScrollController sc = new ScrollController(1000, true, 10_000 * MS);
    sc.setTarget(0.01, 0);
    assertEquals(0.0, sc.step(16 * MS));
    sc.setTarget(1.0, 16 * MS);
    assertTrue(sc.step(5000 * MS) <= 100, "a stalled frame cannot produce a huge jump");
  }

  // ------------------------------------------------------------------ dispatcher
  private static final class Recorder implements ActionHandler {
    final List<GestureAction> actions = new ArrayList<>();
    boolean blocked;
    @Override public void perform(GestureAction a, String g) { actions.add(a); }
    @Override public boolean isBlocked() { return blocked; }
  }

  private static GestureEvent trig(String g) { return new GestureEvent(g, GestureEvent.Phase.TRIGGER, 0, 0.9); }

  @Test
  void mapsDiscreteGesturesThroughProfile() {
    Recorder r = new Recorder();
    long[] now = {0};
    GestureDispatcher d = new GestureDispatcher(r, Runnable::run, new ScrollController(900, true, 3000 * MS), GestureProfile.work(), () -> now[0]);
    d.onEvent(trig(Gestures.SWIPE_LEFT));
    now[0] += 500 * MS;
    d.onEvent(trig(Gestures.SWIPE_RIGHT));
    now[0] += 500 * MS;
    d.onEvent(trig("unknown_gesture"));
    assertEquals(List.of(GestureAction.NEXT_NOTE, GestureAction.PREV_NOTE), r.actions);
  }

  @Test
  void rateLimitAndPendingCollapsePreventFloods() {
    Recorder r = new Recorder();
    List<Runnable> queue = new ArrayList<>();
    long[] now = {0};
    GestureDispatcher d = new GestureDispatcher(r, queue::add, new ScrollController(900, true, 3000 * MS), GestureProfile.work(), () -> now[0]);
    for (int i = 0; i < 50; i++) {
      d.onEvent(trig(Gestures.SWIPE_LEFT));
      now[0] += 200 * MS; // above the min interval, but UI has not run yet
    }
    assertEquals(1, queue.size(), "only one pending UI task per action");
    queue.forEach(Runnable::run);
    assertEquals(1, r.actions.size());
    d.onEvent(trig(Gestures.SWIPE_LEFT));
    d.onEvent(trig(Gestures.SWIPE_LEFT)); // within 150 ms
    assertEquals(2, queue.size());
  }

  @Test
  void disabledPausedAndBlockedAreIgnored() {
    Recorder r = new Recorder();
    long[] now = {0};
    GestureProfile p = GestureProfile.work();
    p.bindings.get(Gestures.SWIPE_LEFT).enabled = false;
    GestureDispatcher d = new GestureDispatcher(r, Runnable::run, new ScrollController(900, true, 3000 * MS), p, () -> now[0]);
    d.onEvent(trig(Gestures.SWIPE_LEFT));
    d.setPaused(true);
    now[0] += 1000 * MS;
    d.onEvent(trig(Gestures.SWIPE_RIGHT));
    d.setPaused(false);
    r.blocked = true;
    now[0] += 1000 * MS;
    d.onEvent(trig(Gestures.SWIPE_RIGHT));
    assertEquals(List.of(), r.actions);
    assertEquals(3, d.ignoredCount());
  }

  @Test
  void continuousScrollStartUpdateEndAndInversion() {
    Recorder r = new Recorder();
    ScrollController sc = new ScrollController(900, true, 3000 * MS);
    GestureProfile p = GestureProfile.work();
    GestureDispatcher d = new GestureDispatcher(r, Runnable::run, sc, p, () -> 0L);
    d.onEvent(new GestureEvent(Gestures.SCROLL, GestureEvent.Phase.START, 0.6, 0.9));
    assertTrue(sc.isActive());
    assertTrue(sc.step(16 * MS) > 0);
    d.onEvent(new GestureEvent(Gestures.SCROLL, GestureEvent.Phase.END, 0, 1));
    assertFalse(sc.isActive());
    p.bindings.get(Gestures.SCROLL).action = GestureAction.SCROLL_INVERTED;
    d.onEvent(new GestureEvent(Gestures.SCROLL, GestureEvent.Phase.START, 0.6, 0.9));
    assertTrue(sc.step(32 * MS) < 0);
    d.setPaused(true);
    assertFalse(sc.isActive(), "pausing stops scrolling immediately");
    assertEquals(List.of(), r.actions, "scroll never goes through the discrete path");
  }

  // ------------------------------------------------------------------ worker config mapping
  @Test
  @SuppressWarnings("unchecked")
  void workerConfigReflectsProfile() {
    Settings s = new Settings();
    s.activeProfile = "Presentation";
    Map<String, Object> cfg = WorkerConfigFactory.startup(s);
    Map<String, Object> policy = (Map<String, Object>) cfg.get("policy");
    Map<String, Map<String, Object>> rules = (Map<String, Map<String, Object>>) policy.get("rules");
    assertEquals(false, rules.get(Gestures.SCROLL).get("enabled"));
    assertEquals(1, rules.get(Gestures.SCROLL).get("min_frames"));
    assertEquals(0, rules.get(Gestures.SCROLL).get("min_ms"));
    assertEquals(1200, rules.get(Gestures.SWIPE_LEFT).get("cooldown_ms"));
    assertEquals(Map.of("kind", "kinematic"), cfg.get("recognizer"));
    assertEquals(Map.of("finger_motion", true), cfg.get("kinematic"));
  }

  @Test
  @SuppressWarnings("unchecked")
  void liveProfileChangeKeepsTheFingerMotionScrollRule() {
    // regression: a settings change used to send the policy without the finger_motion scroll rule
    Settings s = new Settings();
    var rules = (Map<String, Map<String, Object>>) ((Map<String, Object>) WorkerConfigFactory.live(s.activeProfile(),
        WorkerConfigFactory.fingerMotion(s, true)).get("policy")).get("rules");
    assertEquals(1, rules.get(Gestures.SCROLL).get("min_frames"));
    assertEquals(0, rules.get(Gestures.SCROLL).get("min_ms"));
    var simulated = (Map<String, Map<String, Object>>) ((Map<String, Object>) WorkerConfigFactory.live(s.activeProfile(),
        WorkerConfigFactory.fingerMotion(s, false)).get("policy")).get("rules");
    assertFalse(simulated.get(Gestures.SCROLL).containsKey("min_ms"));
  }

  @Test
  @SuppressWarnings("unchecked")
  void simulationKeepsLegacyScrollPolicy() {
    var config = WorkerConfigFactory.startup(new Settings(), false);
    var policy = (Map<String, Object>) config.get("policy");
    var rules = (Map<String, Map<String, Object>>) policy.get("rules");
    assertFalse(rules.get(Gestures.SCROLL).containsKey("min_ms"));
    assertEquals(Map.of("finger_motion", false), config.get("kinematic"));
  }

  @Test
  void poseControlsAreAcceptedAndLaunchedWithoutAModel() {
    Settings s = new Settings();
    s.recognizer = "pose_controls";
    assertTrue(SettingsValidator.validate(s).isEmpty());
    SettingsValidator.sanitize(s);
    var config = WorkerConfigFactory.startup(s);
    assertEquals(Map.of("kind", "pose_controls"), config.get("recognizer"));
    assertFalse(config.containsKey("kinematic"));
    assertFalse(WorkerConfigFactory.fingerMotion(s, true));
  }
}
