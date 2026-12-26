package skrib.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static skrib.ui.SkribHarness.onFx;
import static skrib.ui.SkribHarness.runFx;
import static skrib.ui.SkribHarness.waitFor;

import java.nio.file.Files;
import java.nio.file.Path;
import javafx.scene.control.Alert;
import javafx.scene.control.TabPane;
import javafx.scene.control.TreeView;
import javafx.scene.canvas.Canvas;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.input.PickResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import skrib.gesture.GestureService;
import skrib.ui.main.GestureController.UiContext;
import skrib.ui.main.NoteTab;
import skrib.ui.main.NoteEditorView;

/**
 * Acceptance: worker protocol lines go through the production path (parse → dispatcher → context
 * route → registry action → next frame). No camera or worker process: lines are injected where the
 * worker's stdout reader would deliver them.
 */
@Tag("ui")
class GestureUiTest {
  @TempDir Path tmp;
  SkribHarness h;
  long seq;

  @BeforeEach
  void allowUnfocused() {
    // robot-free test: OS window focus is not guaranteed on CI desktops; the modal-dialog guard is still active
    System.setProperty("skrib.gestures.allowUnfocused", "true");
  }

  @AfterEach
  void close() throws Exception {
    System.clearProperty("skrib.gestures.allowUnfocused");
    if (h != null) h.close();
  }

  private GestureService service() {
    return onFx(() -> h.window().gestures().service());
  }

  private void send(String gesture, String phase, double value, String extra) throws Exception {
    String line = "{\"proto\":\"skrib-ipc\",\"v\":1,\"type\":\"gesture\",\"seq\":" + (++seq) + ",\"t\":" + (1000 + seq * 10)
        + ",\"gesture\":\"" + gesture + "\",\"phase\":\"" + phase + "\",\"value\":" + value + ",\"confidence\":0.95,\"t_frame\":"
        + (900 + seq * 10) + (extra == null ? "" : "," + extra) + "}";
    service().injectForTest(line);
  }

  private TabPane tabs() {
    return onFx(() -> (TabPane) h.scene().lookup("#noteTabs"));
  }

  private NoteTab current() {
    return onFx(() -> (NoteTab) tabs().getSelectionModel().getSelectedItem());
  }

  private UiContext context() {
    return onFx(() -> h.window().currentContext());
  }

