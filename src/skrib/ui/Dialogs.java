package skrib.ui;

import java.util.Optional;
import javafx.scene.control.Alert;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.TextInputDialog;
import javafx.stage.Window;

/** Small helpers so every dialog has an owner (centred, modal to the main window, focusable). */
public final class Dialogs {
  public static final ButtonType SAVE = new ButtonType("Save", ButtonBar.ButtonData.YES);
  public static final ButtonType DISCARD = new ButtonType("Don't save", ButtonBar.ButtonData.NO);

  private Dialogs() {}

  private static void own(Dialog<?> d, Window owner, String title) {
    if (owner != null) d.initOwner(owner);
    d.setTitle(title);
    d.setHeaderText(null);
  }

  public static void error(Window owner, String title, String message) {
    Alert a = new Alert(Alert.AlertType.ERROR, message, ButtonType.OK);
    own(a, owner, title);
    a.showAndWait();
  }

  public static void info(Window owner, String title, String message) {
    Alert a = new Alert(Alert.AlertType.INFORMATION, message, ButtonType.OK);
    own(a, owner, title);
    a.showAndWait();
  }

  public static boolean confirm(Window owner, String title, String message, String okLabel) {
    ButtonType ok = new ButtonType(okLabel, ButtonBar.ButtonData.OK_DONE);
    Alert a = new Alert(Alert.AlertType.CONFIRMATION, message, ok, ButtonType.CANCEL);
    own(a, owner, title);
    ((javafx.scene.control.Button) a.getDialogPane().lookupButton(ButtonType.CANCEL)).setDefaultButton(true);
    ((javafx.scene.control.Button) a.getDialogPane().lookupButton(ok)).setDefaultButton(false);
    return a.showAndWait().filter(b -> b == ok).isPresent();
  }

  /** Save / Don't save / Cancel. Empty = cancel. */
  public static Optional<ButtonType> unsavedChanges(Window owner, String noteName) {
    Alert a = new Alert(Alert.AlertType.CONFIRMATION, "Save changes to \"" + noteName + "\"?", SAVE, DISCARD, ButtonType.CANCEL);
    own(a, owner, "Unsaved changes");
    return a.showAndWait().filter(b -> b != ButtonType.CANCEL);
  }

  public static Optional<String> text(Window owner, String title, String header, String initial) {
    TextInputDialog d = new TextInputDialog(initial);
    own(d, owner, title);
    d.setHeaderText(header);
    return d.showAndWait().map(String::trim);
  }
}
