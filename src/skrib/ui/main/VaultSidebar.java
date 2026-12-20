package skrib.ui.main;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import javafx.geometry.Orientation;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.MenuItem;
import javafx.scene.control.SeparatorMenuItem;
import javafx.scene.control.SplitPane;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Tooltip;
import javafx.scene.control.TreeCell;
import javafx.scene.control.TreeItem;
import javafx.scene.control.TreeView;
import javafx.scene.input.KeyCode;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import skrib.notes.NoteIndex;
import skrib.workspace.Workspace;

/**
 * Left sidebar: open vaults (with status), the active vault's notes tree, and scoped search.
 * Pure view - it reports user intents through callbacks and holds no file-system logic.
 */
public final class VaultSidebar {
  /** Callbacks implemented by the main window. */
  public interface Listener {
    void vaultSelected(Workspace.Vault v);
    void vaultMenu(Workspace.Vault v, String command); // close | locate | rename | reveal
    void openVaultRequested();
    void noteActivated(Path note, boolean newTab);
    void searchChanged(String query, boolean allVaults);
    void searchHitActivated(NoteIndex.SearchHit hit);
    void treeExpansionChanged(Workspace.Vault v);
    void treeContextMenu(Path item, ContextMenu menu);
  }

  private final VBox root = new VBox();
  final ListView<Workspace.Vault> vaultList = new ListView<>();
  final TreeView<Path> tree = new TreeView<>();
  final ListView<NoteIndex.SearchHit> results = new ListView<>();
  final TextField search = new TextField();
  private final ToggleButton scopeVault = new ToggleButton("This vault");
  private final ToggleButton scopeAll = new ToggleButton("All vaults");
  private final Label notesHeader = new Label("NOTES");
  private final Label empty = new Label();
  private final Map<Path, TreeItem<Path>> items = new HashMap<>();
  private final Listener listener;
  private Workspace.Vault shownVault;
  private boolean suppress;
  private Predicate<Path> pinned = p -> false;
  private Function<Workspace.Vault, String> vaultColor = v -> "#888";
  private Function<Path, String> hitLabel = p -> p.getFileName().toString();

