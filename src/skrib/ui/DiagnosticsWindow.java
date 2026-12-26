package skrib.ui;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import javafx.stage.Window;
import skrib.app.AppInfo;
import skrib.app.Log;
import skrib.gesture.GestureService;
import skrib.worker.WorkerManager;

/**
 * Local diagnostics: worker health, camera FPS, latency, dropped frames, CPU/memory. Refreshes
 * once per second from the latest snapshot - it never sits on the gesture critical path.
 */
public final class DiagnosticsWindow {
  private static Stage open;

  private final GestureService service;
  private final Map<String, Label> values = new LinkedHashMap<>();
  private long lastCpuNanos = -1;
  private long lastSampleNanos;
  private String cpuText = "-";

  private DiagnosticsWindow(GestureService service) {
    this.service = service;
  }

  public static void show(Window owner, GestureService service) {
    if (open != null && open.isShowing()) {
      open.toFront();
      return;
    }
    open = new DiagnosticsWindow(service).build(owner);
    open.show();
  }

  private Stage build(Window owner) {
    GridPane g = new GridPane();
    g.setHgap(16);
    g.setVgap(4);
    String[] keys = {"Skrib version", "Session id", "Worker state", "Worker detail", "Worker pid", "Worker uptime",
        "Worker restarts", "Protocol", "Recognizer", "Input", "Camera", "Camera resolution", "Hand detected",
        "Processed FPS", "Camera frames", "Dropped (stale) frames", "Detect latency p50/p95 (ms)",
        "Pipeline latency p50/p95 (ms)", "Capture→event latency p50/p95 (ms)", "Policy state", "Gesture events (worker)",
        "Actions run / ignored (app)", "Gesture → action (app) p50/p95 (ms)", "Gesture → next frame (app) p50/p95 (ms)",
        "Scroll start / stop → frame p50/p95 (ms)", "Frame → event (worker, per gesture) p50/p95 (ms)",
        "Malformed / rejected msgs", "Worker CPU", "App heap used / max"};
    for (int i = 0; i < keys.length; i++) {
      Label v = new Label("-");
      values.put(keys[i], v);
      g.addRow(i, new Label(keys[i]), v);
    }
    Button copy = new Button("Copy to clipboard");
    copy.setOnAction(e -> {
      StringBuilder sb = new StringBuilder();
      values.forEach((k, v) -> sb.append(k).append(": ").append(v.getText()).append('\n'));
      ClipboardContent c = new ClipboardContent();
      c.putString(sb.toString());
      Clipboard.getSystemClipboard().setContent(c);
    });
    Label note = new Label("All data stays on this computer. Copy only if you want to share it, e.g. in a bug report.");
    note.getStyleClass().add("hint");
    VBox root = new VBox(10, g, copy, note);
    root.setPadding(new Insets(12));
    Stage st = new Stage();
    st.initOwner(owner);
    st.setTitle("Skrib diagnostics");
    st.setScene(new Scene(root));
    Timeline t = new Timeline(new KeyFrame(javafx.util.Duration.seconds(1), e -> refresh()));
    t.setCycleCount(Timeline.INDEFINITE);
    t.play();
    st.setOnHidden(e -> t.stop());
    refresh();
    return st;
  }

  private void set(String k, Object v) {
    Label l = values.get(k);
    if (l != null) l.setText(v == null ? "-" : String.valueOf(v));
  }

  private static String pp(skrib.gesture.LatencyStats.Summary s) {
    return s == null || s.count() == 0 ? "-" : String.format("%.0f / %.0f (n=%d)", s.p50(), s.p95(), s.count());
  }

  private static String j(JsonObject o, String k) {
    if (o == null) return "-";
    JsonElement e = o.get(k);
    return e == null || e.isJsonNull() ? "-" : (e.isJsonPrimitive() ? e.getAsString() : e.toString());
  }

  private void refresh() {
    GestureService.Status st = service.status();
    WorkerManager m = service.manager();
    JsonObject t = st.telemetry();
    JsonObject h = st.hello();
    set("Skrib version", AppInfo.version());
    set("Session id", Log.SESSION_ID);
    set("Worker state", st.workerState());
    set("Worker detail", st.detail());
    ProcessHandle ph = m.processHandle();
    set("Worker pid", ph == null ? "-" : ph.pid());
    set("Worker uptime", ph == null ? "-" : Duration.ofMillis(m.uptimeMillis()).toSeconds() + " s");
    set("Worker restarts", m.restarts());
    set("Protocol", h == null ? "-" : j(h, "protocol") + " v" + j(h, "protocol_version") + ", worker " + j(h, "worker_version"));
    set("Recognizer", h == null || !h.has("recognizer") ? "-" : j(h.getAsJsonObject("recognizer"), "name"));
    set("Input", j(h, "input"));
    set("Camera", st.cameraState());
    set("Camera resolution", j(t, "camera_resolution"));
    set("Hand detected", st.handPresent() ? "yes" : "no");
    set("Processed FPS", j(t, "fps"));
    set("Camera frames", j(t, "camera_frames"));
    set("Dropped (stale) frames", j(t, "dropped_frames"));
    set("Detect latency p50/p95 (ms)", j(t, "detect_ms_p50") + " / " + j(t, "detect_ms_p95"));
    set("Pipeline latency p50/p95 (ms)", j(t, "process_ms_p50") + " / " + j(t, "process_ms_p95"));
    set("Capture→event latency p50/p95 (ms)", j(t, "e2e_ms_p50") + " / " + j(t, "e2e_ms_p95"));
    set("Policy state", t == null ? "-" : j(t, "policy"));
    set("Gesture events (worker)", j(t, "events"));
    set("Actions run / ignored (app)", service.dispatcher().dispatchedCount() + " / " + service.dispatcher().ignoredCount());
    var stats = service.dispatcher().stats();
    set("Gesture → action (app) p50/p95 (ms)", pp(stats.summary("app.event_to_action_ms")));
    set("Gesture → next frame (app) p50/p95 (ms)", pp(stats.summary("app.event_to_frame_ms")));
    set("Scroll start / stop → frame p50/p95 (ms)", pp(stats.summary("app.scroll_start_to_frame_ms")) + "  |  "
        + pp(stats.summary("app.scroll_stop_to_frame_ms")));
    set("Frame → event (worker, per gesture) p50/p95 (ms)", pp(stats.summary("worker.frame_to_event_ms")));
    set("Malformed / rejected msgs", m.malformedLines() + " / " + m.rejectedMessages());
    if (ph != null) {
      long now = System.nanoTime();
      long cpu = ph.info().totalCpuDuration().map(Duration::toNanos).orElse(-1L);
      if (cpu >= 0 && lastCpuNanos >= 0 && now > lastSampleNanos) {
        double pct = 100.0 * (cpu - lastCpuNanos) / (now - lastSampleNanos) / Runtime.getRuntime().availableProcessors();
        cpuText = String.format("%.1f %% of all cores", pct);
      }
      lastCpuNanos = cpu;
      lastSampleNanos = now;
    } else {
      cpuText = "-";
      lastCpuNanos = -1;
    }
    set("Worker CPU", cpuText);
    Runtime rt = Runtime.getRuntime();
    set("App heap used / max", (rt.totalMemory() - rt.freeMemory()) / (1 << 20) + " MB / " + rt.maxMemory() / (1 << 20) + " MB");
  }
}
