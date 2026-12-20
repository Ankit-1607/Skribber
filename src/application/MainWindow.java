package application;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;
import javafx.animation.KeyFrame;
import javafx.animation.PauseTransition;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckMenuItem;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.Menu;
import javafx.scene.control.MenuBar;
import javafx.scene.control.MenuItem;
import javafx.scene.control.RadioMenuItem;
import javafx.scene.control.SeparatorMenuItem;
import javafx.scene.control.SplitPane;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Tooltip;
import javafx.scene.control.TreeView;
import javafx.scene.input.KeyCombination;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.ScrollEvent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.transform.Scale;
import javafx.stage.DirectoryChooser;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import javafx.util.Duration;
import skrib.actions.ActionRegistry;
import skrib.actions.AppAction;
import skrib.app.AppContext;
import skrib.app.AppInfo;
import skrib.app.AtomicFiles;
import skrib.app.Log;
import skrib.notes.BackupManager;
import skrib.notes.NoteExporter;
import skrib.notes.NoteFiles;
import skrib.notes.NoteIndex;
import skrib.settings.GestureProfile;
import skrib.settings.Settings;
import skrib.settings.Shortcuts;
import skrib.ui.BackupDialog;
import skrib.ui.CalibrationDialog;
import skrib.ui.DiagnosticsWindow;
import skrib.ui.Dialogs;
import skrib.ui.SettingsDialog;
import skrib.ui.main.CommandPalette;
import skrib.ui.main.EditorFactory;
import skrib.ui.main.EditorView;
import skrib.ui.main.GestureController;
import skrib.ui.main.GestureController.UiContext;
import skrib.ui.main.Icons;
import skrib.ui.main.NoteTab;
import skrib.ui.main.ThemeManager;
import skrib.ui.main.VaultSidebar;
import skrib.workspace.Workspace;

/**
 * Main window: composes the toolbar, vault sidebar, note tabs and status bar, owns the action
 * registry (menus, shortcuts, command palette and gestures all run the same actions) and the
 * multi-vault session.
 *
 * <p>Threading: everything here is FX-thread confined. Disk I/O runs on {@code io()} (one
 * serial thread, so saves keep their order) and results come back with {@link Platform#runLater}.
 * Every asynchronous scan/search carries a generation number and the target vault, so a stale
 * result can never be shown for another vault.
 */
public final class MainWindow implements VaultSidebar.Listener, GestureController.Targets {
  private static final Logger LOG = Log.get(MainWindow.class);
  private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");
  private static final double ZOOM_STEP = 1.1;
  static final String EMPTY_NOTE = "<html dir=\"ltr\"><head></head><body contenteditable=\"true\"></body></html>";
  private static final String[] VAULT_COLORS = {"#2f6fde", "#c2410c", "#15803d", "#9333ea", "#b45309", "#0e7490", "#be185d", "#4d7c0f"};

  private final AppContext context;
  private final Stage stage;
  private final ThemeManager theme;
  private final Workspace workspace = new Workspace();
  private final ActionRegistry actions = new ActionRegistry();
  private final Map<KeyCombination, String> keymap = new LinkedHashMap<>();
  private final Map<String, VaultState> vaultStates = new HashMap<>();
  private final AtomicInteger searchGeneration = new AtomicInteger();
  private final PauseTransition searchDebounce = new PauseTransition(Duration.millis(220));
  private final PauseTransition feedbackTimer = new PauseTransition(Duration.seconds(2.5));
  private final Timeline autosaveTicker;
  private final BorderPane root = new BorderPane();
  private final Scale appScale = new Scale();
  private final StackPane viewport = new StackPane(root) {
    @Override protected void layoutChildren() {
      // Reflow at the zoomed viewport size rather than scaling a fixed layout and cropping it.
      root.resizeRelocate(0, 0, getWidth() / appScale.getX(), getHeight() / appScale.getY());
    }
  };
  private final VaultSidebar sidebar;
  private final TabPane tabs = new TabPane();
  private final StackPane editorArea = new StackPane() {
    @Override protected void layoutChildren() {
      super.layoutChildren();
      if (graph == null || !graphVisible) return;
      Node header = tabs.isVisible() ? tabs.lookup(".tab-header-area") : null;
      double top = header == null ? 0 : header.getBoundsInParent().getMaxY();
      graph.node().resizeRelocate(0, top, getWidth(), Math.max(0, getHeight() - top));
    }
  };
  private final VBox emptyState = new VBox();
  private final SplitPane split = new SplitPane();
  private final skrib.ui.main.LinkService links = new skrib.ui.main.LinkService(Platform::runLater);
  private skrib.ui.main.BacklinksPanel backlinks;
  private skrib.ui.main.GraphPane graph;
  private skrib.ui.main.ProblemsWindow problemsWindow;
  private final javafx.animation.PauseTransition linkRefresh = new javafx.animation.PauseTransition(Duration.millis(250));
  private boolean backlinksVisible;
  private skrib.notes.DraftStore drafts;
  /** Per tab: {last seen editor version, time of last change, version written as a draft (-1 = none)}. */
  private final Map<NoteTab, long[]> draftState = new java.util.IdentityHashMap<>();
  static final long DRAFT_DELAY_MS = 2000;
  private boolean graphVisible;
  private long noteNavigation;
  private final Label wordCount = new Label("");
  private final Label saveStatus = new Label("");
  private final Label feedback = new Label("");
  private final Label contextLabel = new Label("");
  private final Label gestureStatus = new Label("");
  private final Label cameraLabel = new Label("Camera off");
  private final Button gestureChip = new Button();
  private final MenuBar menuBar = new MenuBar();
  private final List<Runnable> menuRefreshers = new ArrayList<>();
  private GestureController gestures;
  private CommandPalette<AppAction> palette;
  private CommandPalette<Path> switcher;
  private CheckMenuItem gesturesToggleItem;
  private CheckMenuItem pauseItem;
  private Menu recentMenu;
  private Menu profileMenu;
  private boolean suppressGestureToggle;
  private boolean failureShown;
  private boolean sidebarVisible = true;
  private boolean restoring;
  private String pendingSearchQuery = "";

  /** Per-vault scan state. */
  private static final class VaultState {
    NoteIndex.Node root;
    List<Path> notes = List.of();
    int generation;
  }

  private Settings settings() { return context.settings(); }

  private volatile boolean closed;

  /** The serial I/O executor; work submitted after shutdown is dropped (window already closed). */
  private java.util.concurrent.Executor io() {
    return r -> {
      if (closed) return;
      try {
        context.io().execute(r);
      } catch (java.util.concurrent.RejectedExecutionException e) {
        LOG.fine("I/O task after shutdown ignored");
      }
    };
  }

  public MainWindow(AppContext context, Stage stage, ThemeManager theme) {
    this.context = context;
    this.stage = stage;
    this.theme = theme;
    this.sidebar = new VaultSidebar(this);
    sidebar.setPinnedPredicate(p -> settings().pinnedNotes.contains(norm(p).toString()));
    sidebar.setVaultColors(this::vaultColor);
    sidebar.setHitLabel(p -> workspace.vaultFor(p).map(v -> v.name() + " › " + v.root().relativize(p).toString().replace('\\', '/'))
        .orElse(p.getFileName().toString()));
    drafts = new skrib.notes.DraftStore(context.paths().home());
    autosaveTicker = new Timeline(new KeyFrame(Duration.millis(400), e -> autosaveTick()));
    autosaveTicker.setCycleCount(Timeline.INDEFINITE);
  }