  public VaultSidebar(Listener listener) {
    this.listener = listener;
    root.getStyleClass().add("sidebar");

    // ---- vaults
    Label vaultsHeader = new Label("VAULTS");
    vaultsHeader.getStyleClass().add("sidebar-header");
    javafx.scene.control.Button add = new javafx.scene.control.Button();
    add.setGraphic(Icons.icon(Icons.PLUS, 12));
    add.getStyleClass().add("tool-button");
    add.setTooltip(new Tooltip("Open another vault"));
    add.setAccessibleText("Open vault");
    add.setOnAction(e -> listener.openVaultRequested());
    Region gap = new Region();
    HBox.setHgrow(gap, Priority.ALWAYS);
    HBox vaultBar = new HBox(vaultsHeader, gap, add);
    vaultBar.setAlignment(Pos.CENTER_LEFT);
    vaultList.setAccessibleText("Open vaults");
    vaultList.setId("vaultList");
    vaultList.setCellFactory(lv -> new VaultCell());
    vaultList.getSelectionModel().selectedItemProperty().addListener((o, a, v) -> {
      if (!suppress && v != null) listener.vaultSelected(v);
    });
    VBox vaultBox = new VBox(vaultBar, vaultList);
    VBox.setVgrow(vaultList, Priority.ALWAYS);
    vaultBox.setMinHeight(70);

    // ---- search + notes
    notesHeader.getStyleClass().add("sidebar-header");
    search.setPromptText("Search notes (Ctrl+F)");
    search.setAccessibleText("Search notes");
    search.getStyleClass().add("search-field");
    search.setId("searchField");
    ToggleGroup scope = new ToggleGroup();
    scopeVault.setToggleGroup(scope);
    scopeAll.setToggleGroup(scope);
    scopeVault.setSelected(true);
    scope.selectedToggleProperty().addListener((o, a, b) -> {
      if (b == null) a.setSelected(true);
      else fireSearch();
    });
    scopeVault.setTooltip(new Tooltip("Search only the active vault"));
    scopeAll.setTooltip(new Tooltip("Search every open vault"));
    HBox scopeBox = new HBox(scopeVault, scopeAll);
    scopeBox.getStyleClass().add("scope-toggle");
    search.textProperty().addListener((o, a, b) -> fireSearch());
    search.setOnKeyPressed(e -> {
      if (e.getCode() == KeyCode.ESCAPE) clearSearch();
      if (e.getCode() == KeyCode.DOWN && results.isVisible() && !results.getItems().isEmpty()) {
        results.requestFocus();
        results.getSelectionModel().selectFirst();
      }
      if (e.getCode() == KeyCode.ENTER && results.isVisible() && !results.getItems().isEmpty()) {
        activateFirstResult();
      }
    });
    VBox searchBox = new VBox(4, search, scopeBox);
    searchBox.setStyle("-fx-padding: 6 8 6 8;");

    tree.setShowRoot(false);
    tree.setId("notesTree");
    tree.setAccessibleText("Notes");
    tree.setCellFactory(tv -> new NoteCell());
    tree.setOnMouseClicked(e -> {
      if (e.getButton() != MouseButton.PRIMARY) return;
      Path p = selectedPath();
      if (p != null && !Files.isDirectory(p)) listener.noteActivated(p, e.isShortcutDown());
    });
    tree.setOnKeyPressed(e -> {
      Path p = selectedPath();
      if (e.getCode() == KeyCode.ENTER && p != null && !Files.isDirectory(p)) listener.noteActivated(p, e.isShortcutDown());
    });
    ContextMenu treeMenu = new ContextMenu();
    tree.setContextMenu(treeMenu);
    treeMenu.setOnShowing(e -> listener.treeContextMenu(selectedPath(), treeMenu));

    results.setId("searchResults");
    results.setAccessibleText("Search results");
    results.setVisible(false);
    results.setCellFactory(lv -> new ListCell<>() {
      @Override protected void updateItem(NoteIndex.SearchHit h, boolean emptyCell) {
        super.updateItem(h, emptyCell);
        if (emptyCell || h == null) {
          setText(null);
          return;
        }
        setText(hitLabel.apply(h.path()) + (h.snippet().isEmpty() ? "" : "\n   " + h.snippet()));
        setAccessibleText(getText());
      }
    });
    results.setOnMouseClicked(e -> {
      var h = results.getSelectionModel().getSelectedItem();
      if (h != null) listener.searchHitActivated(h);
    });
    results.setOnKeyPressed(e -> {
      var h = results.getSelectionModel().getSelectedItem();
      if (e.getCode() == KeyCode.ENTER && h != null) listener.searchHitActivated(h);
      if (e.getCode() == KeyCode.ESCAPE) clearSearch();
    });
    empty.getStyleClass().add("hint");
    empty.setWrapText(true);
    StackPane notesStack = new StackPane(tree, results, empty);
    VBox.setVgrow(notesStack, Priority.ALWAYS);
    VBox notesBox = new VBox(notesHeader, searchBox, notesStack);

    SplitPane split = new SplitPane(vaultBox, notesBox);
    split.setOrientation(Orientation.VERTICAL);
    split.setDividerPositions(0.22);
    SplitPane.setResizableWithParent(vaultBox, false);
    VBox.setVgrow(split, Priority.ALWAYS);
    root.getChildren().add(split);
    root.setMinWidth(160);
    showEmpty("No vault open.\nUse the + button or Vault › Open Vault… to add a folder of notes.");
  }

  public Node node() { return root; }

  public ListView<Workspace.Vault> vaultListNode() { return vaultList; }

  public TreeView<Path> treeNode() { return tree; }

  public ListView<NoteIndex.SearchHit> resultsNode() { return results; }

  public TextField searchNode() { return search; }

  public void setPinnedPredicate(Predicate<Path> p) { pinned = p; }

  public void setVaultColors(Function<Workspace.Vault, String> f) { vaultColor = f; }

  public void setHitLabel(Function<Path, String> f) { hitLabel = f; }

  // ------------------------------------------------------------------ vaults
  public void setVaults(List<Workspace.Vault> vaults, Workspace.Vault active) {
    suppress = true;
    vaultList.getItems().setAll(vaults);
    vaultList.getSelectionModel().select(active);
    suppress = false;
    vaultList.refresh();
    if (vaults.isEmpty()) {
      clearTree(null);
      clearSearchResults();
      showEmpty("No vault open.\nUse the + button or Vault › Open Vault… to add a folder of notes.");
    }
  }

  private final class VaultCell extends ListCell<Workspace.Vault> {
    VaultCell() {
      getStyleClass().add("vault-cell");
    }

