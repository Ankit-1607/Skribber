package skrib.worker;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import skrib.app.Log;
import skrib.ipc.Protocol;

/**
 * Owns the gesture worker process: start, handshake, health monitoring, bounded restarts and
 * graceful shutdown.
 *
 * <p>Threads (all daemon, none of them the JavaFX thread):
 * <ul>
 *   <li>{@code skrib-worker-out}: reads stdout, validates protocol lines, drops duplicates /
 *       out-of-order messages, forwards to the listener;</li>
 *   <li>{@code skrib-worker-err}: drains stderr into the app log (never parsed);</li>
 *   <li>{@code skrib-worker-monitor}: handshake timeout, heartbeat pings, liveness check,
 *       restart back-off.</li>
 * </ul>
 * Listener callbacks arrive on these threads; UI code must marshal to the FX thread itself.
 * A generation counter makes callbacks from an old (restarted) process harmless.
 */
public final class WorkerManager {
  private static final Logger LOG = Log.get(WorkerManager.class);

  public enum State { STOPPED, STARTING, RUNNING, RESTARTING, STOPPING, FAILED }

  public interface Listener {
    void onState(State state, String detail);
    void onMessage(Protocol.Message message);
  }

  /** Timeouts and limits; defaults suit a cold MediaPipe start on a slow laptop. */
  public record Timing(Duration handshake, Duration heartbeat, Duration liveness, Duration gracefulStop,
                       Duration restartBase, int maxRestarts) {
    public static Timing defaults(int maxRestarts) {
      return new Timing(Duration.ofSeconds(45), Duration.ofSeconds(2), Duration.ofSeconds(8),
          Duration.ofSeconds(3), Duration.ofSeconds(1), maxRestarts);
    }
  }

  private final Supplier<WorkerLaunch.Spec> specSupplier;
  private final Listener listener;
  private final Timing timing;
  private final ScheduledExecutorService monitor;
  private final Protocol.SequenceGuard guard = new Protocol.SequenceGuard();

  private final Object lock = new Object();
  private Process process;
  private BufferedWriter stdin;
  private State state = State.STOPPED;
  private long generation;
  private int restarts;
  private ScheduledFuture<?> handshakeTask;
  private ScheduledFuture<?> heartbeatTask;
  private final AtomicLong lastMessageNanos = new AtomicLong();
  private final AtomicLong malformed = new AtomicLong();
  private final AtomicLong received = new AtomicLong();
  private volatile long startedAtMillis;
  private volatile String lastError = "";

  public WorkerManager(Supplier<WorkerLaunch.Spec> specSupplier, Listener listener, Timing timing) {
    this.specSupplier = Objects.requireNonNull(specSupplier);
    this.listener = Objects.requireNonNull(listener);
    this.timing = timing;
    this.monitor = Executors.newSingleThreadScheduledExecutor(r -> {
      Thread t = new Thread(r, "skrib-worker-monitor");
      t.setDaemon(true);
      return t;
    });
  }

  // ------------------------------------------------------------------ public API
  public State state() { synchronized (lock) { return state; } }
  public int restarts() { synchronized (lock) { return restarts; } }
  public long malformedLines() { return malformed.get(); }
  public long rejectedMessages() { return guard.rejected(); }
  public long receivedMessages() { return received.get(); }
  public String lastError() { return lastError; }
  public long uptimeMillis() { return startedAtMillis == 0 ? 0 : System.currentTimeMillis() - startedAtMillis; }

  public ProcessHandle processHandle() {
    synchronized (lock) { return process != null && process.isAlive() ? process.toHandle() : null; }
  }

  /** Start the worker (no-op if already starting/running). */
  public void start() {
    synchronized (lock) {
      if (state == State.STARTING || state == State.RUNNING || state == State.RESTARTING) return;
      restarts = 0;
      launchLocked();
    }
  }

  /** Send a command; silently ignored unless the worker is running. Thread-safe. */
  public boolean send(String type, Map<String, ?> fields) {
    synchronized (lock) {
      if (stdin == null || (state != State.RUNNING && state != State.STARTING)) return false;
      try {
        stdin.write(Protocol.command(type, fields));
        stdin.write('\n');
        stdin.flush();
        return true;
      } catch (IOException e) {
        LOG.fine("send failed: " + e.getMessage());
        return false;
      }
    }
  }

