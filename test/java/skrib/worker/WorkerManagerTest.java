package skrib.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import skrib.ipc.Protocol;

@Timeout(60)
class WorkerManagerTest {
  private final List<WorkerManager.State> states = new CopyOnWriteArrayList<>();
  private final List<Protocol.Message> messages = new CopyOnWriteArrayList<>();
  private WorkerManager manager;

  private WorkerManager create(String mode, int maxRestarts, Duration handshake, Duration liveness) {
    String java = ProcessHandle.current().info().command().orElse("java");
    WorkerLaunch.Spec spec = new WorkerLaunch.Spec(
        List.of(java, "-cp", System.getProperty("java.class.path"), FakeWorker.class.getName(), mode), Path.of("."), "fake " + mode);
    WorkerManager.Timing timing = new WorkerManager.Timing(handshake, Duration.ofMillis(300), liveness,
        Duration.ofSeconds(2), Duration.ofMillis(100), maxRestarts);
    manager = new WorkerManager(() -> spec, new WorkerManager.Listener() {
      @Override public void onState(WorkerManager.State s, String d) { states.add(s); }
      @Override public void onMessage(Protocol.Message m) { messages.add(m); }
    }, timing);
    return manager;
  }

  private WorkerManager create(String mode, int maxRestarts) {
    return create(mode, maxRestarts, Duration.ofSeconds(20), Duration.ofSeconds(5));
  }

  @AfterEach
  void tearDown() {
    if (manager != null) manager.close();
  }

  private static void await(BooleanSupplier cond, long ms) throws InterruptedException {
    long end = System.currentTimeMillis() + ms;
    while (!cond.getAsBoolean()) {
      if (System.currentTimeMillis() > end) throw new AssertionError("condition not met within " + ms + " ms");
      Thread.sleep(20);
    }
  }

  private long count(String type) {
    return messages.stream().filter(m -> m.type().equals(type)).count();
  }

  @Test
  void handshakeEventsHeartbeatAndGracefulStop() throws Exception {
    create("normal", 0).start();
    await(() -> manager.state() == WorkerManager.State.RUNNING, 20_000);
    await(() -> count("gesture") == 1, 5_000);
    await(() -> count("pong") >= 1, 5_000); // heartbeat ping answered
    ProcessHandle ph = manager.processHandle();
    assertNotNull(ph);
    manager.stop();
    assertEquals(WorkerManager.State.STOPPED, manager.state());
    await(() -> !ph.isAlive(), 5_000);
    assertTrue(states.containsAll(List.of(WorkerManager.State.STARTING, WorkerManager.State.RUNNING, WorkerManager.State.STOPPING)));
  }

  @Test
  void crashIsRestartedThenGivesUpAfterMaxRestarts() throws Exception {
    create("crash", 2).start();
    await(() -> manager.state() == WorkerManager.State.FAILED, 40_000);
    assertEquals(2, manager.restarts());
    assertEquals(3, count("hello")); // initial + 2 restarts
    assertTrue(states.contains(WorkerManager.State.RESTARTING));
  }

  @Test
  void fatalExitCodeIsNotRetried() throws Exception {
    create("fatal", 3).start();
    await(() -> manager.state() == WorkerManager.State.FAILED, 20_000);
    assertEquals(0, manager.restarts());
    assertTrue(manager.lastError().contains("model missing"));
  }

  @Test
  void handshakeTimeoutKillsAndFails() throws Exception {
    create("silent", 0, Duration.ofMillis(1500), Duration.ofSeconds(5)).start();
    await(() -> manager.state() == WorkerManager.State.FAILED, 20_000);
    assertTrue(manager.lastError().contains("handshake"));
  }

  @Test
  void hungWorkerIsDetectedByLiveness() throws Exception {
    create("hang", 0, Duration.ofSeconds(20), Duration.ofMillis(1200)).start();
    await(() -> manager.state() == WorkerManager.State.RUNNING, 20_000);
    await(() -> manager.state() == WorkerManager.State.FAILED, 20_000);
    assertTrue(manager.lastError().contains("stopped responding"));
  }

  @Test
  void incompatibleProtocolFails() throws Exception {
    create("badproto", 3).start();
    await(() -> manager.state() == WorkerManager.State.FAILED, 20_000);
    assertTrue(manager.lastError().contains("incompatible"));
    assertEquals(0, manager.restarts());
  }

  @Test
  void malformedDuplicateAndOutOfOrderMessagesAreDropped() throws Exception {
    create("noisy", 0).start();
    await(() -> manager.state() == WorkerManager.State.RUNNING, 20_000);
    await(() -> manager.rejectedMessages() >= 2, 5_000);
    assertEquals(1, count("gesture"));
    assertEquals(1, count("hello"));
    assertTrue(manager.malformedLines() >= 2);
  }

  @Test
  void stopForceKillsWorkerIgnoringShutdownAndItsChildren() throws Exception {
    create("ignore-shutdown", 0).start();
    await(() -> manager.state() == WorkerManager.State.RUNNING, 20_000);
    ProcessHandle ph = manager.processHandle();
    long t0 = System.currentTimeMillis();
    manager.stop();
    assertFalse(ph.isAlive());
    assertTrue(System.currentTimeMillis() - t0 < 8_000);
  }

  @Test
  void descendantsAreKilledOnStop() throws Exception {
    create("spawn-child", 0).start();
    await(() -> manager.state() == WorkerManager.State.RUNNING, 20_000);
    ProcessHandle ph = manager.processHandle();
    await(() -> ph.descendants().findAny().isPresent(), 10_000);
    List<ProcessHandle> kids = ph.descendants().toList();
    manager.stop();
    for (ProcessHandle k : kids) await(() -> !k.isAlive(), 5_000);
  }

  @Test
  void missingWorkerFailsCleanly() throws Exception {
    manager = new WorkerManager(() -> null, new WorkerManager.Listener() {
      @Override public void onState(WorkerManager.State s, String d) { states.add(s); }
      @Override public void onMessage(Protocol.Message m) { }
    }, WorkerManager.Timing.defaults(3));
    manager.start();
    assertEquals(WorkerManager.State.FAILED, manager.state());
    assertFalse(manager.send("ping", null));
  }
}