    @Override protected void updateItem(Workspace.Vault v, boolean emptyCell) {
      super.updateItem(v, emptyCell);
      if (emptyCell || v == null) {
        setGraphic(null);
        setText(null);
        setContextMenu(null);
        return;
      }
      Region stripe = new Region();
      stripe.setMinWidth(4);
      stripe.setPrefWidth(4);
      stripe.setStyle("-fx-background-color: " + vaultColor.apply(v) + "; -fx-background-radius: 2;");
      Label name = new Label(v.name());
      name.getStyleClass().add("vault-name");
      Node icon = Icons.icon(v.status().usable() ? Icons.FOLDER : Icons.WARNING, 14);
      VBox text = new VBox(1, name);
      if (v.status() != Workspace.Status.AVAILABLE) {
        Label st = new Label(v.status().label + (v.status().usable() ? "" : " – right-click to locate"));
        st.getStyleClass().addAll("muted", v.status().usable() ? "muted" : "vault-status-warn");
        text.getChildren().add(st);
      }
      HBox box = new HBox(6, stripe, icon, text);
      box.setAlignment(Pos.CENTER_LEFT);
      setGraphic(box);
      setText(null);
      setTooltip(new Tooltip(v.root().toString() + "\n" + v.status().label));
      setAccessibleText("Vault " + v.name() + ", " + v.status().label);
      ContextMenu m = new ContextMenu();
      m.getItems().addAll(item("Rename display name…", v, "rename"), item("Show in Explorer", v, "reveal"));
      if (!v.status().usable()) m.getItems().add(item("Locate folder…", v, "locate"));
      m.getItems().addAll(new SeparatorMenuItem(), item("Close vault", v, "close"));
      setContextMenu(m);
    }

    private MenuItem item(String label, Workspace.Vault v, String cmd) {
      MenuItem mi = new MenuItem(label);
      mi.setOnAction(e -> listener.vaultMenu(v, cmd));
      return mi;
    }
  }

  // ------------------------------------------------------------------ tree
  /** Show {@code rootNode} (scan result) for {@code v}, restoring expansion and selection. */
  public void showTree(Workspace.Vault v, NoteIndex.Node rootNode, Set<String> expandedRel, Path select) {
    shownVault = v;
    items.clear();
    TreeItem<Path> r = build(rootNode, v.root(), expandedRel);
    r.setExpanded(true);
    suppress = true;
    tree.setRoot(r);
    suppress = false;
    notesHeader.setText("NOTES — " + v.name().toUpperCase());
    boolean none = rootNode.children().isEmpty();
    if (none) showEmpty("This vault has no notes yet.\nCreate one with File › New Skrib (Ctrl+N).");
    else showContent();
    if (select != null) select(select);
  }

  public void showUnavailable(Workspace.Vault v) {
    clearTree(v);
    showEmpty(v.name() + ": " + v.status().label + ".\n" + v.root() + "\n\nRight-click the vault to locate the folder or close it.");
  }

  public void showLoading(Workspace.Vault v) {
    clearTree(v);
    showEmpty("Loading notes…");
  }

  private void clearTree(Workspace.Vault v) {
    shownVault = v;
    items.clear();
    suppress = true;
    tree.setRoot(null);
    suppress = false;
    notesHeader.setText(v == null ? "NOTES" : "NOTES — " + v.name().toUpperCase());
  }

  public Workspace.Vault shownVault() { return shownVault; }

  private TreeItem<Path> build(NoteIndex.Node node, Path vaultRoot, Set<String> expandedRel) {
    TreeItem<Path> item = new TreeItem<>(node.path());
    items.put(node.path(), item);
    if (expandedRel.contains(rel(vaultRoot, node.path()))) item.setExpanded(true);
    item.expandedProperty().addListener((o, a, b) -> {
      if (!suppress && shownVault != null) listener.treeExpansionChanged(shownVault);
    });
    for (NoteIndex.Node c : node.children()) item.getChildren().add(build(c, vaultRoot, expandedRel));
    return item;
  }

  static String rel(Path root, Path p) {
    return root.relativize(p).toString().replace('\\', '/');
  }

  /** Vault-relative paths of expanded folders. */
  public Set<String> expandedFolders() {
    Set<String> out = new HashSet<>();
    if (shownVault == null) return out;
    items.forEach((p, it) -> {
      if (it.isExpanded() && it != tree.getRoot() && !it.isLeaf()) out.add(rel(shownVault.root(), p));
    });
    return out;
  }

  public void select(Path p) {
    TreeItem<Path> item = find(p);
    if (item == null) return;
    for (TreeItem<Path> parent = item.getParent(); parent != null; parent = parent.getParent()) parent.setExpanded(true);
    suppress = true;
    tree.getSelectionModel().select(item);
    int row = tree.getRow(item);
    if (row >= 0) tree.scrollTo(Math.max(0, row - 3));
    suppress = false;
  }

  private TreeItem<Path> find(Path p) {
    TreeItem<Path> it = items.get(p);
    if (it != null) return it;
    String k = Workspace.key(p);
    for (var e : items.entrySet()) {
      if (Workspace.key(e.getKey()).equals(k)) return e.getValue();
    }
    return null;
  }

