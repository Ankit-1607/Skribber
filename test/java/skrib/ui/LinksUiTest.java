package skrib.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static skrib.ui.SkribHarness.onFx;
import static skrib.ui.SkribHarness.runFx;
import static skrib.ui.SkribHarness.waitFor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import javafx.application.Platform;
import javafx.embed.swing.SwingFXUtils;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.DialogPane;
import javafx.scene.control.ListView;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextField;
import javafx.scene.control.Label;
import javafx.scene.control.MenuButton;
import javafx.scene.control.ToggleButton;
import javafx.scene.canvas.Canvas;
import javafx.geometry.Point2D;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.stage.Stage;
import javafx.stage.Window;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import skrib.actions.ActionRegistry;
import skrib.graph.GraphModel;
import skrib.notes.NoteIndex;
import skrib.ui.main.BacklinksPanel;
import skrib.ui.main.GestureController.UiContext;
import skrib.ui.main.GraphPane;
import skrib.ui.main.NoteEditorView;
import skrib.ui.main.NoteTab;

/** Acceptance: backlinks, tags, cross-vault links, broken links, rename with link update, graph. */
@Tag("ui")
class LinksUiTest {
  @TempDir Path tmp;
  SkribHarness h;
  long seq;

  @AfterEach
  void close() throws Exception {
    System.clearProperty("skrib.gestures.allowUnfocused");
    if (h != null) h.close();
  }

  private TabPane tabs() { return onFx(() -> (TabPane) h.scene().lookup("#noteTabs")); }

  private NoteTab current() { return onFx(() -> (NoteTab) tabs().getSelectionModel().getSelectedItem()); }

  private void run(String action) {
    runFx(() -> h.window().actionsForTest().run(action, ActionRegistry.Source.MENU));
  }

  private void open(Path p) throws Exception {
    runFx(() -> h.window().noteActivated(p, false));
    waitFor(15, () -> current() != null && current().file().equals(p) && current().editor().readyProperty().get());
  }

  private Object js(String script) {
    return onFx(() -> ((NoteEditorView) current().editor()).editor().webView().getEngine().executeScript(script));
  }

  private void waitForReveal() throws Exception {
    try {
      waitFor(10, () -> Boolean.TRUE.equals(js("(() => {const mark=document.querySelector('.skrib-reveal');"
          + "if (!mark) return false; const r=mark.getBoundingClientRect();"
          + "return window.scrollY>100 && r.top>=0 && r.bottom<=window.innerHeight;})()")));
    } catch (java.util.concurrent.TimeoutException e) {
      throw new AssertionError(String.valueOf(js("JSON.stringify({scrollY:window.scrollY, viewport:window.innerHeight,"
          + "rect:document.querySelector('.skrib-reveal')?.getBoundingClientRect()})")), e);
    }
  }

  @SuppressWarnings("unchecked")
  private ListView<BacklinksPanel.Row> list(String id) {
    return onFx(() -> (ListView<BacklinksPanel.Row>) h.scene().lookup(id));
  }

  private List<String> rows(String id) {
    return onFx(() -> list(id).getItems().stream().map(r -> r.text() + " | " + r.detail()).toList());
  }

  /** The topmost showing dialog's pane (dialogs are opened with showAndWait from a runLater). */
  private DialogPane dialog() {
    return onFx(() -> Window.getWindows().stream().filter(w -> w.isShowing() && w instanceof Stage s && s.getScene() != null
        && s.getScene().getRoot() instanceof DialogPane).map(w -> (DialogPane) ((Stage) w).getScene().getRoot()).reduce((a, b) -> b).orElse(null));
  }

  private void press(String buttonText) throws Exception {
    waitFor(10, () -> dialog() != null && dialog().getButtonTypes().stream().anyMatch(b -> b.getText().equals(buttonText)));
    runFx(() -> {
      DialogPane d = dialog();
      d.getButtonTypes().stream().filter(b -> b.getText().equals(buttonText)).findFirst()
          .ifPresent(b -> ((Button) d.lookupButton(b)).fire());
    });
  }