  @Test
  void gesturesRouteToTheActiveContextOnlyAndRespectSafetyRules() throws Exception {
    Path v = Files.createDirectories(tmp.resolve("V"));
    StringBuilder longDoc = new StringBuilder("<html><body>");
    for (int i = 0; i < 300; i++) longDoc.append("<p>line ").append(i).append("</p>");
    Files.writeString(v.resolve("a.html"), longDoc.append("</body></html>").toString());
    Files.writeString(v.resolve("b.html"), "<p>bee</p>");
    Files.writeString(v.resolve("c.html"), "<p>sea</p>");
    h = SkribHarness.start(tmp, SkribHarness.json("{'schemaVersion':2,'vaults':[{'path':'" + SkribHarness.path(v)
        + "'}],'openVaults':['" + SkribHarness.path(v) + "'],'activeVault':'" + SkribHarness.path(v) + "','theme':'light'}"));
    TreeView<?> tree = onFx(() -> (TreeView<?>) h.scene().lookup("#notesTree"));
    waitFor(10, () -> tree.getExpandedItemCount() == 3);

    // NOTES context: swipe moves the highlight, select opens it (Enter equivalent)
    runFx(() -> {
      tree.requestFocus();
      tree.getSelectionModel().select(0);
    });
    waitFor(5, () -> context() == UiContext.NOTES);
    send("swipe_left", "trigger", 0, null); // Work profile: swipe left = next
    waitFor(5, () -> tree.getSelectionModel().getSelectedIndex() == 1);
    assertEquals(0, onFx(() -> tabs().getTabs().size()), "moving the highlight opens nothing");
    send("select", "trigger", 0, null);
    waitFor(10, () -> current() != null && current().file().getFileName().toString().equals("b.html"));
    var stats = service().dispatcher().stats();
    waitFor(5, () -> stats.summary("app.event_to_action_ms") != null && stats.summary("app.event_to_frame_ms") != null);

    // EDITOR context: select without a suggestion must do nothing
    runFx(() -> h.window().noteActivated(v.resolve("a.html"), false));
    waitFor(15, () -> current().file().getFileName().toString().equals("a.html") && current().editor().readyProperty().get());
    runFx(() -> current().editor().focusEditor());
    waitFor(5, () -> context() == UiContext.EDITOR);
    int tabsBefore = onFx(() -> tabs().getTabs().size());
    send("select", "trigger", 0, null);
    waitFor(5, () -> h.window().gestures().lastFeedback().contains("Accept highlighted link suggestion not available"));
    assertEquals(tabsBefore, onFx(() -> tabs().getTabs().size()));
    assertEquals("a.html", current().file().getFileName().toString());

    // continuous scroll in the editor; the value-0 update stops it on the next frame
    double before = onFx(() -> current().editor().scrollFraction());
    send("scroll", "start", -0.9, null); // negative = down
    waitFor(5, () -> current().editor().scrollFraction() > before + 0.02);
    send("scroll", "update", 0.0, null);
    waitFor(5, () -> !service().scroll().isActive());
    Thread.sleep(50); // let any in-flight frame land (not a wait-for-condition: we assert NO change)
    double stopped = onFx(() -> current().editor().scrollFraction());
    Thread.sleep(300);
    assertEquals(stopped, onFx(() -> current().editor().scrollFraction()), 1e-9, "no movement after the stop signal");
    waitFor(5, () -> stats.summary("app.scroll_start_to_frame_ms") != null && stats.summary("app.scroll_stop_to_frame_ms") != null);
    send("scroll", "end", 0.0, null);

    // pinch-and-drag outside the graph does nothing and says so
    send("pinch_pan", "start", 0, "\"dx\":0,\"dy\":0");
    send("pinch_pan", "update", 0, "\"dx\":0.4,\"dy\":0.2");
    waitFor(5, () -> h.window().gestures().lastFeedback().contains("pinch and drag — no action in Editor"));
    send("pinch_pan", "end", 0, null);
    assertEquals(stopped, onFx(() -> current().editor().scrollFraction()), 1e-9);

    // a modal dialog blocks everything, including continuous scroll
    Alert[] alert = new Alert[1];
    runFx(() -> {
      alert[0] = new Alert(Alert.AlertType.CONFIRMATION, "Unsaved changes?");
      alert[0].initOwner(h.stage);
      alert[0].show();
    });
    NoteTab tabBeforeDialog = current();
    send("swipe_left", "trigger", 0, null);
    send("scroll", "start", -0.9, null);
    Thread.sleep(300); // asserting absence of an effect
    assertTrue(alert[0].isShowing(), "the gesture did not dismiss the dialog");
    assertEquals(tabBeforeDialog, current(), "no note switch behind a dialog");
    assertFalse(service().scroll().isActive(), "no scrolling behind a dialog");
    assertEquals(stopped, onFx(() -> current().editor().scrollFraction()), 1e-9);
    runFx(() -> alert[0].close());
    send("scroll", "end", 0.0, null);

    // editor swipe = next note (keyboard equivalent Ctrl+PageDown)
    String from = current().file().getFileName().toString();
    runFx(() -> current().editor().focusEditor());
    send("swipe_left", "trigger", 0, null);
    waitFor(10, () -> !current().file().getFileName().toString().equals(from));

    // measurement pass (app side only): repeated swipes in the notes list, scroll start/stop in the editor
    stats.clear();
    runFx(() -> { tree.requestFocus(); tree.getSelectionModel().select(0); });
    waitFor(5, () -> context() == UiContext.NOTES);
    Thread.sleep(200); // previous swipe was < 150 ms ago: the per-action rate limit would (correctly) drop the next one
    for (int i = 0; i < 40; i++) {
      int expect = i % 2 == 0 ? 1 : 0;
      send(i % 2 == 0 ? "swipe_left" : "swipe_right", "trigger", 0, null);
      try {
        waitFor(5, () -> tree.getSelectionModel().getSelectedIndex() == expect);
      } catch (java.util.concurrent.TimeoutException te) {
        throw new AssertionError("swipe " + i + ": index " + onFx(() -> tree.getSelectionModel().getSelectedIndex()) + " context "
            + context() + " feedback " + onFx(() -> h.window().gestures().lastFeedback()) + " ignored " + service().dispatcher().ignoredCount());
      }
      Thread.sleep(160); // the dispatcher's 150 ms per-action rate limit (by design) - pace like a user
    }
    runFx(() -> h.window().noteActivated(v.resolve("a.html"), false));
    waitFor(15, () -> current().file().getFileName().toString().equals("a.html") && current().editor().readyProperty().get());
    runFx(() -> current().editor().focusEditor());
    waitFor(5, () -> context() == UiContext.EDITOR);
    for (int i = 0; i < 10; i++) {
      double y0 = onFx(() -> current().editor().scrollFraction());
      double dir = y0 > 0.5 ? 0.9 : -0.9;
      send("scroll", "start", dir, null);
      waitFor(5, () -> Math.abs(current().editor().scrollFraction() - y0) > 0.005);
      send("scroll", "update", 0.0, null);
      send("scroll", "end", 0.0, null);
      waitFor(5, () -> !service().scroll().isActive());
      Thread.sleep(50);
    }
    waitFor(5, () -> stats.summary("app.scroll_stop_to_frame_ms") != null && stats.summary("app.scroll_stop_to_frame_ms").count() >= 10);
    StringBuilder rep = new StringBuilder("# App-side gesture latency (GestureUiTest, injected protocol lines, "
        + System.getProperty("os.name") + ", " + Runtime.getRuntime().availableProcessors() + " cores)\n");
    stats.summaries().values().forEach(sm -> rep.append(sm).append('\n'));
    Path out = Path.of(System.getProperty("skrib.uiShots", "target/ui-shots"), "gesture-app-latency.txt");
    Files.createDirectories(out.getParent());
    Files.writeString(out, rep.toString());

    // pause_toggle is opt-in: ignored with default profiles
    send("pause_toggle", "trigger", 0, null);
    Thread.sleep(200);
    assertFalse(service().isPaused());
  }

