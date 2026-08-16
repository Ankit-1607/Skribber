package skrib.gesture;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Logger;
import skrib.app.AppPaths;
import skrib.app.AtomicFiles;
import skrib.app.Log;
import skrib.ipc.Protocol;
import skrib.settings.GestureProfile;
import skrib.settings.Settings;
import skrib.worker.WorkerConfigFactory;
import skrib.worker.WorkerLaunch;
import skrib.worker.WorkerManager;

/**
 * Facade over the camera gesture pipeline: worker lifecycle, event dispatch, telemetry.
 * Thread-safe. UI observers receive callbacks on the UI executor.
 */
public final class GestureService implements AutoCloseable {
  private static final Logger LOG = Log.get(GestureService.class);

  /** Snapshot for the status bar / diagnostics panel. */
  public record Status(WorkerManager.State workerState, String detail, String cameraState, boolean handPresent,
                       boolean paused, JsonObject telemetry, JsonObject hello) {}

  private final AppPaths paths;
  private final Executor ui;
  private final WorkerManager manager;
  private final GestureDispatcher dispatcher;
  private final ScrollController scroll;
  private final List<Consumer<Status>> statusListeners = new CopyOnWriteArrayList<>();
  private final List<Consumer<Protocol.Message>> messageListeners = new CopyOnWriteArrayList<>();
  private final AtomicReference<Status> status = new AtomicReference<>(
      new Status(WorkerManager.State.STOPPED, "off", "off", false, false, null, null));
  private volatile Settings settings;
  private volatile String simulateScenario = firstNonBlank(System.getProperty("skrib.simulate"), System.getenv("SKRIB_SIMULATE"));

  private static String firstNonBlank(String a, String b) {
    return (a != null && !a.isBlank()) ? a : (b != null && !b.isBlank() ? b : null);
  }

  public GestureService(AppPaths paths, Settings settings, ActionHandler handler, Executor ui) {
    this.paths = paths;
    this.ui = ui;
    this.settings = settings;
    this.scroll = new ScrollController(settings.scrollMaxSpeedPx, settings.reducedMotion, 3_000_000_000L);
    this.dispatcher = new GestureDispatcher(handler, ui, scroll, settings.activeProfile(), System::nanoTime);
    this.manager = new WorkerManager(this::launchSpec, new WorkerManager.Listener() {
      @Override public void onState(WorkerManager.State s, String detail) { onWorkerState(s, detail); }
      @Override public void onMessage(Protocol.Message m) { onWorkerMessage(m); }
    }, WorkerManager.Timing.defaults(settings.workerMaxRestarts));
  }

  public ScrollController scroll() { return scroll; }
  public GestureDispatcher dispatcher() { return dispatcher; }
  public WorkerManager manager() { return manager; }
  public Status status() { return status.get(); }

  public void addStatusListener(Consumer<Status> l) { statusListeners.add(l); }
  public void addMessageListener(Consumer<Protocol.Message> l) { messageListeners.add(l); }
  public void removeMessageListener(Consumer<Protocol.Message> l) { messageListeners.remove(l); }

  /** For demos and tests without a camera: -Dskrib.simulate=demo. */
  public void setSimulateScenario(String scenario) { simulateScenario = scenario; }

  public void start() {
    dispatcher.setPaused(false);
    manager.start();
  }

  /** Blocking (up to a few seconds); call off the FX thread. */
  public void stop() {
    dispatcher.stopContinuous();
    manager.stop();
  }

  public boolean isOn() {
    WorkerManager.State s = manager.state();
    return s == WorkerManager.State.STARTING || s == WorkerManager.State.RUNNING || s == WorkerManager.State.RESTARTING;
  }

  public void setPaused(boolean paused) {
    dispatcher.setPaused(paused);
    manager.send(paused ? "pause" : "resume", null);
    update(s -> new Status(s.workerState(), s.detail(), s.cameraState(), s.handPresent(), paused, s.telemetry(), s.hello()));
  }

  public boolean isPaused() { return dispatcher.isPaused(); }

  public void setPreview(boolean enabled) {
    manager.send("preview", Map.of("enabled", enabled));
  }

