package skrib.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static skrib.ui.SkribHarness.onFx;
import static skrib.ui.SkribHarness.runFx;
import static skrib.ui.SkribHarness.waitFor;

import java.nio.file.Files;
import java.nio.file.Path;
import javafx.geometry.Bounds;
import javafx.scene.Node;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.ScrollEvent;
import javafx.scene.web.WebView;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Editor must fill the centre pane (bug: WebView stuck at its 600 px default height). */
@Tag("ui")
class EditorLayoutUiTest {
  @TempDir Path tmp;
  SkribHarness h;

  @AfterEach
  void close() throws Exception {
    if (h != null) h.close();
  }

  private SkribHarness open() throws Exception {
    Path vault = Files.createDirectories(tmp.resolve("vault"));
    StringBuilder body = new StringBuilder();
    for (int i = 1; i <= 400; i++) body.append("<p>Line ").append(i).append("</p>");
    Files.writeString(vault.resolve("Long.html"), "<html><body>" + body + "<p id='last'>FINAL LINE</p></body></html>");
    h = SkribHarness.start(tmp, SkribHarness.json("{'schemaVersion':1,'vaultPath':'" + SkribHarness.path(vault)
        + "','recentNotes':['" + SkribHarness.path(vault.resolve("Long.html")) + "']}"));
    // schema-1 settings: migration turns the most recent note into a restored tab
    waitFor(20, () -> webView() != null && webView().isVisible() && h.stage.getTitle().contains("Long"));
    return h;
  }

  private Node cellWithText(String text) throws Exception {
    waitFor(10, () -> h.scene().getRoot().lookupAll(".tree-cell").stream()
        .anyMatch(n -> text.equals(((javafx.scene.control.TreeCell<?>) n).getText())));
    return onFx(() -> h.scene().getRoot().lookupAll(".tree-cell").stream()
        .filter(n -> text.equals(((javafx.scene.control.TreeCell<?>) n).getText())).findFirst().orElseThrow());
  }

  private WebView webView() {
    return onFx(() -> (WebView) h.scene().lookup(".web-view"));
  }

  /** Fraction of the editor pane's height covered by the WebView. */
  private double fill() {
    return onFx(() -> {
            WebView w = (WebView) h.scene().lookup(".web-view");
      Node tabContent = ((javafx.scene.control.TabPane) h.scene().lookup("#noteTabs")).getSelectionModel().getSelectedItem().getContent();
      Bounds p = tabContent.localToScene(tabContent.getLayoutBounds());
      Bounds b = w.localToScene(w.getLayoutBounds());
      double coveredBottom = Math.min(b.getMaxY(), p.getMaxY());
      return (coveredBottom - p.getMinY()) / p.getHeight();
    });
  }

  @Test
  void editorFillsPaneWhenResizedMaximizedAndSidebarHidden() throws Exception {
    open();
    waitFor(15, () -> webView() != null && webView().isVisible()
        && (Boolean) webView().getEngine().executeScript("!!document.getElementById('last')"));
    runFx(() -> { h.stage.setWidth(1000); h.stage.setHeight(680); });
    h.screenshot("editor-1000x680");
    assertTrue(fill() > 0.97, "editor fills pane at 1000x680, was " + fill());

    runFx(() -> { h.stage.setWidth(1400); h.stage.setHeight(1100); });
    waitFor(5, () -> fill() > 0.97);
    h.screenshot("editor-1400x1100");

    runFx(() -> h.stage.setMaximized(true));
    waitFor(5, () -> fill() > 0.97);
    h.screenshot("editor-maximized");

    runFx(() -> application.NoteApplication.current.run("view.toggleSidebar", skrib.actions.ActionRegistry.Source.MENU));
    waitFor(5, () -> fill() > 0.97);
    h.screenshot("editor-maximized-no-sidebar");
  }