  @Test
  void graphNodeDragPersistsAndConfirmedLinkUsesNormalSave() throws Exception {
    Path vault = Files.createDirectories(tmp.resolve("Vault"));
    Path a = Files.writeString(vault.resolve("Alpha.txt"), "alpha");
    Files.writeString(vault.resolve("Beta.txt"), "beta");
    h = SkribHarness.start(tmp, SkribHarness.json("{'schemaVersion':2,'vaults':[{'path':'" + SkribHarness.path(vault)
        + "'}],'openVaults':['" + SkribHarness.path(vault) + "'],'activeVault':'" + SkribHarness.path(vault) + "'}"));
    waitFor(15, () -> h.window().linksForTest().index().size() == 2);
    open(a);
    run("view.graph");
    var graph = onFx(() -> h.window().graphForTest());
    waitFor(15, () -> graph.model() != null && !graph.isLayoutRunning());
    String id = onFx(() -> graph.model().nodes().stream().filter(n -> n.title().equals("Alpha")).findFirst().orElseThrow().id());
    var before = onFx(() -> graph.positions().get(id));
    double[] translation = onFx(graph::translation);
    runFx(() -> {
      Canvas canvas = h.lookup("#graphCanvas");
      double x = before.x() * graph.scale() + translation[0];
      double y = before.y() * graph.scale() + translation[1];
      fireGraphDrag(canvas, javafx.scene.input.MouseEvent.MOUSE_PRESSED, x, y);
      fireGraphDrag(canvas, javafx.scene.input.MouseEvent.MOUSE_DRAGGED, x + 28, y + 20);
      fireGraphDrag(canvas, javafx.scene.input.MouseEvent.MOUSE_RELEASED, x + 28, y + 20);
    });
    var moved = onFx(() -> graph.positions().get(id));
    assertTrue(moved.x() > before.x() && moved.y() > before.y());
    org.junit.jupiter.api.Assertions.assertArrayEquals(translation, onFx(graph::translation));
    h.restart();
    waitFor(15, () -> h.window().linksForTest().index().size() == 2);
    run("view.graph");
    var reopened = onFx(() -> h.window().graphForTest());
    waitFor(15, () -> reopened.model() != null && !reopened.isLayoutRunning());
    assertEquals(moved, onFx(() -> reopened.positions().get(id)));
    runFx(() -> reopened.list().getSelectionModel().select(reopened.list().getItems().stream()
        .filter(n -> n.id().equals(id)).findFirst().orElseThrow()));
    Platform.runLater(() -> reopened.node().lookupAll(".menu-button").stream()
        .filter(n -> n instanceof MenuButton b && b.getText().equals("Graph tools"))
        .map(n -> (MenuButton) n).findFirst().orElseThrow().getItems().stream()
        .filter(item -> item.getText().equals("Link selected note to…")).findFirst().orElseThrow().fire());
    press("OK");
    press("Create and save");
    var source = onFx(() -> reopened.model().node(id).key());
    waitFor(15, () -> !h.window().linksForTest().index().outgoing(source).isEmpty());
    assertTrue(Files.readString(a).endsWith("[[Beta]]"));
  }

  private static void fireGraphDrag(Canvas canvas, javafx.event.EventType<javafx.scene.input.MouseEvent> type,
                                    double x, double y) {
    Point2D scene = canvas.localToScene(x, y);
    canvas.fireEvent(new javafx.scene.input.MouseEvent(type, scene.getX(), scene.getY(), scene.getX(), scene.getY(),
        javafx.scene.input.MouseButton.PRIMARY, 1, false, false, false, false,
        type != javafx.scene.input.MouseEvent.MOUSE_RELEASED, false, false, false, false, false,
        new javafx.scene.input.PickResult(canvas, scene.getX(), scene.getY())));
  }