  public Path selectedPath() {
    TreeItem<Path> item = tree.getSelectionModel().getSelectedItem();
    return item == null ? null : item.getValue();
  }

  /** Move the tree selection by {@code delta} visible rows (gesture / keyboard navigation). */
  public void moveSelection(int delta) {
    int i = tree.getSelectionModel().getSelectedIndex();
    int n = tree.getExpandedItemCount();
    if (n == 0) return;
    int next = Math.max(0, Math.min(n - 1, (i < 0 ? 0 : i + delta)));
    tree.getSelectionModel().select(next);
    tree.scrollTo(Math.max(0, next - 3));
  }

  /**
   * Activate the selected tree row, like Enter: open a note, expand/collapse a folder
   * (gesture "select" / keyboard equivalent Enter). Returns false if nothing is selected.
   */
  public boolean activateSelection() {
    TreeItem<Path> item = tree.getSelectionModel().getSelectedItem();
    if (item == null || item.getValue() == null) return false;
    if (Files.isDirectory(item.getValue())) item.setExpanded(!item.isExpanded());
    else listener.noteActivated(item.getValue(), false);
    return true;
  }

  /** Open the selected search hit (Enter equivalent). */
  public boolean activateResult() {
    var h = results.getSelectionModel().getSelectedItem();
    if (h == null) return false;
    listener.searchHitActivated(h);
    return true;
  }

  public void activateFirstResult() {
    if (results.isVisible() && !results.getItems().isEmpty()) listener.searchHitActivated(results.getItems().getFirst());
  }

  /** Make the focused vault row the active vault (Enter/click equivalent). */
  public boolean activateFocusedVault() {
    int i = vaultList.getFocusModel().getFocusedIndex();
    if (i < 0 || i >= vaultList.getItems().size()) return false;
    vaultList.getSelectionModel().select(i);
    return true;
  }

  public void refreshCells() {
    tree.refresh();
    vaultList.refresh();
  }

  private final class NoteCell extends TreeCell<Path> {
    @Override protected void updateItem(Path p, boolean emptyCell) {
      super.updateItem(p, emptyCell);
      getStyleClass().removeAll("folder-cell", "pinned-cell");
      if (emptyCell || p == null) {
        setText(null);
        setGraphic(null);
        return;
      }
      boolean dir = Files.isDirectory(p);
      boolean pin = !dir && pinned.test(p);
      String name = p.getFileName().toString();
      setText((pin ? "★ " : "") + name);
      setGraphic(Icons.icon(dir ? Icons.FOLDER : Icons.NOTE, 13));
      if (dir) getStyleClass().add("folder-cell");
      if (pin) getStyleClass().add("pinned-cell");
      setAccessibleText((dir ? "Folder " : "Note ") + name + (pin ? ", favourite" : ""));
    }
  }

  // ------------------------------------------------------------------ search
  private void fireSearch() {
    listener.searchChanged(search.getText() == null ? "" : search.getText().strip(), scopeAll.isSelected());
  }

  public boolean searchAllVaults() { return scopeAll.isSelected(); }

  public void setSearchAllVaults(boolean all) {
    (all ? scopeAll : scopeVault).setSelected(true);
  }

  public void showResults(List<NoteIndex.SearchHit> hits, String query) {
    results.getItems().setAll(hits);
    results.setPlaceholder(new Label("No notes match \"" + query + "\""));
    results.setVisible(true);
    tree.setVisible(false);
    empty.setVisible(false);
  }

  public void clearSearch() {
    search.clear();
    clearSearchResults();
  }

  public void clearSearchResults() {
    results.getItems().clear();
    results.setVisible(false);
    showContent();
  }

  public void focusSearch() {
    search.requestFocus();
    search.selectAll();
  }

  public boolean isSearching() { return results.isVisible(); }

  public void moveResultSelection(int delta) {
    int n = results.getItems().size();
    if (n == 0) return;
    int i = results.getSelectionModel().getSelectedIndex();
    int next = Math.max(0, Math.min(n - 1, i < 0 ? 0 : i + delta));
    results.getSelectionModel().select(next);
    results.scrollTo(Math.max(0, next - 3));
  }

  public NoteIndex.SearchHit selectedHit() { return results.getSelectionModel().getSelectedItem(); }

  private void showEmpty(String text) {
    empty.setText(text);
    empty.setVisible(true);
    tree.setVisible(false);
    if (!results.isVisible()) results.setVisible(false);
  }

  private void showContent() {
    boolean hasTree = tree.getRoot() != null && !tree.getRoot().getChildren().isEmpty();
    empty.setVisible(!hasTree && !results.isVisible());
    tree.setVisible(hasTree && !results.isVisible());
  }

}
