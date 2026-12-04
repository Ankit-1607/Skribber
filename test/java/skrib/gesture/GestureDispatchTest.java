package skrib.gesture;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import skrib.ipc.Protocol;
import skrib.settings.GestureProfile;
import skrib.settings.Settings;
import skrib.settings.SettingsValidator;

/** New worker gesture vocabulary: value-0 stop, pinch_pan deltas, select, pause_toggle, latency fields. */
class GestureDispatchTest {
  private static final long MS = 1_000_000L;

  private static final class Recorder implements ActionHandler {
    final List<GestureAction> actions = new ArrayList<>();
    final List<String> toggles = new ArrayList<>();
    final List<GestureEvent> performed = new ArrayList<>();
    boolean blocked;
    @Override public void perform(GestureAction a, String g) { actions.add(a); }
    @Override public boolean isBlocked() { return blocked; }
    @Override public void togglePause(String g) { toggles.add(g); }
    @Override public void performed(GestureAction a, GestureEvent e) { performed.add(e); }
  }

  private static GestureEvent ev(String g, GestureEvent.Phase ph, double v) {
    return new GestureEvent(g, ph, v, 0.9);
  }

  private static GestureEvent pan(GestureEvent.Phase ph, double dx, double dy) {
    return new GestureEvent(Gestures.PINCH_PAN, ph, 0, 0.9, dx, dy, 0, 0, 0, null);
  }

  @Test
  void scrollStopsOnValueZeroUpdateWithoutRampAndResumesWithinGrace() {
    Recorder r = new Recorder();
    ScrollController sc = new ScrollController(900, false, 3000 * MS); // acceleration-limited mode
    GestureDispatcher d = new GestureDispatcher(r, Runnable::run, sc, GestureProfile.work(), () -> 0L);
    d.onEvent(ev(Gestures.SCROLL, GestureEvent.Phase.START, 0.8));
    for (long t = 16; t <= 400; t += 16) sc.step(t * MS);
    assertTrue(sc.currentValue() > 0.7);
    d.onEvent(ev(Gestures.SCROLL, GestureEvent.Phase.UPDATE, 0.0));
    assertFalse(sc.isActive(), "value 0 stops at once");
    assertEquals(0.0, sc.step(416 * MS), "no deceleration tail");
    // the pose comes back within the grace period: continues without a new start
    d.onEvent(ev(Gestures.SCROLL, GestureEvent.Phase.UPDATE, -0.5));
    assertTrue(sc.isActive());
    d.onEvent(ev(Gestures.SCROLL, GestureEvent.Phase.END, 0.0));
    assertFalse(sc.isActive());
  }

  @Test
  void fingerHoldKeepsScrollingWithoutUpdatesWhileTelemetryArrivesAndStopsOnRelease() {
    // finger_motion hold: the worker sends one start and then nothing while the value stays the same;
    // only telemetry (every ~1 s) proves it is alive. Scrolling must continue for the whole hold.
    Recorder r = new Recorder();
    ScrollController sc = new ScrollController(900, false, 3000 * MS);
    GestureDispatcher d = new GestureDispatcher(r, Runnable::run, sc, GestureProfile.work(), () -> 0L);
    d.onEvent(ev(Gestures.SCROLL, GestureEvent.Phase.START, -0.6)); // flick up -> scroll down
    double moved = 0;
    for (long t = 16; t <= 5000; t += 16) {
      if (t % 1000 < 16) sc.keepAlive(t * MS); // telemetry
      moved += sc.step(t * MS);
    }
    assertTrue(sc.isActive(), "still scrolling after a 5 s hold");
    assertTrue(moved < -2000, "kept moving down the whole time: " + moved);
    d.onEvent(ev(Gestures.SCROLL, GestureEvent.Phase.UPDATE, 0.0)); // fingers came back
    assertFalse(sc.isActive());
    assertEquals(0.0, sc.step(5016 * MS));
  }

  @Test
  void holdStopsWhenWorkerFallsSilent() {
    ScrollController sc = new ScrollController(900, true, 3000 * MS);
    sc.setTarget(0.6, 0);
    sc.step(16 * MS);
    assertTrue(sc.isActive());
    assertEquals(0.0, sc.step(3100 * MS), "no messages for > 3 s: stop even without an end event");
    assertFalse(sc.isActive());
  }

  @Test
  void stopArrivalIsRecordedForLatencyProbe() {
    Recorder r = new Recorder();
    ScrollController sc = new ScrollController(900, true, 3000 * MS);
    long[] now = {5 * MS};
    GestureDispatcher d = new GestureDispatcher(r, Runnable::run, sc, GestureProfile.work(), () -> now[0]);
    d.onEvent(ev(Gestures.SCROLL, GestureEvent.Phase.START, 0.5));
    assertEquals(5 * MS, d.takeScrollStartArrival());
    assertEquals(0, d.takeScrollStartArrival(), "consumed once");
    now[0] = 9 * MS;
    d.onEvent(new GestureEvent(Gestures.SCROLL, GestureEvent.Phase.UPDATE, 0, 0.9, 0, 0, 0, 0, 7 * MS, null));
    assertEquals(7 * MS, d.takeScrollStopArrival(), "arrival time of the line, not dispatch time");
  }