  /** Graceful stop: shutdown command, wait, then terminate the process tree. Blocking. */
  public void stop() {
    Process p;
    synchronized (lock) {
      if (state == State.STOPPED || state == State.FAILED) {
        setStateLocked(State.STOPPED, "stopped");
        return;
      }
      setStateLocked(State.STOPPING, "stopping");
      generation++; // ignore any further events from this process
      cancelTasksLocked();
      p = process;
      if (stdin != null) {
        try {
          stdin.write(Protocol.command("shutdown", null));
          stdin.write('\n');
          stdin.flush();
          stdin.close();
        } catch (IOException ignored) {
          // already gone
        }
      }
      stdin = null;
      process = null;
    }
    terminate(p, timing.gracefulStop());
    synchronized (lock) {
      setStateLocked(State.STOPPED, "stopped");
    }
  }

  /** Stop and release the monitor thread (application exit). */
  public void close() {
    stop();
    monitor.shutdownNow();
  }

  // ------------------------------------------------------------------ lifecycle internals
  private void launchLocked() {
    long gen = ++generation;
    guard.reset();
    WorkerLaunch.Spec spec;
    try {
      spec = specSupplier.get();
    } catch (RuntimeException e) {
      spec = null;
      lastError = e.getMessage();
    }
    if (spec == null) {
      lastError = lastError == null || lastError.isEmpty() ? "gesture worker not found" : lastError;
      setStateLocked(State.FAILED, "Gesture engine not installed: " + lastError);
      return;
    }
    setStateLocked(restarts == 0 ? State.STARTING : State.RESTARTING, "starting " + spec.description());
    ProcessBuilder pb = new ProcessBuilder(spec.command());
    if (spec.workDir() != null) pb.directory(spec.workDir().toFile());
    pb.environment().put("PYTHONUNBUFFERED", "1");
    pb.environment().put("PYTHONIOENCODING", "utf-8");
    pb.redirectErrorStream(false); // stdout is protocol-only; stderr is diagnostics
    Process p;
    try {
      p = pb.start();
    } catch (IOException e) {
      lastError = e.getMessage();
      LOG.warning("worker failed to start: " + e.getMessage());
      scheduleRestartLocked(gen, "could not start worker: " + e.getMessage(), false);
      return;
    }
    process = p;
    stdin = new BufferedWriter(new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8));
    startedAtMillis = System.currentTimeMillis();
    lastMessageNanos.set(System.nanoTime());
    LOG.info("worker started pid=" + p.pid() + " (" + spec.description() + ")");
    startThread("skrib-worker-out", () -> readStdout(p, gen));
    startThread("skrib-worker-err", () -> drainStderr(p));
    p.onExit().thenAccept(ph -> onExit(gen, ph.exitValue()));
    handshakeTask = monitor.schedule(() -> onHandshakeTimeout(gen), timing.handshake().toMillis(), TimeUnit.MILLISECONDS);
  }

  private void readStdout(Process p, long gen) {
    try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
      String line;
      while ((line = r.readLine()) != null) {
        if (line.isBlank()) continue;
        Protocol.Message m;
        try {
          m = Protocol.parse(line);
        } catch (Protocol.ProtocolException e) {
          long n = malformed.incrementAndGet();
          if (n <= 5 || n % 100 == 0) LOG.warning("malformed worker line ignored (" + e.getMessage() + "), total=" + n);
          continue;
        }
        if (!isCurrent(gen)) return;
        if (!guard.accept(m.seq())) continue;
        lastMessageNanos.set(System.nanoTime());
        received.incrementAndGet();
        if ("hello".equals(m.type())) onHello(gen, m);
        if ("error".equals(m.type())) {
          lastError = m.str("message", "");
          LOG.warning("worker error " + m.str("code", "?") + ": " + lastError);
        }
        try {
          listener.onMessage(m);
        } catch (RuntimeException e) {
          LOG.log(Level.WARNING, "listener failed for " + m.type(), e);
        }
      }
    } catch (IOException e) {
      LOG.fine("worker stdout closed: " + e.getMessage());
    }
  }

  private void drainStderr(Process p) {
    try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
      String line;
      while ((line = r.readLine()) != null) {
        if (line.length() > 500) line = line.substring(0, 500) + "…";
        LOG.info("[worker] " + line);
      }
    } catch (IOException ignored) {
      // process ended
    }
  }

  private void onHello(long gen, Protocol.Message hello) {
    synchronized (lock) {
      if (gen != generation) return;
      if (hello.num("protocol_version", -1) != Protocol.VERSION) {
        lastError = "incompatible worker protocol " + hello.str("protocol_version", "?");
        setStateLocked(State.FAILED, lastError);
        generation++;
        Process p = process;
        process = null;
        stdin = null;
        cancelTasksLocked();
        monitor.execute(() -> terminate(p, Duration.ZERO));
        return;
      }
      if (handshakeTask != null) handshakeTask.cancel(false);
      setStateLocked(State.RUNNING, "worker " + hello.str("worker_version", "?") + " ready");
      long period = timing.heartbeat().toMillis();
      heartbeatTask = monitor.scheduleAtFixedRate(() -> heartbeat(gen), period, period, TimeUnit.MILLISECONDS);
    }
  }

  private void heartbeat(long gen) {
    if (!isCurrent(gen)) return;
    long silentMs = (System.nanoTime() - lastMessageNanos.get()) / 1_000_000;
    if (silentMs > timing.liveness().toMillis()) {
      LOG.warning("worker unresponsive for " + silentMs + " ms; restarting");
      Process p;
      synchronized (lock) {
        if (gen != generation) return;
        p = process;
      }
      lastError = "worker stopped responding";
      terminate(p, Duration.ZERO); // onExit will schedule the restart
      return;
    }
    send("ping", Map.of("id", System.currentTimeMillis()));
  }

  private void onHandshakeTimeout(long gen) {
    Process p;
    synchronized (lock) {
      if (gen != generation || state == State.RUNNING) return;
      p = process;
    }
    lastError = "no handshake within " + timing.handshake().toSeconds() + " s";
    LOG.warning("worker handshake timed out");
    terminate(p, Duration.ZERO);
  }

  private void onExit(long gen, int code) {
    synchronized (lock) {
      if (gen != generation) return; // stale process or deliberate stop
      cancelTasksLocked();
      process = null;
      stdin = null;
      LOG.info("worker exited with code " + code);
      // exit codes 2 (bad config) and 3 (model error) will not fix themselves by retrying
      boolean fatal = code == 2 || code == 3;
      String reason = fatal ? lastError : "worker exited (code " + code + ")" + (lastError.isEmpty() ? "" : ": " + lastError);
      scheduleRestartLocked(gen, reason, fatal);
    }
  }

  private void scheduleRestartLocked(long gen, String reason, boolean fatal) {
    if (fatal || restarts >= timing.maxRestarts()) {
      setStateLocked(State.FAILED, reason);
      return;
    }
    restarts++;
    long delay = timing.restartBase().toMillis() * (1L << Math.min(restarts - 1, 5));
    setStateLocked(State.RESTARTING, reason + " - retry " + restarts + "/" + timing.maxRestarts() + " in " + delay + " ms");
    monitor.schedule(() -> {
      synchronized (lock) {
        if (gen == generation && state == State.RESTARTING) launchLocked();
      }
    }, delay, TimeUnit.MILLISECONDS);
  }

  private boolean isCurrent(long gen) {
    synchronized (lock) { return gen == generation; }
  }

  private void cancelTasksLocked() {
    if (handshakeTask != null) handshakeTask.cancel(false);
    if (heartbeatTask != null) heartbeatTask.cancel(false);
    handshakeTask = heartbeatTask = null;
  }

  private void setStateLocked(State s, String detail) {
    state = s;
    LOG.info("worker state " + s + ": " + detail);
    try {
      listener.onState(s, detail);
    } catch (RuntimeException e) {
      LOG.log(Level.WARNING, "state listener failed", e);
    }
  }

  /** Wait for a graceful exit, then kill the process and any descendants (no orphans). */
  static void terminate(Process p, Duration grace) {
    if (p == null) return;
    List<ProcessHandle> descendants = new ArrayList<>();
    try {
      p.descendants().forEach(descendants::add);
    } catch (RuntimeException ignored) {
      // process already gone
    }
    try {
      if (!grace.isZero() && p.waitFor(grace.toMillis(), TimeUnit.MILLISECONDS)) {
        descendants.forEach(ProcessHandle::destroyForcibly);
        return;
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    p.destroy();
    try {
      if (!p.waitFor(1, TimeUnit.SECONDS)) p.destroyForcibly().waitFor(2, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      p.destroyForcibly();
    }
    descendants.forEach(ProcessHandle::destroyForcibly);
  }

  private static void startThread(String name, Runnable r) {
    Thread t = new Thread(r, name);
    t.setDaemon(true);
    t.start();
  }
}
