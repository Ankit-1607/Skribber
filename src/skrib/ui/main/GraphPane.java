package skrib.ui.main;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.VPos;
import javafx.scene.Node;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.CheckMenuItem;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.MenuButton;
import javafx.scene.control.MenuItem;
import javafx.scene.control.ChoiceDialog;
import javafx.scene.control.Spinner;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.paint.Color;
import javafx.scene.text.Font;
import javafx.scene.text.TextAlignment;
import skrib.app.Log;
import skrib.graph.ForceLayout;
import skrib.graph.GraphModel;
import skrib.links.LinkIndex;
import skrib.links.NoteKey;

/**
 * Interactive link graph shown inside the main window (so it is a regular gesture context).
 *
 * <ul>
 *   <li>Global graph or local neighbourhood (depth 1–3) of the current note; filters by title,
 *       vault, tag, placeholders and orphans.</li>
 *   <li>Mouse: drag a note to move it, drag the background to pan, wheel to zoom, double-click opens.
 *       Keyboard: arrows pan, +/− zoom, 0 resets, Tab / Shift+Tab select next/previous node,
 *       Enter opens. Gestures: pinch-and-drag pans, swipes select, pinch-tap opens.</li>
 *   <li>A list view of the visible nodes is the non-visual alternative (same selection).</li>
 *   <li>Model building and layout run off the FX thread; a quick first layout is drawn, then a
 *       full warm-started refinement. Rebuilds are generation-guarded and cancellable, and keep
 *       existing node positions (incremental updates).</li>
 * </ul>
 */
public final class GraphPane {
  private static final Logger LOG = Log.get(GraphPane.class);
  /** Above this many notes the graph opens in local mode (the global layout takes seconds). */
  public static final int LARGE_GRAPH = 2500;

  public interface Host {
    LinkIndex index();

    /** The note in the active tab, or null (FX thread). */
    NoteKey currentNote();

    void open(NoteKey key);

    /** A placeholder node (missing note / closed vault) was opened. */
    void openPlaceholder(GraphModel.Node node);

    String vaultColor(String vaultId);

    Map<String, ForceLayout.Point> movedPositions();

    void savePosition(NoteKey key, ForceLayout.Point point);

    boolean resetPositions();

    void createLink(NoteKey source, NoteKey target);
  }