  @Test
  void pinchPanDeliversDeltasNeverJumpsAndStops() {
    Recorder r = new Recorder();
    long[] now = {0};
    GestureDispatcher d = new GestureDispatcher(r, Runnable::run, new ScrollController(900, true, 3000 * MS), GestureProfile.work(), () -> now[0]);
    PanController p = d.pan();
    d.onEvent(pan(GestureEvent.Phase.START, 0.10, 0.0));
    assertNull(p.drain(now[0]), "start carries the origin, not a delta");
    d.onEvent(pan(GestureEvent.Phase.UPDATE, 0.30, 0.10));
    d.onEvent(pan(GestureEvent.Phase.UPDATE, 0.35, 0.15));
    double[] delta = p.drain(now[0]);
    assertArrayEquals(new double[] {0.25, 0.15}, delta, 1e-9);
    assertNull(p.drain(now[0]));
    d.onEvent(pan(GestureEvent.Phase.END, 0, 0));
    assertFalse(p.isActive());
    // a missed start (e.g. after a context change) never applies the whole offset
    d.onEvent(pan(GestureEvent.Phase.UPDATE, 2.0, 2.0));
    assertNull(p.drain(now[0]));
    d.onEvent(pan(GestureEvent.Phase.UPDATE, 2.1, 2.0));
    assertArrayEquals(new double[] {0.1, 0.0}, p.drain(now[0]), 1e-9);
    // blocked (modal dialog / unfocused) stops it; watchdog stops a silent worker
    r.blocked = true;
    d.onEvent(pan(GestureEvent.Phase.UPDATE, 2.5, 2.0));
    assertFalse(p.isActive());
    r.blocked = false;
    d.onEvent(pan(GestureEvent.Phase.START, 0, 0));
    d.onEvent(pan(GestureEvent.Phase.UPDATE, 0.2, 0));
    assertNull(p.drain(now[0] + 3500 * MS), "stale worker: pan stops");
    assertFalse(p.isActive());
    assertEquals(List.of(), r.actions, "pan never runs discrete actions");
  }

  @Test
  void pausedIgnoresPanAndSelect() {
    Recorder r = new Recorder();
    GestureDispatcher d = new GestureDispatcher(r, Runnable::run, new ScrollController(900, true, 3000 * MS), GestureProfile.work(), () -> 0L);
    d.setPaused(true);
    d.onEvent(pan(GestureEvent.Phase.START, 0, 0));
    d.onEvent(ev(Gestures.SELECT, GestureEvent.Phase.TRIGGER, 0));
    assertFalse(d.pan().isActive());
    assertEquals(List.of(), r.actions);
  }

  @Test
  void selectMapsToSelectIntent() {
    Recorder r = new Recorder();
    GestureDispatcher d = new GestureDispatcher(r, Runnable::run, new ScrollController(900, true, 3000 * MS), GestureProfile.work(), () -> 0L);
    d.onEvent(new GestureEvent(Gestures.SELECT, GestureEvent.Phase.TRIGGER, 0, 0.9, 0, 0, 0, 0, 42, null));
    assertEquals(List.of(GestureAction.SELECT), r.actions);
    assertEquals(42, r.performed.get(0).arrivalNanos(), "timing hook sees the event");
  }

  @Test
  void pauseToggleIsOptInWorksWhilePausedAndNeverResumesBehindADialog() {
    Recorder r = new Recorder();
    long[] now = {0};
    GestureProfile p = GestureProfile.work();
    GestureDispatcher d = new GestureDispatcher(r, Runnable::run, new ScrollController(900, true, 3000 * MS), p, () -> now[0]);
    d.onEvent(ev(Gestures.PAUSE_TOGGLE, GestureEvent.Phase.TRIGGER, 0));
    assertEquals(List.of(), r.toggles, "off by default");

    p.bindings.get(Gestures.PAUSE_TOGGLE).enabled = true;
    now[0] += 2000 * MS;
    d.onEvent(ev(Gestures.PAUSE_TOGGLE, GestureEvent.Phase.TRIGGER, 0));
    assertEquals(1, r.toggles.size(), "pauses");
    d.setPaused(true);
    now[0] += 2000 * MS;
    d.onEvent(ev(Gestures.PAUSE_TOGGLE, GestureEvent.Phase.TRIGGER, 0));
    assertEquals(2, r.toggles.size(), "resumes while paused");
    r.blocked = true;
    now[0] += 2000 * MS;
    d.onEvent(ev(Gestures.PAUSE_TOGGLE, GestureEvent.Phase.TRIGGER, 0));
    assertEquals(2, r.toggles.size(), "no resume behind a modal dialog / other app");
    d.setPaused(false);
    now[0] += 2000 * MS;
    d.onEvent(ev(Gestures.PAUSE_TOGGLE, GestureEvent.Phase.TRIGGER, 0));
    assertEquals(3, r.toggles.size(), "pausing is always allowed");
    assertEquals(List.of(), r.actions);
  }

