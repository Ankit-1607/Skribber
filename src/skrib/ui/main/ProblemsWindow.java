package skrib.ui.main;

import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import javafx.stage.Window;
import skrib.links.LinkIndex;
import skrib.links.LinkRef;
import skrib.links.NoteKey;

/**
 * Broken-link view: unresolved and ambiguous links (optionally also informational entries:
 * duplicate titles and links into closed vaults). Non-modal; refreshed when the index changes.
 * Nothing is changed automatically: "Create note" goes through the normal confirmation.
 */
public final class ProblemsWindow {
  private final Stage stage = new Stage();
  private final TableView<LinkIndex.BrokenLink> table = new TableView<>();
  private final CheckBox all = new CheckBox("Also show duplicate titles and links to closed vaults");
  private final Label summary = new Label();
  private final LinkIndex index;
  private final java.util.function.Function<NoteKey, String> label;

  public ProblemsWindow(Window owner, ThemeManager theme, LinkIndex index, java.util.function.Function<NoteKey, String> label,
                        Consumer<NoteKey> openSource, BiConsumer<NoteKey, LinkRef> follow) {
    this.index = index;
    this.label = label;
    stage.initOwner(owner);
    stage.setTitle("Broken links");
    table.setId("problemsTable");
    table.setPlaceholder(new Label("No broken links."));
    TableColumn<LinkIndex.BrokenLink, String> src = new TableColumn<>("In note");
    src.setCellValueFactory(c -> new ReadOnlyStringWrapper(label.apply(c.getValue().from())));
    src.setPrefWidth(220);
    TableColumn<LinkIndex.BrokenLink, String> link = new TableColumn<>("Link");
    link.setCellValueFactory(c -> new ReadOnlyStringWrapper(c.getValue().ref().raw()));
    link.setPrefWidth(220);
    TableColumn<LinkIndex.BrokenLink, String> why = new TableColumn<>("Problem");
    why.setCellValueFactory(c -> new ReadOnlyStringWrapper(reason(c.getValue())));
    why.setPrefWidth(320);
    table.getColumns().add(src);
    table.getColumns().add(link);
    table.getColumns().add(why);
    table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
    all.setOnAction(e -> refresh());
    Button open = new Button("Open note");
    open.setOnAction(e -> {
      var b = table.getSelectionModel().getSelectedItem();
      if (b != null) openSource.accept(b.from());
    });
    Button fix = new Button("Follow / create…");
    fix.setOnAction(e -> {
      var b = table.getSelectionModel().getSelectedItem();
      if (b != null) follow.accept(b.from(), b.ref());
    });
    open.disableProperty().bind(table.getSelectionModel().selectedItemProperty().isNull());
    fix.disableProperty().bind(table.getSelectionModel().selectedItemProperty().isNull());
    table.setOnKeyPressed(e -> {
      if (e.getCode() == KeyCode.ENTER) open.fire();
    });
    Region gap = new Region();
    HBox.setHgrow(gap, Priority.ALWAYS);
    HBox buttons = new HBox(8, summary, gap, open, fix);
    buttons.setAlignment(Pos.CENTER_LEFT);
    VBox box = new VBox(8, all, table, buttons);
    VBox.setVgrow(table, Priority.ALWAYS);
    box.setPadding(new Insets(10));
    Scene scene = new Scene(box, 820, 460);
    scene.setOnKeyPressed(e -> {
      if (e.getCode() == KeyCode.ESCAPE) stage.hide();
    });
    stage.setScene(scene);
    theme.style(scene);
  }

  private String reason(LinkIndex.BrokenLink b) {
    return switch (b.reason()) {
      case UNRESOLVED -> "No note with this name" + (b.ref().vaultName() == null ? "" : " in vault \"" + b.ref().vaultName() + "\"");
      case AMBIGUOUS -> b.candidates().size() + " notes match equally: " + names(b.candidates()) + " — use [[folder/name]]";
      case AMBIGUOUS_VAULT -> "More than one open vault is named \"" + b.ref().vaultName() + "\"";
      case DUPLICATE_TITLE -> "Works, but " + (b.candidates().size() + 1) + " notes share this title (closest one is used)";
      case VAULT_NOT_OPEN -> "Vault \"" + b.ref().vaultName() + "\" is not open (resolves when it is opened)";
    };
  }

  private String names(List<NoteKey> keys) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < keys.size() && i < 3; i++) sb.append(i > 0 ? ", " : "").append(keys.get(i).relPath());
    if (keys.size() > 3) sb.append(", …");
    return sb.toString();
  }

  public void show() {
    refresh();
    stage.show();
    stage.toFront();
  }

  public boolean isShowing() { return stage.isShowing(); }

  public Stage stage() { return stage; }

  public TableView<LinkIndex.BrokenLink> table() { return table; }

  public void refresh() {
    List<LinkIndex.BrokenLink> rows = index.problems().stream().filter(b -> all.isSelected() || b.isBroken())
        .sorted(java.util.Comparator.comparing((LinkIndex.BrokenLink b) -> label.apply(b.from()).toLowerCase(java.util.Locale.ROOT))).toList();
    var sel = table.getSelectionModel().getSelectedItem();
    table.getItems().setAll(rows);
    if (sel != null) table.getSelectionModel().select(sel);
    long broken = rows.stream().filter(LinkIndex.BrokenLink::isBroken).count();
    summary.setText(broken + " broken link" + (broken == 1 ? "" : "s") + (all.isSelected() ? ", " + (rows.size() - broken) + " notices" : ""));
  }
}