  @Test
  void existingNoteActivationAndTabSwitchDismissGraph() throws Exception {
    Path vault = Files.createDirectories(tmp.resolve("Vault"));
    Path a = Files.writeString(vault.resolve("Alpha.txt"), "alpha");
    Path b = Files.writeString(vault.resolve("Beta.txt"), "beta");
    h = SkribHarness.start(tmp, SkribHarness.json("{'schemaVersion':2,'vaults':[{'path':'" + SkribHarness.path(vault)
        + "'}],'openVaults':['" + SkribHarness.path(vault) + "'],'activeVault':'" + SkribHarness.path(vault) + "'}"));
    waitFor(15, () -> h.window().linksForTest().index().size() == 2);
    open(a);
    open(b);
    var graph = onFx(() -> h.window().graphForTest());
    run("view.graph");
    waitFor(15, () -> graph.model() != null && !graph.isLayoutRunning());
    run("graph.zoomIn");
    double zoom = onFx(graph::scale);
    open(b);
    assertFalse(onFx(() -> graph.node().isVisible()), "reopening the current note reveals it");
    run("view.graph");
    waitFor(15, () -> !graph.isLayoutRunning());
    assertEquals(zoom, onFx(graph::scale));
    run("tab.next");
    assertEquals(a, current().file());
    assertFalse(onFx(() -> graph.node().isVisible()), "the tab shortcut reveals the selected note");
  }