  @Test
  void zoomShortcutsAndWheelFollowFocusAndKeepAppAndEditorIndependent() throws Exception {
    open();
    WebView editor = webView();
    Node search = onFx(() -> h.scene().lookup("#searchField"));
    Node status = onFx(() -> h.scene().lookup("#saveStatus"));
    double fullHeight = onFx(() -> status.localToScene(status.getLayoutBounds()).getMaxY());
    double searchHeight = onFx(() -> search.localToScene(search.getLayoutBounds()).getHeight());

    runFx(editor::requestFocus);
    waitFor(5, editor::isFocused);
    runFx(() -> zoomKey(editor, KeyCode.EQUALS, true)); // Ctrl+Plus on the main keyboard
    assertEquals(1.1, onFx(editor::getZoom), 0.001);
    assertEquals(searchHeight, onFx(() -> search.localToScene(search.getLayoutBounds()).getHeight()), 0.01);
    runFx(() -> zoomWheel(editor, -40, true));
    assertEquals(1.0, onFx(editor::getZoom), 0.001);
    runFx(() -> zoomKey(editor, KeyCode.ADD, false));
    assertEquals(1.1, onFx(editor::getZoom), 0.001);
    runFx(() -> zoomWheel(editor, 40, false));
    assertEquals(1.1, onFx(editor::getZoom), 0.001);

    runFx(search::requestFocus);
    waitFor(5, search::isFocused);
    runFx(() -> zoomWheel(search, 40, true));
    waitFor(5, () -> search.localToScene(search.getLayoutBounds()).getHeight() > searchHeight * 1.05);
    assertEquals(1.1, onFx(editor::getZoom), 0.001);
    assertEquals(fullHeight, onFx(() -> status.localToScene(status.getLayoutBounds()).getMaxY()), 5);
    assertTrue(fill() > 0.97);
    runFx(() -> zoomKey(search, KeyCode.MINUS, false));
    waitFor(5, () -> Math.abs(search.localToScene(search.getLayoutBounds()).getHeight() - searchHeight) < 0.01);

    runFx(() -> zoomKey(search, KeyCode.EQUALS, false));
    runFx(editor::requestFocus);
    waitFor(5, editor::isFocused);
    runFx(() -> zoomKey(editor, KeyCode.DIGIT0, false));
    assertEquals(1.0, onFx(editor::getZoom), 0.001);
    assertTrue(onFx(() -> search.localToScene(search.getLayoutBounds()).getHeight()) > searchHeight * 1.05);
    runFx(() -> application.NoteApplication.current.run("view.appZoomReset", skrib.actions.ActionRegistry.Source.MENU));
    waitFor(5, () -> Math.abs(search.localToScene(search.getLayoutBounds()).getHeight() - searchHeight) < 0.01);
  }

  private static void zoomKey(Node target, KeyCode key, boolean shift) {
    target.fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", key, shift, true, false, false));
  }

  private static void zoomWheel(Node target, double delta, boolean control) {
    target.fireEvent(new ScrollEvent(ScrollEvent.SCROLL, 0, 0, 0, 0, false, control, false, false, false, false,
        0, delta, 0, delta, ScrollEvent.HorizontalTextScrollUnits.NONE, 0,
        ScrollEvent.VerticalTextScrollUnits.NONE, 0, 0, null));
  }

  @Test
  void longDocumentScrollsToFinalLine() throws Exception {
    open();
    waitFor(15, () -> webView() != null && webView().isVisible());
    try {
      waitFor(10, () -> (Boolean) onFx(() -> webView().getEngine().executeScript("!!document.getElementById('last')")));
    } catch (Exception e) {
      throw new AssertionError("BODY=" + onFx(() -> webView().getEngine().executeScript(
          "document.documentElement.outerHTML.substring(0,300) + ' ... ' + document.body.innerHTML.slice(-200)")), e);
    }
    runFx(() -> webView().getEngine().executeScript("window.scrollTo(0, document.body.scrollHeight)"));
    waitFor(5, () -> (Boolean) onFx(() -> webView().getEngine().executeScript(
        "(function(){var r=document.getElementById('last').getBoundingClientRect();"
            + "return r.bottom <= window.innerHeight && r.top >= 0;})()")));
    h.screenshot("editor-scrolled-to-end");
  }
}
