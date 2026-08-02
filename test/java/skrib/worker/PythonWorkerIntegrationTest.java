package skrib.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import skrib.gesture.ActionHandler;
import skrib.gesture.GestureAction;
import skrib.gesture.GestureDispatcher;
import skrib.gesture.GestureEvent;
import skrib.gesture.ScrollController;
import skrib.ipc.Protocol;
import skrib.settings.GestureProfile;

/**
 * End-to-end: Java WorkerManager + real Python worker in simulation mode (no webcam) + the
 * gesture dispatcher. Skipped automatically if no Python worker environment is available.
 */
@Timeout(120)
class PythonWorkerIntegrationTest {

  @Test
  void simulatedDemoDrivesActionsEndToEnd() throws Exception {
    var base = WorkerLaunch.resolve(null);
    assumeTrue(base.isPresent() && base.get().description().startsWith("development"), "no Python worker environment");
    List<String> cmd = new ArrayList<>(base.get().command());
    cmd.addAll(List.of("--simulate", "demo"));
    WorkerLaunch.Spec spec = new WorkerLaunch.Spec(cmd, base.get().workDir(), "python simulate demo");

    List<GestureAction> actions = new CopyOnWriteArrayList<>();
    List<String> phases = new CopyOnWriteArrayList<>();
    ScrollController scroll = new ScrollController(900, false, 3_000_000_000L);
    ActionHandler handler = (a, g) -> actions.add(a);
    GestureDispatcher dispatcher = new GestureDispatcher(handler, Runnable::run, scroll, GestureProfile.work(), System::nanoTime);
    List<WorkerManager.State> states = new CopyOnWriteArrayList<>();
    double[] maxScroll = {0, 0};

    WorkerManager m = new WorkerManager(() -> spec, new WorkerManager.Listener() {
      @Override public void onState(WorkerManager.State s, String d) { states.add(s); }
      @Override public void onMessage(Protocol.Message msg) {
        if (msg.type().equals("gesture")) {
          phases.add(msg.str("gesture", "") + ":" + msg.str("phase", ""));
          dispatcher.onEvent(new GestureEvent(msg.str("gesture", ""), GestureEvent.phaseOf(msg.str("phase", "")), msg.num("value", 0), 1));
          maxScroll[0] = Math.max(maxScroll[0], scroll.isActive() ? 1 : 0);
        }
      }
    }, new WorkerManager.Timing(Duration.ofSeconds(60), Duration.ofSeconds(1), Duration.ofSeconds(8), Duration.ofSeconds(3), Duration.ofMillis(500), 0));
    try {
      m.start();
      long end = System.currentTimeMillis() + 60_000;
      // the demo scenario ends on its own; worker then exits with code 0 -> FAILED (no restarts allowed)
      while (System.currentTimeMillis() < end && phases.stream().filter(p -> p.equals("scroll:end")).count() < 2) {
        Thread.sleep(50);
      }
    } finally {
      m.close();
    }
    assertTrue(states.contains(WorkerManager.State.RUNNING), "handshake completed");
    assertEquals(List.of(GestureAction.NEXT_NOTE, GestureAction.PREV_NOTE), actions, "swipes mapped through the Work profile");
    assertEquals(2, phases.stream().filter(p -> p.equals("scroll:start")).count());
    assertEquals(2, phases.stream().filter(p -> p.equals("scroll:end")).count());
    assertEquals(1.0, maxScroll[0], "scroll became active");
    assertFalse(scroll.isActive(), "scroll stopped after end events");
  }
}