  @Test
  void searchResultUsesItsOwnQueryInRichTextAndShowsFilenameOnlyFeedback() throws Exception {
    Path main = Files.createDirectories(tmp.resolve("Main"));
    Path other = Files.createDirectories(tmp.resolve("Other"));
    Files.writeString(main.resolve("Home.txt"), "home");
    Path rich = Files.writeString(other.resolve("Rich.html"), "<p>before</p>".repeat(90) + "<p><b>ÉmO</b>ji 😺</p>");
    Path nameOnly = Files.writeString(main.resolve("Émoji 😺.txt"), "unrelated");
    h = SkribHarness.start(tmp, SkribHarness.json("{'schemaVersion':2,'vaults':[{'path':'" + SkribHarness.path(main) + "'},{'path':'"
        + SkribHarness.path(other) + "'}],'openVaults':['" + SkribHarness.path(main) + "','" + SkribHarness.path(other) + "'],'activeVault':'"
        + SkribHarness.path(main) + "'}"));
    waitFor(20, () -> h.window().linksForTest().index().size() == 3);
    open(main.resolve("Home.txt"));
    TextField field = h.lookup("#searchField");
    var results = h.<ListView<NoteIndex.SearchHit>>lookup("#searchResults");
    runFx(() -> {
      h.scene().getRoot().lookupAll(".toggle-button").stream().filter(n -> n instanceof ToggleButton b && b.getText().equals("All vaults"))
          .map(n -> (ToggleButton) n).findFirst().orElseThrow().fire();
      field.setText("émoji 😺");
    });
    waitFor(10, () -> results.getItems().stream().anyMatch(x -> x.path().equals(rich)));
    NoteIndex.SearchHit filenameHit = onFx(() -> results.getItems().stream().filter(x -> x.path().equals(nameOnly)).findFirst().orElseThrow());
    run("view.graph");
    runFx(() -> {
      var hit = results.getItems().stream().filter(x -> x.path().equals(rich)).findFirst().orElseThrow();
      results.getSelectionModel().select(hit);
      field.setText("replacement query");
      results.fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.ENTER, false, false, false, false));
    });
    waitFor(15, () -> current().file().equals(rich) && current().editor().readyProperty().get());
    waitForReveal();
    assertFalse(onFx(() -> h.window().graphForTest().node().isVisible()));
    assertFalse(onFx(() -> current().isDirty()));
    assertEquals(Files.readString(rich), onFx(() -> current().editor().getContent()));
    runFx(() -> h.window().searchHitActivated(filenameHit));
    waitFor(10, () -> current().file().equals(nameOnly)
        && h.<Label>lookup("#feedback").getText().contains("No content match"));
    assertEquals(false, js("!!document.querySelector('.skrib-reveal')"));
  }

  @Test
  void doubleClickLineLinkRevealsBlankLineInExistingDirtyCrossVaultNote() throws Exception {
    Path main = Files.createDirectories(tmp.resolve("Main"));
    Path other = Files.createDirectories(tmp.resolve("Other"));
    Path source = Files.writeString(main.resolve("Source.html"), "<p>Go to [[|line=2|Other:Target|blank line]]</p>");
    String longLine = "many words ".repeat(600);
    Path target = Files.writeString(other.resolve("Target.txt"), longLine + "\n\nline three");
    h = SkribHarness.start(tmp, SkribHarness.json("{'schemaVersion':2,'vaults':[{'path':'" + SkribHarness.path(main) + "'},{'path':'"
        + SkribHarness.path(other) + "'}],'openVaults':['" + SkribHarness.path(main) + "','" + SkribHarness.path(other) + "'],'activeVault':'"
        + SkribHarness.path(main) + "'}"));
    waitFor(20, () -> h.window().linksForTest().index().size() == 2);
    open(target);
    js("Skrib.focus(); document.querySelector('#text').setSelectionRange(" + (longLine.length() + 12) + "," + (longLine.length() + 12)
        + "); document.execCommand('insertText',false,' dirty')");
    assertTrue(onFx(() -> current().isDirty()));
    String dirty = onFx(() -> current().editor().getContent());
    open(source);
    waitFor(10, () -> Boolean.TRUE.equals(js("!!document.querySelector('.skrib-link-label')")));
    js("(() => {const r=document.querySelector('.skrib-link-label').getBoundingClientRect(),"
        + "x=r.left+r.width/2,y=r.top+r.height/2;"
        + "document.elementFromPoint(x,y).dispatchEvent(new MouseEvent('dblclick',{bubbles:true,clientX:x,clientY:y}));})()");
    waitFor(15, () -> current().file().equals(target));
    waitForReveal();
    assertTrue(onFx(() -> current().isDirty()));
    assertEquals(dirty, onFx(() -> current().editor().getContent()));
    assertEquals(longLine + "\n\nline three", Files.readString(target));
    assertEquals(14, ((Number) js("document.querySelector('.skrib-reveal').getBoundingClientRect().width")).intValue());
  }

  @Test
  void autocompleteStaysInSourceAndLinkDialogEditsLabelWithoutReplacingSourceBuffer() throws Exception {
    Path vault = Files.createDirectories(tmp.resolve("Vault"));
    Path source = Files.writeString(vault.resolve("Source.txt"), "draft ");
    Files.writeString(vault.resolve("Target.txt"), "destination");
    h = SkribHarness.start(tmp, SkribHarness.json("{'schemaVersion':2,'vaults':[{'path':'" + SkribHarness.path(vault)
        + "'}],'openVaults':['" + SkribHarness.path(vault) + "'],'activeVault':'" + SkribHarness.path(vault) + "'}"));
    waitFor(15, () -> h.window().linksForTest().index().size() == 2);
    open(source);
    js("Skrib.focus(); document.querySelector('#text').setSelectionRange(6,6); document.execCommand('insertText',false,'[[Tar')");
    waitFor(10, () -> Boolean.TRUE.equals(js("Skrib.hasSuggest()")));
    js("document.querySelector('#text').dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',bubbles:true,cancelable:true}))");
    waitFor(10, () -> current().editor().getContent().equals("draft [[Target]]"));
    assertEquals(source, onFx(() -> current().file()));
    assertTrue(onFx(() -> current().isDirty()));
    js("document.querySelector('#text').setSelectionRange(10,10)");
    Platform.runLater(() -> h.window().actionsForTest().run("edit.link", ActionRegistry.Source.MENU));
    waitFor(10, () -> dialog() != null && dialog().lookup("#noteLinkDisplay") != null);
    runFx(() -> {
      assertEquals("Target", ((TextField) dialog().lookup("#noteLinkTarget")).getText());
      ((TextField) dialog().lookup("#noteLinkDisplay")).setText("shown");
    });
    press("OK");
    waitFor(10, () -> current().editor().getContent().equals("draft [[Target|shown]]"));
    assertEquals("draft ", Files.readString(source));
  }

  @Test
  void backlinksTagsCrossVaultProblemsRenameAndGraph() throws Exception {
    Path main = Files.createDirectories(tmp.resolve("Main"));
    Path other = Files.createDirectories(tmp.resolve("Other"));
    Files.createDirectories(main.resolve("Sub"));
    Files.writeString(main.resolve("Alpha.html"), "<html><body><p>See [[Beta]] and [[Missing]] #project</p><p><code>[[NotALink]]</code></p></body></html>");
    Files.writeString(main.resolve("Beta.html"), "<html><body><p>Back to [[Alpha|the start]]</p></body></html>");
    Files.writeString(main.resolve("Sub/Gamma.txt"), "Gamma points at [[Beta]] too. #project #draft");
    Files.writeString(other.resolve("Ext.html"), "<p>Cross: [[Main:Alpha]] and [[Nowhere:Thing]]</p>");
    h = SkribHarness.start(tmp, SkribHarness.json("{'schemaVersion':2,'vaults':[{'path':'" + SkribHarness.path(main) + "'},{'path':'"
        + SkribHarness.path(other) + "'}],'openVaults':['" + SkribHarness.path(main) + "','" + SkribHarness.path(other) + "'],'activeVault':'"
        + SkribHarness.path(main) + "','theme':'light'}"));
    waitFor(20, () -> h.window().linksForTest().index().size() == 4);

    // backlinks panel for Beta: Alpha and Gamma link here
    open(main.resolve("Beta.html"));
    run("view.backlinks");
    waitFor(10, () -> rows("#backlinksList").size() == 2);
    assertTrue(rows("#backlinksList").get(0).startsWith("Alpha"), rows("#backlinksList").toString());
    assertTrue(rows("#backlinksList").get(1).startsWith("Gamma  (Sub)"), rows("#backlinksList").toString());
    assertEquals(List.of("[[Alpha|the start]] | → Alpha"), rows("#outgoingLinksList"));

    // Alpha: a broken link, a tag, a cross-vault backlink, code is ignored
    open(main.resolve("Alpha.html"));
    waitFor(10, () -> rows("#outgoingLinksList").size() == 2);
    assertTrue(rows("#outgoingLinksList").get(1).contains("no such note"), rows("#outgoingLinksList").toString());
    assertTrue(onFx(() -> h.scene().getRoot().lookupAll(".tag-chip").stream().anyMatch(n -> ((Button) n).getText().equals("#project"))));
    assertTrue(rows("#backlinksList").stream().anyMatch(r -> r.startsWith("Other: Ext")), rows("#backlinksList").toString());

    // selecting a backlink row (Enter / click / gesture select) opens that note
    runFx(() -> {
      list("#backlinksList").requestFocus();
      list("#backlinksList").getSelectionModel().select(rows("#backlinksList").indexOf(
          rows("#backlinksList").stream().filter(r -> r.startsWith("Beta")).findFirst().orElseThrow()));
    });
    waitFor(5, () -> h.window().currentContext() == UiContext.BACKLINKS);
    run("view.graph");
    runFx(() -> list("#backlinksList").requestFocus());
    waitFor(5, () -> h.window().currentContext() == UiContext.BACKLINKS);
    run("context.open");
    waitFor(10, () -> current().file().getFileName().toString().equals("Beta.html") && !h.window().graphForTest().node().isVisible());

    // broken links view lists [[Missing]] (not the cross-vault link to a closed vault)
    run("vault.brokenLinks");
    var pw = onFx(() -> h.window().problemsForTest());
    waitFor(5, () -> pw.isShowing() && !pw.table().getItems().isEmpty());
    List<String> problems = onFx(() -> pw.table().getItems().stream().map(b -> b.ref().raw() + ":" + b.reason()).toList());
    assertEquals(List.of("[[Missing]]:UNRESOLVED"), problems);
    runFx(() -> pw.stage().hide());

    // rename Beta -> "Beta Two": confirm the link update; files are rewritten with backups, open tabs reload
    Platform.runLater(() -> h.window().actionsForTest().run("note.rename", ActionRegistry.Source.MENU));
    waitFor(10, () -> dialog() != null && dialog().lookup(".text-field") != null);
    runFx(() -> ((TextField) dialog().lookup(".text-field")).setText("Beta Two"));
    press("OK");
    press("Rename and update links");
    waitFor(15, () -> Files.exists(main.resolve("Beta Two.html")) && Files.readString(main.resolve("Alpha.html")).contains("[[Beta Two]]")
        && Files.readString(main.resolve("Sub/Gamma.txt")).contains("[[Beta Two]]"));
    assertFalse(Files.exists(main.resolve("Beta.html")));
    assertTrue(Files.readString(main.resolve("Alpha.html")).contains("<code>[[NotALink]]</code>"), "code untouched");
    assertTrue(Files.readString(main.resolve("Alpha.html")).contains("[[Missing]]"), "other links untouched");
    try (Stream<Path> b = Files.walk(h.home.resolve("backups"))) {
      assertTrue(b.filter(Files::isRegularFile).count() >= 2, "edited notes were backed up first");
    }
    waitFor(10, () -> rows("#backlinksList").size() == 2 && current().file().getFileName().toString().equals("Beta Two.html"));

    // graph: global view, placeholders, keyboard/gesture navigation, pan and zoom
    System.setProperty("skrib.gestures.allowUnfocused", "true");
    run("view.graph");
    GraphPane g = onFx(() -> h.window().graphForTest());
    waitFor(15, () -> g.model() != null && !g.isLayoutRunning());
    List<String> titles = onFx(() -> g.model().nodes().stream().map(GraphPane::labelForTest).sorted().toList());
    assertTrue(titles.containsAll(List.of("Alpha", "Beta Two", "Gamma", "Ext", "Missing (missing)", "Nowhere:Thing (vault not open)"))
        || titles.containsAll(List.of("Alpha", "Beta Two", "Gamma", "Ext", "Missing (missing)")), titles.toString());
    assertTrue(onFx(() -> g.model().edges().size()) >= 4);
    runFx(g::focus);
    waitFor(5, () -> h.window().currentContext() == UiContext.GRAPH);
    double s0 = onFx(g::scale);
    run("graph.zoomIn");
    assertTrue(onFx(g::scale) > s0);
    double[] t0 = onFx(g::translation);
    String pan = "{\"proto\":\"skrib-ipc\",\"v\":1,\"type\":\"gesture\",\"seq\":%d,\"t\":%d,\"gesture\":\"pinch_pan\",\"phase\":\"%s\",\"value\":0,"
        + "\"confidence\":0.9,\"dx\":%s,\"dy\":0}";
    var svc = onFx(() -> h.window().gestures().service());
    svc.injectForTest(String.format(pan, ++seq, 100, "start", "0"));
    svc.injectForTest(String.format(pan, ++seq, 133, "update", "0.2"));
    waitFor(5, () -> g.translation()[0] > t0[0] + 50);
    svc.injectForTest(String.format(pan, ++seq, 166, "end", "0.2"));
    runFx(() -> g.list().getItems().stream().filter(n -> n.title().equals("Gamma")).findFirst().ifPresent(n -> g.list().getSelectionModel().select(n)));
    runFx(g::focus);
    Path shots = Path.of(System.getProperty("skrib.uiShots", "target/ui-shots"));
    Files.createDirectories(shots);
    ImageIO.write(SwingFXUtils.fromFXImage(onFx(() -> h.scene().snapshot(null)), null), "png", shots.resolve("graph-light.png").toFile());
    run("context.open"); // gesture "select" / Enter on the selected node
    waitFor(10, () -> current().file().getFileName().toString().equals("Gamma.txt") && !onFx(() -> g.node().isVisible()));

    // tag chip opens the graph filtered by that tag
    runFx(() -> h.scene().getRoot().lookupAll(".tag-chip").stream().filter(n -> ((Button) n).getText().equals("#draft")).findFirst()
        .map(n -> (Button) n).ifPresent(Button::fire));
    waitFor(15, () -> g.node().isVisible() && g.model() != null && g.model().nodes().stream()
        .filter(n -> n.kind() == GraphModel.Kind.NOTE).map(GraphModel.Node::title).toList().equals(List.of("Gamma")));
  }
}