  /** Apply changed settings. Returns true if the worker must restart for them to take effect. */
  public boolean applySettings(Settings newSettings) {
    Settings old = settings;
    settings = newSettings;
    scroll.configure(newSettings.scrollMaxSpeedPx, newSettings.reducedMotion);
    GestureProfile p = newSettings.activeProfile();
    dispatcher.setProfile(p);
    manager.send("configure", Map.of("config", WorkerConfigFactory.live(p)));
    boolean restart = old.cameraIndex != newSettings.cameraIndex || old.mirrorCamera != newSettings.mirrorCamera
        || old.cameraSourceMirrored != newSettings.cameraSourceMirrored
        || !old.preferredHand.equals(newSettings.preferredHand) || !old.recognizer.equals(newSettings.recognizer)
        || !old.recognizerModel.equals(newSettings.recognizerModel) || old.debugOverlay != newSettings.debugOverlay
        || !old.pythonPath.equals(newSettings.pythonPath);
    return restart && isOn();
  }

  @Override
  public void close() {
    manager.close();
  }

  // ------------------------------------------------------------------ worker wiring
  private WorkerLaunch.Spec launchSpec() {
    Settings s = settings;
    WorkerLaunch.Spec base = WorkerLaunch.resolve(s.pythonPath)
        .orElseThrow(() -> new IllegalStateException(
            "no packaged worker and no Python found (see README: gesture setup)"));
    Path cfgFile = paths.workerDir().resolve("worker-config.json");
    try {
      AtomicFiles.writeString(cfgFile, new GsonBuilder().setPrettyPrinting().create().toJson(WorkerConfigFactory.startup(s)));
    } catch (IOException e) {
      throw new IllegalStateException("cannot write worker config: " + e.getMessage(), e);
    }
    List<String> cmd = new ArrayList<>(base.command());
    cmd.addAll(List.of("--config", cfgFile.toString(), "--session", Log.SESSION_ID, "--log-dir", paths.logsDir().toString()));
    if (simulateScenario != null && !simulateScenario.isBlank()) {
      cmd.addAll(List.of("--simulate", simulateScenario, "--loop"));
    }
    return new WorkerLaunch.Spec(cmd, base.workDir(), base.description() + (simulateScenario != null ? " [simulated]" : ""));
  }

  private void onWorkerState(WorkerManager.State s, String detail) {
    if (s != WorkerManager.State.RUNNING) dispatcher.stopContinuous();
    update(old -> new Status(s, detail,
        s == WorkerManager.State.RUNNING ? old.cameraState() : (s == WorkerManager.State.STARTING ? "starting" : "off"),
        s == WorkerManager.State.RUNNING && old.handPresent(), old.paused(), old.telemetry(), old.hello()));
  }

  private void onWorkerMessage(Protocol.Message m) {
    scroll.keepAlive(System.nanoTime());
    switch (m.type()) {
      case "hello" -> update(s -> new Status(s.workerState(), s.detail(), "starting", false, s.paused(), s.telemetry(), m.body()));
      case "gesture" -> {
        try {
          dispatcher.onEvent(new GestureEvent(m.str("gesture", ""), GestureEvent.phaseOf(m.str("phase", "")),
              m.num("value", 0), m.num("confidence", 0)));
        } catch (IllegalArgumentException e) {
          LOG.fine("ignored gesture: " + e.getMessage());
        }
      }
      case "status" -> {
        String st = m.str("state", "");
        if ("hand_lost".equals(st) || "camera_lost".equals(st) || "paused".equals(st)) dispatcher.stopContinuous();
        update(s -> {
          String camera = switch (st) {
            case "ready", "hand_detected", "hand_lost", "paused" -> "on";
            case "camera_unavailable" -> "unavailable";
            case "camera_lost" -> "lost";
            default -> s.cameraState();
          };
          boolean hand = "hand_detected".equals(st) || (s.handPresent() && !"hand_lost".equals(st) && !"camera_lost".equals(st));
          return new Status(s.workerState(), s.detail(), camera, hand, s.paused(), s.telemetry(), s.hello());
        });
      }
      case "telemetry" -> update(s -> new Status(s.workerState(), s.detail(), s.cameraState(),
          m.bool("hand", s.handPresent()), s.paused(), m.body(), s.hello()));
      default -> { }
    }
    for (Consumer<Protocol.Message> l : messageListeners) {
      ui.execute(() -> l.accept(m));
    }
  }

  private void update(java.util.function.UnaryOperator<Status> fn) {
    Status next = status.updateAndGet(fn);
    for (Consumer<Status> l : statusListeners) ui.execute(() -> l.accept(next));
  }

  public static Duration staleAfter() { return Duration.ofSeconds(3); }
}
