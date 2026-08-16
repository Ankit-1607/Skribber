package skrib.ui;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static skrib.ui.SkribHarness.onFx;
import static skrib.ui.SkribHarness.runFx;
import static skrib.ui.SkribHarness.waitFor;

import java.nio.file.Files;
import java.nio.file.Path;
import javafx.geometry.Bounds;
import javafx.scene.Node;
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
    waitFor(10, () -> h.scene().lookup(".tree-cell") != null);
    runFx(() -> { h.stage.toFront(); h.stage.requestFocus(); });
    new org.testfx.api.FxRobot().clickOn(cellWithText("Long.html"));
    try {
      waitFor(10, () -> h.stage.getTitle().contains("Long"));
    } catch (Exception e) {
      h.screenshot("debug-after-click");
      throw new AssertionError("title=" + onFx(() -> h.stage.getTitle()) + " stage=" + onFx(() -> h.stage.getX() + "," + h.stage.getY()
          + " " + h.stage.getWidth() + "x" + h.stage.getHeight()), e);
    }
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
      Node pane = h.scene().lookup("#editorPane");
      WebView w = (WebView) h.scene().lookup(".web-view");
      Bounds p = pane.localToScene(pane.getLayoutBounds());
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

    runFx(() -> ((javafx.scene.control.Button) h.scene().lookup("#toggleTreeViewButton")).fire());
    waitFor(5, () -> fill() > 0.97);
    h.screenshot("editor-maximized-no-sidebar");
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