  @Test
  void pinchAcceptsLinkSuggestionAndOpensNodePannedUnderStationaryPointer() throws Exception {
    Path vault = Files.createDirectories(tmp.resolve("V"));
    Path a = Files.writeString(vault.resolve("Alpha.txt"), "");
    Path b = Files.writeString(vault.resolve("Beta.txt"), "beta");
    h = SkribHarness.start(tmp, SkribHarness.json("{'schemaVersion':2,'vaults':[{'path':'" + SkribHarness.path(vault)
        + "'}],'openVaults':['" + SkribHarness.path(vault) + "'],'activeVault':'" + SkribHarness.path(vault) + "'}"));
    waitFor(15, () -> h.window().linksForTest().index().size() == 2);
    runFx(() -> h.window().openNote(a));
    waitFor(15, () -> current() != null && current().editor().readyProperty().get());
    var editor = onFx(() -> ((NoteEditorView) current().editor()).editor());
    runFx(() -> {
      editor.focusEditor();
      editor.webView().getEngine().executeScript("Skrib.focus(); document.execCommand('insertText',false,'[[Bet')");
    });
    waitFor(5, () -> editor.hasHighlightedSuggestion() && context() == UiContext.EDITOR);
    send("select", "trigger", 0, null);
    waitFor(5, () -> current().editor().getContent().contains("[[Beta]]"));

    var graph = onFx(() -> h.window().graphForTest());
    runFx(() -> h.window().actionsForTest().run("view.graph", skrib.actions.ActionRegistry.Source.MENU));
    waitFor(15, () -> graph.model() != null && !graph.isLayoutRunning() && context() == UiContext.GRAPH);
    double[] initial = onFx(graph::translation);
    runFx(() -> {
      graph.list().getSelectionModel().select(graph.list().getItems().stream()
          .filter(n -> n.title().equals("Alpha")).findFirst().orElseThrow());
      graph.focus();
      Canvas canvas = h.lookup("#graphCanvas");
      var target = graph.list().getItems().stream().filter(n -> n.title().equals("Beta")).findFirst().orElseThrow();
      var p = graph.positions().get(target.id());
      var loc = canvas.localToScene(p.x() * graph.scale() + initial[0] + 45, p.y() * graph.scale() + initial[1]);
      canvas.fireEvent(new MouseEvent(MouseEvent.MOUSE_MOVED, loc.getX(), loc.getY(), loc.getX(), loc.getY(),
          MouseButton.NONE, 0, false, false, false, false, false, false, false, false, false, false,
          new PickResult(canvas, loc.getX(), loc.getY())));
    });
    send("pinch_pan", "start", 0, "\"dx\":0,\"dy\":0");
    send("pinch_pan", "update", 0, "\"dx\":0.1,\"dy\":0");
    waitFor(5, () -> Math.abs(graph.translation()[0] - initial[0] - 45) < 0.01);
    send("pinch_pan", "end", 0, null);
    send("select", "trigger", 0, null);
    waitFor(10, () -> current().file().equals(b));
  }
}
