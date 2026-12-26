package skrib.ui.main;

import java.nio.file.Path;
import javafx.beans.property.ReadOnlyBooleanProperty;
import javafx.beans.property.ReadOnlyIntegerProperty;
import javafx.beans.property.ReadOnlyStringProperty;
import javafx.scene.Node;
import skrib.editor.EditorHost;
import skrib.editor.NoteEditor;

/** Adapts the WebView {@link NoteEditor} to the tab's {@link EditorView}. */
public final class NoteEditorView implements EditorView {
  private final NoteEditor editor;

  public NoteEditorView(EditorHost host) {
    editor = new NoteEditor(host);
  }

  public NoteEditor editor() { return editor; }

  @Override public Node node() { return editor; }

  @Override public void load(String content, boolean plainText, Path noteFile, Path vaultRoot) {
    editor.load(content, plainText ? NoteEditor.Kind.TEXT : NoteEditor.Kind.HTML, noteFile, vaultRoot);
  }

  @Override public ReadOnlyBooleanProperty readyProperty() { return editor.readyProperty(); }

  @Override public String getContent() { return editor.getContent(); }

  @Override public ReadOnlyBooleanProperty dirtyProperty() { return editor.dirtyProperty(); }

  @Override public long version() { return editor.version(); }

  @Override public void markSaved(long version) { editor.markSaved(version); }

  @Override public ReadOnlyIntegerProperty wordCountProperty() { return editor.wordCountProperty(); }

  @Override public void setZoom(double z) { editor.setZoom(z); }

  @Override public double getZoom() { return editor.getZoom(); }

  @Override public void scrollBy(double px) { editor.scrollBy(px); }

  @Override public double scrollFraction() { return editor.scrollFraction(); }

  @Override public boolean isAtEnd() { return editor.isAtEnd(); }

  @Override public void setDark(boolean dark) { editor.setDark(dark); }

  @Override public void showFind(boolean replace) { editor.showFind(replace); }

  @Override public void focusEditor() { editor.focusEditor(); }

  @Override public void markRecovered() { editor.markRecovered(); }

  @Override public void insertInternalLink(String target, String display) { editor.insertInternalLink(target, display); }

  @Override public void editInternalLink() { editor.command(skrib.editor.EditorCommand.LINK); }

  @Override public boolean reveal(String kind, String value) { return editor.reveal(kind, value); }

  @Override public boolean isReadOnly() { return editor.isReadOnly(); }

  @Override public ReadOnlyStringProperty bannerProperty() { return editor.bannerProperty(); }
}
