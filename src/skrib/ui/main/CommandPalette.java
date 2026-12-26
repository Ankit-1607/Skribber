package skrib.ui.main;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.TextField;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Popup;
import javafx.stage.Window;

/**
 * Keyboard-first picker used for the command palette (actions) and the quick switcher (notes):
 * type to filter, Up/Down to move, Enter to run, Esc to close. Each row shows a primary label, a
 * secondary text (category / vault › path) and an optional hint (shortcut).
 */
public final class CommandPalette<T> {
  public record Row(String primary, String secondary, String hint) {}

  private final Popup popup = new Popup();
  private final TextField field = new TextField();
  private final ListView<T> list = new ListView<>();
  private final Function<String, List<T>> provider;
  private final Function<T, Row> rows;
  private final Consumer<T> onPick;

  public CommandPalette(String prompt, Function<String, List<T>> provider, Function<T, Row> rows, Consumer<T> onPick) {
    this.provider = provider;
    this.rows = rows;
    this.onPick = onPick;
    field.setPromptText(prompt);
    field.setAccessibleText(prompt);
    list.setAccessibleText("Results");
    list.setPrefHeight(320);
    list.setFocusTraversable(false);
    list.setCellFactory(lv -> new ListCell<>() {
      @Override protected void updateItem(T item, boolean empty) {
        super.updateItem(item, empty);
        if (empty || item == null) {
          setGraphic(null);
          setText(null);
          return;
        }
        Row r = rows.apply(item);
        Label p = new Label(r.primary());
        Label s = new Label(r.secondary() == null ? "" : r.secondary());
        s.getStyleClass().add("palette-category");
        Label h = new Label(r.hint() == null ? "" : r.hint());
        h.getStyleClass().add("palette-shortcut");
        Region gap = new Region();
        HBox.setHgrow(gap, Priority.ALWAYS);
        HBox box = new HBox(8, new VBox(1, p, s), gap, h);
        box.setAlignment(Pos.CENTER_LEFT);
        setGraphic(box);
        setText(null);
        setAccessibleText(r.primary() + (r.secondary() == null ? "" : ", " + r.secondary()) + (r.hint() == null || r.hint().isEmpty() ? "" : ", " + r.hint()));
      }
    });
    VBox box = new VBox(field, list);
    box.getStyleClass().add("palette");
    box.setPrefWidth(560);
    popup.getContent().add(box);
    popup.setAutoHide(true);
    popup.setHideOnEscape(true);
    field.textProperty().addListener((o, a, b) -> refresh());
    field.addEventFilter(KeyEvent.KEY_PRESSED, e -> {
      int i = list.getSelectionModel().getSelectedIndex();
      if (e.getCode() == KeyCode.DOWN) {
        list.getSelectionModel().select(Math.min(list.getItems().size() - 1, i + 1));
        list.scrollTo(Math.max(0, list.getSelectionModel().getSelectedIndex() - 3));
        e.consume();
      } else if (e.getCode() == KeyCode.UP) {
        list.getSelectionModel().select(Math.max(0, i - 1));
        list.scrollTo(Math.max(0, list.getSelectionModel().getSelectedIndex() - 3));
        e.consume();
      } else if (e.getCode() == KeyCode.ENTER) {
        pick();
        e.consume();
      } else if (e.getCode() == KeyCode.ESCAPE) {
        popup.hide();
        e.consume();
      }
    });
    list.setOnMouseClicked(e -> {
      if (e.getClickCount() >= 1) pick();
    });
  }

  private void refresh() {
    list.getItems().setAll(provider.apply(field.getText()));
    if (!list.getItems().isEmpty()) list.getSelectionModel().selectFirst();
  }

  private void pick() {
    T item = list.getSelectionModel().getSelectedItem();
    if (item == null) return;
    popup.hide();
    Platform.runLater(() -> onPick.accept(item));
  }

  public boolean isShowing() { return popup.isShowing(); }

  public void show(Window owner, String initialText) {
    field.setText(initialText == null ? "" : initialText);
    refresh();
    double w = 560;
    popup.show(owner, owner.getX() + (owner.getWidth() - w) / 2, owner.getY() + 80);
    field.requestFocus();
    field.end();
  }

  public void hide() { popup.hide(); }

  TextField field() { return field; }

  ListView<T> list() { return list; }
}
