package skrib.ui.main;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import javafx.scene.control.Label;
import javafx.scene.control.Tab;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import skrib.notes.NoteFiles;
import skrib.workspace.Workspace;

/**
 * One open note. Identity = (vault, canonical file). The header shows the vault name as text
 * (plus a coloured stripe - never colour alone), the note title and an unsaved marker.
 */
public final class NoteTab extends Tab {
  /** File size + modification time as last read/written by Skrib (external-change detection). */
  public record DiskStamp(long size, long modifiedMillis) {
    public static DiskStamp of(Path p) {
      try {
        BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class);
        return new DiskStamp(a.size(), a.lastModifiedTime().toMillis());
      } catch (Exception e) {
        return null;
      }
    }
  }

  private final Workspace.Vault vault;
  private Path file;
  private final EditorView editor;
  private final Label badge = new Label();
  private final Label title = new Label();
  private final Label dirtyMark = new Label("●");
  private final BorderPane content = new BorderPane();
  private DiskStamp stamp;
  private String saveStatus = "";
  /** Set while a save for this tab is in flight. */
  public boolean saving;
  /** The file changed on disk while this tab had unsaved edits (resolved on the next save). */
  public boolean externallyChanged;

  public NoteTab(Workspace.Vault vault, Path file, EditorView editor, String vaultColor) {
    this.vault = vault;
    this.file = file;
    this.editor = editor;
    badge.getStyleClass().add("tab-vault-badge");
    badge.setStyle("-fx-border-color: " + vaultColor + ";");
    dirtyMark.getStyleClass().add("tab-dirty");
    dirtyMark.visibleProperty().bind(editor.dirtyProperty());
    dirtyMark.managedProperty().bind(editor.dirtyProperty());
    dirtyMark.setAccessibleText("unsaved changes");
    HBox header = new HBox(5, badge, title, dirtyMark);
    header.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
    setGraphic(header);
    content.setCenter(editor.node());
    setContent(content);
    refreshLabels();
    editor.dirtyProperty().addListener((o, a, b) -> refreshLabels());
  }

  public Workspace.Vault vault() { return vault; }

  public Path file() { return file; }

  public EditorView editor() { return editor; }

  public boolean isDirty() { return editor.dirtyProperty().get(); }

  public String title() { return NoteFiles.title(file.getFileName().toString()); }

  /** Vault-relative path with '/' separators. */
  public String relPath() {
    return vault.root().relativize(file).toString().replace('\\', '/');
  }

  public DiskStamp stamp() { return stamp; }

  public void setStamp(DiskStamp s) { stamp = s; }

  public void setFile(Path newFile) {
    file = newFile;
    refreshLabels();
  }

  public BorderPane body() { return content; }

  public void setSaveStatus(String s) {
    saveStatus = s == null ? "" : s;
    refreshLabels();
  }

  public String saveStatus() { return saveStatus; }

  public void refreshLabels() {
    badge.setText(vault.name());
    title.setText(title());
    setText(null);
    String tip = vault.name() + " › " + relPath() + (isDirty() ? "\nUnsaved changes" : "")
        + (saveStatus.isEmpty() ? "" : "\n" + saveStatus);
    setTooltip(new Tooltip(tip));
    getGraphic().setAccessibleText(vault.name() + ", " + title() + (isDirty() ? ", unsaved" : ""));
  }

  /** Same note? (canonical comparison, case-insensitive on Windows via Workspace keys). */
  public boolean isFor(Path canonicalFile) {
    return Workspace.key(file).equals(Workspace.key(canonicalFile));
  }

}
