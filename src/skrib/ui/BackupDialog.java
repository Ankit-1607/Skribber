package skrib.ui;

import java.nio.file.Path;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import javafx.collections.FXCollections;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.TextArea;
import javafx.scene.layout.HBox;
import javafx.stage.Window;
import skrib.notes.BackupManager;
import skrib.notes.HtmlText;

/** Lists backups of the current note with a text preview; returns the one to restore. */
public final class BackupDialog {
  private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

  private BackupDialog() {}

  public static Optional<BackupManager.Backup> show(Window owner, Path note, List<BackupManager.Backup> backups, BackupManager bm) {
    Dialog<ButtonType> d = new Dialog<>();
    d.initOwner(owner);
    d.setTitle("Restore \"" + note.getFileName() + "\" from backup");
    ButtonType restore = new ButtonType("Restore selected", ButtonBar.ButtonData.OK_DONE);
    d.getDialogPane().getButtonTypes().addAll(restore, ButtonType.CANCEL);
    ListView<BackupManager.Backup> list = new ListView<>(FXCollections.observableArrayList(backups));
    list.setCellFactory(v -> new ListCell<>() {
      @Override protected void updateItem(BackupManager.Backup b, boolean empty) {
        super.updateItem(b, empty);
        setText(empty || b == null ? null : FMT.format(b.time()) + "  (" + Math.max(1, b.size() / 1024) + " KB)");
      }
    });
    TextArea preview = new TextArea();
    preview.setEditable(false);
    preview.setWrapText(true);
    list.getSelectionModel().selectedItemProperty().addListener((o, a, b) -> {
      try {
        preview.setText(b == null ? "" : HtmlText.toPlainText(bm.read(b)));
      } catch (Exception e) {
        preview.setText("(cannot read backup: " + e.getMessage() + ")");
      }
    });
    d.getDialogPane().lookupButton(restore).disableProperty().bind(list.getSelectionModel().selectedItemProperty().isNull());
    HBox box = new HBox(10, list, preview);
    box.setPrefSize(720, 380);
    d.getDialogPane().setContent(box);
    if (!backups.isEmpty()) list.getSelectionModel().select(0);
    return d.showAndWait().filter(b -> b == restore).map(b -> list.getSelectionModel().getSelectedItem());
  }
}