  @Test
  void parsesNewFieldsAndToleratesMissingOnes() throws Exception {
    Protocol.Message full = Protocol.parse("{\"proto\":\"skrib-ipc\",\"v\":1,\"type\":\"gesture\",\"seq\":3,\"t\":1500,"
        + "\"gesture\":\"pinch_pan\",\"phase\":\"update\",\"value\":0,\"confidence\":0.93,\"dx\":0.25,\"dy\":-0.5,"
        + "\"t_frame\":1380,\"lat\":{\"queue_ms\":4.5,\"detect_ms\":70.1,\"recog_ms\":1.2,\"policy_ms\":33,\"total_ms\":120}}");
    GestureEvent e = GestureService.toEvent(full, 77);
    assertEquals(0.25, e.dx());
    assertEquals(-0.5, e.dy());
    assertEquals(120, e.workerDelayMs());
    assertEquals(77, e.arrivalNanos());
    assertEquals(70.1, e.lat().detectMs());
    assertTrue(Double.isNaN(e.lat().motionMs()), "absent lat fields are NaN, not 0");

    Protocol.Message old = Protocol.parse("{\"proto\":\"skrib-ipc\",\"v\":1,\"type\":\"gesture\",\"seq\":4,\"t\":10,"
        + "\"gesture\":\"swipe_left\",\"phase\":\"trigger\",\"value\":0,\"confidence\":0.9,\"lat\":\"bogus\",\"dx\":\"x\"}");
    GestureEvent o = GestureService.toEvent(old, 1);
    assertEquals(0, o.dx());
    assertNull(o.lat());
    assertEquals(-1, o.workerDelayMs());

    Protocol.Message huge = Protocol.parse("{\"proto\":\"skrib-ipc\",\"v\":1,\"type\":\"gesture\",\"seq\":5,\"t\":10,"
        + "\"gesture\":\"pinch_pan\",\"phase\":\"update\",\"value\":0,\"dx\":1e300,\"dy\":-1e300}");
    GestureEvent hg = GestureService.toEvent(huge, 1);
    assertEquals(100, hg.dx(), "offsets are clamped");
    assertEquals(-100, hg.dy());
  }

  @Test
  void workerLatencyIsRecordedForDecisionsOnly() {
    Recorder r = new Recorder();
    GestureDispatcher d = new GestureDispatcher(r, Runnable::run, new ScrollController(900, true, 3000 * MS), GestureProfile.work(), () -> 0L);
    var lat = new GestureEvent.WorkerLatency(1, 70, 2, 30, Double.NaN, Double.NaN);
    d.onEvent(new GestureEvent(Gestures.SWIPE_LEFT, GestureEvent.Phase.TRIGGER, 0, 0.9, 0, 0, 1100, 1000, 0, lat));
    d.onEvent(new GestureEvent(Gestures.SCROLL, GestureEvent.Phase.UPDATE, 0.5, 0.9, 0, 0, 2100, 1000, 0, lat));
    assertEquals(1, d.stats().summary("worker.frame_to_event_ms").count());
    assertEquals(100, d.stats().summary("worker.frame_to_event_ms").p50());
    assertEquals(70, d.stats().summary("worker.detect_ms").p50());
    assertNull(d.stats().summary("worker.motion_ms"), "NaN samples are skipped");
  }

  @Test
  void latencyPercentilesAreNearestRank() {
    LatencyStats s = new LatencyStats();
    for (int i = 1; i <= 100; i++) s.record("m", i);
    LatencyStats.Summary sum = s.summary("m");
    assertEquals(50, sum.p50());
    assertEquals(95, sum.p95());
    assertEquals(100, sum.max());
    for (int i = 0; i < 1000; i++) s.record("m", 1);
    assertEquals(LatencyStats.CAPACITY, s.summary("m").count(), "bounded memory");
    s.record("m", -5);
    s.record("m", Double.NaN);
    assertEquals(1, s.summary("m").max());
  }

  @Test
  void existingProfilesGainNewGesturesWithPauseToggleOff() {
    Settings s = new Settings();
    GestureProfile legacy = GestureProfile.study();
    legacy.bindings.remove(Gestures.PINCH_PAN);
    legacy.bindings.remove(Gestures.SELECT);
    legacy.bindings.remove(Gestures.PAUSE_TOGGLE);
    s.profiles = new ArrayList<>(List.of(legacy));
    s.activeProfile = legacy.name;
    SettingsValidator.sanitize(s);
    GestureProfile p = s.profile(legacy.name);
    assertTrue(p.bindings.get(Gestures.PINCH_PAN).enabled);
    assertEquals(GestureAction.SELECT, p.bindings.get(Gestures.SELECT).action);
    assertFalse(p.bindings.get(Gestures.PAUSE_TOGGLE).enabled, "pause_toggle stays opt-in after upgrade");
    assertFalse(p.bindings.get(Gestures.SWIPE_LEFT).enabled, "existing choices are kept");
    assertTrue(SettingsValidator.validateProfile(p).isEmpty(), SettingsValidator.validateProfile(p).toString());
  }
}
