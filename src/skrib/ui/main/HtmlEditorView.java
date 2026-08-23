package skrib.ui.main;

import java.nio.file.Path;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyBooleanProperty;
import javafx.beans.property.ReadOnlyBooleanWrapper;
import javafx.beans.property.ReadOnlyIntegerProperty;
import javafx.beans.property.ReadOnlyIntegerWrapper;
import javafx.beans.property.ReadOnlyStringProperty;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.scene.Node;
import javafx.scene.control.TextArea;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.web.HTMLEditor;
import javafx.scene.web.WebView;
import skrib.notes.HtmlText;

/**
 * Interim editor: JavaFX HTMLEditor for HTML notes (with the full-height fix) and a TextArea for
 * plain-text notes. Replaced by the custom WebView note editor; kept small on purpose.
 */
final class HtmlEditorView implements EditorView {
  private final StackPane root = new StackPane();
  private final HTMLEditor html = new HTMLEditor();
  private final TextArea text = new TextArea();
  private final ReadOnlyBooleanWrapper ready = new ReadOnlyBooleanWrapper(false);
  private final ReadOnlyBooleanWrapper dirty = new ReadOnlyBooleanWrapper(false);
  private final ReadOnlyIntegerWrapper words = new ReadOnlyIntegerWrapper(0);
  private final ReadOnlyStringWrapper banner = new ReadOnlyStringWrapper("");
  private boolean plain;
  private long version;
  private double zoom = 1.0;

  HtmlEditorView() {
    root.getChildren().addAll(html, text);
    text.setWrapText(true);
    html.setVisible(false);
    text.setVisible(false);
    html.skinProperty().addListener((o, a, b) -> Platform.runLater(this::fill));
    html.addEventFilter(KeyEvent.KEY_TYPED, e -> edited());
    html.addEventFilter(KeyEvent.KEY_PRESSED, e -> {
      switch (e.getCode()) {
        case BACK_SPACE, DELETE, ENTER, TAB -> edited();
        default -> {
          if (e.isShortcutDown() && "VXZYBIU".indexOf(e.getCode().getChar().isEmpty() ? ' ' : e.getCode().getChar().charAt(0)) >= 0) edited();
        }
      }
    });
    html.addEventFilter(javafx.scene.input.MouseEvent.MOUSE_RELEASED, e -> {
      if (!(e.getTarget() instanceof Node n) || !inside(n, WebView.class)) edited();
    });
    text.textProperty().addListener((o, a, b) -> {
      if (ready.get()) edited();
    });
  }

  private static boolean inside(Node n, Class<?> t) {
    for (Node p = n; p != null; p = p.getParent()) if (t.isInstance(p)) return true;
    return false;
  }

  private void fill() {
    WebView w = webView();
    if (w == null) return;
    GridPane.setVgrow(w, Priority.ALWAYS);
    GridPane.setHgrow(w, Priority.ALWAYS);
    w.setMinHeight(0);
    w.setPrefHeight(100);
    w.setMaxHeight(Double.MAX_VALUE);
    w.setZoom(zoom);
  }

  private WebView webView() {
    return (WebView) html.lookup("WebView");
  }

  private void edited() {
    version++;
    dirty.set(true);
    Platform.runLater(this::count);
  }

  private void count() {
    words.set(plain ? HtmlText.wordCount(HtmlText.escape(text.getText())) : HtmlText.wordCount(html.getHtmlText()));
  }

  @Override public Node node() { return root; }

  @Override public void load(String content, boolean plainText, Path noteFile, Path vaultRoot) {
    ready.set(false);
    plain = plainText;
    if (plain) {
      text.setText(content);
    } else {
      html.setHtmlText(content);
    }
    html.setVisible(!plain);
    text.setVisible(plain);
    dirty.set(false);
    version++;
    Platform.runLater(() -> {
      fill();
      count();
      ready.set(true);
    });
  }

  @Override public ReadOnlyBooleanProperty readyProperty() { return ready.getReadOnlyProperty(); }

  @Override public String getContent() { return plain ? text.getText() : html.getHtmlText(); }

  @Override public ReadOnlyBooleanProperty dirtyProperty() { return dirty.getReadOnlyProperty(); }

  @Override public long version() { return version; }

  @Override public void markSaved(long v) {
    if (v == version) dirty.set(false);
  }

  @Override public ReadOnlyIntegerProperty wordCountProperty() { return words.getReadOnlyProperty(); }

  @Override public void setZoom(double z) {
    zoom = z;
    WebView w = webView();
    if (w != null) w.setZoom(z);
    text.setStyle("-fx-font-size: " + (z * 1.0) + "em;");
  }

  @Override public double getZoom() { return zoom; }

  @Override public void scrollBy(double px) {
    if (plain) {
      text.setScrollTop(text.getScrollTop() + px);
      return;
    }
    WebView w = webView();
    if (w != null) w.getEngine().executeScript("window.scrollBy(0," + Math.round(px) + ")");
  }

  @Override public double scrollFraction() {
    WebView w = webView();
    if (plain || w == null) return 0;
    Object r = w.getEngine().executeScript("(function(){var h=document.body.scrollHeight-window.innerHeight;return h>0?window.scrollY/h:1;})()");
    return r instanceof Number n ? n.doubleValue() : 0;
  }

  @Override public boolean isAtEnd() { return scrollFraction() >= 0.999; }

  @Override public void setDark(boolean dark) { }

  @Override public void showFind(boolean replace) { }

  @Override public void focusEditor() {
    if (plain) text.requestFocus();
    else html.requestFocus();
  }

  @Override public void insertInternalLink(String target, String display) { }

  @Override public boolean isReadOnly() { return false; }

  @Override public ReadOnlyStringProperty bannerProperty() { return banner.getReadOnlyProperty(); }
}