  // ================================================================== build
  public Parent build() {
    registerActions();
    gestures = new GestureController(context.paths(), settings(), actions, this, stage);
    buildMenus();
    tabs.getStyleClass().add("note-tabs");
    tabs.setId("noteTabs");
    tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.ALL_TABS);
    tabs.setTabDragPolicy(TabPane.TabDragPolicy.REORDER);
    tabs.getSelectionModel().selectedItemProperty().addListener((o, a, t) -> {
      if (a != null) {
        noteNavigation++;
        if (t != null && graphVisible) showGraph(false);
      }
      onTabSelected((NoteTab) t);
    });
    tabs.addEventFilter(javafx.scene.input.MouseEvent.MOUSE_CLICKED, e -> {
      if (!graphVisible || e.getButton() != javafx.scene.input.MouseButton.PRIMARY) return;
      for (Node n = e.getPickResult().getIntersectedNode(); n != null && n != tabs; n = n.getParent()) {
        if (n.getStyleClass().contains("tab")) {
          showGraph(false);
          break;
        }
      }
    });
    tabs.getTabs().addListener((javafx.collections.ListChangeListener<Tab>) c -> {
      updateEmptyState();
      if (!restoring) persistSession();
    });
    buildEmptyState();
    editorArea.getStyleClass().add("editor-area");
    buildLinkViews();
    editorArea.getChildren().addAll(tabs, emptyState, graph.node());
    split.getItems().addAll(sidebar.node(), editorArea);
    split.setDividerPositions(settings().sidebarDivider);
    SplitPane.setResizableWithParent(sidebar.node(), false);
    split.getDividers().get(0).positionProperty().addListener((o, a, b) -> {
      if (sidebarVisible) settings().sidebarDivider = b.doubleValue();
    });
    root.setTop(new VBox(menuBar, buildToolbar()));
    root.setCenter(split);
    root.setBottom(buildStatusBar());
    searchDebounce.setOnFinished(e -> runSearch());
    feedbackTimer.setOnFinished(e -> feedback.setText(""));
    addToolbarAction("view.graph", "Graph", Icons.GRAPH);
    gestures.setViewListener(this::showGestureView);
    gestures.service().addStatusListener(st -> Platform.runLater(() -> onGestureStatus(st)));
    autosaveTicker.play();
    updateEmptyState();
    root.getTransforms().add(appScale);
    applyAppZoom(settings().appZoom);
    return viewport;
  }

  /** After the scene exists: shortcuts, theme listeners, session restore. */
  public void attach(Scene scene) {
    scene.addEventFilter(KeyEvent.KEY_PRESSED, this::onShortcut);
    scene.addEventFilter(ScrollEvent.SCROLL, e -> {
      if (e.isShortcutDown() && !e.isInertia() && e.getDeltaY() != 0) {
        runFocusedShortcut(e.getDeltaY() > 0 ? "view.zoomIn" : "view.zoomOut");
        e.consume();
      }
    });
    scene.focusOwnerProperty().addListener((o, a, b) -> {
      gestures.contextChanged();
      contextLabel.setText("Gestures act on: " + currentContext().label);
    });
    stage.focusedProperty().addListener((o, a, focused) -> {
      if (focused) {
        theme.refreshSystemTheme();
        checkExternalChanges();
        refreshVaultStatus();
      }
    });
    theme.addListener(dark -> forEachTab(t -> t.editor().setDark(dark)));
    applyShortcuts();
    rebuildProfileMenu();
    if (!settings().showNotesList) toggleSidebar();
    restoreSession();
    updateTitle();
    Platform.runLater(this::offerRecovery);
    if (Boolean.getBoolean("skrib.autostartGestures") || "true".equalsIgnoreCase(System.getenv("SKRIB_AUTOSTART_GESTURES"))) {
      Platform.runLater(() -> gesturesToggleItem.setSelected(true));
    }
  }

  // ================================================================== actions
  private void registerActions() {
    // ---- note
    reg(AppAction.of("note.new", "New note…").category("Note").shortcut(Shortcuts.NEW_NOTE).enabledWhen(this::hasUsableVault)
        .description("Create a note in the selected folder").run(this::newNote));
    reg(AppAction.of("note.save", "Save note").category("Note").shortcut(Shortcuts.SAVE).enabledWhen(() -> currentTab() != null)
        .gestureSafe().run(() -> saveTab(currentTab(), true)));
    reg(AppAction.of("note.saveAll", "Save all notes").category("Note").enabledWhen(() -> anyDirty()).run(this::saveAll));
    reg(AppAction.of("note.close", "Close tab").category("Note").shortcut(Shortcuts.CLOSE_NOTE).enabledWhen(() -> currentTab() != null)
        .run(() -> closeTab(currentTab())));
    reg(AppAction.of("note.rename", "Rename note…").category("Note").enabledWhen(() -> selectedOrCurrentNote() != null).run(this::renameNote));
    reg(AppAction.of("note.delete", "Delete note…").category("Note").enabledWhen(() -> selectedNoteInTree() != null).destructive()
        .run(this::deleteNote));
    reg(AppAction.of("folder.new", "New folder…").category("Note").enabledWhen(this::hasUsableVault).run(this::newFolder));
    reg(AppAction.of("folder.delete", "Delete folder…").category("Note").enabledWhen(() -> selectedFolderInTree() != null).destructive()
        .run(this::deleteFolder));
    reg(AppAction.of("note.next", "Next note").category("Navigate").shortcut(Shortcuts.NEXT_NOTE).enabledWhen(this::hasUsableVault)
        .gestureSafe().run(() -> navigateNote(+1)));
    reg(AppAction.of("note.prev", "Previous note").category("Navigate").shortcut(Shortcuts.PREV_NOTE).enabledWhen(this::hasUsableVault)
        .gestureSafe().run(() -> navigateNote(-1)));
    reg(AppAction.of("tab.next", "Next tab").category("Navigate").shortcut(Shortcuts.NEXT_TAB).enabledWhen(() -> tabs.getTabs().size() > 1)
        .gestureSafe().run(() -> cycleTab(+1)));
    reg(AppAction.of("tab.prev", "Previous tab").category("Navigate").shortcut(Shortcuts.PREV_TAB).enabledWhen(() -> tabs.getTabs().size() > 1)
        .gestureSafe().run(() -> cycleTab(-1)));
    reg(AppAction.of("context.next", "Next item (focused list)").category("Navigate").gestureSafe().run(() -> moveInContext(+1)));
    reg(AppAction.of("context.prev", "Previous item (focused list)").category("Navigate").gestureSafe().run(() -> moveInContext(-1)));
    reg(AppAction.of("context.open", "Open highlighted item (focused list)").category("Navigate").gestureSafe()
        .run(this::activateInContext));
    reg(AppAction.of("editor.acceptSuggestion", "Accept highlighted link suggestion").category("Editor").gestureSafe()
        .enabledWhen(() -> currentTab() != null && currentTab().editor() instanceof skrib.ui.main.NoteEditorView view
            && view.editor().hasHighlightedSuggestion())
        .run(() -> {
          if (currentTab() != null && currentTab().editor() instanceof skrib.ui.main.NoteEditorView view) {
            view.editor().acceptHighlightedSuggestion();
          }
        }));
    reg(AppAction.of("note.togglePin", "Add/remove favourite").category("Note").enabledWhen(() -> selectedOrCurrentNote() != null)
        .run(this::togglePin));
    reg(AppAction.of("note.import", "Import (Markdown / text / HTML)…").category("Note").enabledWhen(this::hasUsableVault).run(this::importNotes));
    reg(AppAction.of("note.export", "Export current note…").category("Note").enabledWhen(() -> currentTab() != null).run(this::exportNote));
    reg(AppAction.of("vault.exportMarkdown", "Export vault as Markdown…").category("Vault").enabledWhen(this::hasUsableVault).run(this::exportVault));
    reg(AppAction.of("vault.backupZip", "Back up vault as ZIP…").category("Vault").enabledWhen(this::hasUsableVault)
        .description("Copy the whole vault (notes, folders, attachments) into one verified ZIP file").run(this::backupVaultZip));
    reg(AppAction.of("vault.unusedAttachments", "Unused attachments…").category("Vault").enabledWhen(this::hasUsableVault)
        .run(this::showUnusedAttachments));
    reg(AppAction.of("note.restoreBackup", "Restore current note from backup…").category("Note").enabledWhen(() -> currentTab() != null)
        .run(this::restoreBackup));
    reg(AppAction.of("note.quickSwitch", "Open note by name…").category("Navigate").shortcut(Shortcuts.QUICK_SWITCHER)
        .enabledWhen(this::hasUsableVault).run(this::showQuickSwitcher));
    // ---- edit
    reg(AppAction.of("edit.find", "Find & replace in note").category("Edit").shortcut(Shortcuts.FIND_IN_NOTE)
        .enabledWhen(() -> currentTab() != null).run(() -> currentTab().editor().showFind(true)));
    reg(AppAction.of("edit.link", "Insert or edit link…").category("Edit")
        .description("Insert a link, or edit the link at the caret (Ctrl+K in the editor)")
        .enabledWhen(() -> currentTab() != null && !currentTab().editor().isReadOnly())
        .run(() -> currentTab().editor().editInternalLink()));
    // ---- vault
    reg(AppAction.of("vault.open", "Open vault…").category("Vault").shortcut(Shortcuts.OPEN_VAULT).run(this::openVaultDialog));
    reg(AppAction.of("vault.create", "New vault (folder)…").category("Vault").run(this::createVault));
    reg(AppAction.of("vault.close", "Close active vault").category("Vault").enabledWhen(() -> workspace.active().isPresent())
        .run(() -> workspace.active().ifPresent(this::closeVault)));
    reg(AppAction.of("vault.refresh", "Refresh").category("Vault").enabledWhen(() -> workspace.active().isPresent())
        .run(() -> { refreshVaultStatus(); workspace.active().ifPresent(v -> scanVault(v, null)); }));
    // ---- view
    reg(AppAction.of("view.search", "Search notes").category("View").shortcut(Shortcuts.SEARCH).run(this::focusSearch));
    reg(AppAction.of("view.toggleSidebar", "Show/hide sidebar").category("View").shortcut(Shortcuts.TOGGLE_NOTES_LIST).gestureSafe()
        .run(this::toggleSidebar));
    reg(AppAction.of("view.zoomIn", "Zoom in editor").category("View").shortcut(Shortcuts.ZOOM_IN).gestureSafe()
        .run(() -> zoomBy(ZOOM_STEP)));
    reg(AppAction.of("view.zoomOut", "Zoom out editor").category("View").shortcut(Shortcuts.ZOOM_OUT).gestureSafe()
        .run(() -> zoomBy(1 / ZOOM_STEP)));
    reg(AppAction.of("view.zoomReset", "Reset editor zoom").category("View").shortcut(Shortcuts.ZOOM_RESET).gestureSafe()
        .run(() -> setZoom(1.0)));
    reg(AppAction.of("view.appZoomIn", "Zoom in app").category("View").run(() -> setAppZoom(appScale.getX() * ZOOM_STEP)));
    reg(AppAction.of("view.appZoomOut", "Zoom out app").category("View").run(() -> setAppZoom(appScale.getX() / ZOOM_STEP)));
    reg(AppAction.of("view.appZoomReset", "Reset app zoom").category("View").run(() -> setAppZoom(1.0)));
    reg(AppAction.of("editor.scrollUp", "Scroll up").category("View").gestureSafe().enabledWhen(() -> currentTab() != null)
        .run(() -> currentTab().editor().scrollBy(-120)));
    reg(AppAction.of("editor.scrollDown", "Scroll down").category("View").gestureSafe().enabledWhen(() -> currentTab() != null)
        .run(() -> currentTab().editor().scrollBy(120)));
    reg(AppAction.of("view.theme.light", "Light theme").category("View").run(() -> setTheme("light")));
    reg(AppAction.of("view.theme.dark", "Dark theme").category("View").run(() -> setTheme("dark")));
    reg(AppAction.of("view.theme.system", "Theme: follow Windows").category("View").run(() -> setTheme("system")));
    reg(AppAction.of("view.reducedMotion", "Toggle reduced motion").category("View").run(() -> {
      settings().reducedMotion = !settings().reducedMotion;
      context.saveSettingsAsync();
      gestures.service().applySettings(settings());
      refreshMenus();
    }));
    reg(AppAction.of("view.sort.name", "Sort notes by name (A–Z)").category("View").run(() -> setSort("NAME")));
    reg(AppAction.of("view.sort.nameDesc", "Sort notes by name (Z–A)").category("View").run(() -> setSort("NAME_DESC")));
    reg(AppAction.of("view.sort.modified", "Sort notes by recently modified").category("View").run(() -> setSort("MODIFIED")));
    reg(AppAction.of("view.palette", "Command palette").category("View").shortcut(Shortcuts.COMMAND_PALETTE).run(this::showPalette));
    // ---- gestures
    reg(AppAction.of("gestures.toggle", "Turn hand gestures on/off").category("Hands Free").shortcut(Shortcuts.TOGGLE_GESTURES)
        .run(() -> gesturesToggleItem.setSelected(!gesturesToggleItem.isSelected())));
    reg(AppAction.of("gestures.pause", "Pause/resume gesture control").category("Hands Free").shortcut(Shortcuts.PAUSE_GESTURES)
        .gestureSafe().run(() -> pauseItem.setSelected(!pauseItem.isSelected())));
    reg(AppAction.of("gestures.setup", "Set up & practice gestures…").category("Hands Free").run(this::calibration));
    reg(AppAction.of("app.settings", "Settings…").category("Hands Free").shortcut(Shortcuts.SETTINGS).run(this::openSettings));
    reg(AppAction.of("gestures.diagnostics", "Diagnostics…").category("Hands Free").shortcut(Shortcuts.DIAGNOSTICS)
        .run(() -> DiagnosticsWindow.show(stage, gestures.service())));
    // ---- links & graph
    reg(AppAction.of("view.graph", "Graph view").category("View").shortcut(Shortcuts.GRAPH)
        .description("Show the notes and their [[links]] as a graph").run(this::toggleGraph));
    reg(AppAction.of("view.graphLocal", "Graph of the current note").category("View").enabledWhen(() -> currentTab() != null)
        .run(() -> {
          showGraph(true);
          graph.setLocal(true);
        }));
    reg(AppAction.of("view.backlinks", "Show/hide backlinks panel").category("View").shortcut(Shortcuts.BACKLINKS)
        .run(this::toggleBacklinks));
    reg(AppAction.of("vault.brokenLinks", "Broken links…").category("Vault").run(this::showProblems));
    reg(AppAction.of("links.cancelIndexing", "Cancel link indexing").category("Vault").enabledWhen(links::isIndexing)
        .run(() -> {
          links.cancelIndexing();
          flash("Link indexing cancelled — links, backlinks and graph may be incomplete until Vault › Refresh");
        }));
    reg(AppAction.of("graph.zoomIn", "Graph: zoom in").category("Graph").enabledWhen(() -> graphVisible).gestureSafe()
        .run(() -> graph.zoom(1.25)));
    reg(AppAction.of("graph.zoomOut", "Graph: zoom out").category("Graph").enabledWhen(() -> graphVisible).gestureSafe()
        .run(() -> graph.zoom(0.8)));
    reg(AppAction.of("graph.reset", "Graph: fit to window").category("Graph").enabledWhen(() -> graphVisible).gestureSafe()
        .run(() -> graph.reset()));
    reg(AppAction.of("graph.toggleMode", "Graph: toggle local/global").category("Graph").enabledWhen(() -> graphVisible).gestureSafe()
        .run(() -> graph.toggleMode()));
    reg(AppAction.of("graph.center", "Graph: center selected node").category("Graph")
        .enabledWhen(() -> graphVisible && graph.hasSelection()).gestureSafe().run(() -> graph.centerSelected()));
    reg(AppAction.of("graph.openAtPointer", "Graph: open node under pointer or selected node").category("Graph")
        .enabledWhen(() -> graphVisible && graph.hasGestureTarget()).gestureSafe().run(() -> graph.openGestureTarget()));

    // ---- help
    reg(AppAction.of("help.open", "Help").category("Help").shortcut(Shortcuts.HELP).run(this::showHelp));
    reg(AppAction.of("help.shortcuts", "Keyboard shortcuts").category("Help").run(this::showShortcuts));
    reg(AppAction.of("help.privacy", "Privacy").category("Help").run(this::showPrivacy));
    reg(AppAction.of("help.troubleshooting", "Troubleshooting").category("Help").run(() -> showHelpTopic("troubleshooting")));
    reg(AppAction.of("help.gestures", "Hand gestures help").category("Help").run(() -> showHelpTopic("gestures")));
    reg(AppAction.of("help.about", "About Skrib").category("Help").run(this::showAbout));
    reg(AppAction.of("app.exit", "Exit").category("App").run(this::exit));
  }

  private void reg(AppAction a) {
    actions.register(a);
  }

  /** Run an action (used by menus/toolbar/palette/tests). */
  public boolean run(String id, ActionRegistry.Source source) {
    return actions.run(id, source);
  }

  public ActionRegistry actions() { return actions; }

  public Workspace workspace() { return workspace; }

  public GestureController gestures() { return gestures; }

  // ================================================================== menus / toolbar / status
  private MenuItem item(String id) {
    AppAction a = actions.require(id);
    MenuItem mi = new MenuItem(a.label());
    mi.setMnemonicParsing(false);
    mi.setUserData(a);
    mi.setOnAction(e -> actions.run(id, ActionRegistry.Source.MENU));
    menuRefreshers.add(() -> mi.setDisable(!a.isEnabled()));
    return mi;
  }

  private void buildMenus() {
    recentMenu = new Menu("Recent notes");
    Menu file = new Menu("_File");
    file.getItems().addAll(item("note.new"), item("folder.new"), item("note.quickSwitch"), new SeparatorMenuItem(), item("note.save"),
        item("note.saveAll"));
    CheckMenuItem autosave = new CheckMenuItem("Autosave");
    autosave.setSelected(settings().autosave);
    autosave.selectedProperty().addListener((o, a, b) -> {
      settings().autosave = b;
      context.saveSettingsAsync();
    });
    menuRefreshers.add(() -> autosave.setSelected(settings().autosave));
    file.getItems().addAll(autosave, item("note.close"), item("note.rename"), item("note.delete"), item("folder.delete"), recentMenu,
        new SeparatorMenuItem(), item("note.import"), item("note.export"), item("vault.exportMarkdown"), item("vault.backupZip"), item("note.restoreBackup"),
        new SeparatorMenuItem(), item("app.exit"));
    file.setOnShowing(e -> rebuildRecentMenu());

    Menu edit = new Menu("_Edit");
    edit.getItems().addAll(item("edit.find"), item("edit.link"), item("view.palette"));

    Menu vault = new Menu("_Vault");
    vault.getItems().addAll(item("vault.open"), item("vault.create"), item("vault.close"), item("vault.refresh"),
        new SeparatorMenuItem(), item("vault.brokenLinks"), item("vault.unusedAttachments"), item("links.cancelIndexing"));

    Menu view = new Menu("V_iew");
    Menu sort = new Menu("Sort notes");
    ToggleGroup sg = new ToggleGroup();
    sort.getItems().addAll(radio("view.sort.name", "Name (A–Z)", sg, () -> "NAME".equals(settings().sortMode)),
        radio("view.sort.nameDesc", "Name (Z–A)", sg, () -> "NAME_DESC".equals(settings().sortMode)),
        radio("view.sort.modified", "Recently modified", sg, () -> "MODIFIED".equals(settings().sortMode)));
    Menu themeMenu = new Menu("Theme");
    ToggleGroup tg = new ToggleGroup();
    themeMenu.getItems().addAll(radio("view.theme.light", "Light", tg, () -> "light".equals(settings().theme)),
        radio("view.theme.dark", "Dark", tg, () -> "dark".equals(settings().theme)),
        radio("view.theme.system", "Follow Windows", tg, () -> "system".equals(settings().theme)));
    CheckMenuItem reduced = new CheckMenuItem("Reduced motion");
    reduced.setOnAction(e -> actions.run("view.reducedMotion", ActionRegistry.Source.MENU));
    menuRefreshers.add(() -> reduced.setSelected(settings().reducedMotion));
    view.getItems().addAll(item("view.toggleSidebar"), item("view.backlinks"), item("view.graph"), item("view.graphLocal"),
        item("view.search"), item("view.palette"), new SeparatorMenuItem(),
        item("view.zoomIn"), item("view.zoomOut"), item("view.zoomReset"),
        item("view.appZoomIn"), item("view.appZoomOut"), item("view.appZoomReset"),
        new SeparatorMenuItem(), sort, item("note.togglePin"),
        themeMenu, reduced);

    Menu hands = new Menu("_Hands Free");
    gesturesToggleItem = new CheckMenuItem("Detect Hand Gestures");
    gesturesToggleItem.selectedProperty().addListener((o, a, on) -> {
      if (suppressGestureToggle) return;
      if (on) enableGestures();
      else disableGestures();
    });
    pauseItem = new CheckMenuItem("Pause gesture control");
    pauseItem.selectedProperty().addListener((o, a, b) -> {
      gestures.service().setPaused(b);
      flash(b ? "Gesture control paused" : "Gesture control resumed");
    });
    profileMenu = new Menu("Gesture profile");
    hands.getItems().addAll(gesturesToggleItem, pauseItem, profileMenu, new SeparatorMenuItem(), item("gestures.setup"),
        item("app.settings"), item("gestures.diagnostics"));

    Menu help = new Menu("_Help");
    help.getItems().addAll(item("help.open"), item("help.shortcuts"), item("view.palette"), item("help.gestures"), item("help.troubleshooting"), item("help.privacy"), item("help.about"));

    menuBar.getMenus().addAll(file, edit, vault, view, hands, help);
    for (Menu m : menuBar.getMenus()) m.setOnShowing(withRefresh(m.getOnShowing()));
  }

  private javafx.event.EventHandler<javafx.event.Event> withRefresh(javafx.event.EventHandler<javafx.event.Event> prev) {
    return e -> {
      if (prev != null) prev.handle(e);
      refreshMenus();
    };
  }

  private RadioMenuItem radio(String id, String label, ToggleGroup g, java.util.function.BooleanSupplier selected) {
    RadioMenuItem r = new RadioMenuItem(label);
    r.setToggleGroup(g);
    r.setOnAction(e -> actions.run(id, ActionRegistry.Source.MENU));
    menuRefreshers.add(() -> r.setSelected(selected.getAsBoolean()));
    return r;
  }

  private void refreshMenus() {
    menuRefreshers.forEach(Runnable::run);
  }

  private Node buildToolbar() {
    HBox bar = new HBox();
    bar.getStyleClass().add("app-toolbar");
    bar.setAlignment(Pos.CENTER_LEFT);
    bar.getChildren().addAll(
        toolButton("note.new", "New note", Icons.PLUS),
        toolButton("vault.open", "Open vault", Icons.FOLDER_OPEN),
        toolButton("view.search", "Search", Icons.SEARCH),
        toolButton("view.palette", "Commands", Icons.COMMAND));
    graphButtonSlot = new HBox();
    bar.getChildren().add(graphButtonSlot);
    Region gap = new Region();
    HBox.setHgrow(gap, Priority.ALWAYS);
    gestureChip.getStyleClass().addAll("tool-button", "gesture-chip");
    gestureChip.setGraphic(Icons.icon(Icons.HAND, 14));
    gestureChip.setId("gestureChip");
    gestureChip.setOnAction(e -> {
      ContextMenu m = new ContextMenu();
      MenuItem toggle = new MenuItem(gestures.service().isOn() ? "Turn gestures off" : "Turn gestures on");
      toggle.setOnAction(x -> actions.run("gestures.toggle", ActionRegistry.Source.TOOLBAR));
      MenuItem pause = new MenuItem(pauseItem.isSelected() ? "Resume gestures (F8)" : "Pause gestures (F8)");
      pause.setOnAction(x -> actions.run("gestures.pause", ActionRegistry.Source.TOOLBAR));
      pause.setDisable(!gestures.service().isOn());
      MenuItem setup = new MenuItem("Set up & practice…");
      setup.setOnAction(x -> actions.run("gestures.setup", ActionRegistry.Source.TOOLBAR));
      MenuItem diag = new MenuItem("Diagnostics…");
      diag.setOnAction(x -> actions.run("gestures.diagnostics", ActionRegistry.Source.TOOLBAR));
      m.getItems().addAll(toggle, pause, setup, diag);
      m.show(gestureChip, javafx.geometry.Side.BOTTOM, 0, 4);
    });
    bar.getChildren().addAll(gap, gestureChip, toolButton("help.open", "Help", Icons.HELP));
    return bar;
  }

  private HBox graphButtonSlot;

  /** Adds a toolbar button for an action registered later (e.g. the graph). */
  public void addToolbarAction(String id, String text, String icon) {
    graphButtonSlot.getChildren().add(toolButton(id, text, icon));
  }

  private Button toolButton(String id, String text, String icon) {
    AppAction a = actions.require(id);
    Button b = new Button(text, Icons.icon(icon, 15));
    b.getStyleClass().add("tool-button");
    b.setId("tb-" + id.replace('.', '-'));
    String sc = a.shortcutId() == null ? "" : settings().shortcuts.getOrDefault(a.shortcutId(), "");
    b.setTooltip(new Tooltip(a.label() + (sc.isBlank() ? "" : "  (" + sc.replace("Shortcut", "Ctrl") + ")")));
    b.setAccessibleText(a.label());
    b.setOnAction(e -> actions.run(id, ActionRegistry.Source.TOOLBAR));
    b.setFocusTraversable(true);
    return b;
  }

  private Node buildStatusBar() {
    HBox bar = new HBox();
    bar.getStyleClass().add("status-bar");
    bar.setAlignment(Pos.CENTER_LEFT);
    saveStatus.setId("saveStatus");
    wordCount.setId("wordCount");
    feedback.getStyleClass().add("gesture-feedback");
    feedback.setId("feedback");
    gestureStatus.setId("gestureStatus");
    contextLabel.setId("gestureContext");
    cameraLabel.setId("cameraLabel");
    cameraLabel.getStyleClass().add("camera-off");
    Region gap = new Region();
    HBox.setHgrow(gap, Priority.ALWAYS);
    indexStatus.setId("indexStatus");
    indexStatus.setTooltip(new Tooltip("Click to cancel link indexing"));
    indexStatus.setOnAction(e -> actions.run("links.cancelIndexing", ActionRegistry.Source.MENU));
    setIndexStatus("");
    bar.getChildren().addAll(wordCount, saveStatus, feedback, indexStatus, gap, contextLabel, gestureStatus, cameraLabel);
    return bar;
  }

  private void buildEmptyState() {
    emptyState.getStyleClass().add("empty-state");
    Label title = new Label("No note open");
    title.getStyleClass().add("title");
    Label hint = new Label("Open a note from the sidebar, or press Ctrl+P to find one by name.");
    hint.getStyleClass().add("muted");
    hint.setWrapText(true);
    Button newNote = new Button("New note", Icons.icon(Icons.PLUS, 14));
    newNote.setOnAction(e -> actions.run("note.new", ActionRegistry.Source.TOOLBAR));
    Button openVault = new Button("Open vault", Icons.icon(Icons.FOLDER_OPEN, 14));
    openVault.setOnAction(e -> actions.run("vault.open", ActionRegistry.Source.TOOLBAR));
    Button help = new Button("Help", Icons.icon(Icons.HELP, 14));
    help.setOnAction(e -> actions.run("help.open", ActionRegistry.Source.TOOLBAR));
    HBox buttons = new HBox(8, newNote, openVault, help);
    buttons.setAlignment(Pos.CENTER);
    emptyState.getChildren().addAll(title, hint, buttons);
    emptyState.setId("emptyState");
  }

  private void updateEmptyState() {
    boolean none = tabs.getTabs().isEmpty();
    emptyState.setVisible(none && !graphVisible);
    emptyState.setManaged(none && !graphVisible);
    tabs.setVisible(!none);
    if (none) {
      wordCount.setText("");
      setSaveStatus("", "save-ok");
    }
    updateTitle();
  }

  private void setSaveStatus(String text, String style) {
    saveStatus.setText(text);
    saveStatus.getStyleClass().removeAll("save-ok", "save-dirty", "save-progress", "save-error");
    saveStatus.getStyleClass().add(style);
  }

  private void flash(String text) {
    feedback.setText(text);
    feedbackTimer.playFromStart();
  }

  // ================================================================== shortcuts
  private void applyShortcuts() {
    keymap.clear();
    for (AppAction a : actions.all()) {
      if (a.shortcutId() == null) continue;
      String combo = settings().shortcuts.get(a.shortcutId());
      if (combo == null || combo.isBlank()) continue;
      try {
        keymap.put(KeyCombination.valueOf(combo), a.id());
      } catch (RuntimeException e) {
        LOG.warning("invalid shortcut ignored for " + a.id());
      }
    }
    // show accelerators in menus (display only; the scene filter handles the keys)
    for (Menu m : menuBar.getMenus()) setAccelerators(m.getItems());
  }

  private void setAccelerators(List<MenuItem> items) {
    for (MenuItem mi : items) {
      if (mi instanceof Menu sub) setAccelerators(sub.getItems());
      if (mi.getUserData() instanceof AppAction a && a.shortcutId() != null) {
        String combo = settings().shortcuts.get(a.shortcutId());
        try {
          mi.setAccelerator(combo == null || combo.isBlank() ? null : KeyCombination.valueOf(combo));
        } catch (RuntimeException e) {
          mi.setAccelerator(null);
        }
      }
    }
    if (gesturesToggleItem != null) gesturesToggleItem.setAccelerator(accel(Shortcuts.TOGGLE_GESTURES));
    if (pauseItem != null) pauseItem.setAccelerator(accel(Shortcuts.PAUSE_GESTURES));
  }

  private KeyCombination accel(String shortcutId) {
    try {
      String c = settings().shortcuts.get(shortcutId);
      return c == null || c.isBlank() ? null : KeyCombination.valueOf(c);
    } catch (RuntimeException e) {
      return null;
    }
  }

  /** Scene filter: runs before the editor so shortcuts work while typing. */
  private void onShortcut(KeyEvent e) {
    for (Map.Entry<KeyCombination, String> s : keymap.entrySet()) {
      if (s.getKey().match(e)) {
        e.consume();
        runFocusedShortcut(s.getValue());
        return;
      }
    }
    if (!e.isShortcutDown() || e.isAltDown()) return;
    String alias = switch (e.getCode()) {
      case PLUS, ADD -> Shortcuts.ZOOM_IN;
      case EQUALS -> e.isShiftDown() ? Shortcuts.ZOOM_IN : null;
      case SUBTRACT -> e.isShiftDown() ? null : Shortcuts.ZOOM_OUT;
      case NUMPAD0 -> e.isShiftDown() ? null : Shortcuts.ZOOM_RESET;
      default -> null;
    };
    if (alias != null && Shortcuts.DEFAULTS.get(alias).equals(settings().shortcuts.get(alias))) {
      String action = keymap.get(KeyCombination.valueOf(Shortcuts.DEFAULTS.get(alias)));
      if (action != null) {
        e.consume();
        runFocusedShortcut(action);
      }
    }
  }

  private void runFocusedShortcut(String action) {
    NoteTab tab = currentTab();
    Node focus = stage.getScene().getFocusOwner();
    if (graphVisible || tab == null || !isInside(focus, tab.editor().node())) {
      action = switch (action) {
        case "view.zoomIn" -> "view.appZoomIn";
        case "view.zoomOut" -> "view.appZoomOut";
        case "view.zoomReset" -> "view.appZoomReset";
        default -> action;
      };
    }
    actions.run(action, ActionRegistry.Source.SHORTCUT);
  }

  // ================================================================== session
  private void restoreSession() {
    restoring = true;
    Settings s = settings();
    for (String p : s.openVaults) {
      Settings.VaultEntry entry = entry(p);
      Workspace.OpenResult r = workspace.restore(Paths.get(p), entry != null ? entry.name : null);
      if (r instanceof Workspace.Overlaps o) LOG.warning("skipped overlapping vault from session (inside/contains " + o.other().name() + ")");
    }
    if (s.activeVault != null) workspace.byPath(Paths.get(s.activeVault)).filter(v -> v.status().usable()).ifPresent(workspace::setActive);
    refreshVaultList();
    workspace.vaults().forEach(v -> {
      if (v.status().usable()) scanVault(v, null);
    });
    workspace.active().ifPresentOrElse(this::showVault, () -> sidebar.setVaults(workspace.vaults(), null));
    // tabs
    List<Settings.TabEntry> saved = new ArrayList<>(s.openTabs);
    int active = s.activeTab;
    List<String> skipped = new ArrayList<>();
    List<CompletableFuture<NoteTab>> opening = new ArrayList<>();
    for (Settings.TabEntry t : saved) {
      Optional<Workspace.Vault> v = workspace.byPath(Paths.get(t.vault));
      if (v.isEmpty() || !v.get().status().usable()) {
        skipped.add(t.note);
        continue;
      }
      Path file = v.get().root().resolve(t.note);
      if (!Files.isRegularFile(file) || !NoteFiles.isNote(file)) {
        skipped.add(t.note);
        continue;
      }
      opening.add(openTab(v.get(), Workspace.canonical(file), false));
    }
    CompletableFuture.allOf(opening.toArray(CompletableFuture[]::new)).whenComplete((x, err) -> Platform.runLater(() -> {
      restoring = false;
      if (active >= 0 && active < tabs.getTabs().size()) tabs.getSelectionModel().select(active);
      if (!skipped.isEmpty()) flash("Not restored (missing): " + String.join(", ", skipped));
      persistSession();
    }));
    if (opening.isEmpty()) restoring = false;
  }

  private Settings.VaultEntry entry(String path) {
    String key = Workspace.key(Workspace.canonical(Paths.get(path)));
    for (Settings.VaultEntry e : settings().vaults) {
      if (Workspace.key(Workspace.canonical(Paths.get(e.path))).equals(key)) return e;
    }
    return null;
  }

  private Settings.VaultEntry entry(Workspace.Vault v) {
    Settings.VaultEntry e = entry(v.root().toString());
    if (e == null) {
      e = new Settings.VaultEntry(v.root().toString());
      settings().vaults.add(e);
    }
    return e;
  }

  /** Write workspace + tabs into settings (async save). */
  private void persistSession() {
    if (restoring) return;
    Settings s = settings();
    s.openVaults = new ArrayList<>();
    for (Workspace.Vault v : workspace.vaults()) {
      s.openVaults.add(v.root().toString());
      Settings.VaultEntry e = entry(v);
      e.name = v.hasCustomName() ? v.name() : null;
    }
    s.activeVault = workspace.active().map(v -> v.root().toString()).orElse(null);
    s.vaultPath = s.activeVault; // schema-1 compatibility
    s.openTabs = new ArrayList<>();
    for (Tab t : tabs.getTabs()) {
      NoteTab nt = (NoteTab) t;
      s.openTabs.add(new Settings.TabEntry(nt.vault().root().toString(), nt.relPath()));
    }
    s.activeTab = tabs.getSelectionModel().getSelectedIndex();
    s.searchScope = sidebar.searchAllVaults() ? "all" : "vault";
    context.saveSettingsAsync();
  }

  // ================================================================== vaults
  private boolean hasUsableVault() {
    return workspace.active().map(v -> v.status().usable()).orElse(false);
  }

  private String vaultColor(Workspace.Vault v) {
    int i = workspace.vaults().indexOf(v);
    return VAULT_COLORS[Math.floorMod(i < 0 ? v.key().hashCode() : i, VAULT_COLORS.length)];
  }

  private void openVaultDialog() {
    DirectoryChooser dc = new DirectoryChooser();
    dc.setTitle("Open a folder as a vault");
    File initial = workspace.active().map(v -> v.root().getParent()).map(Path::toFile).orElse(new File(System.getProperty("user.home")));
    if (initial != null && initial.isDirectory()) dc.setInitialDirectory(initial);
    File chosen = dc.showDialog(stage);
    if (chosen != null) openVault(chosen.toPath());
  }

  /** Open (or switch to) a vault. Returns the vault if it is open afterwards. */
  public Optional<Workspace.Vault> openVault(Path folder) {
    Workspace.OpenResult r = workspace.open(folder, null);
    switch (r) {
      case Workspace.Opened o -> {
        Workspace.Vault v = o.vault();
        entry(v);
        workspace.setActive(v);
        refreshVaultList();
        showVault(v);
        scanVault(v, null);
        persistSession();
        flash("Opened vault " + v.name());
        return Optional.of(v);
      }
      case Workspace.AlreadyOpen a -> {
        workspace.setActive(a.vault());
        refreshVaultList();
        showVault(a.vault());
        flash(a.vault().name() + " is already open");
        return Optional.of(a.vault());
      }
      case Workspace.Overlaps ov -> {
        Dialogs.error(stage, "Overlapping vaults", ov.nestedInExisting()
            ? "This folder is inside the open vault \"" + ov.other().name() + "\" (" + ov.other().root() + ").\n\n"
                + "Its notes are already part of that vault. Open the outer vault's folder, or close it first."
            : "This folder contains the open vault \"" + ov.other().name() + "\" (" + ov.other().root() + ").\n\n"
                + "Close that vault first, so no note belongs to two vaults.");
        return Optional.empty();
      }
      case Workspace.Unavailable u -> {
        Dialogs.error(stage, "Cannot open vault", u.path() + "\n\n" + u.status().label + ".");
        return Optional.empty();
      }
    }
  }

  private void createVault() {
    DirectoryChooser dc = new DirectoryChooser();
    dc.setTitle("Choose where to create the new vault folder");
    File parent = dc.showDialog(stage);
    if (parent == null) return;
    Optional<String> name = Dialogs.text(stage, "New vault", "Name of the new vault folder (in \"" + parent.getName() + "\"):", "My Vault");
    if (name.isEmpty()) return;
    Optional<String> problem = NoteFiles.validateName(name.get());
    if (problem.isPresent()) {
      Dialogs.error(stage, "Invalid name", problem.get());
      return;
    }
    Path dir = parent.toPath().resolve(name.get().trim());
    ioThen(() -> Files.createDirectory(dir), created -> openVault(created), "The vault folder could not be created (it may already exist).");
  }

  private Workspace.Vault vaultClosePrompt;

  /** Close a vault: resolves unsaved tabs first; never touches the folder. */
  public boolean closeVault(Workspace.Vault v) {
    if (!workspace.vaults().contains(v)) return false;
    List<NoteTab> mine = tabsOf(v);
    if (vaultSaveInProgress(mine)) return false;
    List<NoteTab> dirty = mine.stream().filter(NoteTab::isDirty).toList();
    if (dirty.isEmpty()) {
      finishCloseVault(v);
      return true;
    }
    Optional<ButtonType> choice;
    vaultClosePrompt = v;
    try {
      choice = askUnsaved(dirty, "Close vault \"" + v.name() + "\"");
    } finally {
      vaultClosePrompt = null;
    }
    if (choice.isEmpty() || vaultSaveInProgress(tabsOf(v))) return false;
    if (choice.get() == Dialogs.DISCARD) {
      finishCloseVault(v);
    } else {
      afterSuccessfulSaves(dirty, true, () -> {
        if (tabsOf(v).stream().anyMatch(NoteTab::isDirty)) {
          flash("A Skrib changed while saving. Close the vault again when ready.");
        } else finishCloseVault(v);
      });
    }
    return true;
  }

  private boolean vaultSaveInProgress(List<NoteTab> mine) {
    if (mine.stream().noneMatch(t -> t.saving)) return false;
    flash("A Skrib is still saving. Close the vault again when ready.");
    return true;
  }

  private void finishCloseVault(Workspace.Vault v) {
    if (!workspace.vaults().contains(v)) return;
    Settings.VaultEntry e = entry(v);
    if (v == sidebar.shownVault()) e.expanded = new ArrayList<>(sidebar.expandedFolders());
    vaultStates.remove(v.key());
    workspace.close(v);
    sidebar.clearSearchResults();
    refreshSearch();
    links.closeVault(v);
    tabsOf(v).forEach(this::removeTab);
    refreshVaultList();
    workspace.active().ifPresent(this::showVault);
    persistSession();
    flash("Closed vault " + v.name());
  }

  private void refreshVaultList() {
    sidebar.setVaults(workspace.vaults(), workspace.active().orElse(null));
  }

  private void refreshVaultStatus() {
    List<Workspace.Vault> changed = workspace.refreshStatus();
    if (changed.isEmpty()) return;
    refreshVaultList();
    for (Workspace.Vault v : changed) {
      if (v == sidebar.shownVault()) showVault(v);
      if (!v.status().usable()) flash("Vault " + v.name() + ": " + v.status().label);
      else scanVault(v, null);
    }
  }

  /** Show a vault in the sidebar (cached scan if available). */
  private void showVault(Workspace.Vault v) {
    if (sidebar.shownVault() != null && sidebar.shownVault() != v && workspace.vaults().contains(sidebar.shownVault())) {
      entry(sidebar.shownVault()).expanded = new ArrayList<>(sidebar.expandedFolders());
    }
    if (!v.status().usable()) {
      sidebar.showUnavailable(v);
      return;
    }
    VaultState st = vaultStates.get(v.key());
    if (st != null && st.root != null) {
      Path sel = currentTab() != null && currentTab().vault() == v ? currentTab().file() : null;
      sidebar.showTree(v, st.root, new HashSet<>(entry(v).expanded), sel);
    } else sidebar.showLoading(v);
    if (sidebar.isSearching()) searchDebounce.playFromStart();
  }

  private void scanVault(Workspace.Vault v, Path select) {
    VaultState st = vaultStates.computeIfAbsent(v.key(), k -> new VaultState());
    int gen = ++st.generation;
    NoteIndex.Sort sort = NoteIndex.Sort.valueOf(settings().sortMode);
    Set<Path> pinned = new HashSet<>();
    settings().pinnedNotes.forEach(p -> pinned.add(Paths.get(p)));
    Path root = v.root();
    CompletableFuture.supplyAsync(() -> {
      try {
        return NoteIndex.scan(root, sort, pinned);
      } catch (IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
    }, io()).whenComplete((node, err) -> Platform.runLater(() -> {
      if (!workspace.vaults().contains(v) || st != vaultStates.get(v.key()) || gen != st.generation) return; // stale
      if (err != null) {
        LOG.warning("vault scan failed: " + err.getClass().getSimpleName());
        refreshVaultStatus();
        return;
      }
      st.root = node;
      st.notes = NoteIndex.flattenNotes(node);
      links.sync(v);
      if (workspace.active().orElse(null) == v) {
        Path sel = select != null ? select : (currentTab() != null && currentTab().vault() == v ? currentTab().file() : null);
        sidebar.showTree(v, node, new HashSet<>(entry(v).expanded), sel);
      }
      if (!pendingSearchQuery.isEmpty() && (sidebar.searchAllVaults() || workspace.active().orElse(null) == v)) {
        refreshSearch();
      }
    }));
  }

  // VaultSidebar.Listener ---------------------------------------------
  @Override public void vaultSelected(Workspace.Vault v) {
    workspace.setActive(v);
    showVault(v);
    if (v.status().usable() && vaultStates.get(v.key()) == null) scanVault(v, null);
    persistSession();
  }

  @Override public void vaultMenu(Workspace.Vault v, String command) {
    switch (command) {
      case "close" -> closeVault(v);
      case "rename" -> Dialogs.text(stage, "Rename vault", "Display name for " + v.root() + " (the folder is not renamed):", v.name())
          .ifPresent(n -> {
            v.rename(n);
            links.sync(v);
            refreshVaultList();
            forEachTab(NoteTab::refreshLabels);
            persistSession();
          });
      case "reveal" -> reveal(v.root());
      case "locate" -> {
        DirectoryChooser dc = new DirectoryChooser();
        dc.setTitle("Locate the folder of vault \"" + v.name() + "\"");
        File f = dc.showDialog(stage);
        if (f == null) return;
        String oldPath = v.root().toString();
        Workspace.OpenResult r = workspace.relocate(v, f.toPath());
        if (r instanceof Workspace.Opened) {
          Settings.VaultEntry e = entry(oldPath);
          if (e != null) e.path = v.root().toString();
          refreshVaultList();
          workspace.setActive(v);
          scanVault(v, null);
          showVault(v);
          persistSession();
        } else {
          Dialogs.error(stage, "Cannot use this folder", describe(r));
        }
      }
      default -> { }
    }
  }

  private static String describe(Workspace.OpenResult r) {
    return switch (r) {
      case Workspace.AlreadyOpen a -> "That folder is already open as \"" + a.vault().name() + "\".";
      case Workspace.Overlaps o -> "That folder overlaps the open vault \"" + o.other().name() + "\".";
      case Workspace.Unavailable u -> u.status().label + ".";
      case Workspace.Opened o -> "";
    };
  }

  @Override public void openVaultRequested() { openVaultDialog(); }

  @Override public void noteActivated(Path note, boolean newTab) {
    openNote(note);
  }

  @Override public void treeExpansionChanged(Workspace.Vault v) {
    entry(v).expanded = new ArrayList<>(sidebar.expandedFolders());
  }

  @Override public void treeContextMenu(Path item, ContextMenu menu) {
    menu.getItems().clear();
    menu.getItems().addAll(item("note.new"), item("folder.new"));
    if (item != null && !Files.isDirectory(item)) menu.getItems().addAll(item("note.rename"), item("note.togglePin"), item("note.delete"));
    if (item != null && Files.isDirectory(item)) menu.getItems().add(item("folder.delete"));
    menu.getItems().forEach(mi -> {
      if (mi.getUserData() instanceof AppAction a) mi.setDisable(!a.isEnabled());
    });
  }

  // ================================================================== tabs
  public NoteTab currentTab() {
    return (NoteTab) tabs.getSelectionModel().getSelectedItem();
  }

  private List<NoteTab> tabsOf(Workspace.Vault v) {
    List<NoteTab> out = new ArrayList<>();
    for (Tab t : tabs.getTabs()) {
      if (((NoteTab) t).vault() == v) out.add((NoteTab) t);
    }
    return out;
  }

  private void forEachTab(Consumer<NoteTab> c) {
    for (Tab t : new ArrayList<>(tabs.getTabs())) c.accept((NoteTab) t);
  }

  private Optional<NoteTab> tabFor(Path canonicalFile) {
    for (Tab t : tabs.getTabs()) {
      if (((NoteTab) t).isFor(canonicalFile)) return Optional.of((NoteTab) t);
    }
    return Optional.empty();
  }

  /** Open a note (in a new tab, or focus its existing tab). */
  public void openNote(Path note) {
    openNote(note, null);
  }

  private void openNote(Path note, Consumer<NoteTab> reveal) {
    if (!NoteFiles.isNote(note)) {
      Dialogs.error(stage, "Unsupported file type", "Skrib opens .html, .htm and .txt files:\n" + note.getFileName());
      return;
    }
    Path file = Workspace.canonical(note);
    Optional<Workspace.Vault> v = workspace.vaultFor(file);
    if (v.isEmpty()) {
      Dialogs.error(stage, "Not in an open vault", "This note is not inside an open vault:\n" + file);
      return;
    }
    long request = ++noteNavigation;
    boolean fromGraph = graphVisible;
    if (fromGraph) showGraph(false);
    Consumer<NoteTab> activate = tab -> {
      if (tab == null || request != noteNavigation || !tabs.getTabs().contains(tab)) return;
      tabs.getSelectionModel().select(tab);
      if (fromGraph || reveal != null) whenEditorReady(tab, t -> {
        if (fromGraph) t.editor().focusEditor();
        if (reveal != null) reveal.accept(t);
      });
    };
    Optional<NoteTab> existing = tabFor(file);
    if (existing.isPresent()) activate.accept(existing.get());
    else openTab(v.get(), file, false).thenAccept(activate);
  }

  private void whenEditorReady(NoteTab tab, Consumer<NoteTab> reveal) {
    long request = noteNavigation;
    Runnable apply = () -> Platform.runLater(() -> {
      if (request == noteNavigation && currentTab() == tab && !graphVisible) reveal.accept(tab);
    });
    var ready = tab.editor().readyProperty();
    if (ready.get()) apply.run();
    else ready.addListener(new javafx.beans.value.ChangeListener<Boolean>() {
      @Override public void changed(javafx.beans.value.ObservableValue<? extends Boolean> value, Boolean old, Boolean on) {
        if (!on) return;
        ready.removeListener(this);
        apply.run();
      }
    });
  }

  private CompletableFuture<NoteTab> openTab(Workspace.Vault v, Path file, boolean select) {
    CompletableFuture<NoteTab> done = new CompletableFuture<>();
    ioThen(() -> new Object[] {context.notes().read(file), NoteTab.DiskStamp.of(file)}, r -> {
      if (!workspace.vaults().contains(v)) {
        done.complete(null);
        return;
      }
      Optional<NoteTab> raced = tabFor(file);
      if (raced.isPresent()) {
        if (select) tabs.getSelectionModel().select(raced.get());
        done.complete(raced.get());
        return;
      }
      NoteTab tab = createTab(v, file);
      tab.setStamp((NoteTab.DiskStamp) r[1]);
      tab.editor().load((String) r[0], isPlainText(file), file, v.root());
      int idx = tabs.getSelectionModel().getSelectedIndex();
      tabs.getTabs().add(idx < 0 ? tabs.getTabs().size() : idx + 1, tab);
      if (select || tabs.getTabs().size() == 1) tabs.getSelectionModel().select(tab);
      rememberRecent(file);
      done.complete(tab);
    }, "Could not open the note.", () -> done.complete(null));
    return done;
  }

  private static boolean isPlainText(Path file) {
    return file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".txt");
  }

  private NoteTab createTab(Workspace.Vault v, Path file) {
    NoteTab[] ref = new NoteTab[1];
    EditorView view = EditorFactory.create(editorHost(v, () -> ref[0]));
    NoteTab tab = new NoteTab(v, file, view, vaultColor(v));
    ref[0] = tab;
    if (view instanceof skrib.ui.main.NoteEditorView nev) {
      nev.editor().setOnEnableEditingRequested(() -> enableEditingDespiteActiveContent(tab, nev));
    }
    tab.editor().setDark(theme.isDark());
    tab.editor().setZoom(settings().zoom);
    tab.editor().dirtyProperty().addListener((o, a, dirty) -> {
      if (tab == currentTab()) {
        setSaveStatus(dirty ? "Unsaved changes" : tab.saveStatus(), dirty ? "save-dirty" : "save-ok");
        updateTitle();
      }
    });
    tab.editor().wordCountProperty().addListener((o, a, n) -> {
      if (tab == currentTab()) showWordCount(n.intValue());
    });
    tab.setOnCloseRequest(e -> {
      e.consume();
      closeTab(tab);
    });
    tab.setContextMenu(tabCloseMenu(tab));
    return tab;
  }

  private ContextMenu tabCloseMenu(NoteTab tab) {
    MenuItem close = new MenuItem("Close current Skrib");
    close.setOnAction(e -> closeTab(tab));
    MenuItem right = new MenuItem("Close Skribs to the right");
    right.setOnAction(e -> closeTabsAround(tab, false, true));
    MenuItem left = new MenuItem("Close Skribs to the left");
    left.setOnAction(e -> closeTabsAround(tab, true, false));
    MenuItem others = new MenuItem("Close all Skribs but this");
    others.setOnAction(e -> closeTabsAround(tab, true, true));
    Menu multiple = new Menu("Close multiple Skribs", null, right, left, others);
    MenuItem all = new MenuItem("Close all Skribs");
    all.setOnAction(e -> closeTabs(openNoteTabs(), "Close all Skribs"));
    ContextMenu menu = new ContextMenu(close, multiple, new SeparatorMenuItem(), all);
    menu.setOnShowing(e -> {
      int index = tabs.getTabs().indexOf(tab);
      int size = tabs.getTabs().size();
      left.setDisable(index <= 0);
      right.setDisable(index < 0 || index == size - 1);
      others.setDisable(size <= 1);
      multiple.setDisable(size <= 1);
    });
    return menu;
  }

  private List<NoteTab> openNoteTabs() {
    return tabs.getTabs().stream().map(t -> (NoteTab) t).toList();
  }

  private void closeTabsAround(NoteTab anchor, boolean left, boolean right) {
    List<NoteTab> open = openNoteTabs();
    int index = open.indexOf(anchor);
    if (index < 0) return;
    List<NoteTab> closing = new ArrayList<>();
    if (left) closing.addAll(open.subList(0, index));
    if (right) closing.addAll(open.subList(index + 1, open.size()));
    closeTabs(closing, "Close multiple Skribs");
  }

  private skrib.editor.EditorHost editorHost(Workspace.Vault v, java.util.function.Supplier<NoteTab> tab) {
    return new skrib.editor.EditorHost() {
      @Override public String storeAttachment(Path noteFile, Path vaultRoot, byte[] data, String extension) throws IOException {
        String ref = skrib.notes.Attachments.store(vaultRoot, noteFile, data, extension);
        flash("Image saved to " + v.name() + " › " + skrib.notes.Attachments.FOLDER);
        return ref;
      }

      @Override public List<String> suggestLinks(String prefix, int limit) {
        return linkSuggestions(prefix, v, tab.get(), limit);
      }

      @Override public void openInternalLink(String rawTarget) {
        openLink(rawTarget, tab.get());
      }

      @Override public void openExternalLink(String url) {
        openExternal(url);
      }
    };
  }

  /** The note contains scripts/embedded objects: editing removes them, so back up first and ask. */
  private void enableEditingDespiteActiveContent(NoteTab t, skrib.ui.main.NoteEditorView nev) {
    if (!Dialogs.confirm(stage, "Edit note with active content", "\"" + t.title() + "\" contains scripts or embedded objects that "
        + "Skrib never runs. If you edit it, saving will remove that active content.\n\nA backup of the current file is made first "
        + "(File › Restore current note from backup…).", "Back up and edit")) return;
    ioThen(() -> context.notes().backups().backupIfDue(t.vault().root(), t.file(), true), b -> {
      nev.editor().enableEditingDespiteActiveContent();
      flash("Backup made — editing enabled");
    }, "Could not back up the note, so editing stays disabled.", null);
  }

  // ================================================================== vault backup & attachments
  private void backupVaultZip() {
    Workspace.Vault v = workspace.active().orElse(null);
    if (v == null) return;
    javafx.stage.FileChooser fc = new javafx.stage.FileChooser();
    fc.setTitle("Back up vault \"" + v.name() + "\" as ZIP");
    fc.getExtensionFilters().add(new javafx.stage.FileChooser.ExtensionFilter("ZIP archive", "*.zip"));
    fc.setInitialFileName(skrib.notes.VaultTools.datedName(v.name(), "backup") + ".zip");
    Path parent = v.root().getParent();
    if (parent != null && Files.isDirectory(parent)) fc.setInitialDirectory(parent.toFile());
    File chosen = fc.showSaveDialog(stage); // the system dialog asks before replacing an existing file
    if (chosen == null) return;
    Path zip = chosen.toPath().toString().toLowerCase(Locale.ROOT).endsWith(".zip") ? chosen.toPath() : Paths.get(chosen + ".zip");
    if (Workspace.isInside(v.root(), Workspace.canonical(zip.getParent()).resolve(zip.getFileName()))) {
      Dialogs.error(stage, "Back up vault", "Please choose a location outside the vault.");
      return;
    }
    saveAll(); // include the latest edits; the backup copies files on disk
    flash("Backing up " + v.name() + "…");
    io().execute(() -> {
      // queued after the saves above; the archive itself is written on its own thread
      CompletableFuture.supplyAsync(() -> {
        try {
          return skrib.notes.VaultTools.zipVault(v.root(), zip, (done, total) -> Platform.runLater(() ->
              flash("Backing up " + v.name() + "… " + done + "/" + total)), () -> closed);
        } catch (IOException e) {
          throw new java.io.UncheckedIOException(e);
        }
      }).whenComplete((r, err) -> Platform.runLater(() -> {
        if (err != null) {
          Throwable c = err.getCause() != null ? err.getCause() : err;
          LOG.warning("vault backup failed: " + c.getClass().getSimpleName());
          Dialogs.error(stage, "Back up vault", "The backup could not be written: " + c.getMessage() + "\n\nNo partial file was left behind.");
          return;
        }
        Dialogs.info(stage, "Back up vault", "Backed up " + r.files() + " file(s) (" + (r.bytes() / 1024) + " KB) of \"" + v.name()
            + "\" to\n" + r.zip() + "\n\nThe archive was verified after writing.");
      }));
    });
  }

  private void showUnusedAttachments() {
    Workspace.Vault v = workspace.active().orElse(null);
    if (v == null) return;
    VaultState st = vaultStates.get(v.key());
    List<Path> notes = st == null ? List.of() : List.copyOf(st.notes);
    ioThen(() -> skrib.notes.VaultTools.unusedAttachments(v.root(), notes, p -> context.notes().read(p)), unused -> {
      if (unused == null) {
        Dialogs.info(stage, "Unused attachments", "Some notes could not be read, so Skrib cannot tell which attachments are unused.");
        return;
      }
      if (unused.isEmpty()) {
        Dialogs.info(stage, "Unused attachments", "Every file in " + v.name() + " › " + skrib.notes.Attachments.FOLDER + " is used by a note.");
        return;
      }
      long bytes = 0;
      StringBuilder sb = new StringBuilder();
      for (int i = 0; i < unused.size(); i++) {
        try {
          bytes += Files.size(unused.get(i));
        } catch (IOException ignored) {
          // size is informational
        }
        if (i < 25) sb.append("\n • ").append(v.root().relativize(unused.get(i)).toString().replace('\\', '/'));
      }
      if (unused.size() > 25) sb.append("\n … and ").append(unused.size() - 25).append(" more");
      boolean trash = trashSupported();
      ButtonType remove = new ButtonType("Move to Recycle Bin…", ButtonBar.ButtonData.YES);
      ButtonType show = new ButtonType("Show folder", ButtonBar.ButtonData.OTHER);
      javafx.scene.control.Alert a = new javafx.scene.control.Alert(javafx.scene.control.Alert.AlertType.INFORMATION,
          unused.size() + " attachment(s) (" + (bytes / 1024) + " KB) are not referenced by any note in " + v.name() + ":\n" + sb
              + "\n\nNotes in other vaults or outside Skrib may still use them.", trash ? new ButtonType[] {remove, show, ButtonType.CLOSE}
              : new ButtonType[] {show, ButtonType.CLOSE});
      a.initOwner(stage);
      a.setTitle("Unused attachments");
      a.setHeaderText(null);
      Optional<ButtonType> c = a.showAndWait();
      if (c.isEmpty()) return;
      if (c.get() == show) reveal(v.root().resolve(skrib.notes.Attachments.FOLDER));
      if (c.get() == remove && Dialogs.confirm(stage, "Move to Recycle Bin", "Move " + unused.size()
          + " unused attachment(s) to the Recycle Bin? You can restore them from there.", "Move to Recycle Bin")) {
        ioThen(() -> {
          int n = 0;
          for (Path p : unused) {
            if (Files.isRegularFile(p)) {
              delete(p, true);
              n++;
            }
          }
          return n;
        }, n -> flash(n + " attachment(s) moved to the Recycle Bin"), "Some attachments could not be moved to the Recycle Bin.", null);
      }
    }, "Attachments could not be checked.", null);
  }

  // ================================================================== links, backlinks, graph
  private void buildLinkViews() {
    backlinks = new skrib.ui.main.BacklinksPanel(new skrib.ui.main.BacklinksPanel.Actions() {
      @Override public void openNote(skrib.links.NoteKey key) { openKey(key); }
      @Override public void followLink(skrib.links.LinkRef ref) { followRef(backlinks.shownNote(), ref); }
      @Override public void tagSelected(String tag) {
        showGraph(true);
        graph.setTagFilter(tag);
      }
      @Override public void showProblems() { MainWindow.this.showProblems(); }
    });
    graph = new skrib.ui.main.GraphPane(new skrib.ui.main.GraphPane.Host() {
      @Override public skrib.links.LinkIndex index() { return links.index(); }
      @Override public skrib.links.NoteKey currentNote() { return currentKey(); }
      @Override public void open(skrib.links.NoteKey key) { openKey(key); }
      @Override public void openPlaceholder(skrib.graph.GraphModel.Node node) {
        if (node.kind() == skrib.graph.GraphModel.Kind.CLOSED_VAULT) {
          Dialogs.info(stage, "Vault not open", "Links point to the vault \"" + node.vaultName() + "\", which is not open.\n\n"
              + "Open it with Vault › Open vault… to see those notes.");
          return;
        }
        // a missing note: same confirmation path as following the link in the editor
        Workspace.Vault v = workspace.byKey(node.vaultId()).orElse(workspace.active().orElse(null));
        if (v != null) openLinkIn(node.title(), v, null);
      }
      @Override public String vaultColor(String vaultId) {
        return workspace.byKey(vaultId).map(MainWindow.this::vaultColor).orElse("#888888");
      }
      @Override public Map<String, skrib.graph.ForceLayout.Point> movedPositions() {
        Map<String, skrib.graph.ForceLayout.Point> result = new HashMap<>();
        for (var v : workspace.vaults()) {
          var e = entry(v.root().toString());
          if (e == null) continue;
          e.graphPositions.forEach((path, p) -> result.put(new skrib.links.NoteKey(v.key(), path).id(),
              new skrib.graph.ForceLayout.Point(p.x(), p.y())));
        }
        return result;
      }
      @Override public void savePosition(skrib.links.NoteKey key, skrib.graph.ForceLayout.Point p) {
        workspace.byKey(key.vaultId()).ifPresent(v -> {
          entry(v).graphPositions.put(graphPositionKey(key), new Settings.GraphPosition(p.x(), p.y()));
          context.saveSettingsAsync();
        });
      }
      @Override public boolean resetPositions() {
        if (!Dialogs.confirm(stage, "Reset moved nodes", "Reset saved node positions for all open vaults?", "Reset")) return false;
        workspace.vaults().forEach(v -> entry(v).graphPositions.clear());
        context.saveSettingsAsync();
        return true;
      }
      @Override public void createLink(skrib.links.NoteKey source, skrib.links.NoteKey target) {
        createGraphLink(source, target);
      }
    });
    graph.node().setVisible(false);
    graph.node().setManaged(false);
    setGraphContextCheck(n -> graphVisible && graph.contains(n));
    setContextPan((ctx, d) -> {
      if (ctx != UiContext.GRAPH || !graphVisible) return false;
      graph.pan(d[0], d[1]);
      return true;
    });
    setContextNav((ctx, d) -> {
      if (ctx == UiContext.GRAPH) graph.moveSelection(d);
    });
    setContextActivate(ctx -> {
      if (ctx == UiContext.GRAPH) graph.openSelected();
    });
    setContextScroll((ctx, px) -> {
      if (ctx == UiContext.GRAPH) graph.pan(0, -px);
    });
    linkRefresh.setOnFinished(e -> refreshLinkViews());
    links.setListener(new skrib.ui.main.LinkService.Listener() {
      @Override public void indexChanged() { linkRefresh.playFromStart(); }
      @Override public void progress(String vault, int done, int total, boolean finished, boolean cancelled) {
        if (!finished) setIndexStatus("Indexing links in " + vault + "… " + done + "/" + total);
        else {
          setIndexStatus("");
          if (!cancelled && total > 0) flash("Links indexed: " + vault + " (" + total + " notes)");
        }

        refreshMenus();
      }
    });
  }

  private static String graphPositionKey(skrib.links.NoteKey key) {
    return key.relPath().toLowerCase(Locale.ROOT);
  }

  private void createGraphLink(skrib.links.NoteKey source, skrib.links.NoteKey target) {
    var index = links.index();
    var sourceFile = index.file(source).filter(Files::isRegularFile);
    var targetVault = index.vault(target.vaultId()).orElse(null);
    if (sourceFile.isEmpty() || targetVault == null || index.file(target).filter(Files::isRegularFile).isEmpty()) {
      Dialogs.info(stage, "Link not created", "Both notes must still exist in open vaults.");
      return;
    }
    String raw = skrib.links.LinkRef.format(source.vaultId().equalsIgnoreCase(target.vaultId()) ? null : targetVault.name(),
        target.pathWithoutExtension(), null, null);
    var ref = skrib.links.LinkParser.parseLiteral(raw);
    if (ref == null || !(index.resolve(ref, source) instanceof skrib.links.Resolution.Resolved resolved)
        || !target.equals(resolved.target()) || !resolved.alternatives().isEmpty()) {
      Dialogs.info(stage, "Link not created", "The selected target cannot be named unambiguously by a wiki link.");
      return;
    }
    openNote(sourceFile.get(), t -> {
      if (!(t.editor() instanceof skrib.ui.main.NoteEditorView view) || t.editor().isReadOnly()
          || !Files.isWritable(t.file()) || t.isDirty() || t.saving) {
        Dialogs.info(stage, "Link not created", "The source note must be writable and have no pending edits. Save any edits and try again.");
        return;
      }
      var existing = skrib.links.LinkParser.parse(skrib.links.NoteText.extract(source.fileName(), t.editor().getContent()));
      if (existing.stream().anyMatch(link -> index.resolve(link, source) instanceof skrib.links.Resolution.Resolved r
          && target.equals(r.target()))) {
        Dialogs.info(stage, "Link already exists", "The source note already links to the selected target.");
        return;
      }
      if (!Dialogs.confirm(stage, "Create link", "Add " + raw + " to \"" + t.title() + "\" and save the note?", "Create and save")) return;
      if (!view.editor().appendInternalLink(raw)) {
        Dialogs.error(stage, "Link not created", "The editor could not append the link.");
        return;
      }
      saveTab(t, true).thenAccept(saved -> {
        if (saved) flash("Link saved");
      });
    });
  }

  private void setIndexStatus(String text) {
    indexStatus.setText(text);
    indexStatus.setVisible(!text.isEmpty());
    indexStatus.setManaged(!text.isEmpty());
  }

  private final javafx.scene.control.Hyperlink indexStatus = new javafx.scene.control.Hyperlink();

  /** Backlinks panel, problems view and (if shown) the graph follow the index and the current note. */
  private void refreshLinkViews() {
    skrib.links.NoteKey cur = currentKey();
    if (backlinksVisible) {
      backlinks.show(cur, links.index(), skrib.ui.main.BacklinksPanel.labels(links.index(), cur),
          cur != null && links.isIndexed(cur.vaultId()));
    }
    if (graphVisible) graph.refresh();
    if (problemsWindow != null && problemsWindow.isShowing()) problemsWindow.refresh();
  }

  private skrib.links.NoteKey currentKey() {
    NoteTab t = currentTab();
    return t == null || !workspace.vaults().contains(t.vault()) ? null : links.key(t.vault(), t.file());
  }

  private void openKey(skrib.links.NoteKey key) {
    openKey(key, null);
  }

  private void openKey(skrib.links.NoteKey key, Consumer<NoteTab> reveal) {
    Optional<Path> f = links.index().file(key);
    if (f.isPresent() && (tabFor(Workspace.canonical(f.get())).isPresent() || Files.isRegularFile(f.get()))) {
      openNote(f.get(), reveal);
    }
    else flash("That note no longer exists");
  }

  private void toggleGraph() {
    showGraph(!graphVisible);
  }

  private void showGraph(boolean show) {
    if (show == graphVisible) {
      if (show) graph.focus();
      return;
    }
    graphVisible = show;
    graph.node().setVisible(show);
    editorArea.requestLayout();
    if (show) {
      noteNavigation++;
      emptyState.setVisible(false);
      graph.open();
      graph.focus();
    } else {
      updateEmptyState();
      if (currentTab() != null) currentTab().editor().focusEditor();
    }
    gestures.contextChanged();
    refreshMenus();
  }

  private void toggleBacklinks() {
    backlinksVisible = !backlinksVisible;
    if (backlinksVisible) {
      split.getItems().add(backlinks.node());
      SplitPane.setResizableWithParent(backlinks.node(), false);
      split.setDividerPosition(split.getDividers().size() - 1, 0.78);
      refreshLinkViews();
    } else {
      split.getItems().remove(backlinks.node());
    }
    refreshMenus();
  }

  private void showProblems() {
    if (problemsWindow == null) {
      problemsWindow = new skrib.ui.main.ProblemsWindow(stage, theme, links.index(),
          k -> links.index().vault(k.vaultId()).map(v -> v.name() + " › ").orElse("") + k.pathWithoutExtension(),
          this::openKey, this::followRef);
    }
    problemsWindow.show();
  }

  /** Follow a parsed link from a note through the index (same behaviour as Ctrl+click in the editor). */
  private void followRef(skrib.links.NoteKey from, skrib.links.LinkRef ref) {
    Workspace.Vault v = from == null ? workspace.active().orElse(null) : workspace.byKey(from.vaultId()).orElse(null);
    if (v == null) return;
    Path fromFile = from == null ? null : links.index().file(from).orElse(null);
    openLinkRef(ref, v, fromFile);
  }

  // ---- links (title-based resolution; see docs/LINKS.md)
  /** Titles for [[ autocomplete: same vault first, prefix before substring. */
  List<String> linkSuggestions(String prefix, Workspace.Vault from, NoteTab source, int limit) {
    if (links.isIndexed(from.key())) {
      List<String> out = new ArrayList<>();
      var fromKey = source == null ? new skrib.links.NoteKey(from.key(), "__link_origin__.txt") : links.key(from, source.file());
      for (skrib.links.LinkIndex.Suggestion sg : links.index().suggest(prefix, fromKey, limit)) out.add(sg.linkText());
      return out;
    }
    String q = prefix == null ? "" : prefix.strip().toLowerCase(Locale.ROOT);
    List<String> starts = new ArrayList<>();
    List<String> contains = new ArrayList<>();
    List<Workspace.Vault> order = new ArrayList<>(workspace.vaults());
    order.remove(from);
    order.add(0, from);
    Set<String> seen = new HashSet<>();
    for (Workspace.Vault v : order) {
      VaultState st = vaultStates.get(v.key());
      if (st == null) continue;
      for (Path p : st.notes) {
        String title = NoteFiles.title(p.getFileName().toString());
        String shown = v == from ? title : v.name() + ":" + title;
        if (!seen.add(shown.toLowerCase(Locale.ROOT))) continue;
        String t = title.toLowerCase(Locale.ROOT);
        if (t.startsWith(q)) starts.add(shown);
        else if (t.contains(q)) contains.add(shown);
      }
    }
    starts.addAll(contains);
    return starts.size() > limit ? starts.subList(0, limit) : starts;
  }

  /** Open the note an internal link points to; offer to create it (explicit confirmation) if missing. */
  void openLink(String raw, NoteTab from) {
    Workspace.Vault fromVault = from != null ? from.vault() : workspace.active().orElse(null);
    if (fromVault == null) return;
    openLinkIn(raw, fromVault, from != null ? from.file() : null);
  }

  /** Follow [[raw]] written in {@code fromFile} (may be null) of {@code fromVault}. */
  void openLinkIn(String raw, Workspace.Vault fromVault, Path fromFile) {
    skrib.links.LinkRef ref = skrib.links.LinkParser.parseLiteral("[[" + raw + "]]");
    if (ref != null) openLinkRef(ref, fromVault, fromFile);
  }

  private void openLinkRef(skrib.links.LinkRef ref, Workspace.Vault fromVault, Path fromFile) {
    if (ref.line() != null && ref.lineNumber() == 0) {
      flash("Invalid line number — use a positive whole number starting at 1");
      return;
    }
    Consumer<NoteTab> reveal = null;
    if (ref.line() != null) {
      reveal = tab -> {
        if (!tab.editor().reveal("line", Integer.toString(ref.lineNumber()))) flash("Line " + ref.lineNumber() + " is outside this note");
      };
    } else if (ref.heading() != null && !ref.heading().isBlank()) {
      reveal = tab -> {
        if (!tab.editor().reveal("heading", ref.heading())) flash("Heading \"" + ref.heading() + "\" was not found");
      };
    }
    if (ref.target().isEmpty() && ref.vaultName() == null && fromFile != null) {
      openNote(fromFile, reveal);
      return;
    }
    List<Workspace.Vault> matchingVaults = ref.vaultName() == null ? List.of(fromVault) : workspace.vaults().stream()
        .filter(v -> v.name().equalsIgnoreCase(ref.vaultName())).toList();
    if (matchingVaults.isEmpty()) {
      Dialogs.info(stage, "Vault not open", "This link points to the vault \"" + ref.vaultName() + "\", which is not open.\n\n"
          + "Open that vault (Vault › Open Vault…) to follow the link.");
      return;
    }
    if (matchingVaults.size() > 1) {
      Dialogs.info(stage, "Ambiguous vault", "More than one open vault is named \"" + ref.vaultName()
          + "\". Use distinct vault names before following this link.");
      return;
    }
    Workspace.Vault target = matchingVaults.getFirst();
    var from = fromFile == null ? new skrib.links.NoteKey(fromVault.key(), "__link_origin__.txt") : links.key(fromVault, fromFile);
    var resolution = links.index().resolve(ref, from);
    if (!links.isIndexed(target.key()) || resolution instanceof skrib.links.Resolution.Unresolved
        || resolution instanceof skrib.links.Resolution.VaultNotOpen || resolution instanceof skrib.links.Resolution.AmbiguousVault) {
      VaultState st = vaultStates.get(target.key());
      if (st != null && st.notes != null) {
        var fallback = new skrib.links.LinkIndex();
        fallback.openVault(target.key(), target.name(), target.root());
        fallback.putAll(st.notes.stream().map(p -> skrib.links.LinkIndex.parse(links.key(target, p), "")).toList());
        resolution = fallback.resolve(ref, from);
      }
    }
    Consumer<NoteTab> onOpen = reveal;
    switch (resolution) {
      case skrib.links.Resolution.Resolved res -> {
        if (!res.alternatives().isEmpty()) {
          flash((res.alternatives().size() + 1) + " notes share this title — opened the closest; use the full folder path to be exact");
        }
        openResolvedLink(target, res.target(), onOpen);
        return;
      }
      case skrib.links.Resolution.Ambiguous amb -> {
        List<String> choices = amb.candidates().stream().map(skrib.links.NoteKey::relPath).toList();
        javafx.scene.control.ChoiceDialog<String> cd = new javafx.scene.control.ChoiceDialog<>(choices.getFirst(), choices);
        cd.initOwner(stage);
        cd.setTitle("Which note?");
        cd.setHeaderText(choices.size() + " notes match \"" + ref.target() + "\" equally well.");
        cd.setContentText("Open:");
        cd.showAndWait().ifPresent(c -> openResolvedLink(target, amb.candidates().get(choices.indexOf(c)), onOpen));
        return;
      }
      default -> { }
    }
    if (!links.isIndexed(target.key()) && !vaultStates.containsKey(target.key())) {
      flash("Still indexing " + target.name() + " — try the link again after indexing");
      return;
    }
    String name = ref.target();
    if (name.isEmpty() || ref.line() != null || !target.status().usable() || target.status() == Workspace.Status.READ_ONLY) {
      Dialogs.info(stage, "Link target missing", "No note \"" + name + "\" exists in " + target.name() + ".");
      return;
    }
    String title = name.substring(name.lastIndexOf('/') + 1);
    Optional<String> problem = NoteFiles.validateName(title);
    if (problem.isPresent()) {
      Dialogs.error(stage, "Cannot create note", "\"" + title + "\" is not a valid note name: " + problem.get());
      return;
    }
    Path dir = ref.isPathQualified() ? target.root().resolve(name.substring(0, name.lastIndexOf('/')))
        : (fromFile != null && fromVault == target ? fromFile.getParent() : target.root());
    if (!NoteFiles.isInside(target.root(), dir.resolve(title + ".html")) ) {
      Dialogs.error(stage, "Cannot create note", "The link points outside the vault.");
      return;
    }
    if (!Dialogs.confirm(stage, "Create linked note", "No note \"" + name + "\" exists yet.\n\nCreate \"" + title + ".html\" in "
        + target.name() + (dir.equals(target.root()) ? "" : " › " + target.root().relativize(dir).toString().replace('\\', '/')) + "?", "Create note")) return;
    ioThen(() -> {
      Files.createDirectories(dir);
      return NoteFiles.createNote(dir, title, EMPTY_NOTE);
    }, created -> {
      scanVault(target, created);
      openNote(created, onOpen);
    }, "The note could not be created.", null);
  }

  private void openResolvedLink(Workspace.Vault vault, skrib.links.NoteKey key, Consumer<NoteTab> reveal) {
    Path file = vault.root().resolve(key.relPath());
    if (tabFor(Workspace.canonical(file)).isPresent() || Files.isRegularFile(file)) openNote(file, reveal);
    else flash("That link's target note no longer exists");
  }

  private void openExternal(String url) {
    String lower = url == null ? "" : url.toLowerCase(Locale.ROOT);
    if (!(lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("mailto:"))) return;
    if (!Dialogs.confirm(stage, "Open link", "Open this link in your browser or mail program?\n\n" + url, "Open")) return;
    CompletableFuture.runAsync(() -> {
      try {
        java.awt.Desktop.getDesktop().browse(java.net.URI.create(url));
      } catch (Exception e) {
        LOG.warning("cannot open external link: " + e.getClass().getSimpleName());
      }
    });
  }

  private void onTabSelected(NoteTab t) {
    if (t == null) {
      updateEmptyState();
      return;
    }
    if (t.vault() != workspace.active().orElse(null) && workspace.vaults().contains(t.vault())) {
      workspace.setActive(t.vault());
      refreshVaultList();
      showVault(t.vault());
    }
    sidebar.select(t.file());
    refreshLinkViews();
    showWordCount(t.editor().wordCountProperty().get());
    setSaveStatus(t.isDirty() ? "Unsaved changes" : t.saveStatus(), t.isDirty() ? "save-dirty" : "save-ok");
    updateTitle();
    gestures.contextChanged();
    if (!restoring) persistSession();
  }

  private void showWordCount(int n) {
    wordCount.setText(n == 1 ? "1 word" : n + " words");
  }

  private void cycleTab(int d) {
    int n = tabs.getTabs().size();
    if (n == 0) return;
    int i = tabs.getSelectionModel().getSelectedIndex();
    tabs.getSelectionModel().select(Math.floorMod(i + d, n));
  }

  /** Request closure, resolving unsaved changes first. Returns false if cancelled. */
  public boolean closeTab(NoteTab t) {
    return t == null || closeTabs(List.of(t), "Close \"" + t.title() + "\"");
  }

  private boolean closeTabs(List<NoteTab> closing, String what) {
    List<NoteTab> dirty = closing.stream().filter(NoteTab::isDirty).toList();
    Runnable remove = () -> closing.stream().filter(tabs.getTabs()::contains).forEach(this::removeTab);
    if (dirty.isEmpty()) {
      remove.run();
      return true;
    }
    Optional<ButtonType> choice = settings().autosave ? Optional.of(Dialogs.SAVE) : askUnsaved(dirty, what);
    if (choice.isEmpty()) return false;
    if (choice.get() == Dialogs.DISCARD) {
      remove.run();
    } else {
      afterSuccessfulSaves(dirty, !settings().autosave, () -> {
        if (closing.stream().anyMatch(t -> tabs.getTabs().contains(t) && t.isDirty())) {
          flash("A Skrib changed while saving. Close it again when ready.");
        } else remove.run();
      });
    }
    return true;
  }

  private void afterSuccessfulSaves(List<NoteTab> dirty, boolean manual, Runnable onSaved) {
    List<CompletableFuture<Boolean>> saves = dirty.stream().map(t -> saveTab(t, manual)).toList();
    CompletableFuture.allOf(saves.toArray(CompletableFuture<?>[]::new)).thenRun(() -> {
      if (saves.stream().allMatch(CompletableFuture::join)) onSaved.run();
    });
  }

  private void removeTab(NoteTab t) {
    draftState.remove(t);
    // a save in flight keeps the draft until it succeeds; otherwise the changes were saved before or
    // explicitly discarded ("Don't save", note deleted), so the draft is obsolete
    if (!t.saving) drafts.delete(t.file());
    t.editor().dispose();
    tabs.getTabs().remove(t);
  }

  /**
   * Resolve unsaved edits in {@code dirtyCandidates}: with autosave they are saved; otherwise the
   * user chooses Save / Don't save / Cancel (one prompt for several notes). Returns false on cancel.
   */
  private boolean resolveUnsaved(List<NoteTab> dirtyCandidates, String what) {
    List<NoteTab> dirty = dirtyCandidates.stream().filter(NoteTab::isDirty).toList();
    if (dirty.isEmpty()) return true;
    if (settings().autosave) {
      dirty.forEach(t -> saveTab(t, false));
      return true;
    }
    Optional<ButtonType> c = askUnsaved(dirty, what);
    if (c.isEmpty()) return false;
    if (c.get() == Dialogs.SAVE) dirty.forEach(t -> saveTab(t, true));
    return true;
  }

  private Optional<ButtonType> askUnsaved(List<NoteTab> dirty, String what) {
    if (dirty.size() == 1) {
      return Dialogs.unsavedChanges(stage, dirty.get(0).vault().name() + " › " + dirty.get(0).title());
    } else {
      StringBuilder sb = new StringBuilder(what + ": " + dirty.size() + " notes have unsaved changes:\n");
      dirty.stream().limit(12).forEach(t -> sb.append("\n • ").append(t.vault().name()).append(" › ").append(t.title()));
      ButtonType saveAll = new ButtonType("Save all", ButtonBar.ButtonData.YES);
      ButtonType discard = new ButtonType("Don't save", ButtonBar.ButtonData.NO);
      javafx.scene.control.Alert a = new javafx.scene.control.Alert(javafx.scene.control.Alert.AlertType.CONFIRMATION, sb.toString(),
          saveAll, discard, ButtonType.CANCEL);
      a.initOwner(stage);
      a.setTitle("Unsaved changes");
      a.setHeaderText(null);
      return a.showAndWait().filter(b -> b != ButtonType.CANCEL).map(b -> b == saveAll ? Dialogs.SAVE : Dialogs.DISCARD);
    }
  }

  private boolean anyDirty() {
    return tabs.getTabs().stream().anyMatch(t -> ((NoteTab) t).isDirty());
  }

  private void saveAll() {
    forEachTab(t -> {
      if (t.isDirty()) saveTab(t, true);
    });
  }

  // ================================================================== saving
  private enum SaveOutcome { SAVED, CONFLICT, MISSING_FOLDER }

  /**
   * Snapshot the editor on the FX thread, write on the I/O thread. If the file changed on disk
   * since Skrib last read/wrote it, nothing is written and the user resolves the conflict - an
   * external edit is never silently overwritten.
   */
  public CompletableFuture<Boolean> saveTab(NoteTab t, boolean manual) {
    return saveTab(t, manual, false);
  }

  private CompletableFuture<Boolean> saveTab(NoteTab t, boolean manual, boolean overwriteExternal) {
    CompletableFuture<Boolean> result = new CompletableFuture<>();
    if (t == null) {
      result.complete(false);
      return result;
    }
    if (t.editor().isReadOnly()) {
      if (manual) Dialogs.info(stage, "Read-only note", t.editor().bannerProperty().get());
      result.complete(false);
      return result;
    }
    String content = t.editor().getContent();
    long version = t.editor().version();
    Path file = t.file();
    Path vaultRoot = t.vault().root();
    NoteTab.DiskStamp known = t.stamp();
    t.saving = true;
    if (t == currentTab()) setSaveStatus("Saving…", "save-progress");
    CompletableFuture.supplyAsync(() -> {
      try {
        NoteTab.DiskStamp now = NoteTab.DiskStamp.of(file);
        if (!overwriteExternal && known != null && now != null && !now.equals(known)) return new Object[] {SaveOutcome.CONFLICT, now};
        if (!Files.isDirectory(file.getParent())) return new Object[] {SaveOutcome.MISSING_FOLDER, null};
        if (overwriteExternal) context.notes().backups().backupIfDue(vaultRoot, file, true);
        context.notes().write(vaultRoot, file, content);
        return new Object[] {SaveOutcome.SAVED, NoteTab.DiskStamp.of(file)};
      } catch (IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
    }, io()).whenComplete((r, err) -> Platform.runLater(() -> {
      t.saving = false;
      if (err != null) {
        Throwable cause = err.getCause() != null ? err.getCause() : err;
        LOG.warning("save failed: " + cause.getClass().getSimpleName());
        t.setSaveStatus("Save failed");
        if (t == currentTab()) setSaveStatus("Save failed — your text is still in the editor", "save-error");
        Dialogs.error(stage, "Save error", "Could not save \"" + t.title() + "\": " + cause.getMessage()
            + "\n\nYour changes are still in the editor. Try again or use File › Export.");
        result.complete(false);
        return;
      }
      SaveOutcome outcome = (SaveOutcome) r[0];
      switch (outcome) {
        case SAVED -> {
          t.setStamp((NoteTab.DiskStamp) r[1]);
          t.externallyChanged = false;
          t.editor().markSaved(version);
          t.setSaveStatus("Saved " + LocalTime.now().format(TIME));
          if (t == currentTab()) {
            boolean still = t.isDirty();
            setSaveStatus(still ? "Unsaved changes" : t.saveStatus(), still ? "save-dirty" : "save-ok");
          }
          updateTitle();
          LOG.info("note saved (" + content.length() + " chars, " + (manual ? "manual" : "auto") + ")");
          if (workspace.vaults().contains(t.vault())) links.noteSaved(t.vault(), file, content);
          if (!t.isDirty()) {
            long[] d = draftState.get(t);
            if (d != null) d[2] = -1;
            io().execute(() -> drafts.delete(file));
          }
          result.complete(true);
        }
        case CONFLICT -> resolveConflict(t, manual).thenAccept(result::complete);
        case MISSING_FOLDER -> {
          Dialogs.error(stage, "Cannot save", "The folder of \"" + t.title() + "\" no longer exists:\n" + file.getParent()
              + "\n\nYour text is still in the editor. Use File › Export to save it elsewhere.");
          result.complete(false);
        }
      }
    }));
    return result;
  }

  /** The file changed on disk while the tab had unsaved edits: ask, never silently overwrite. */
  private CompletableFuture<Boolean> resolveConflict(NoteTab t, boolean manual) {
    ButtonType keepMine = new ButtonType("Keep my version", ButtonBar.ButtonData.YES);
    ButtonType loadDisk = new ButtonType("Load the version on disk", ButtonBar.ButtonData.NO);
    javafx.scene.control.Alert a = new javafx.scene.control.Alert(javafx.scene.control.Alert.AlertType.WARNING,
        "\"" + t.title() + "\" was changed by another program after Skrib opened it.\n\n"
            + "• Keep my version: saves your edits; the version on disk is kept as a backup.\n"
            + "• Load the version on disk: replaces the editor content; your edits are kept as a backup.\n\n"
            + "Backups: File › Restore current note from backup…",
        keepMine, loadDisk, ButtonType.CANCEL);
    a.initOwner(stage);
    a.setTitle("Note changed on disk");
    a.setHeaderText(null);
    Optional<ButtonType> c = a.showAndWait();
    if (c.isEmpty() || c.get() == ButtonType.CANCEL) {
      t.externallyChanged = true;
      if (t == currentTab()) setSaveStatus("Not saved — changed on disk", "save-error");
      return CompletableFuture.completedFuture(false);
    }
    if (c.get() == keepMine) return saveTab(t, manual, true);
    String mine = t.editor().getContent();
    CompletableFuture<Boolean> f = new CompletableFuture<>();
    ioThen(() -> {
      context.notes().backups().backupContent(t.vault().root(), t.file(), mine);
      return new Object[] {context.notes().read(t.file()), NoteTab.DiskStamp.of(t.file())};
    }, r -> {
      t.editor().load((String) r[0], isPlainText(t.file()), t.file(), t.vault().root());
      t.setStamp((NoteTab.DiskStamp) r[1]);
      t.externallyChanged = false;
      t.setSaveStatus("Reloaded from disk (your edits are in the backups)");
      if (t == currentTab()) setSaveStatus(t.saveStatus(), "save-ok");
      f.complete(false);
    }, "Could not reload the note.", () -> f.complete(false));
    return f;
  }

  private final Map<NoteTab, long[]> autosaveState = new HashMap<>();

  /** Autosave after the user stops typing for autosaveDelayMs (checked every 400 ms). */
  private void autosaveTick() {
    long now = System.currentTimeMillis();
    autosaveState.keySet().removeIf(t -> !tabs.getTabs().contains(t));
    for (Tab tt : tabs.getTabs()) {
      NoteTab t = (NoteTab) tt;
      long[] s = autosaveState.computeIfAbsent(t, k -> new long[] {k.editor().version(), now});
      long v = t.editor().version();
      if (v != s[0]) {
        s[0] = v;
        s[1] = now;
        continue;
      }
      if (settings().autosave && t.vault() != vaultClosePrompt && t.isDirty() && !t.saving
          && !t.externallyChanged && now - s[1] >= settings().autosaveDelayMs) {
        s[1] = now + 3_600_000L; // don't retry every tick if it fails
        saveTab(t, false).thenAccept(ok -> s[1] = System.currentTimeMillis());
      }
    }
    draftTick(now);
  }

  /** Crash-recovery drafts: unsaved content is copied to the profile ~2 s after typing stops. */
  private void draftTick(long now) {
    draftState.keySet().removeIf(t -> !tabs.getTabs().contains(t));
    for (Tab tt : tabs.getTabs()) {
      NoteTab t = (NoteTab) tt;
      long v = t.editor().version();
      long[] d = draftState.computeIfAbsent(t, k -> new long[] {v, now, -1});
      if (v != d[0]) {
        d[0] = v;
        d[1] = now;
        continue;
      }
      if (t.isDirty() && d[2] != v && now - d[1] >= DRAFT_DELAY_MS && !t.editor().isReadOnly()) {
        d[2] = v;
        String content = t.editor().getContent();
        Path f = t.file();
        Path root = t.vault().root();
        io().execute(() -> {
          try {
            drafts.write(f, root, content);
          } catch (IOException e) {
            LOG.warning("recovery draft not written: " + e.getClass().getSimpleName());
          }
        });
      } else if (!t.isDirty() && d[2] >= 0) {
        d[2] = -1;
        Path f = t.file();
        io().execute(() -> drafts.delete(f));
      }
    }
  }

  /** Drafts left from an earlier session: offer to restore them as unsaved edits (files untouched). */
  private void offerRecovery() {
    ioThen(() -> drafts.list(), list -> {
      if (list.isEmpty()) return;
      StringBuilder sb = new StringBuilder("Skrib found unsaved changes to " + list.size() + " note" + (list.size() == 1 ? "" : "s")
          + " from an earlier session (Skrib was closed unexpectedly or could not save):\n");
      java.time.format.DateTimeFormatter fmt = java.time.format.DateTimeFormatter.ofPattern("d MMM HH:mm");
      list.stream().limit(10).forEach(d -> sb.append("\n • ").append(workspace.vaultFor(d.note()).map(v -> v.name() + " › "
          + v.root().relativize(Workspace.canonical(d.note())).toString().replace('\\', '/')).orElse(d.note().toString()))
          .append("  (").append(java.time.Instant.ofEpochMilli(d.savedAt()).atZone(java.time.ZoneId.systemDefault()).format(fmt)).append(")"));
      sb.append("\n\nRestore opens them as unsaved changes; your note files are not changed until you save.");
      ButtonType restore = new ButtonType("Restore", ButtonBar.ButtonData.YES);
      ButtonType discard = new ButtonType("Discard…", ButtonBar.ButtonData.NO);
      ButtonType later = new ButtonType("Decide later", ButtonBar.ButtonData.CANCEL_CLOSE);
      javafx.scene.control.Alert a = new javafx.scene.control.Alert(javafx.scene.control.Alert.AlertType.WARNING, sb.toString(),
          restore, discard, later);
      a.initOwner(stage);
      a.setTitle("Recover unsaved changes");
      a.setHeaderText(null);
      Optional<ButtonType> c = a.showAndWait();
      if (c.isEmpty() || c.get() == later) return;
      if (c.get() == discard) {
        if (Dialogs.confirm(stage, "Discard recovered changes", "Permanently discard the recovered text of " + list.size()
            + " note(s)? This cannot be undone.", "Discard")) {
          list.forEach(drafts::delete);
        }
        return;
      }
      restoreDrafts(list);
    }, "Recovery drafts could not be read.", null);
  }

  private void restoreDrafts(List<skrib.notes.DraftStore.Draft> list) {
    List<String> notOpen = new ArrayList<>();
    for (skrib.notes.DraftStore.Draft d : list) {
      Path note = Workspace.canonical(d.note());
      Optional<Workspace.Vault> v = workspace.vaultFor(note);
      if (v.isEmpty() || !v.get().status().usable()) {
        notOpen.add(d.note().toString());
        continue; // keep the draft until its vault is open again
      }
      if (Files.isRegularFile(note)) {
        Optional<NoteTab> existing = tabFor(note);
        CompletableFuture<NoteTab> tab = existing.map(CompletableFuture::completedFuture).orElseGet(() -> openTab(v.get(), note, true));
        tab.thenAccept(t -> {
          if (t == null) return;
          Runnable apply = () -> {
            t.editor().load(d.content(), isPlainText(note), note, v.get().root());
            t.editor().markRecovered();
            t.setSaveStatus("Recovered — not saved yet");
            if (t == currentTab()) setSaveStatus("Recovered changes — review and save (Ctrl+S)", "save-dirty");
          };
          if (t.editor().readyProperty().get()) apply.run();
          else t.editor().readyProperty().addListener(new javafx.beans.value.ChangeListener<Boolean>() {
            @Override public void changed(javafx.beans.value.ObservableValue<? extends Boolean> o, Boolean was, Boolean ready) {
              if (ready) {
                o.removeListener(this);
                apply.run();
              }
            }
          });
        });
      } else {
        // the note was moved or deleted since: recover into a new note, never over another file
        Path dir = Files.isDirectory(note.getParent()) && NoteFiles.isInside(v.get().root(), note) ? note.getParent() : v.get().root();
        String title = NoteFiles.title(note.getFileName().toString()) + " (recovered)";
        String ext = isPlainText(note) ? ".txt" : ".html";
        ioThen(() -> {
          Path created = NoteFiles.createNote(dir, NoteFiles.suggestTitle(dir, title) + ext, d.content());
          drafts.delete(d);
          return created;
        }, created -> {
          scanVault(v.get(), created);
          openNote(created);
        }, "The recovered text could not be saved as a new note; the draft is kept.", null);
      }
    }
    if (!notOpen.isEmpty()) {
      Dialogs.info(stage, "Some drafts kept", "These recovered notes belong to vaults that are not open, so their drafts are kept:\n\n"
          + String.join("\n", notOpen) + "\n\nOpen the vault and restart Skrib to recover them.");
    }
  }

  /** On window focus: reload unchanged tabs whose file changed on disk; flag dirty ones. */
  private void checkExternalChanges() {
    List<NoteTab> snapshot = new ArrayList<>();
    forEachTab(snapshot::add);
    if (snapshot.isEmpty()) return;
    CompletableFuture.supplyAsync(() -> {
      Map<NoteTab, NoteTab.DiskStamp> now = new HashMap<>();
      for (NoteTab t : snapshot) now.put(t, NoteTab.DiskStamp.of(t.file()));
      return now;
    }, io()).thenAccept(now -> Platform.runLater(() -> {
      for (var e : now.entrySet()) {
        NoteTab t = e.getKey();
        if (!tabs.getTabs().contains(t) || t.saving) continue;
        NoteTab.DiskStamp d = e.getValue();
        if (d == null) {
          t.setSaveStatus("File was deleted or moved outside Skrib — saving will recreate it");
          if (t == currentTab()) setSaveStatus(t.saveStatus(), "save-error");
          continue;
        }
        if (d.equals(t.stamp())) continue;
        if (t.isDirty()) {
          t.externallyChanged = true;
          t.setSaveStatus("Changed on disk — you will be asked when saving");
          if (t == currentTab()) setSaveStatus(t.saveStatus(), "save-error");
        } else {
          ioThen(() -> new Object[] {context.notes().read(t.file()), NoteTab.DiskStamp.of(t.file())}, r -> {
            if (t.isDirty()) return;
            t.editor().load((String) r[0], isPlainText(t.file()), t.file(), t.vault().root());
            t.setStamp((NoteTab.DiskStamp) r[1]);
            t.setSaveStatus("Reloaded (changed on disk)");
            if (t == currentTab()) setSaveStatus(t.saveStatus(), "save-ok");
          }, "Could not reload the note.", null);
        }
      }
    }));
  }

  // ================================================================== note operations
  private Path selectedNoteInTree() {
    Path p = sidebar.selectedPath();
    return p != null && !Files.isDirectory(p) ? p : null;
  }

  private Path selectedFolderInTree() {
    Path p = sidebar.selectedPath();
    return p != null && Files.isDirectory(p) ? p : null;
  }

  private Path selectedOrCurrentNote() {
    Node f = stage.getScene() == null ? null : stage.getScene().getFocusOwner();
    if (f != null && isInside(f, TreeView.class) && selectedNoteInTree() != null) return selectedNoteInTree();
    return currentTab() != null ? currentTab().file() : selectedNoteInTree();
  }

  /** Target folder for new notes: selected tree folder / folder of the selected note / vault root. */
  private Path targetFolder() {
    Workspace.Vault v = workspace.active().orElse(null);
    if (v == null) return null;
    Path p = sidebar.selectedPath();
    if (p != null && workspace.vaultFor(p).orElse(null) == v) return Files.isDirectory(p) ? p : p.getParent();
    if (currentTab() != null && currentTab().vault() == v) return currentTab().file().getParent();
    return v.root();
  }

  private void newNote() {
    Path dir = targetFolder();
    if (dir == null) return;
    promptNewNote(workspace.active().get(), dir, null);
  }

  /** Suggest a free default title, validate, create without ever overwriting. */
  private void promptNewNote(Workspace.Vault v, Path dir, String notice) {
    String suggestion = NoteFiles.suggestTitle(dir, NoteFiles.DEFAULT_TITLE);
    while (true) {
      String prompt = (notice == null ? "" : notice + "\n\n") + "Name of the new note (in " + v.name()
          + (dir.equals(v.root()) ? "" : " › " + v.root().relativize(dir).toString().replace('\\', '/')) + "):";
      Optional<String> name = Dialogs.text(stage, "New note", prompt, suggestion);
      if (name.isEmpty()) return;
      notice = null;
      Optional<String> problem = NoteFiles.validateName(name.get());
      if (problem.isPresent()) {
        Dialogs.error(stage, "Invalid name", problem.get());
        continue;
      }
      String fileName = NoteFiles.withNoteExtension(name.get());
      if (!NoteFiles.isInside(v.root(), dir.resolve(fileName))) {
        Dialogs.error(stage, "Invalid name", "The note must be inside the vault.");
        continue;
      }
      if (NoteFiles.isTitleTaken(dir, NoteFiles.title(fileName))) {
        Dialogs.error(stage, "Name already used", "A note or file named \"" + NoteFiles.title(fileName)
            + "\" already exists in this folder. Please choose a different name.");
        suggestion = NoteFiles.suggestTitle(dir, NoteFiles.title(fileName));
        continue;
      }
      String content = fileName.toLowerCase(Locale.ROOT).endsWith(".txt") ? "" : EMPTY_NOTE;
      String typed = name.get().trim();
      ioThen(() -> {
        try {
          return NoteFiles.createNote(dir, typed, content);
        } catch (FileAlreadyExistsException race) {
          return null; // appeared after the check: nothing was overwritten
        }
      }, created -> {
        if (created == null) {
          promptNewNote(v, dir, "\"" + fileName + "\" was just created by another program, so a new name is suggested.");
        } else {
          scanVault(v, created);
          openNote(created);
        }
      }, "The note could not be created.", null);
      return;
    }
  }

  private void newFolder() {
    Path dir = targetFolder();
    if (dir == null) return;
    Workspace.Vault v = workspace.active().get();
    while (true) {
      Optional<String> name = Dialogs.text(stage, "New folder", "Name of the new folder (in \"" + dir.getFileName() + "\"):", "New Folder");
      if (name.isEmpty()) return;
      Optional<String> problem = NoteFiles.validateName(name.get());
      if (problem.isPresent()) {
        Dialogs.error(stage, "Invalid name", problem.get());
        continue;
      }
      Path target = dir.resolve(name.get().trim());
      if (Files.exists(target)) {
        Dialogs.error(stage, "Folder exists", "A folder with that name already exists.");
        continue;
      }
      ioThen(() -> Files.createDirectory(target), r -> scanVault(v, r), "The folder could not be created.", null);
      return;
    }
  }

  private void renameNote() {
    Path p = selectedOrCurrentNote();
    if (p == null) return;
    Path file = Workspace.canonical(p);
    Workspace.Vault v = workspace.vaultFor(file).orElse(null);
    if (v == null) return;
    Optional<NoteTab> tab = tabFor(file);
    String ext = file.getFileName().toString().substring(NoteFiles.title(file.getFileName().toString()).length());
    while (true) {
      Optional<String> name = Dialogs.text(stage, "Rename note", "New name for \"" + NoteFiles.title(file.getFileName().toString()) + "\":",
          NoteFiles.title(file.getFileName().toString()));
      if (name.isEmpty()) return;
      Optional<String> problem = NoteFiles.validateName(name.get());
      if (problem.isPresent()) {
        Dialogs.error(stage, "Invalid name", problem.get());
        continue;
      }
      String newTitle = NoteFiles.title(name.get().trim());
      if (newTitle.equals(NoteFiles.title(file.getFileName().toString()))) return;
      boolean caseOnly = newTitle.equalsIgnoreCase(NoteFiles.title(file.getFileName().toString()));
      if (!caseOnly && NoteFiles.isTitleTaken(file.getParent(), newTitle)) {
        Dialogs.error(stage, "Name already used", "A note or file named \"" + newTitle + "\" already exists in this folder.");
        continue;
      }
      Path target = file.resolveSibling(newTitle + ext);
      if (tab.isPresent() && tab.get().isDirty() && !resolveUnsaved(List.of(tab.get()), "Rename")) return;
      if (!caseOnly && links.isIndexed(v.key())) {
        skrib.links.NoteKey fromKey = links.key(v, file);
        skrib.links.NoteKey toKey = links.key(v, target);
        links.call(() -> skrib.links.RenameRefactor.plan(links.index(), fromKey, toKey)).whenComplete((plan, err) -> Platform.runLater(() -> {
          if (err != null) {
            LOG.warning("rename link plan failed: " + err.getClass().getSimpleName());
            if (!Dialogs.confirm(stage, "Rename note", "Links to this note could not be checked, so they will not be updated.\n\nRename anyway?",
                "Rename")) return;
            performRename(v, file, target, false, tab, null);
            return;
          }
          performRename(v, file, target, false, tab, plan);
        }));
        return;
      }
      performRename(v, file, target, caseOnly, tab, null);
      return;
    }
  }

  /**
   * Move the file (never overwriting), then - if the user agrees - rewrite links that pointed to it.
   * Edited notes are backed up by NoteStore first; open affected tabs are saved before and reloaded after.
   */
  private void performRename(Workspace.Vault v, Path file, Path target, boolean caseOnly, Optional<NoteTab> tab,
                             skrib.links.RenameRefactor.Plan plan) {
    boolean update = false;
    if (plan != null && plan.linkCount() > 0) {
      int notes = plan.edits().size();
      ButtonType yes = new ButtonType("Rename and update links", ButtonBar.ButtonData.YES);
      ButtonType only = new ButtonType("Rename only", ButtonBar.ButtonData.NO);
      javafx.scene.control.Alert a = new javafx.scene.control.Alert(javafx.scene.control.Alert.AlertType.CONFIRMATION,
          plan.linkCount() + " link" + (plan.linkCount() == 1 ? "" : "s") + " in " + notes + " note" + (notes == 1 ? "" : "s")
              + " point to \"" + NoteFiles.title(file.getFileName().toString()) + "\".\n\nUpdate them to \""
              + NoteFiles.title(target.getFileName().toString()) + "\"? Each changed note is backed up first."
              + (plan.skipped().isEmpty() ? "" : "\n\n" + plan.skipped().size() + " occurrence(s) cannot be updated automatically and will be listed afterwards."),
          yes, only, ButtonType.CANCEL);
      a.initOwner(stage);
      a.setTitle("Rename note");
      a.setHeaderText(null);
      Optional<ButtonType> c = a.showAndWait();
      if (c.isEmpty() || c.get() == ButtonType.CANCEL) return;
      update = c.get() == yes;
      if (update) {
        List<NoteTab> affected = new ArrayList<>();
        for (skrib.links.RenameRefactor.FileEdit e : plan.edits()) {
          tabFor(Workspace.canonical(e.readFrom())).filter(NoteTab::isDirty).ifPresent(affected::add);
        }
        if (!affected.isEmpty() && !resolveUnsaved(affected, "Update links")) return;
      }
    }
    boolean doUpdate = update;
    {
      ioThen(() -> {
        if (caseOnly) {
          Path tmp = file.resolveSibling(AtomicFiles.TEMP_PREFIX + "rename-" + System.nanoTime());
          Files.move(file, tmp);
          Files.move(tmp, target);
        } else {
          Files.move(file, target); // no REPLACE_EXISTING: never overwrites
        }
        return Workspace.canonical(target);
      }, moved -> {
        tab.ifPresent(t -> {
          t.setFile(moved);
          t.setStamp(NoteTab.DiskStamp.of(moved));
        });
        replacePathReferences(file, moved);
        io().execute(() -> drafts.delete(file));
        persistSession();
        if (plan == null) {
          scanVault(v, moved);
          flash("Renamed to " + moved.getFileName());
          return;
        }
        skrib.links.NoteKey fromKey = plan.from();
        skrib.links.NoteKey toKey = plan.to();
        links.call(() -> {
          links.index().rename(fromKey, toKey);
          if (!doUpdate) return null;
          skrib.links.RenameRefactor.ApplyResult res = skrib.links.RenameRefactor.apply(plan,
              skrib.links.RenameRefactor.storeWriter(context.notes(), links.index()));
          for (skrib.links.NoteKey k : res.written()) skrib.links.NoteScanner.reindex(links.index(), k);
          return res;
        }).whenComplete((res, err) -> Platform.runLater(() -> {
          links.fireChanged();
          scanVault(v, moved);
          if (err != null) {
            LOG.warning("link update failed: " + err.getClass().getSimpleName());
            Dialogs.error(stage, "Links not updated", "The note was renamed, but updating links failed: " + err.getMessage()
                + "\n\nBackups of any changed notes are available (File › Restore current note from backup…).");
            return;
          }
          if (res == null) {
            flash("Renamed to " + moved.getFileName() + " (links not changed)");
            return;
          }
          for (skrib.links.NoteKey k : res.written()) {
            links.index().file(k).map(Workspace::canonical).flatMap(this::tabFor).ifPresent(this::reloadFromDisk);
          }
          List<String> skippedLines = new ArrayList<>();
          plan.skipped().forEach(sk -> skippedLines.add(sk.note().relPath() + ": " + sk.link() + " — " + sk.reason()));
          res.skipped().forEach(sk -> skippedLines.add(sk.note().relPath() + ": " + sk.reason()));
          flash("Renamed to " + moved.getFileName() + "; updated links in " + res.written().size() + " note(s)");
          if (!skippedLines.isEmpty()) {
            Dialogs.info(stage, "Some links need attention", "These links were not updated automatically:\n\n"
                + String.join("\n", skippedLines.subList(0, Math.min(20, skippedLines.size())))
                + (skippedLines.size() > 20 ? "\n… and " + (skippedLines.size() - 20) + " more (Vault › Broken links…)" : ""));
          }
        }));
      }, "The note could not be renamed.", null);
    }
  }

  /** Replace a clean tab's content with the file on disk (after Skrib itself edited the file). */
  private void reloadFromDisk(NoteTab t) {
    if (t.isDirty()) return; // never discard edits; the external-change check will offer a choice
    ioThen(() -> new Object[] {context.notes().read(t.file()), NoteTab.DiskStamp.of(t.file())}, r -> {
      t.editor().load((String) r[0], isPlainText(t.file()), t.file(), t.vault().root());
      t.setStamp((NoteTab.DiskStamp) r[1]);
      t.externallyChanged = false;
    }, "Could not reload the note.", null);
  }

  /** Keep recents and favourites pointing at a renamed/moved note. */
  private void replacePathReferences(Path oldFile, Path newFile) {
    String o = norm(oldFile).toString();
    String n = norm(newFile).toString();
    settings().recentNotes.replaceAll(s -> s.equalsIgnoreCase(o) ? n : s);
    settings().pinnedNotes.replaceAll(s -> s.equalsIgnoreCase(o) ? n : s);
    context.saveSettingsAsync();
  }

  private void deleteNote() {
    Path p = selectedNoteInTree();
    if (p == null) return;
    Workspace.Vault v = workspace.vaultFor(p).orElse(null);
    boolean trash = trashSupported();
    if (!Dialogs.confirm(stage, "Delete note", "Delete \"" + p.getFileName() + "\"?\n\n"
        + (trash ? "It will be moved to the Recycle Bin." : "This cannot be undone (no Recycle Bin available)."), "Delete")) return;
    tabFor(Workspace.canonical(p)).ifPresent(this::removeTab); // user confirmed deleting the note itself
    ioThen(() -> {
      delete(p, trash);
      return null;
    }, r -> {
      if (v != null) scanVault(v, null);
      flash(trash ? "Moved to Recycle Bin" : "Deleted");
    }, "The note could not be deleted.", null);
  }

  private void deleteFolder() {
    Path p = selectedFolderInTree();
    if (p == null) return;
    Workspace.Vault v = workspace.vaultFor(p).orElse(null);
    if (v == null || Workspace.key(Workspace.canonical(p)).equals(v.key())) {
      Dialogs.error(stage, "Cannot delete the vault folder", "Skrib never deletes a whole vault. Close it instead (the folder is kept).");
      return;
    }
    long count;
    try (Stream<Path> s = Files.walk(p)) {
      count = s.filter(f -> Files.isRegularFile(f) && NoteFiles.isNote(f)).count();
    } catch (IOException e) {
      count = -1;
    }
    List<NoteTab> inside = new ArrayList<>();
    forEachTab(t -> {
      if (Workspace.isInside(Workspace.canonical(p), t.file())) inside.add(t);
    });
    if (!resolveUnsaved(inside, "Delete folder")) return;
    boolean trash = trashSupported();
    if (!Dialogs.confirm(stage, "Delete folder", "Delete the folder \"" + p.getFileName() + "\""
        + (count >= 0 ? " and the " + count + " note(s) inside it" : "") + "?\n\n"
        + (trash ? "It will be moved to the Recycle Bin." : "This cannot be undone."), "Delete folder")) return;
    inside.forEach(this::removeTab);
    ioThen(() -> {
      delete(p, trash);
      return null;
    }, r -> scanVault(v, null), "The folder could not be deleted.", null);
  }

  private void togglePin() {
    Path p = selectedOrCurrentNote();
    if (p == null) return;
    String key = norm(p).toString();
    if (!settings().pinnedNotes.remove(key)) settings().pinnedNotes.add(key);
    context.saveSettingsAsync();
    workspace.vaultFor(p).ifPresent(v -> scanVault(v, p));
  }

  private void setSort(String mode) {
    settings().sortMode = mode;
    context.saveSettingsAsync();
    workspace.vaults().forEach(v -> {
      if (v.status().usable()) scanVault(v, null);
    });
  }

  /** Next/previous note in the active vault, opened in the current tab (unsaved edits resolved first). */
  private void navigateNote(int direction) {
    Workspace.Vault v = workspace.active().orElse(null);
    if (v == null) return;
    VaultState st = vaultStates.get(v.key());
    if (st == null || st.notes.isEmpty()) return;
    NoteTab cur = currentTab();
    Path from = cur != null && cur.vault() == v ? cur.file() : null;
    Path next = NoteIndex.neighbour(st.notes, from == null ? null : matchCase(st.notes, from), direction);
    if (next == null) {
      flash(direction > 0 ? "Last note reached" : "First note reached");
      return;
    }
    Path canon = Workspace.canonical(next);
    Optional<NoteTab> existing = tabFor(canon);
    if (existing.isPresent()) {
      tabs.getSelectionModel().select(existing.get());
    } else if (cur != null && cur.vault() == v && !cur.isDirty()) {
      int idx = tabs.getTabs().indexOf(cur);
      openTab(v, canon, false).thenAccept(nt -> Platform.runLater(() -> {
        if (nt == null) return;
        tabs.getTabs().remove(nt);
        tabs.getTabs().add(Math.min(idx, tabs.getTabs().size()), nt);
        tabs.getSelectionModel().select(nt);
        removeTab(cur);
      }));
    } else {
      openTab(v, canon, true);
    }
    flash((direction > 0 ? "Next note: " : "Previous note: ") + next.getFileName());
  }

  private static Path matchCase(List<Path> notes, Path p) {
    String k = Workspace.key(p);
    for (Path n : notes) {
      if (Workspace.key(Workspace.canonical(n)).equals(k)) return n;
    }
    return p;
  }

  private void rememberRecent(Path p) {
    List<String> r = settings().recentNotes;
    String key = norm(p).toString();
    r.removeIf(s -> s.equalsIgnoreCase(key));
    r.add(0, key);
    while (r.size() > 30) r.remove(r.size() - 1);
    context.saveSettingsAsync();
  }

  private void rebuildRecentMenu() {
    recentMenu.getItems().clear();
    for (String s : settings().recentNotes) {
      Path p = Paths.get(s);
      Optional<Workspace.Vault> v = workspace.vaultFor(p);
      if (v.isEmpty()) continue;
      MenuItem mi = new MenuItem(v.get().name() + " › " + v.get().root().relativize(Workspace.canonical(p)).toString().replace('\\', '/'));
      mi.setMnemonicParsing(false);
      mi.setOnAction(e -> {
        if (Files.isRegularFile(p)) openNote(p);
      });
      recentMenu.getItems().add(mi);
      if (recentMenu.getItems().size() >= 15) break;
    }
    recentMenu.setDisable(recentMenu.getItems().isEmpty());
  }

  // ---- import / export / backups
  private void importNotes() {
    Path dir = targetFolder();
    Workspace.Vault v = workspace.active().orElse(null);
    if (dir == null || v == null) return;
    FileChooser fc = new FileChooser();
    fc.setTitle("Import notes");
    fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("Markdown, text or HTML", "*.md", "*.markdown", "*.txt", "*.html", "*.htm"));
    List<File> files = fc.showOpenMultipleDialog(stage);
    if (files == null || files.isEmpty()) return;
    ioThen(() -> {
      List<String> failed = new ArrayList<>();
      for (File f : files) {
        try {
          String html = NoteExporter.importToHtml(f.getName(), Files.readString(f.toPath(), StandardCharsets.UTF_8));
          String base = f.getName().replaceFirst("\\.[^.]+$", "");
          String title = NoteFiles.suggestTitle(dir, base);
          NoteFiles.createNote(dir, title, html); // never overwrites
        } catch (Exception e) {
          failed.add(f.getName() + ": " + e.getMessage());
        }
      }
      return failed;
    }, failed -> {
      scanVault(v, null);
      Dialogs.info(stage, "Import", (files.size() - failed.size()) + " file(s) imported into \"" + dir.getFileName() + "\"."
          + (failed.isEmpty() ? "" : "\n\nNot imported:\n" + String.join("\n", failed)));
    }, "Import failed.", null);
  }

  private void exportNote() {
    NoteTab t = currentTab();
    if (t == null) return;
    FileChooser fc = new FileChooser();
    fc.setTitle("Export note");
    FileChooser.ExtensionFilter md = new FileChooser.ExtensionFilter("Markdown (*.md)", "*.md");
    FileChooser.ExtensionFilter txt = new FileChooser.ExtensionFilter("Plain text (*.txt)", "*.txt");
    FileChooser.ExtensionFilter html = new FileChooser.ExtensionFilter("HTML (*.html)", "*.html");
    fc.getExtensionFilters().addAll(md, txt, html);
    fc.setInitialFileName(t.title() + ".md");
    File out = fc.showSaveDialog(stage); // the OS dialog confirms overwriting
    if (out == null) return;
    NoteExporter.Format fmt = fc.getSelectedExtensionFilter() == txt ? NoteExporter.Format.TEXT
        : fc.getSelectedExtensionFilter() == html ? NoteExporter.Format.HTML : NoteExporter.Format.MARKDOWN;
    String source = t.editor().getContent();
    String content = isPlainText(t.file()) ? (fmt == NoteExporter.Format.HTML ? "<pre>" + skrib.notes.HtmlText.escape(source) + "</pre>" : source)
        : NoteExporter.export(source, fmt);
    ioThen(() -> {
      AtomicFiles.writeString(out.toPath(), content);
      return null;
    }, r -> flash("Exported " + out.getName()), "Export failed.", null);
  }

  private void exportVault() {
    Workspace.Vault v = workspace.active().orElse(null);
    if (v == null) return;
    DirectoryChooser dc = new DirectoryChooser();
    dc.setTitle("Choose a folder for the Markdown export");
    File out = dc.showDialog(stage);
    if (out == null) return;
    Path target = Workspace.canonical(out.toPath());
    if (Workspace.isInside(v.root(), target) || Workspace.key(target).equals(v.key())) {
      Dialogs.error(stage, "Export", "Please choose a folder outside the vault.");
      return;
    }
    VaultState st = vaultStates.get(v.key());
    List<Path> notes = st == null ? List.of() : st.notes;
    ioThen(() -> {
      // always a new folder: an export never overwrites earlier exports or other files
      Path dir = skrib.notes.VaultTools.freshFolder(target, skrib.notes.VaultTools.datedName(v.name(), "Markdown"));
      int n = 0;
      for (Path p : notes) {
        Path rel = v.root().relativize(Workspace.canonical(p));
        Path dest = NoteFiles.uniqueSibling(dir.resolve(rel.toString().replaceFirst("\\.[^.\\\\/]+$", "") + ".md"));
        Files.createDirectories(dest.getParent());
        String src = context.notes().read(p);
        AtomicFiles.writeString(dest, isPlainText(p) ? src : NoteExporter.toMarkdown(src));
        n++;
      }
      int att = skrib.notes.VaultTools.copyAttachments(v.root(), dir);
      return new Object[] {n, att, dir};
    }, r -> Dialogs.info(stage, "Export", r[0] + " note(s) exported as Markdown" + ((int) r[1] > 0 ? " with " + r[1] + " attachment(s)" : "")
        + " to\n" + r[2] + "\n\n[[Links]] are kept as written; images point to the copied attachments folder."), "Export failed.", null);
  }

  private void restoreBackup() {
    NoteTab t = currentTab();
    if (t == null) return;
    Runnable go = () -> {
      BackupManager bm = context.notes().backups();
      ioThen(() -> bm.list(t.vault().root(), t.file()), backups -> {
        if (backups.isEmpty()) {
          Dialogs.info(stage, "Backups", "No backups exist yet for this note. Backups are created automatically when you save changes.");
          return;
        }
        BackupDialog.show(stage, t.file(), backups, bm).ifPresent(b -> ioThen(() -> {
          context.notes().restore(t.vault().root(), t.file(), b);
          return new Object[] {context.notes().read(t.file()), NoteTab.DiskStamp.of(t.file())};
        }, r -> {
          t.editor().load((String) r[0], isPlainText(t.file()), t.file(), t.vault().root());
          t.setStamp((NoteTab.DiskStamp) r[1]);
          flash("Restored backup (previous version kept as a backup)");
        }, "Restore failed.", null));
      }, "Could not list backups.", null);
    };
    if (t.isDirty()) saveTab(t, true).thenAccept(ok -> Platform.runLater(go));
    else go.run();
  }

  // ================================================================== search
  private void focusSearch() {
    if (!sidebarVisible) toggleSidebar();
    sidebar.focusSearch();
  }

  @Override public void searchChanged(String query, boolean allVaults) {
    pendingSearchQuery = query;
    refreshSearch();
    persistSession();
  }

  private void refreshSearch() {
    searchGeneration.incrementAndGet();
    searchDebounce.playFromStart();
  }

  private void runSearch() {
    String q = pendingSearchQuery;
    int gen = searchGeneration.incrementAndGet();
    if (q.isEmpty()) {
      sidebar.clearSearch();
      return;
    }
    if (workspace.vaults().isEmpty()) {
      sidebar.clearSearchResults();
      return;
    }
    boolean all = sidebar.searchAllVaults();
    List<Path> notes = new ArrayList<>();
    Workspace.Vault active = workspace.active().orElse(null);
    for (Workspace.Vault v : workspace.vaults()) {
      if (!all && v != active) continue;
      VaultState st = vaultStates.get(v.key());
      if (st != null) notes.addAll(st.notes);
    }
    CompletableFuture.supplyAsync(() -> NoteIndex.search(notes, q, context.notes(), () -> searchGeneration.get() != gen, 200), io())
        .whenComplete((hits, err) -> Platform.runLater(() -> {
          if (gen != searchGeneration.get()) return; // superseded (other query, scope or vault)
          if (err != null) {
            flash("Search failed");
            return;
          }
          // drop hits whose vault was closed meanwhile
          List<NoteIndex.SearchHit> live = hits.stream().filter(h -> workspace.vaultFor(h.path()).isPresent()).toList();
          sidebar.showResults(live, q);
        }));
  }

  @Override public void searchHitActivated(NoteIndex.SearchHit hit) {
    if (tabFor(Workspace.canonical(hit.path())).isEmpty() && !Files.isRegularFile(hit.path())) {
      flash("That search result no longer exists");
      return;
    }
    openNote(hit.path(), tab -> {
      if (!tab.editor().reveal("search", hit.query())) flash("No content match for \"" + hit.query() + "\" in this note");
    });
  }

  // ================================================================== view
  private void toggleSidebar() {
    if (sidebarVisible) {
      settings().sidebarDivider = split.getDividerPositions()[0];
      split.getItems().remove(sidebar.node());
    } else {
      split.getItems().add(0, sidebar.node());
      split.setDividerPositions(settings().sidebarDivider);
    }
    sidebarVisible = !sidebarVisible;
    settings().showNotesList = sidebarVisible;
    context.saveSettingsAsync();
  }

  public boolean isSidebarVisible() { return sidebarVisible; }

  private void zoomBy(double f) {
    setZoom((currentTab() != null ? currentTab().editor().getZoom() : settings().zoom) * f);
  }

  private void setZoom(double z) {
    double clamped = Math.max(0.25, Math.min(5.0, z));
    forEachTab(t -> t.editor().setZoom(clamped));
    if (Math.abs(settings().zoom - clamped) > 1e-6) {
      settings().zoom = clamped;
      context.saveSettingsAsync();
    }
  }

  private void setAppZoom(double zoom) {
    double clamped = Math.max(Settings.MIN_APP_ZOOM, Math.min(Settings.MAX_APP_ZOOM, zoom));
    if (Math.abs(appScale.getX() - clamped) < 1e-6) return;
    applyAppZoom(clamped);
    settings().appZoom = clamped;
    context.saveSettingsAsync();
  }

  private void applyAppZoom(double zoom) {
    appScale.setX(zoom);
    appScale.setY(zoom);
    viewport.requestLayout();
  }

  private void setTheme(String pref) {
    settings().theme = pref;
    theme.setPreference(pref);
    context.saveSettingsAsync();
    flash("Theme: " + switch (pref) { case "light" -> "light"; case "dark" -> "dark"; default -> "follows Windows"; });
  }

  private void updateTitle() {
    NoteTab t = currentTab();
    stage.setTitle(t == null ? "Skrib" : (t.isDirty() ? "• " : "") + t.title() + " — " + t.vault().name() + " — Skrib");
  }

  private void showPalette() {
    if (palette == null) {
      palette = new CommandPalette<>("Type a command…", q -> actions.search(q, false).stream()
          .filter(a -> !a.id().startsWith("context.")).toList(),
          a -> new CommandPalette.Row(a.label(), a.category(), shortcutText(a)),
          a -> actions.run(a.id(), ActionRegistry.Source.PALETTE));
    }
    palette.show(stage, "");
  }

  private String shortcutText(AppAction a) {
    if (a.shortcutId() == null) return "";
    String c = settings().shortcuts.getOrDefault(a.shortcutId(), "");
    return c.replace("Shortcut", "Ctrl");
  }

  private void showQuickSwitcher() {
    if (switcher == null) {
      switcher = new CommandPalette<>("Open a note by name (all open vaults)…", this::switcherItems,
          p -> {
            Workspace.Vault v = workspace.vaultFor(p).orElse(null);
            String rel = v == null ? p.toString() : v.root().relativize(Workspace.canonical(p)).toString().replace('\\', '/');
            return new CommandPalette.Row(NoteFiles.title(p.getFileName().toString()), (v == null ? "" : v.name() + " › ") + rel, "");
          },
          this::openNote);
    }
    switcher.show(stage, "");
  }

  private List<Path> switcherItems(String query) {
    String q = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
    List<Path> all = new ArrayList<>();
    for (Workspace.Vault v : workspace.vaults()) {
      VaultState st = vaultStates.get(v.key());
      if (st != null) all.addAll(st.notes);
    }
    if (q.isEmpty()) {
      List<Path> recent = new ArrayList<>();
      for (String s : settings().recentNotes) {
        Path p = Paths.get(s);
        if (workspace.vaultFor(p).isPresent() && Files.isRegularFile(p)) recent.add(p);
        if (recent.size() >= 20) break;
      }
      return recent;
    }
    List<Path> starts = new ArrayList<>();
    List<Path> contains = new ArrayList<>();
    for (Path p : all) {
      String t = NoteFiles.title(p.getFileName().toString()).toLowerCase(Locale.ROOT);
      if (t.startsWith(q)) starts.add(p);
      else if (t.contains(q) || p.toString().toLowerCase(Locale.ROOT).contains(q)) contains.add(p);
    }
    starts.addAll(contains);
    return starts.size() > 100 ? starts.subList(0, 100) : starts;
  }

  // ================================================================== gestures
  @Override public UiContext currentContext() {
    Scene sc = stage.getScene();
    Node f = sc == null ? null : sc.getFocusOwner();
    if (f != null) {
      if (f == sidebar.node() || isInside(f, sidebar.node())) {
        if (isInside(f, sidebar.vaultListNode())) return UiContext.VAULTS;
        if (sidebar.isSearching() && (isInside(f, sidebar.resultsNode()) || f == sidebar.searchNode())) return UiContext.SEARCH;
        if (isInside(f, sidebar.treeNode())) return UiContext.NOTES;
      }
      if (graphContextCheck != null && graphContextCheck.test(f)) return UiContext.GRAPH;
      if (backlinks != null && backlinksVisible && backlinks.contains(f)) return UiContext.BACKLINKS;
    }
    return currentTab() != null ? UiContext.EDITOR : UiContext.NONE;
  }

  private java.util.function.Predicate<Node> graphContextCheck;

  public void setGraphContextCheck(java.util.function.Predicate<Node> p) { graphContextCheck = p; }

  @Override public void scroll(UiContext ctx, double px) {
    switch (ctx) {
      case EDITOR -> {
        if (currentTab() != null) currentTab().editor().scrollBy(px);
      }
      case NOTES -> scrollControl(sidebar.treeNode(), px);
      case SEARCH -> scrollControl(sidebar.resultsNode(), px);
      case VAULTS -> { } // never scroll/switch vaults continuously
      case BACKLINKS -> scrollControl(backlinks.outgoingList().isFocused() ? backlinks.outgoingList() : backlinks.incomingList(), px);
      default -> {
        if (contextScroll != null) contextScroll.accept(ctx, px);
      }
    }
  }

  private java.util.function.BiConsumer<UiContext, Double> contextScroll;

  public void setContextScroll(java.util.function.BiConsumer<UiContext, Double> c) { contextScroll = c; }

  private static void scrollControl(Node control, double px) {
    for (Node n : control.lookupAll(".scroll-bar")) {
      if (n instanceof javafx.scene.control.ScrollBar sb && sb.getOrientation() == javafx.geometry.Orientation.VERTICAL && sb.isVisible()) {
        double range = sb.getMax() - sb.getMin();
        sb.setValue(Math.max(sb.getMin(), Math.min(sb.getMax(), sb.getValue() + px / Math.max(200, control.getLayoutBounds().getHeight() * 8) * range)));
        return;
      }
    }
  }

  private void moveInContext(int d) {
    switch (currentContext()) {
      case NOTES -> sidebar.moveSelection(d);
      case SEARCH -> sidebar.moveResultSelection(d);
      case VAULTS -> {
        // explicit, focused vault list only: move the highlight; switching needs Enter/click
        ListView<Workspace.Vault> l = sidebar.vaultListNode();
        int n = l.getItems().size();
        if (n > 0) l.getFocusModel().focus(Math.max(0, Math.min(n - 1, l.getFocusModel().getFocusedIndex() + d)));
      }
      case BACKLINKS -> backlinks.moveFocused(d);
      case GRAPH, HELP -> {
        if (contextNav != null) contextNav.accept(currentContext(), d);
      }
      default -> navigateNote(d);
    }
  }

  /** Enter-equivalent for the focused list (gesture "select"). Never destructive. */
  private void activateInContext() {
    switch (currentContext()) {
      case NOTES -> sidebar.activateSelection();
      case SEARCH -> {
        if (!sidebar.activateResult() && sidebar.searchNode().isFocused()) sidebar.activateFirstResult();
      }
      case VAULTS -> sidebar.activateFocusedVault();
      case BACKLINKS -> backlinks.activateFocused();
      case GRAPH, HELP -> {
        if (contextActivate != null) contextActivate.accept(currentContext());
      }
      default -> { }
    }
  }

  private java.util.function.Consumer<UiContext> contextActivate;

  public void setContextActivate(java.util.function.Consumer<UiContext> c) { contextActivate = c; }

  @Override public boolean pan(UiContext ctx, double dxPx, double dyPx) {
    return contextPan != null && contextPan.test(ctx, new double[] {dxPx, dyPx});
  }

  private java.util.function.BiPredicate<UiContext, double[]> contextPan;

  /** Graph/canvas pan hook: return true if the context consumed the pan. */
  public void setContextPan(java.util.function.BiPredicate<UiContext, double[]> c) { contextPan = c; }

  private java.util.function.BiConsumer<UiContext, Integer> contextNav;

  public void setContextNav(java.util.function.BiConsumer<UiContext, Integer> c) { contextNav = c; }

  private void showGestureView(GestureController.View v) {
    gestureChip.setText(v.text());
    gestureChip.setTooltip(new Tooltip(v.detail() == null || v.detail().isEmpty() ? v.text() : v.text() + "\n" + v.detail()));
    gestureChip.setAccessibleText("Gesture status: " + v.text());
    gestureStatus.setText("");
    gestureStatus.getStyleClass().removeAll("status-ok", "status-warn", "status-error", "status-info");
    gestureChip.getStyleClass().removeAll("status-ok", "status-warn", "status-error", "status-info");
    String style = switch (v.state()) {
      case UNAVAILABLE -> "status-error";
      case PAUSED, STARTING -> "status-warn";
      case HAND_TRACKED, DISPATCHED -> "status-ok";
      case RECOGNIZED -> "status-info";
      default -> null;
    };
    if (style != null) gestureChip.getStyleClass().add(style);
    contextLabel.setText(v.state() == GestureController.State.OFF ? "" : "Gestures act on: " + v.context().label);
  }

  private void onGestureStatus(skrib.gesture.GestureService.Status st) {
    cameraLabel.getStyleClass().removeAll("camera-on", "camera-off", "camera-error");
    switch (st.cameraState()) {
      case "on" -> {
        cameraLabel.setText("● Camera on");
        cameraLabel.getStyleClass().add("camera-on");
      }
      case "starting" -> {
        cameraLabel.setText("● Camera starting…");
        cameraLabel.getStyleClass().add("camera-on");
      }
      case "unavailable", "lost" -> {
        cameraLabel.setText("Camera " + st.cameraState());
        cameraLabel.getStyleClass().add("camera-error");
      }
      default -> {
        cameraLabel.setText("Camera off");
        cameraLabel.getStyleClass().add("camera-off");
      }
    }
    cameraLabel.setTooltip(new Tooltip("Camera frames are processed locally and never stored or sent."));
    if (st.workerState() == skrib.worker.WorkerManager.State.FAILED && gesturesToggleItem.isSelected() && !failureShown) {
      failureShown = true;
      setGestureToggle(false);
      Platform.runLater(() -> Dialogs.error(stage, "Hand gestures unavailable", "The gesture engine could not run:\n" + st.detail()
          + "\n\nSkrib keeps working normally — every gesture action has a keyboard shortcut (F1).\nSee Help › Troubleshooting."));
    }
  }

  private void enableGestures() {
    failureShown = false;
    if (!settings().onboardingDone) {
      Platform.runLater(this::calibration);
      return;
    }
    gestures.service().start();
  }

  private void disableGestures() {
    pauseItem.setSelected(false);
    Thread t = new Thread(gestures.service()::stop, "skrib-gesture-stop");
    t.setDaemon(true);
    t.start();
  }

  private void setGestureToggle(boolean on) {
    suppressGestureToggle = true;
    gesturesToggleItem.setSelected(on);
    suppressGestureToggle = false;
  }

  private void restartGestures() {
    Thread t = new Thread(() -> {
      gestures.service().stop();
      gestures.service().start();
    }, "skrib-gesture-restart");
    t.setDaemon(true);
    t.start();
  }

  private void rebuildProfileMenu() {
    profileMenu.getItems().clear();
    ToggleGroup group = new ToggleGroup();
    for (GestureProfile p : settings().profiles) {
      RadioMenuItem item = new RadioMenuItem(p.name);
      item.setMnemonicParsing(false);
      item.setToggleGroup(group);
      item.setSelected(p.name.equals(settings().activeProfile));
      item.setOnAction(e -> {
        settings().activeProfile = p.name;
        gestures.service().applySettings(settings());
        context.saveSettingsAsync();
        flash("Gesture profile: " + p.name);
      });
      profileMenu.getItems().add(item);
    }
  }

  private void calibration() {
    CalibrationDialog.show(stage, gestures.service(), settings()).ifPresentOrElse(s -> {
      boolean restart = gestures.service().applySettings(s);
      context.replaceSettings(s);
      if (restart) restartGestures();
      setGestureToggle(true);
      if (!gestures.service().isOn()) gestures.service().start();
      flash("Gesture setup saved");
    }, () -> {
      if (!settings().onboardingDone) {
        setGestureToggle(false);
        disableGestures();
      } else {
        gestures.service().applySettings(settings());
      }
    });
  }

  private void openSettings() {
    SettingsDialog.show(stage, settings(), context.paths(), 0).ifPresent(s -> {
      boolean restart = gestures.service().applySettings(s);
      context.replaceSettings(s);
      theme.setPreference(s.theme);
      applyShortcuts();
      rebuildProfileMenu();
      refreshMenus();
      if (restart) restartGestures();
      flash("Settings saved");
    });
  }

  // ================================================================== help
  private skrib.ui.main.HelpWindow helpWindow;

  /** Opens the offline Help window at a topic (null: last shown / first topic). */
  public void showHelpTopic(String topicId) {
    if (helpWindow == null) {
      helpWindow = new skrib.ui.main.HelpWindow(stage, theme, () -> {
        java.util.Map<String, String> table = skrib.help.HelpContent.table();
        Shortcuts.LABELS.forEach((id, label) -> table.put(label, settings().shortcuts.getOrDefault(id, "")));
        return table;
      });
    }
    helpWindow.show(topicId);
  }

  /** Test hook. */
  public skrib.ui.main.HelpWindow helpWindow() { return helpWindow; }

  /** Test hooks. */
  public ActionRegistry actionsForTest() { return actions; }

  public skrib.ui.main.LinkService linksForTest() { return links; }

  public skrib.ui.main.GraphPane graphForTest() { return graph; }

  public skrib.ui.main.ProblemsWindow problemsForTest() { return problemsWindow; }

  private void showHelp() { showHelpTopic(null); }

  private void showShortcuts() { showHelpTopic(skrib.help.HelpContent.SHORTCUTS); }

  private void showPrivacy() { showHelpTopic("privacy"); }

  private void showAbout() {
    Dialogs.info(stage, "About Skrib", "Skrib " + AppInfo.version() + "\nLocal-first notes with hand-gesture control.\nJava "
        + System.getProperty("java.version") + ", JavaFX " + System.getProperty("javafx.runtime.version", "?")
        + "\nSession " + Log.SESSION_ID);
  }

  // ================================================================== lifecycle
  private void exit() {
    if (confirmExit()) {
      stage.hide();
      Platform.exit();
    }
  }

  /** Window close: resolve unsaved changes in every tab. Returns false if the user cancelled. */
  public boolean confirmExit() {
    List<NoteTab> all = new ArrayList<>();
    forEachTab(all::add);
    if (!resolveUnsaved(all, "Exit")) return false;
    for (NoteTab t : all) {
      if (t.isDirty() && !t.saving) drafts.delete(t.file()); // explicitly not saved
    }
    if (workspace.active().isPresent() && sidebar.shownVault() != null && workspace.vaults().contains(sidebar.shownVault())) {
      entry(sidebar.shownVault()).expanded = new ArrayList<>(sidebar.expandedFolders());
    }
    persistSession();
    return true;
  }

  /** Application stop: stop the gesture worker (no orphans); pending saves are flushed by AppContext. */
  public void shutdown() {
    closed = true;
    links.close();
    if (graph != null) graph.close();
    autosaveTicker.stop();
    if (gestures != null) {
      try {
        CompletableFuture.runAsync(gestures::close).get(8, TimeUnit.SECONDS);
      } catch (Exception e) {
        LOG.warning("gesture worker did not stop cleanly: " + e.getClass().getSimpleName());
      }
    }
    context.saveSettingsAsync();
  }

  // ================================================================== helpers
  @FunctionalInterface
  private interface IoTask<T> {
    T call() throws Exception;
  }

  private <T> void ioThen(IoTask<T> task, Consumer<T> onSuccess, String errorMessage) {
    ioThen(task, onSuccess, errorMessage, null);
  }

  private <T> void ioThen(IoTask<T> task, Consumer<T> onSuccess, String errorMessage, Runnable onError) {
    CompletableFuture.supplyAsync(() -> {
      try {
        return task.call();
      } catch (Exception e) {
        throw new java.util.concurrent.CompletionException(e);
      }
    }, io()).whenComplete((r, err) -> Platform.runLater(() -> {
      if (err == null) {
        onSuccess.accept(r);
      } else {
        Throwable c = err.getCause() != null ? err.getCause() : err;
        LOG.log(Level.WARNING, errorMessage + " (" + c.getClass().getSimpleName() + ")");
        if (onError != null) onError.run();
        Dialogs.error(stage, "Error", errorMessage + "\n" + c.getMessage());
      }
    }));
  }

  private static boolean isInside(Node n, Class<?> type) {
    for (Node p = n; p != null; p = p.getParent()) if (type.isInstance(p)) return true;
    return false;
  }

  private static boolean isInside(Node n, Node ancestor) {
    for (Node p = n; p != null; p = p.getParent()) if (p == ancestor) return true;
    return false;
  }

  private void reveal(Path folder) {
    CompletableFuture.runAsync(() -> {
      try {
        java.awt.Desktop.getDesktop().open(folder.toFile());
      } catch (Exception e) {
        LOG.warning("cannot open folder: " + e.getClass().getSimpleName());
      }
    });
  }

  private static boolean trashSupported() {
    try {
      return java.awt.Desktop.isDesktopSupported() && java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.MOVE_TO_TRASH);
    } catch (Throwable t) {
      return false;
    }
  }

  private static void delete(Path p, boolean trash) throws IOException {
    if (trash && java.awt.Desktop.getDesktop().moveToTrash(p.toFile())) return;
    if (Files.isDirectory(p)) {
      try (Stream<Path> s = Files.walk(p)) {
        for (Path x : s.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(x);
      }
    } else {
      Files.delete(p);
    }
  }

  private static Path norm(Path p) {
    return p.toAbsolutePath().normalize();
  }
}