  private final Host host;
  private final BorderPane root = new BorderPane();
  private final Pane canvasHolder = new Pane();
  private final Canvas canvas = new Canvas(400, 300);
  private final ToggleButton globalBtn = new ToggleButton("Global");
  private final ToggleButton localBtn = new ToggleButton("Local");
  private final Spinner<Integer> depth = new Spinner<>(1, 3, 1);
  private final TextField filter = new TextField();
  private final ComboBox<String> tag = new ComboBox<>();
  private final MenuButton vaults = new MenuButton("Vaults");
  private final CheckBox placeholders = new CheckBox("Missing notes");
  private final CheckBox orphans = new CheckBox("Unlinked notes");
  private final ToggleButton listToggle = new ToggleButton("List");
  private final ListView<GraphModel.Node> list = new ListView<>();
  private final Label status = new Label();
  private final ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
    Thread t = new Thread(r, "skrib-graph");
    t.setDaemon(true);
    return t;
  });
  private final AtomicLong generation = new AtomicLong();
  private final Set<String> excludedVaults = new HashSet<>();

  private GraphModel model;
  private Map<String, ForceLayout.Point> positions = new HashMap<>();
  private double scale = 1;
  private double tx;
  private double ty;
  private boolean fitPending = true;
  private String selected;
  private String hovered;
  private javafx.geometry.Point2D pointer;
  private double dragX;
  private double dragY;
  private boolean dragging;
  private String draggedNote;
  private ForceLayout.Point dragPosition;
  private NoteKey localCenter;
  private boolean layoutRunning;
  private long lastBuildMillis;
  private boolean suppressList;

  public GraphPane(Host host) {
    this.host = host;
    root.setId("graphPane");
    root.getStyleClass().add("graph-pane");
    canvas.setId("graphCanvas");
    canvas.setFocusTraversable(true);
    canvas.setAccessibleText("Link graph. Tab selects nodes, Enter opens, arrow keys pan, plus and minus zoom. "
        + "Use the List button for a text list of the nodes.");
    canvasHolder.getChildren().add(canvas);
    canvasHolder.setMinSize(100, 100);
    canvas.widthProperty().bind(canvasHolder.widthProperty());
    canvas.heightProperty().bind(canvasHolder.heightProperty());
    canvas.widthProperty().addListener((o, a, b) -> redraw());
    canvas.heightProperty().addListener((o, a, b) -> redraw());

    ToggleGroup mode = new ToggleGroup();
    globalBtn.setToggleGroup(mode);
    localBtn.setToggleGroup(mode);
    globalBtn.setSelected(true);
    mode.selectedToggleProperty().addListener((o, a, b) -> {
      if (b == null) a.setSelected(true);
      else rebuild(true);
    });
    globalBtn.setTooltip(new Tooltip("All notes of the open vaults"));
    localBtn.setTooltip(new Tooltip("Notes around the current note"));
    depth.setPrefWidth(64);
    depth.setTooltip(new Tooltip("Local graph depth (links away from the current note)"));
    depth.valueProperty().addListener((o, a, b) -> {
      if (localBtn.isSelected()) rebuild(true);
    });
    filter.setPromptText("Filter by title");
    filter.setPrefColumnCount(12);
    filter.textProperty().addListener((o, a, b) -> rebuild(false));
    tag.setPromptText("Any tag");
    tag.setOnAction(e -> rebuild(false));
    tag.setPrefWidth(130);
    vaults.setOnShowing(e -> fillVaultMenu());
    placeholders.setSelected(true);
    orphans.setSelected(true);
    placeholders.setOnAction(e -> rebuild(false));
    orphans.setOnAction(e -> rebuild(false));
    Button zoomIn = new Button("+");
    Button zoomOut = new Button("−");
    Button reset = new Button("Fit");
    MenuItem center = new MenuItem("Center selected node");
    center.setOnAction(e -> centerSelected());
    MenuItem neighborhood = new MenuItem("Focus selected neighborhood");
    neighborhood.setOnAction(e -> focusNeighborhood());
    MenuItem find = new MenuItem("Find visible node by title…");
    find.setOnAction(e -> findNode());
    MenuItem link = new MenuItem("Link selected note to…");
    link.setOnAction(e -> linkSelected());
    MenuItem resetMoved = new MenuItem("Reset moved nodes");
    resetMoved.setOnAction(e -> {
      if (host.resetPositions()) {
        draggedNote = null;
        positions.clear();
        rebuild(true);
      }
    });
    MenuButton tools = new MenuButton("Graph tools", null, center, neighborhood, find, link, resetMoved);
    tools.setOnShowing(e -> {
      center.setDisable(selected == null);
      neighborhood.setDisable(selectedNote() == null);
      find.setDisable(list.getItems().isEmpty());
      link.setDisable(selectedNote() == null || list.getItems().stream().noneMatch(n -> n.key() != null && !n.id().equals(selected)));
    });
    zoomIn.setTooltip(new Tooltip("Zoom in (+)"));
    zoomOut.setTooltip(new Tooltip("Zoom out (−)"));
    reset.setTooltip(new Tooltip("Fit the whole graph (0)"));
    zoomIn.setOnAction(e -> zoom(1.25));
    zoomOut.setOnAction(e -> zoom(0.8));
    reset.setOnAction(e -> reset());
    listToggle.setTooltip(new Tooltip("Show the nodes as a list (keyboard / screen reader alternative)"));
    listToggle.selectedProperty().addListener((o, a, b) -> root.setRight(b ? list : null));
    // wraps onto a second row in narrow windows instead of truncating controls to "…"
    javafx.scene.layout.FlowPane bar = new javafx.scene.layout.FlowPane(6, 4);
    HBox modeBox = new HBox(0, globalBtn, localBtn);
    HBox viewBox = new HBox(4, zoomOut, zoomIn, reset, listToggle, tools);
    bar.getChildren().addAll(modeBox, depth, filter, tag, vaults, placeholders, orphans, viewBox);
    for (Node n : List.of(globalBtn, localBtn, depth, tag, vaults, placeholders, orphans, zoomOut, zoomIn, reset, listToggle)) {
      if (n instanceof Region r) r.setMinWidth(Region.USE_PREF_SIZE);
    }
    bar.setAlignment(Pos.CENTER_LEFT);
    bar.setPadding(new Insets(6, 8, 6, 8));
    bar.getStyleClass().add("graph-toolbar");
    status.getStyleClass().add("graph-status");
    status.setPadding(new Insets(2, 8, 4, 8));
    status.setId("graphStatus");

    list.setId("graphList");
    list.setPrefWidth(240);
    list.setAccessibleText("Graph nodes");
    list.setCellFactory(v -> new ListCell<>() {
      @Override protected void updateItem(GraphModel.Node n, boolean empty) {
        super.updateItem(n, empty);
        if (empty || n == null) {
          setText(null);
          return;
        }
        int deg = model == null ? 0 : model.neighbours(n.id()).size();
        setText(label(n) + "  ·  " + deg + " link" + (deg == 1 ? "" : "s"));
      }
    });
    list.getSelectionModel().selectedItemProperty().addListener((o, a, n) -> {
      if (!suppressList && n != null) select(n.id(), true);
    });
    list.setOnKeyPressed(e -> {
      if (e.getCode() == KeyCode.ENTER) {
        openSelected();
        e.consume();
      }
    });
    list.setOnMouseClicked(e -> {
      if (e.getClickCount() == 2) openSelected();
    });

    root.setTop(bar);
    root.setCenter(canvasHolder);
    root.setBottom(status);
    installCanvasInput();
  }

  public Node node() { return root; }

  public boolean contains(Node n) {
    for (Node x = n; x != null; x = x.getParent()) if (x == root) return true;
    return false;
  }

  public void focus() { canvas.requestFocus(); }

  // ------------------------------------------------------------------ public operations
  /** Show the graph; large vaults start in local mode around the current note. */
  public void open() {
    localCenter = null;
    if (model == null && host.index().size() > LARGE_GRAPH && host.currentNote() != null) {
      localBtn.setSelected(true); // triggers rebuild
      status.setText("Large vault (" + host.index().size() + " notes): showing the local graph. Choose Global for everything (layout takes a few seconds).");
    } else {
      rebuild(model == null);
    }
  }

  /** The index or the current note changed. Keeps positions (incremental layout). */
  public void refresh() {
    rebuild(false);
  }

  public void setTagFilter(String t) {
    if (!tag.getItems().contains(t)) tag.getItems().add(t);
    tag.setValue(t);
    globalBtn.setSelected(true);
    rebuild(true);
  }

  public void zoom(double factor) {
    zoomAt(factor, canvas.getWidth() / 2, canvas.getHeight() / 2);
  }

  /** Pan the view by screen pixels (+x right, +y down) - keyboard arrows and pinch-and-drag. */
  public void pan(double dx, double dy) {
    tx += dx;
    ty += dy;
    redraw();
  }

  public void reset() {
    fit();
    redraw();
  }

  public void toggleMode() {
    if (localBtn.isSelected()) globalBtn.setSelected(true);
    else {
      localCenter = null;
      localBtn.setSelected(true);
    }
  }

  public boolean hasSelection() { return selected != null && positions.containsKey(selected); }

  public void centerSelected() {
    if (!hasSelection()) return;
    ForceLayout.Point p = positions.get(selected);
    tx = canvas.getWidth() / 2 - p.x() * scale;
    ty = canvas.getHeight() / 2 - p.y() * scale;
    redraw();
  }

  private NoteKey selectedNote() {
    if (model == null || selected == null || !model.contains(selected)) return null;
    return model.node(selected).key();
  }

  private void focusNeighborhood() {
    localCenter = selectedNote();
    if (localCenter == null) return;
    if (localBtn.isSelected()) rebuild(true);
    else localBtn.setSelected(true);
  }

  private void findNode() {
    var query = new javafx.scene.control.TextInputDialog();
    query.initOwner(root.getScene().getWindow());
    query.setTitle("Find graph node");
    query.setHeaderText("Find a visible node by title");
    query.showAndWait().map(String::strip).filter(q -> !q.isEmpty()).ifPresent(q -> {
      String term = q.toLowerCase(java.util.Locale.ROOT);
      chooseNode("Select matching node", list.getItems().stream()
          .filter(n -> n.title().toLowerCase(java.util.Locale.ROOT).contains(term)).toList(), n -> {
            select(n.id(), false);
            centerSelected();
          });
    });
  }

  private void linkSelected() {
    NoteKey source = selectedNote();
    if (source == null) return;
    chooseNode("Link from " + source.title() + " to", list.getItems().stream()
        .filter(n -> n.key() != null && !source.equals(n.key())).toList(), n -> host.createLink(source, n.key()));
  }

  private void chooseNode(String title, List<GraphModel.Node> nodes, java.util.function.Consumer<GraphModel.Node> onChoose) {
    if (nodes.isEmpty()) {
      status.setText("No matching nodes in the current graph.");
      return;
    }
    List<String> labels = nodes.stream().map(n -> n.vaultName() + ": " + (n.key() == null ? n.title() : n.key().relPath())).toList();
    // Include a unique ordinal even when two open vaults have the same display name.
    List<String> choices = java.util.stream.IntStream.range(0, labels.size())
        .mapToObj(i -> (i + 1) + ". " + labels.get(i)).toList();
    ChoiceDialog<String> dialog = new ChoiceDialog<>(choices.getFirst(), choices);
    dialog.initOwner(root.getScene().getWindow());
    dialog.setTitle(title);
    dialog.setHeaderText(title);
    dialog.showAndWait().ifPresent(choice -> onChoose.accept(nodes.get(choices.indexOf(choice))));
  }

  /** Select the next/previous node in list order (Tab, swipe). */
  public void moveSelection(int d) {
    List<GraphModel.Node> items = list.getItems();
    if (items.isEmpty()) return;
    int i = -1;
    for (int k = 0; k < items.size(); k++) if (items.get(k).id().equals(selected)) i = k;
    int next = i < 0 ? (d > 0 ? 0 : items.size() - 1) : Math.floorMod(i + d, items.size());
    select(items.get(next).id(), true);
  }

  /** Open the selected node (Enter or double-click). Returns false if none is selected. */
  public boolean openSelected() {
    return openNode(selected);
  }

  public boolean hasGestureTarget() {
    return gestureTarget() != null;
  }

  public boolean openGestureTarget() {
    return openNode(gestureTarget());
  }

  private String gestureTarget() {
    if (model == null) return null;
    String underPointer = pointer == null ? null : hit(pointer.getX(), pointer.getY());
    return underPointer != null ? underPointer : selected != null && model.contains(selected) ? selected : null;
  }

  private boolean openNode(String id) {
    if (model == null || id == null || !model.contains(id)) return false;
    GraphModel.Node n = model.node(id);
    if (n.kind() == GraphModel.Kind.NOTE && n.key() != null) host.open(n.key());
    else host.openPlaceholder(n);
    return true;
  }

  public GraphModel model() { return model; }

  public String selectedId() { return selected; }

  public double scale() { return scale; }

  public double[] translation() { return new double[] {tx, ty}; }

  public boolean isLayoutRunning() { return layoutRunning; }

  public Map<String, ForceLayout.Point> positions() { return positions; }

  public ListView<GraphModel.Node> list() { return list; }

  public void close() {
    generation.incrementAndGet();
    exec.shutdownNow();
  }

  // ------------------------------------------------------------------ building
  private GraphModel.Filter currentFilter() {
    GraphModel.Filter f = GraphModel.Filter.all().withTitle(filter.getText() == null ? "" : filter.getText().strip())
        .withPlaceholders(placeholders.isSelected()).withOrphans(orphans.isSelected());
    String t = tag.getValue();
    if (t != null && !t.isBlank() && !t.equals(ANY_TAG)) f = f.withTags(Set.of(t.toLowerCase(java.util.Locale.ROOT)));
    if (!excludedVaults.isEmpty()) {
      Set<String> ids = new HashSet<>();
      for (LinkIndex.Vault v : host.index().vaults()) if (!excludedVaults.contains(v.id().toLowerCase(java.util.Locale.ROOT))) ids.add(v.id());
      f = f.withVaults(ids);
    }
    return f;
  }

  private static final String ANY_TAG = "Any tag";

  private void rebuild(boolean refit) {
    long g = generation.incrementAndGet();
    boolean local = localBtn.isSelected();
    if (localCenter != null && host.index().vault(localCenter.vaultId()).isEmpty()) localCenter = null;
    NoteKey center = localCenter != null ? localCenter : host.currentNote();
    int d = depth.getValue();
    GraphModel.Filter f = currentFilter();
    GraphModel before = model;
    Map<String, ForceLayout.Point> prev = new HashMap<>(positions);
    if (refit) fitPending = true;
    if (local && center == null) {
      layoutRunning = false;
      model = null;
      positions = new HashMap<>();
      list.getItems().clear();
      status.setText("Open a note to see its local graph.");
      redraw();
      return;
    }
    layoutRunning = true;
    status.setText("Building graph…");
    exec.execute(() -> {
      try {
        if (generation.get() != g) return;
        long t0 = System.nanoTime();
        LinkIndex.Snapshot snap = host.index().snapshot();
        GraphModel m = local ? GraphModel.local(snap, center, d, f) : GraphModel.build(snap, f);
        Map<String, Integer> tagCounts = host.index().allTags();
        long buildMs = (System.nanoTime() - t0) / 1_000_000;
        if (generation.get() != g) return;
        Set<String> changed = before == null ? null : GraphModel.changedNodes(before, m);
        boolean incremental = changed != null && !prev.isEmpty() && changed.size() < Math.max(20, m.nodes().size() / 10);
        ForceLayout.Result quick;
        if (incremental) {
          quick = ForceLayout.layout(m, prev, ForceLayout.Options.incremental(changed), () -> generation.get() != g);
        } else {
          quick = ForceLayout.layout(m, prev, ForceLayout.Options.defaults().withIterations(40).withBudget(350), () -> generation.get() != g);
        }
        if (quick.cancelled() || generation.get() != g) return;
        Platform.runLater(() -> apply(g, m, quick, tagCounts, buildMs, !incremental && !quick.converged()));
        if (incremental || quick.converged()) return;
        ForceLayout.Result full = ForceLayout.layout(m, quick.positions(), ForceLayout.Options.defaults(), () -> generation.get() != g);
        if (full.cancelled() || generation.get() != g) return;
        Platform.runLater(() -> apply(g, m, full, tagCounts, buildMs, false));
      } catch (RuntimeException e) {
        LOG.warning("graph build failed: " + e.getClass().getSimpleName());
        Platform.runLater(() -> {
          if (generation.get() == g) {
            layoutRunning = false;
            status.setText("The graph could not be built.");
          }
        });
      }
    });
  }

  private void apply(long g, GraphModel m, ForceLayout.Result r, Map<String, Integer> tagCounts, long buildMs, boolean stillRefining) {
    if (generation.get() != g) return;
    model = m;
    positions = new HashMap<>(r.positions());
    host.movedPositions().forEach((id, p) -> {
      if (m.contains(id)) positions.put(id, p);
    });
    if (dragPosition != null && draggedNote != null && m.contains(draggedNote)) {
      positions.put(draggedNote, dragPosition);
    }
    layoutRunning = stillRefining;
    lastBuildMillis = buildMs;
    // tags
    String chosen = tag.getValue();
    List<String> tagItems = new ArrayList<>();
    tagItems.add(ANY_TAG);
    tagCounts.keySet().stream().sorted().forEach(tagItems::add);
    if (!tagItems.equals(tag.getItems())) {
      tag.getItems().setAll(tagItems);
      if (chosen != null && tagItems.contains(chosen)) tag.setValue(chosen);
    }
    // list (sorted by title)
    List<GraphModel.Node> items = new ArrayList<>(m.nodes());
    items.sort(Comparator.comparing((GraphModel.Node n) -> label(n).toLowerCase(java.util.Locale.ROOT)));
    suppressList = true;
    list.getItems().setAll(items);
    if (selected != null && !m.contains(selected)) selected = null;
    NoteKey center = localCenter != null ? localCenter : host.currentNote();
    if (selected == null && localBtn.isSelected() && center != null && m.contains(center.id())) {
      selected = center.id();
    }
    syncListSelection();
    suppressList = false;
    if (fitPending) fit();
    int notes = (int) m.nodes().stream().filter(n -> n.kind() == GraphModel.Kind.NOTE).count();
    status.setText(notes + " notes, " + m.edges().size() + " links" + (m.nodes().size() > notes ? ", " + (m.nodes().size() - notes) + " placeholders" : "")
        + (stillRefining ? " — refining layout…" : "") + "   (model " + buildMs + " ms, layout " + r.millis() + " ms"
        + (r.converged() ? "" : ", " + r.iterations() + " iterations") + ")");
    redraw();
  }

  private void fillVaultMenu() {
    vaults.getItems().clear();
    for (LinkIndex.Vault v : host.index().vaults()) {
      String id = v.id().toLowerCase(java.util.Locale.ROOT);
      CheckMenuItem mi = new CheckMenuItem(v.name());
      mi.setSelected(!excludedVaults.contains(id));
      mi.setOnAction(e -> {
        if (mi.isSelected()) excludedVaults.remove(id);
        else excludedVaults.add(id);
        rebuild(false);
      });
      vaults.getItems().add(mi);
    }
  }

  // ------------------------------------------------------------------ view transform
  private void fit() {
    fitPending = false;
    if (positions.isEmpty() || canvas.getWidth() < 10) {
      scale = 1;
      tx = canvas.getWidth() / 2;
      ty = canvas.getHeight() / 2;
      fitPending = positions.isEmpty();
      return;
    }
    double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
    for (ForceLayout.Point p : positions.values()) {
      minX = Math.min(minX, p.x());
      minY = Math.min(minY, p.y());
      maxX = Math.max(maxX, p.x());
      maxY = Math.max(maxY, p.y());
    }
    double w = Math.max(1, maxX - minX);
    double h = Math.max(1, maxY - minY);
    double pad = 40;
    scale = Math.max(0.02, Math.min(3.0, Math.min((canvas.getWidth() - 2 * pad) / w, (canvas.getHeight() - 2 * pad) / h)));
    tx = canvas.getWidth() / 2 - (minX + w / 2) * scale;
    ty = canvas.getHeight() / 2 - (minY + h / 2) * scale;
  }

  private void zoomAt(double factor, double sx, double sy) {
    double ns = Math.max(0.02, Math.min(8.0, scale * factor));
    double f = ns / scale;
    tx = sx - (sx - tx) * f;
    ty = sy - (sy - ty) * f;
    scale = ns;
    redraw();
  }

  private void select(String id, boolean reveal) {
    selected = id;
    suppressList = true;
    syncListSelection();
    suppressList = false;
    if (reveal && id != null) {
      ForceLayout.Point p = positions.get(id);
      if (p != null) {
        double sx = p.x() * scale + tx;
        double sy = p.y() * scale + ty;
        double m = 40;
        if (sx < m || sy < m || sx > canvas.getWidth() - m || sy > canvas.getHeight() - m) {
          tx += canvas.getWidth() / 2 - sx;
          ty += canvas.getHeight() / 2 - sy;
        }
      }
    }
    redraw();
  }

  private void syncListSelection() {
    if (selected == null) {
      list.getSelectionModel().clearSelection();
      return;
    }
    for (int i = 0; i < list.getItems().size(); i++) {
      if (list.getItems().get(i).id().equals(selected)) {
        list.getSelectionModel().select(i);
        list.scrollTo(Math.max(0, i - 3));
        return;
      }
    }
  }

  // ------------------------------------------------------------------ input
  private void installCanvasInput() {
    canvas.setOnMousePressed(e -> {
      canvas.requestFocus();
      pointer = new javafx.geometry.Point2D(e.getX(), e.getY());
      dragX = e.getX();
      dragY = e.getY();
      dragging = false;
      draggedNote = e.getButton() == MouseButton.PRIMARY ? hit(e.getX(), e.getY()) : null;
      if (draggedNote != null && model.node(draggedNote).key() == null) draggedNote = null;
      dragPosition = null;
    });
    canvas.setOnMouseDragged(e -> {
      pointer = new javafx.geometry.Point2D(e.getX(), e.getY());
      if (e.getButton() != MouseButton.PRIMARY && e.getButton() != MouseButton.MIDDLE) return;
      double dx = e.getX() - dragX;
      double dy = e.getY() - dragY;
      if (!dragging && Math.hypot(dx, dy) < 3) return;
      dragging = true;
      dragX = e.getX();
      dragY = e.getY();
      ForceLayout.Point p = draggedNote == null ? null : positions.get(draggedNote);
      if (p == null) pan(dx, dy);
      else {
        dragPosition = new ForceLayout.Point(p.x() + dx / scale, p.y() + dy / scale);
        positions.put(draggedNote, dragPosition);
        if (!draggedNote.equals(selected)) select(draggedNote, false);
        else redraw();
      }
    });
    canvas.setOnMouseReleased(e -> {
      if (dragPosition != null && model != null && model.contains(draggedNote)) {
        host.savePosition(model.node(draggedNote).key(), dragPosition);
      }
      draggedNote = null;
      dragPosition = null;
    });
    canvas.setOnMouseClicked(e -> {
      if (dragging || e.getButton() != MouseButton.PRIMARY) return;
      String hit = hit(e.getX(), e.getY());
      select(hit, false);
      if (hit != null && e.getClickCount() == 2) openSelected();
    });
    javafx.event.EventHandler<javafx.scene.input.MouseEvent> trackPointer = e -> {
      pointer = new javafx.geometry.Point2D(e.getX(), e.getY());
      if (!java.util.Objects.equals(hovered, hit(pointer.getX(), pointer.getY()))) redraw();
    };
    canvas.setOnMouseEntered(trackPointer);
    canvas.setOnMouseMoved(trackPointer);
    canvas.setOnMouseExited(e -> {
      pointer = null;
      redraw();
    });
    canvas.setOnScroll(e -> {
      if (e.getDeltaY() == 0) return;
      zoomAt(e.getDeltaY() > 0 ? 1.15 : 1 / 1.15, e.getX(), e.getY());
      e.consume();
    });
    canvas.setOnKeyPressed(e -> {
      double step = e.isShiftDown() ? 160 : 60;
      switch (e.getCode()) {
        case LEFT -> pan(step, 0);
        case RIGHT -> pan(-step, 0);
        case UP -> pan(0, step);
        case DOWN -> pan(0, -step);
        case PLUS, ADD, EQUALS -> zoom(1.25);
        case MINUS, SUBTRACT -> zoom(0.8);
        case DIGIT0, NUMPAD0 -> reset();
        case TAB -> moveSelection(e.isShiftDown() ? -1 : 1);
        case ENTER -> openSelected();
        case ESCAPE -> select(null, false);
        default -> {
          return;
        }
      }
      e.consume();
    });
  }

  private String hit(double sx, double sy) {
    if (model == null) return null;
    double wx = (sx - tx) / scale;
    double wy = (sy - ty) / scale;
    double r = Math.max(6, 9 / scale);
    String best = null;
    double bestD = r * r;
    for (Map.Entry<String, ForceLayout.Point> e : positions.entrySet()) {
      double dx = e.getValue().x() - wx;
      double dy = e.getValue().y() - wy;
      double d2 = dx * dx + dy * dy;
      if (d2 <= bestD && model.contains(e.getKey())) {
        bestD = d2;
        best = e.getKey();
      }
    }
    return best;
  }

  // ------------------------------------------------------------------ drawing
  private final Map<String, Color> colorCache = new LinkedHashMap<>();

  private Color vaultColor(String vaultId) {
    return colorCache.computeIfAbsent(vaultId == null ? "" : vaultId, id -> {
      try {
        return Color.web(host.vaultColor(id));
      } catch (RuntimeException e) {
        return Color.GRAY;
      }
    });
  }

  private boolean dark() {
    return root.getScene() != null && root.getScene().getRoot().getStyleClass().contains("theme-dark");
  }

  void redraw() {
    GraphicsContext gc = canvas.getGraphicsContext2D();
    double w = canvas.getWidth();
    double h = canvas.getHeight();
    boolean dark = dark();
    gc.setFill(dark ? Color.web("#1b1d23") : Color.web("#fbfbfd"));
    gc.fillRect(0, 0, w, h);
    if (model == null) {
      gc.setFill(dark ? Color.web("#9aa3b2") : Color.web("#57606a"));
      gc.setTextAlign(TextAlignment.CENTER);
      gc.fillText(status.getText().isEmpty() ? "No graph" : status.getText(), w / 2, h / 2);
      return;
    }
    if (fitPending && !positions.isEmpty()) fit();
    hovered = pointer == null ? null : hit(pointer.getX(), pointer.getY());
    String focus = hovered != null ? hovered : selected;
    Set<String> near = focus == null ? Set.of() : model.neighbours(focus);
    int n = model.nodes().size();

    // edges: one path for the normal ones (fast for large graphs), highlighted ones on top
    gc.setLineWidth(1);
    gc.setStroke(dark ? Color.rgb(170, 180, 200, n > 2000 ? 0.12 : 0.35) : Color.rgb(60, 70, 90, n > 2000 ? 0.10 : 0.30));
    gc.beginPath();
    List<GraphModel.Edge> hi = new ArrayList<>();
    for (GraphModel.Edge e : model.edges()) {
      if (e.from().equals(e.to())) continue;
      ForceLayout.Point a = positions.get(e.from());
      ForceLayout.Point b = positions.get(e.to());
      if (a == null || b == null) continue;
      if (focus != null && (e.from().equals(focus) || e.to().equals(focus))) {
        hi.add(e);
        continue;
      }
      double ax = a.x() * scale + tx, ay = a.y() * scale + ty, bx = b.x() * scale + tx, by = b.y() * scale + ty;
      if (Math.max(ax, bx) < 0 || Math.min(ax, bx) > w || Math.max(ay, by) < 0 || Math.min(ay, by) > h) continue;
      gc.moveTo(ax, ay);
      gc.lineTo(bx, by);
    }
    gc.stroke();
    gc.setStroke(dark ? Color.web("#6ea2ff") : Color.web("#1f5fd1"));
    gc.setLineWidth(1.6);
    for (GraphModel.Edge e : hi) {
      ForceLayout.Point a = positions.get(e.from());
      ForceLayout.Point b = positions.get(e.to());
      gc.strokeLine(a.x() * scale + tx, a.y() * scale + ty, b.x() * scale + tx, b.y() * scale + ty);
    }

    // nodes
    double baseR = Math.max(2.5, Math.min(7, 5 * Math.sqrt(scale)));
    boolean labels = scale > 0.6 || n <= 60;
    gc.setFont(Font.font(11));
    gc.setTextAlign(TextAlignment.CENTER);
    gc.setTextBaseline(VPos.TOP);
    Color text = dark ? Color.web("#d7dbe3") : Color.web("#24292f");
    for (GraphModel.Node node : model.nodes()) {
      ForceLayout.Point p = positions.get(node.id());
      if (p == null) continue;
      double x = p.x() * scale + tx;
      double y = p.y() * scale + ty;
      if (x < -20 || y < -20 || x > w + 20 || y > h + 20) continue;
      boolean isFocus = node.id().equals(focus);
      boolean isSel = node.id().equals(selected);
      boolean isNear = near.contains(node.id());
      double r = baseR * (isFocus || isSel ? 1.6 : 1) + Math.min(4, Math.log1p(model.neighbours(node.id()).size()));
      Color c = node.kind() == GraphModel.Kind.NOTE ? vaultColor(node.vaultId()) : Color.GRAY;
      if (focus != null && !isFocus && !isNear) c = c.deriveColor(0, 0.6, 1, 0.45);
      if (node.kind() == GraphModel.Kind.NOTE) {
        gc.setFill(c);
        gc.fillOval(x - r, y - r, 2 * r, 2 * r);
      } else {
        gc.setStroke(c);
        gc.setLineDashes(3, 3);
        gc.setLineWidth(1.2);
        gc.strokeOval(x - r, y - r, 2 * r, 2 * r);
        gc.setLineDashes((double[]) null);
      }
      if (isSel) {
        gc.setStroke(dark ? Color.WHITE : Color.BLACK);
        gc.setLineWidth(2);
        gc.strokeOval(x - r - 3, y - r - 3, 2 * r + 6, 2 * r + 6);
      }
      if (labels || isFocus || isSel || isNear) {
        gc.setFill(focus != null && !isFocus && !isNear && !isSel ? text.deriveColor(0, 1, 1, 0.5) : text);
        gc.fillText(label(node), x, y + r + 2);
      }
    }
  }

  public static String labelForTest(GraphModel.Node n) { return label(n); }

  static String label(GraphModel.Node n) {
    return switch (n.kind()) {
      case NOTE -> n.title();
      case UNRESOLVED -> n.title() + " (missing)";
      case CLOSED_VAULT -> n.title() + " (vault not open)";
    };
  }

  /** Data shown to tests and diagnostics. */
  public String statusText() { return status.getText(); }

  long lastBuildMillis() { return lastBuildMillis; }

  /** For the tag combo in tests. */
  public ComboBox<String> tagBox() { return tag; }

  /** All tags currently offered (without "Any tag"). */
  public List<String> tagChoices() {
    List<String> l = new ArrayList<>(tag.getItems());
    l.remove(ANY_TAG);
    return FXCollections.observableArrayList(l);
  }

  public void setLocal(boolean local) {
    boolean recenter = local && localBtn.isSelected() && localCenter != null;
    localCenter = null;
    (local ? localBtn : globalBtn).setSelected(true);
    if (recenter) rebuild(true);
  }

  public void setDepth(int d) {
    depth.getValueFactory().setValue(d);
  }

  public void setTitleFilter(String q) {
    filter.setText(q);
  }
}
