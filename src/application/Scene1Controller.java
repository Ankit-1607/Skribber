package application;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;
import javafx.animation.AnimationTimer;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckMenuItem;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.Menu;
import javafx.scene.control.MenuBar;
import javafx.scene.control.MenuItem;
import javafx.scene.control.RadioMenuItem;
import javafx.scene.control.SplitPane;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Tooltip;
import javafx.scene.control.TreeCell;
import javafx.scene.control.TreeItem;
import javafx.scene.control.TreeView;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCombination;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.web.HTMLEditor;
import javafx.scene.web.WebView;
import javafx.stage.DirectoryChooser;
import javafx.stage.FileChooser;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.util.Duration;
import skrib.app.AppContext;
import skrib.app.AppInfo;
import skrib.app.AtomicFiles;
import skrib.app.Log;
import skrib.gesture.ActionHandler;
import skrib.gesture.GestureAction;
import skrib.gesture.GestureService;
import skrib.notes.BackupManager;
import skrib.notes.HtmlText;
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
import skrib.worker.WorkerManager;

/**
 * Main window controller.
 *
 * <p>Thread ownership: every field here is confined to the JavaFX Application Thread. Disk I/O
 * runs on {@code context.io()} and results come back via {@link Platform#runLater}. Gesture
 * events arrive through {@link GestureService}, which marshals discrete actions onto the FX
 * thread; continuous scrolling is polled once per frame by {@link #scrollTimer}.
 */
public class Scene1Controller implements ActionHandler {
  private static final Logger LOG = Log.get(Scene1Controller.class);
  private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");
  private static final String EMPTY_NOTE = "<html dir=\"ltr\"><head></head><body contenteditable=\"true\"></body></html>";

  // ------------------------------------------------------------------ FXML
  @FXML private BorderPane borderPane;
  @FXML private MenuBar menuBar;
  @FXML private HTMLEditor htmlEditor;
  @FXML private TreeView<Path> treeView;
  @FXML private ListView<NoteIndex.SearchHit> searchResults;
  @FXML private TextField searchField;
  @FXML private VBox treePane;
  @FXML private StackPane editorPane;
  @FXML private SplitPane splitPane;
  @FXML private Button toggleTreeViewButton;
  @FXML private Label wordCountLabel;
  @FXML private Label saveStatusLabel;
  @FXML private Label predictionLabel;
  @FXML private Label gestureStatusLabel;
  @FXML private Label cameraLabel;
  @FXML private Label emptyVaultLabel;
  @FXML private Label noNoteLabel;
  @FXML private CheckMenuItem autosaveMenuItem;
  @FXML private CheckMenuItem detectHandGestures;
  @FXML private CheckMenuItem pauseGesturesItem;
  @FXML private CheckMenuItem reducedMotionItem;
  @FXML private Menu recentMenu;
  @FXML private Menu profileMenu;
  @FXML private RadioMenuItem sortNameItem;
  @FXML private RadioMenuItem sortNameDescItem;
  @FXML private RadioMenuItem sortModifiedItem;
  @FXML private ToggleGroup sortGroup;
  @FXML private MenuItem newNoteItem;
  @FXML private MenuItem saveItem;
  @FXML private MenuItem closeItem;
  @FXML private MenuItem toggleListItem;
  @FXML private MenuItem searchItem;
  @FXML private MenuItem zoomInItem;
  @FXML private MenuItem zoomOutItem;
  @FXML private MenuItem zoomResetItem;
  @FXML private MenuItem settingsItem;
  @FXML private MenuItem diagnosticsItem;
  @FXML private MenuItem helpItem;

  // ------------------------------------------------------------------ state (FX thread only)
  private AppContext context;
  private Stage stage;
  private GestureService gestures;
  private Path vault;
  private Path currentFile;
  private boolean dirty;
  private long editVersion;
  private List<Path> flatNotes = List.of();
  private final Map<Path, TreeItem<Path>> itemsByPath = new LinkedHashMap<>();
  private boolean suppressSelection;
  private boolean suppressGestureToggle;
  private boolean failureShown;
  private double[] dividerPositions;
  private final Map<KeyCombination, Runnable> shortcuts = new LinkedHashMap<>();
  private final PauseTransition autosaveTimer = new PauseTransition();
  private final PauseTransition searchDebounce = new PauseTransition(Duration.millis(250));
  private final PauseTransition feedbackTimer = new PauseTransition(Duration.seconds(2));
  private final AtomicInteger searchGeneration = new AtomicInteger();
  private AnimationTimer scrollTimer;

  private Settings settings() { return context.settings(); }

  // ------------------------------------------------------------------ initialisation
  @FXML
  public void initialize() {
    treeView.setCellFactory(tv -> new TreeCell<>() {
      @Override protected void updateItem(Path p, boolean empty) {
        super.updateItem(p, empty);
        getStyleClass().removeAll("folder-cell", "pinned-cell");
        if (empty || p == null) {
          setText(null);
          return;
        }
        boolean dir = Files.isDirectory(p);
        boolean pinned = context != null && settings().pinnedNotes.contains(norm(p).toString());
        setText((pinned ? "★ " : "") + p.getFileName());
        if (dir) getStyleClass().add("folder-cell");
        if (pinned) getStyleClass().add("pinned-cell");
      }
    });
    treeView.getSelectionModel().selectedItemProperty().addListener((obs, oldValue, newValue) -> {
      if (suppressSelection || newValue == null) return;
      Path p = newValue.getValue();
      if (p != null && !Files.isDirectory(p) && !p.equals(currentFile)) openNote(p);
    });
    searchResults.setCellFactory(lv -> new ListCell<>() {
      @Override protected void updateItem(NoteIndex.SearchHit h, boolean empty) {
        super.updateItem(h, empty);
        if (empty || h == null) {
          setText(null);
          return;
        }
        String rel = vault != null ? vault.relativize(h.path()).toString() : h.path().getFileName().toString();
        setText(rel + (h.snippet().isEmpty() ? "" : "\n   " + h.snippet()));
      }
    });
    searchResults.setOnMouseClicked(e -> openSelectedSearchHit());
    searchResults.setOnKeyPressed(e -> {
      if (e.getCode() == KeyCode.ENTER) openSelectedSearchHit();
      if (e.getCode() == KeyCode.ESCAPE) clearSearch();
    });
    searchField.textProperty().addListener((o, a, b) -> searchDebounce.playFromStart());
    searchField.setOnKeyPressed(e -> {
      if (e.getCode() == KeyCode.ESCAPE) clearSearch();
      if (e.getCode() == KeyCode.DOWN && searchResults.isVisible()) {
        searchResults.requestFocus();
        searchResults.getSelectionModel().selectFirst();
      }
      if (e.getCode() == KeyCode.ENTER && searchResults.isVisible() && !searchResults.getItems().isEmpty()) {
        searchResults.getSelectionModel().selectFirst();
        openSelectedSearchHit();
      }
    });
    searchDebounce.setOnFinished(e -> runSearch());
    feedbackTimer.setOnFinished(e -> predictionLabel.setText(""));
    htmlEditor.setVisible(false);
  }

  /** Called by NoteApplication after FXML loading. */
  public void init(AppContext ctx, Stage stage, Scene scene) {
    this.context = ctx;
    this.stage = stage;
    Settings s = settings();
    makeEditorFillPane();

    autosaveMenuItem.setSelected(s.autosave);
    autosaveMenuItem.selectedProperty().addListener((obs, oldValue, newValue) -> {
      settings().autosave = newValue;
      context.saveSettingsAsync();
      if (newValue && dirty) autosaveTimer.playFromStart();
    });
    autosaveTimer.setDuration(Duration.millis(s.autosaveDelayMs));
    autosaveTimer.setOnFinished(e -> {
      if (dirty && settings().autosave) save(false);
    });

    reducedMotionItem.setSelected(s.reducedMotion);
    reducedMotionItem.selectedProperty().addListener((o, a, b) -> {
      settings().reducedMotion = b;
      context.saveSettingsAsync();
      gestures.applySettings(settings());
    });
    switch (s.sortMode) {
      case "NAME_DESC" -> sortNameDescItem.setSelected(true);
      case "MODIFIED" -> sortModifiedItem.setSelected(true);
      default -> sortNameItem.setSelected(true);
    }

    installDirtyTracking();
    gestures = new GestureService(ctx.paths(), s, this, Platform::runLater);
    gestures.addStatusListener(this::onGestureStatus);
    detectHandGestures.selectedProperty().addListener((obs, oldValue, newValue) -> {
      if (suppressGestureToggle) return;
      if (newValue) enableGestures();
      else disableGestures();
    });
    pauseGesturesItem.selectedProperty().addListener((o, a, b) -> {
      gestures.setPaused(b);
      feedback(b ? "Gesture control paused" : "Gesture control resumed");
    });
    scrollTimer = new AnimationTimer() {
      @Override public void handle(long now) {
        double px = gestures.scroll().step(now);
        if (px != 0) scrollEditorBy(-px);
      }
    };
    scrollTimer.start();

    scene.addEventFilter(KeyEvent.KEY_PRESSED, this::onShortcut);
    applyShortcuts();
    rebuildProfileMenu();
    if (!s.showNotesList) toggleNotesList();

    if (s.vaultPath != null && Files.isDirectory(Paths.get(s.vaultPath))) {
      loadVault(Paths.get(s.vaultPath), null);
    } else {
      showEmptyVault(true);
    }
    rebuildRecentMenu();
    Platform.runLater(() -> setZoom(settings().zoom));
    updateTitle();
    onGestureStatus(gestures.status());
    // development / demo aid: -Dskrib.autostartGestures=true or SKRIB_AUTOSTART_GESTURES=true (combine with skrib.simulate / SKRIB_SIMULATE=demo)
    if (Boolean.getBoolean("skrib.autostartGestures") || "true".equalsIgnoreCase(System.getenv("SKRIB_AUTOSTART_GESTURES"))) Platform.runLater(() -> detectHandGestures.setSelected(true));
  }

  // ------------------------------------------------------------------ dirty tracking & saving
  private void installDirtyTracking() {
    htmlEditor.addEventFilter(KeyEvent.KEY_TYPED, e -> {
      if (!e.getCharacter().isEmpty() && !e.isShortcutDown()) markDirty();
    });
    htmlEditor.addEventFilter(KeyEvent.KEY_PRESSED, e -> {
      KeyCode c = e.getCode();
      if (c == KeyCode.BACK_SPACE || c == KeyCode.DELETE || c == KeyCode.ENTER || c == KeyCode.TAB
          || (e.isShortcutDown() && (c == KeyCode.V || c == KeyCode.X || c == KeyCode.Z || c == KeyCode.Y
              || c == KeyCode.B || c == KeyCode.I || c == KeyCode.U))) {
        markDirty();
      }
    });
    // formatting toolbar (bold, colours, fonts...) changes content without key presses
    htmlEditor.addEventFilter(MouseEvent.MOUSE_RELEASED, e -> {
      if (!(e.getTarget() instanceof javafx.scene.Node n) || !isInside(n, WebView.class)) markDirty();
    });
  }

  private static boolean isInside(javafx.scene.Node n, Class<?> type) {
    for (javafx.scene.Node p = n; p != null; p = p.getParent()) if (type.isInstance(p)) return true;
    return false;
  }

  private void markDirty() {
    if (currentFile == null) return;
    editVersion++;
    if (!dirty) {
      dirty = true;
      setSaveStatus("Unsaved changes", "save-dirty");
      updateTitle();
    }
    if (settings().autosave) {
      autosaveTimer.setDuration(Duration.millis(settings().autosaveDelayMs));
      autosaveTimer.playFromStart();
    }
  }

  /** Snapshot the editor on the FX thread and write it on the I/O thread. */
  private CompletableFuture<Void> save(boolean manual) {
    if (currentFile == null) {
      if (manual) Dialogs.error(stage, "No Skrib open", "No file is currently opened to save.");
      return CompletableFuture.completedFuture(null);
    }
    autosaveTimer.stop();
    String html = htmlEditor.getHtmlText();
    long version = editVersion;
    Path file = currentFile;
    Path v = vault;
    setSaveStatus("Saving…", "save-progress");
    return CompletableFuture.runAsync(() -> {
      try {
        context.notes().write(v, file, html);
      } catch (IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
    }, context.io()).whenComplete((ok, err) -> Platform.runLater(() -> {
      if (err == null) {
        if (file.equals(currentFile) && version == editVersion) {
          dirty = false;
          updateTitle();
        }
        boolean stillDirty = dirty && file.equals(currentFile);
        setSaveStatus(stillDirty ? "Unsaved changes" : "Saved " + LocalTime.now().format(TIME), stillDirty ? "save-dirty" : "save-ok");
        LOG.info("note saved (" + html.length() + " chars, " + (manual ? "manual" : "auto") + ")");
      } else {
        Throwable cause = err.getCause() != null ? err.getCause() : err;
        LOG.warning("save failed: " + cause.getClass().getSimpleName());
        setSaveStatus("Save failed - your text is still in the editor", "save-error");
        Dialogs.error(stage, "Save error", "Could not save \"" + file.getFileName() + "\": " + cause.getMessage()
            + "\n\nYour changes are still in the editor. Try again or use File › Export.");
      }
    }));
  }

  private void setSaveStatus(String text, String style) {
    saveStatusLabel.setText(text);
    saveStatusLabel.getStyleClass().removeAll("save-ok", "save-dirty", "save-progress", "save-error");
    saveStatusLabel.getStyleClass().add(style);
  }

  /**
   * Resolve unsaved edits before leaving the current note. With autosave on, changes are saved
   * automatically; otherwise the user chooses. Returns false if the user cancelled.
   * (Skrib 1.x silently discarded edits when another note was selected.)
   */
  private boolean resolveUnsaved() {
    if (!dirty || currentFile == null) return true;
    if (settings().autosave) {
      save(false);
      return true;
    }
    Optional<ButtonType> choice = Dialogs.unsavedChanges(stage, currentFile.getFileName().toString());
    if (choice.isEmpty()) return false;
    if (choice.get() == Dialogs.SAVE) save(true);
    else dirty = false;
    return true;
  }

  // ------------------------------------------------------------------ FXML handlers: notes
  public void saveFileContent() { save(true); }

  public void handleClickEventInWebView() { updateWordCount(); }

  public void createNewFile() {
    if (vault == null) {
      Dialogs.error(stage, "No vault", "Open a vault (folder) first: Vault › Open Vault…");
      return;
    }
    promptNewNote(selectedFolder(), null);
  }

  /** File › New Skrib: suggest a free default title, validate, create without ever overwriting. */
  private void promptNewNote(Path dir, String notice) {
    String suggestion = NoteFiles.suggestTitle(dir, NoteFiles.DEFAULT_TITLE);
    while (true) {
      String prompt = (notice == null ? "" : notice + "\n\n") + "Name of the new Skrib (in \"" + dir.getFileName() + "\"):";
      Optional<String> name = Dialogs.text(stage, "Create New Skrib", prompt, suggestion);
      if (name.isEmpty()) return;
      notice = null;
      Optional<String> problem = NoteFiles.validateName(name.get());
      if (problem.isPresent()) {
        Dialogs.error(stage, "Invalid name", problem.get());
        continue;
      }
      String fileName = NoteFiles.withNoteExtension(name.get());
      if (!NoteFiles.isInside(vault, dir.resolve(fileName))) {
        Dialogs.error(stage, "Invalid name", "The Skrib must be inside the vault.");
        continue;
      }
      if (NoteFiles.isTitleTaken(dir, NoteFiles.title(fileName))) {
        Dialogs.error(stage, "Name already used", "A Skrib or file named \"" + NoteFiles.title(fileName)
            + "\" already exists in this folder. Please choose a different name.");
        suggestion = NoteFiles.suggestTitle(dir, NoteFiles.title(fileName));
        continue;
      }
      if (!resolveUnsaved()) return;
      String content = fileName.toLowerCase().endsWith(".txt") ? "" : EMPTY_NOTE;
      ioThen(() -> {
        try {
          return NoteFiles.createNote(dir, name.get().trim(), content);
        } catch (java.nio.file.FileAlreadyExistsException race) {
          return null; // appeared after the check: nothing was overwritten
        }
      }, created -> {
        if (created == null) {
          promptNewNote(dir, "\"" + fileName + "\" was just created by another program, so a new name is suggested.");
        } else {
          loadVault(vault, created);
        }
      }, "The file could not be created.");
      return;
    }
  }

  public void createNewDirectory() {
    if (vault == null) {
      Dialogs.error(stage, "No vault", "Open a vault (folder) first: Vault › Open Vault…");
      return;
    }
    Path dir = selectedFolder();
    while (true) {
      Optional<String> name = Dialogs.text(stage, "Create New Folder", "Name of the new folder (in \"" + dir.getFileName() + "\"):", "New Folder");
      if (name.isEmpty()) return;
      Optional<String> problem = NoteFiles.validateName(name.get());
      if (problem.isPresent()) {
        Dialogs.error(stage, "Invalid name", problem.get());
        continue;
      }
      Path target = dir.resolve(name.get().trim());
      if (Files.exists(target)) {
        Dialogs.error(stage, "Directory Creation Error", "A folder with the same name already exists. Please enter a different name.");
        continue;
      }
      ioThen(() -> Files.createDirectory(target), r -> loadVault(vault, currentFile), "The folder could not be created.");
      return;
    }
  }

  public void closeCurrentFile() {
    if (currentFile == null) return;
    if (resolveUnsaved()) clearEditor();
  }

  public void deleteSelectedFile() {
    Path p = selectedPath();
    if (p == null || Files.isDirectory(p)) {
      Dialogs.error(stage, "No Skrib selected", "Please select a Skrib (file) to delete.");
      return;
    }
    boolean trash = trashSupported();
    if (!Dialogs.confirm(stage, "Delete Skrib", "Delete \"" + p.getFileName() + "\"?\n\n"
        + (trash ? "It will be moved to the Recycle Bin." : "This cannot be undone (no Recycle Bin available)."), "Delete")) return;
    if (p.equals(currentFile)) {
      dirty = false;
      clearEditor();
    }
    ioThen(() -> {
      delete(p, trash);
      return null;
    }, r -> {
      loadVault(vault, currentFile);
      feedback(trash ? "Moved to Recycle Bin" : "Deleted");
    }, "An error occurred while deleting the file.");
  }

  public void deleteSelectedDirectory() {
    Path p = selectedPath();
    if (p == null || !Files.isDirectory(p)) {
      Dialogs.error(stage, "No folder selected", "Please select a folder to delete.");
      return;
    }
    if (norm(p).equals(norm(vault))) {
      Dialogs.error(stage, "Cannot delete the open vault",
          "To protect all of your notes, Skrib does not delete the whole vault. Open a different vault first, then remove "
              + "this folder in File Explorer if you really want to.");
      return;
    }
    long count;
    try (Stream<Path> s = Files.walk(p)) {
      count = s.filter(f -> Files.isRegularFile(f) && NoteFiles.isNote(f)).count();
    } catch (IOException e) {
      count = -1;
    }
    boolean trash = trashSupported();
    if (!Dialogs.confirm(stage, "Delete folder", "Delete the folder \"" + p.getFileName() + "\""
        + (count >= 0 ? " and the " + count + " Skrib(s) inside it" : "") + "?\n\n"
        + (trash ? "It will be moved to the Recycle Bin." : "This cannot be undone."), "Delete folder")) return;
    if (currentFile != null && norm(currentFile).startsWith(norm(p))) {
      dirty = false;
      clearEditor();
    }
    ioThen(() -> {
      delete(p, trash);
      return null;
    }, r -> loadVault(vault, currentFile), "An error occurred while deleting the folder.");
  }

  public void handleSelectDirectory() {
    if (!resolveUnsaved()) return;
    DirectoryChooser dc = new DirectoryChooser();
    dc.setTitle("Choose vault folder");
    File initial = vault != null ? vault.toFile() : new File(System.getProperty("user.home"));
    if (initial.isDirectory()) dc.setInitialDirectory(initial);
    File chosen = dc.showDialog(stage);
    if (chosen == null) return;
    settings().vaultPath = chosen.getAbsolutePath();
    context.saveSettingsAsync();
    clearEditor();
    clearSearch();
    loadVault(chosen.toPath(), null);
  }

  public void handleRefresh() {
    if (vault != null) loadVault(vault, currentFile);
  }

  public void handleExit() {
    if (confirmExit()) {
      stage.hide();
      Platform.exit();
    }
  }

  // ------------------------------------------------------------------ import / export / backups
  public void handleImport() {
    if (vault == null) {
      Dialogs.error(stage, "No vault", "Open a vault first.");
      return;
    }
    FileChooser fc = new FileChooser();
    fc.setTitle("Import notes");
    fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("Markdown, text or HTML", "*.md", "*.markdown", "*.txt", "*.html", "*.htm"));
    List<File> files = fc.showOpenMultipleDialog(stage);
    if (files == null || files.isEmpty()) return;
    Path dir = selectedFolder();
    ioThen(() -> {
      List<String> failed = new ArrayList<>();
      for (File f : files) {
        try {
          String html = NoteExporter.importToHtml(f.getName(), Files.readString(f.toPath(), StandardCharsets.UTF_8));
          String base = f.getName().replaceFirst("\\.[^.]+$", "");
          AtomicFiles.writeString(NoteFiles.uniqueSibling(dir.resolve(base + ".html")), html); // never overwrite
        } catch (Exception e) {
          failed.add(f.getName() + ": " + e.getMessage());
        }
      }
      return failed;
    }, failed -> {
      loadVault(vault, currentFile);
      Dialogs.info(stage, "Import", (files.size() - failed.size()) + " file(s) imported into \"" + dir.getFileName() + "\"."
          + (failed.isEmpty() ? "" : "\n\nNot imported:\n" + String.join("\n", failed)));
    }, "Import failed.");
  }

  public void handleExportNote() {
    if (currentFile == null) {
      Dialogs.error(stage, "No Skrib open", "Open the Skrib you want to export first.");
      return;
    }
    FileChooser fc = new FileChooser();
    fc.setTitle("Export Skrib");
    FileChooser.ExtensionFilter md = new FileChooser.ExtensionFilter("Markdown (*.md)", "*.md");
    FileChooser.ExtensionFilter txt = new FileChooser.ExtensionFilter("Plain text (*.txt)", "*.txt");
    FileChooser.ExtensionFilter html = new FileChooser.ExtensionFilter("HTML (*.html)", "*.html");
    fc.getExtensionFilters().addAll(md, txt, html);
    fc.setInitialFileName(currentFile.getFileName().toString().replaceFirst("\\.[^.]+$", "") + ".md");
    File out = fc.showSaveDialog(stage); // the OS dialog confirms overwriting an existing file
    if (out == null) return;
    NoteExporter.Format fmt = fc.getSelectedExtensionFilter() == txt ? NoteExporter.Format.TEXT
        : fc.getSelectedExtensionFilter() == html ? NoteExporter.Format.HTML : NoteExporter.Format.MARKDOWN;
    String content = NoteExporter.export(htmlEditor.getHtmlText(), fmt);
    ioThen(() -> {
      AtomicFiles.writeString(out.toPath(), content);
      return null;
    }, r -> feedback("Exported " + out.getName()), "Export failed.");
  }

  public void handleExportVault() {
    if (vault == null) return;
    DirectoryChooser dc = new DirectoryChooser();
    dc.setTitle("Choose a folder for the Markdown export");
    File out = dc.showDialog(stage);
    if (out == null) return;
    Path target = out.toPath();
    if (norm(target).startsWith(norm(vault))) {
      Dialogs.error(stage, "Export", "Please choose a folder outside the vault.");
      return;
    }
    List<Path> notes = flatNotes;
    Path v = vault;
    ioThen(() -> {
      int n = 0;
      for (Path p : notes) {
        Path rel = v.relativize(p);
        Path dest = NoteFiles.uniqueSibling(target.resolve(rel.toString().replaceFirst("\\.[^.\\\\/]+$", "") + ".md"));
        AtomicFiles.writeString(dest, NoteExporter.toMarkdown(context.notes().read(p)));
        n++;
      }
      return n;
    }, n -> Dialogs.info(stage, "Export", n + " Skrib(s) exported as Markdown to " + target), "Export failed.");
  }

  public void handleRestoreBackup() {
    if (currentFile == null) {
      Dialogs.error(stage, "No Skrib open", "Open the Skrib you want to restore first.");
      return;
    }
    if (dirty) save(true);
    Path note = currentFile;
    Path v = vault;
    BackupManager bm = context.notes().backups();
    ioThen(() -> bm.list(v, note), backups -> {
      if (backups.isEmpty()) {
        Dialogs.info(stage, "Backups", "No backups exist yet for this Skrib. Backups are created automatically when you save changes.");
        return;
      }
      BackupDialog.show(stage, note, backups, bm).ifPresent(b -> ioThen(() -> {
        context.notes().restore(v, note, b);
        return null;
      }, r -> {
        currentFile = null; // force reload
        openNote(note);
        feedback("Restored backup (previous version kept as a backup)");
      }, "Restore failed."));
    }, "Could not list backups.");
  }

  // ------------------------------------------------------------------ view handlers
  public void handleToggleButtonClick() { toggleNotesList(); }

  public void handleToggleNotesList() { toggleNotesList(); }

  private void toggleNotesList() {
    if (splitPane.getItems().contains(treePane)) {
      dividerPositions = splitPane.getDividerPositions();
      splitPane.getItems().remove(treePane);
      toggleTreeViewButton.setText("Show Notes List");
      settings().showNotesList = false;
    } else {
      splitPane.getItems().add(0, treePane);
      if (dividerPositions != null) splitPane.setDividerPositions(dividerPositions);
      toggleTreeViewButton.setText("Hide Notes List");
      settings().showNotesList = true;
    }
    context.saveSettingsAsync();
  }

  public void handleFocusSearch() {
    if (!splitPane.getItems().contains(treePane)) toggleNotesList();
    searchField.requestFocus();
    searchField.selectAll();
  }

  public void handleZoomIn() { setZoom(currentZoom() * 1.1); }

  public void handleZoomOut() { setZoom(currentZoom() / 1.1); }

  public void handleZoomReset() { setZoom(1.0); }

  public void handleSort() {
    settings().sortMode = sortNameDescItem.isSelected() ? "NAME_DESC" : sortModifiedItem.isSelected() ? "MODIFIED" : "NAME";
    context.saveSettingsAsync();
    handleRefresh();
  }

  public void handleTogglePin() {
    Path p = selectedPath();
    if (p == null || Files.isDirectory(p)) {
      Dialogs.error(stage, "Pin", "Select a Skrib to pin or unpin.");
      return;
    }
    String key = norm(p).toString();
    if (!settings().pinnedNotes.remove(key)) settings().pinnedNotes.add(key);
    context.saveSettingsAsync();
    handleRefresh();
  }

  // ------------------------------------------------------------------ hands free handlers
  public void handleCalibration() {
    CalibrationDialog.show(stage, gestures, settings()).ifPresentOrElse(s -> {
      boolean restart = gestures.applySettings(s);
      context.replaceSettings(s);
      if (restart) restartGestures();
      setGestureToggle(true);
      feedback("Gesture setup saved");
    }, () -> {
      if (!settings().onboardingDone) {
        // onboarding cancelled: respect the decision and turn the camera off again
        setGestureToggle(false);
        stopGesturesAsync();
      } else {
        gestures.applySettings(settings()); // undo live sensitivity previews
      }
    });
  }

  public void handleSettings() {
    SettingsDialog.show(stage, settings(), context.paths(), 0).ifPresent(s -> {
      boolean restart = gestures.applySettings(s);
      context.replaceSettings(s);
      autosaveMenuItem.setSelected(s.autosave);
      reducedMotionItem.setSelected(s.reducedMotion);
      applyShortcuts();
      rebuildProfileMenu();
      if (restart) restartGestures();
      feedback("Settings saved");
    });
  }

  public void handleDiagnostics() { DiagnosticsWindow.show(stage, gestures); }

  public void handleShortcutsHelp() {
    StringBuilder sb = new StringBuilder();
    Shortcuts.LABELS.forEach((id, label) -> {
      String combo = settings().shortcuts.getOrDefault(id, "");
      sb.append(label).append(":  ").append(combo.isBlank() ? "(unassigned)" : combo.replace("Shortcut", "Ctrl")).append('\n');
    });
    sb.append("\nEditor: Ctrl+B bold, Ctrl+I italic, Ctrl+U underline.\nSearch box: ↓ to results, Enter to open, Esc to clear.");
    Dialogs.info(stage, "Keyboard shortcuts", sb.toString());
  }

  public void handlePrivacy() {
    Dialogs.info(stage, "Privacy", """
        Skrib is local-first.
        • Notes stay in your vault folder; backups and settings are stored in your user profile (%APPDATA%\\Skrib).
        • The camera is used only while Hands Free › Detect Hand Gestures is on (red indicator in the status bar).
        • Camera frames and hand landmarks are processed on this computer and are never stored, logged or transmitted.
        • Skrib makes no network connections and collects no telemetry.
        • Logs contain only states, timings and errors - never note content - and are deleted after the retention \
        period set in Settings › Privacy.""");
  }

  public void handleAbout() {
    Dialogs.info(stage, "About Skrib", "Skrib " + AppInfo.version() + "\nGesture-enabled note-taking.\nJava "
        + System.getProperty("java.version") + ", JavaFX " + System.getProperty("javafx.runtime.version", "?")
        + "\nSession " + Log.SESSION_ID);
  }

  // ------------------------------------------------------------------ gestures
  private void enableGestures() {
    failureShown = false;
    if (!settings().onboardingDone) {
      Platform.runLater(this::handleCalibration);
      return;
    }
    gestures.start();
  }

  private void disableGestures() {
    pauseGesturesItem.setSelected(false);
    stopGesturesAsync();
  }

  private void stopGesturesAsync() {
    Thread t = new Thread(gestures::stop, "skrib-gesture-stop");
    t.setDaemon(true);
    t.start();
  }

  private void restartGestures() {
    Thread t = new Thread(() -> {
      gestures.stop();
      gestures.start();
    }, "skrib-gesture-restart");
    t.setDaemon(true);
    t.start();
  }

  private void setGestureToggle(boolean on) {
    suppressGestureToggle = true;
    detectHandGestures.setSelected(on);
    suppressGestureToggle = false;
  }

  private void onGestureStatus(GestureService.Status st) {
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
    String text = switch (st.workerState()) {
      case STOPPED -> "";
      case STARTING -> "Gestures: starting…";
      case RESTARTING -> "Gestures: recovering…";
      case STOPPING -> "Gestures: stopping…";
      case FAILED -> "Gestures unavailable";
      case RUNNING -> st.paused() ? "Gestures paused (F8)" : (st.handPresent() ? "Gestures: hand detected" : "Gestures: ready - show your hand");
    };
    gestureStatusLabel.setText(text);
    gestureStatusLabel.setTooltip(st.detail() == null || st.detail().isEmpty() ? null : new Tooltip(st.detail()));
    if (st.workerState() == WorkerManager.State.FAILED && detectHandGestures.isSelected() && !failureShown) {
      failureShown = true;
      setGestureToggle(false);
      Platform.runLater(() -> Dialogs.error(stage, "Hand gestures unavailable",
          "The gesture engine could not run:\n" + st.detail()
              + "\n\nSkrib keeps working normally - every gesture action has a keyboard shortcut (F1)."
              + "\nSee Hands Free › Diagnostics and docs/TROUBLESHOOTING.md."));
    }
  }

  @Override
  public void perform(GestureAction action, String sourceGesture) {
    LOG.info("gesture action " + action + " (from " + sourceGesture + ")");
    switch (action) {
      case NEXT_NOTE -> navigate(+1, "Next note");
      case PREV_NOTE -> navigate(-1, "Previous note");
      case ZOOM_IN -> {
        handleZoomIn();
        feedback("Zoom in");
      }
      case ZOOM_OUT -> {
        handleZoomOut();
        feedback("Zoom out");
      }
      case SCROLL_UP_STEP -> scrollEditorBy(-120);
      case SCROLL_DOWN_STEP -> scrollEditorBy(120);
      case TOGGLE_NOTES_LIST -> toggleNotesList();
      case SAVE_NOTE -> save(true);
      default -> { }
    }
  }

  /** Never act on notes while a modal dialog (unsaved-changes prompt, settings, setup...) is open. */
  @Override
  public boolean isBlocked() {
    for (Window w : Window.getWindows()) {
      if (w != stage && w.isShowing() && w instanceof Stage s && s.getModality() != Modality.NONE) return true;
    }
    return false;
  }

  private void navigate(int direction, String label) {
    Path next = NoteIndex.neighbour(flatNotes, currentFile, direction);
    if (next == null) {
      feedback(direction > 0 ? "Last Skrib reached" : "First Skrib reached");
      return;
    }
    openNote(next);
    feedback(label + ": " + next.getFileName());
  }

  private void feedback(String text) {
    predictionLabel.setText(text);
    feedbackTimer.playFromStart();
  }

  // ------------------------------------------------------------------ keyboard shortcuts
  private void applyShortcuts() {
    shortcuts.clear();
    Map<String, Runnable> actions = new LinkedHashMap<>();
    actions.put(Shortcuts.SAVE, this::saveFileContent);
    actions.put(Shortcuts.NEW_NOTE, this::createNewFile);
    actions.put(Shortcuts.CLOSE_NOTE, this::closeCurrentFile);
    actions.put(Shortcuts.SEARCH, this::handleFocusSearch);
    actions.put(Shortcuts.NEXT_NOTE, () -> navigate(+1, "Next note"));
    actions.put(Shortcuts.PREV_NOTE, () -> navigate(-1, "Previous note"));
    actions.put(Shortcuts.ZOOM_IN, this::handleZoomIn);
    actions.put(Shortcuts.ZOOM_OUT, this::handleZoomOut);
    actions.put(Shortcuts.ZOOM_RESET, this::handleZoomReset);
    actions.put(Shortcuts.TOGGLE_NOTES_LIST, this::toggleNotesList);
    actions.put(Shortcuts.TOGGLE_GESTURES, () -> detectHandGestures.setSelected(!detectHandGestures.isSelected()));
    actions.put(Shortcuts.PAUSE_GESTURES, () -> pauseGesturesItem.setSelected(!pauseGesturesItem.isSelected()));
    actions.put(Shortcuts.SETTINGS, this::handleSettings);
    actions.put(Shortcuts.DIAGNOSTICS, this::handleDiagnostics);
    actions.put(Shortcuts.HELP, this::handleShortcutsHelp);
    Map<String, MenuItem> menuItems = Map.ofEntries(
        Map.entry(Shortcuts.SAVE, saveItem), Map.entry(Shortcuts.NEW_NOTE, newNoteItem), Map.entry(Shortcuts.CLOSE_NOTE, closeItem),
        Map.entry(Shortcuts.SEARCH, searchItem), Map.entry(Shortcuts.ZOOM_IN, zoomInItem), Map.entry(Shortcuts.ZOOM_OUT, zoomOutItem),
        Map.entry(Shortcuts.ZOOM_RESET, zoomResetItem), Map.entry(Shortcuts.TOGGLE_NOTES_LIST, toggleListItem),
        Map.entry(Shortcuts.TOGGLE_GESTURES, detectHandGestures), Map.entry(Shortcuts.PAUSE_GESTURES, pauseGesturesItem),
        Map.entry(Shortcuts.SETTINGS, settingsItem), Map.entry(Shortcuts.DIAGNOSTICS, diagnosticsItem), Map.entry(Shortcuts.HELP, helpItem));
    actions.forEach((id, run) -> {
      String combo = settings().shortcuts.get(id);
      MenuItem mi = menuItems.get(id);
      if (mi != null) mi.setAccelerator(null);
      if (combo == null || combo.isBlank()) return;
      try {
        KeyCombination kc = KeyCombination.valueOf(combo);
        shortcuts.put(kc, run);
        // shown in menus for discoverability; the scene filter below actually handles the key
        if (mi != null) mi.setAccelerator(kc);
      } catch (RuntimeException e) {
        LOG.warning("invalid shortcut ignored for " + id);
      }
    });
  }

  /** Scene-level filter: runs before the WebView, so shortcuts work while typing in a note. */
  private void onShortcut(KeyEvent e) {
    for (Map.Entry<KeyCombination, Runnable> s : shortcuts.entrySet()) {
      if (s.getKey().match(e)) {
        e.consume();
        s.getValue().run();
        return;
      }
    }
  }

  // ------------------------------------------------------------------ menus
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
        gestures.applySettings(settings());
        context.saveSettingsAsync();
        feedback("Gesture profile: " + p.name);
      });
      profileMenu.getItems().add(item);
    }
  }

  private void rebuildRecentMenu() {
    recentMenu.getItems().clear();
    for (String s : settings().recentNotes) {
      Path p = Paths.get(s);
      if (vault == null || !NoteFiles.isInside(vault, p)) continue;
      MenuItem mi = new MenuItem(vault.relativize(p).toString());
      mi.setMnemonicParsing(false);
      mi.setOnAction(e -> {
        if (Files.isRegularFile(p)) openNote(p);
      });
      recentMenu.getItems().add(mi);
    }
    recentMenu.setDisable(recentMenu.getItems().isEmpty());
  }

  private void rememberRecent(Path p) {
    List<String> r = settings().recentNotes;
    String key = norm(p).toString();
    r.remove(key);
    r.add(0, key);
    while (r.size() > 10) r.remove(r.size() - 1);
    context.saveSettingsAsync();
    rebuildRecentMenu();
  }

  // ------------------------------------------------------------------ vault tree
  private void loadVault(Path dir, Path select) {
    NoteIndex.Sort sort = NoteIndex.Sort.valueOf(settings().sortMode);
    Set<Path> pinned = new HashSet<>();
    settings().pinnedNotes.forEach(s -> pinned.add(Paths.get(s)));
    Set<Path> expanded = new HashSet<>();
    itemsByPath.forEach((p, item) -> {
      if (item.isExpanded()) expanded.add(p);
    });
    ioThen(() -> NoteIndex.scan(dir, sort, pinned), root -> {
      vault = dir;
      itemsByPath.clear();
      TreeItem<Path> rootItem = build(root, expanded);
      rootItem.setExpanded(true);
      suppressSelection = true;
      treeView.setRoot(rootItem);
      suppressSelection = false;
      flatNotes = NoteIndex.flattenNotes(root);
      showEmptyVault(false);
      rebuildRecentMenu();
      if (select != null && Files.isRegularFile(select)) {
        if (select.equals(currentFile)) selectInTree(select);
        else openNote(select);
      }
      updateTitle();
    }, "Could not read the vault folder.");
  }

  private TreeItem<Path> build(NoteIndex.Node node, Set<Path> expanded) {
    TreeItem<Path> item = new TreeItem<>(node.path());
    itemsByPath.put(node.path(), item);
    if (expanded.contains(node.path())) item.setExpanded(true);
    for (NoteIndex.Node c : node.children()) item.getChildren().add(build(c, expanded));
    return item;
  }

  private void selectInTree(Path p) {
    TreeItem<Path> item = itemsByPath.get(p);
    if (item == null) return;
    for (TreeItem<Path> parent = item.getParent(); parent != null; parent = parent.getParent()) parent.setExpanded(true);
    suppressSelection = true;
    treeView.getSelectionModel().select(item);
    int row = treeView.getRow(item);
    if (row >= 0) treeView.scrollTo(Math.max(0, row - 3));
    suppressSelection = false;
  }

  private void showEmptyVault(boolean empty) {
    emptyVaultLabel.setVisible(empty);
    treeView.setVisible(!empty && !searchResults.isVisible());
  }

  private Path selectedPath() {
    TreeItem<Path> item = treeView.getSelectionModel().getSelectedItem();
    return item == null ? null : item.getValue();
  }

  /** Folder of the current selection (or the vault root). */
  private Path selectedFolder() {
    Path p = selectedPath();
    if (p == null) return vault;
    return Files.isDirectory(p) ? p : p.getParent();
  }

  // ------------------------------------------------------------------ open / clear notes
  private void openNote(Path p) {
    if (!NoteFiles.isNote(p)) {
      Dialogs.error(stage, "Unsupported File Type", "The selected file type is unsupported: " + p.getFileName()
          + "\nSkrib opens .html, .htm and .txt files.");
      reselectCurrent();
      return;
    }
    if (!resolveUnsaved()) {
      reselectCurrent();
      return;
    }
    ioThen(() -> context.notes().read(p), content -> {
      htmlEditor.setHtmlText(content);
      currentFile = p;
      dirty = false;
      editVersion++;
      htmlEditor.setVisible(true);
      noNoteLabel.setVisible(false);
      selectInTree(p);
      rememberRecent(p);
      setSaveStatus("Opened", "save-ok");
      updateTitle();
      Platform.runLater(() -> {
        updateWordCount();
        setZoom(settings().zoom);
      });
    }, "Could not open the Skrib.");
  }

  private void reselectCurrent() {
    suppressSelection = true;
    if (currentFile != null && itemsByPath.containsKey(currentFile)) treeView.getSelectionModel().select(itemsByPath.get(currentFile));
    else treeView.getSelectionModel().clearSelection();
    suppressSelection = false;
  }

  private void clearEditor() {
    autosaveTimer.stop();
    htmlEditor.setHtmlText("");
    htmlEditor.setVisible(false);
    noNoteLabel.setVisible(true);
    currentFile = null;
    dirty = false;
    wordCountLabel.setText("0 Words");
    setSaveStatus("", "save-ok");
    updateTitle();
  }

  private void updateTitle() {
    if (stage == null) return;
    String t = "Skrib";
    if (currentFile != null) t = (dirty ? "• " : "") + currentFile.getFileName() + " - Skrib";
    stage.setTitle(t);
  }

  private void updateWordCount() {
    int n = HtmlText.wordCount(htmlEditor.getHtmlText());
    wordCountLabel.setText(n == 1 ? "1 Word" : n + " Words");
  }

  // ------------------------------------------------------------------ search
  private void runSearch() {
    String q = searchField.getText() == null ? "" : searchField.getText().strip();
    int gen = searchGeneration.incrementAndGet();
    if (q.isEmpty() || vault == null) {
      searchResults.setVisible(false);
      treeView.setVisible(vault != null);
      return;
    }
    List<Path> notes = flatNotes;
    ioThen(() -> NoteIndex.search(notes, q, context.notes(), () -> searchGeneration.get() != gen, 200), hits -> {
      if (gen != searchGeneration.get()) return; // a newer query superseded this one
      searchResults.getItems().setAll(hits);
      searchResults.setPlaceholder(new Label("No Skribs match \"" + q + "\""));
      searchResults.setVisible(true);
      treeView.setVisible(false);
    }, "Search failed.");
  }

  private void openSelectedSearchHit() {
    NoteIndex.SearchHit h = searchResults.getSelectionModel().getSelectedItem();
    if (h != null) openNote(h.path());
  }

  private void clearSearch() {
    searchField.clear();
    searchResults.setVisible(false);
    treeView.setVisible(vault != null);
  }

  // ------------------------------------------------------------------ editor helpers
  /**
   * Root cause of the "editor uses ~60% of the height" bug: HTMLEditorSkin places its WebView in a
   * GridPane row without vertical grow, so the WebView keeps its 600 px default preferred height and
   * the rest of the pane stays blank. Let the WebView grow instead of fixing any pixel height.
   */
  private void makeEditorFillPane() {
    Runnable apply = () -> {
      WebView w = webView();
      if (w == null) return;
      javafx.scene.layout.GridPane.setVgrow(w, javafx.scene.layout.Priority.ALWAYS);
      javafx.scene.layout.GridPane.setHgrow(w, javafx.scene.layout.Priority.ALWAYS);
      w.setMinHeight(0);
      w.setPrefHeight(100); // small preference; vgrow hands it all remaining space
      w.setMaxHeight(Double.MAX_VALUE);
      htmlEditor.requestLayout();
    };
    htmlEditor.skinProperty().addListener((o, a, b) -> Platform.runLater(apply));
    Platform.runLater(apply);
  }

  private WebView webView() {
    return (WebView) htmlEditor.lookup("WebView");
  }

  private double currentZoom() {
    WebView w = webView();
    return w != null ? w.getZoom() : settings().zoom;
  }

  private void setZoom(double z) {
    double clamped = Math.max(0.25, Math.min(5.0, z));
    WebView w = webView();
    if (w != null) w.setZoom(clamped);
    if (Math.abs(settings().zoom - clamped) > 1e-6) {
      settings().zoom = clamped;
      context.saveSettingsAsync();
    }
  }

  private void scrollEditorBy(double px) {
    WebView w = webView();
    if (w != null && htmlEditor.isVisible()) {
      w.getEngine().executeScript("window.scrollBy(0," + Math.round(px) + ")");
    }
  }

  // ------------------------------------------------------------------ async + file helpers
  @FunctionalInterface
  private interface IoTask<T> {
    T call() throws Exception;
  }

  /** Run {@code task} on the I/O thread, then {@code onSuccess} on the FX thread. */
  private <T> void ioThen(IoTask<T> task, java.util.function.Consumer<T> onSuccess, String errorMessage) {
    CompletableFuture.supplyAsync(() -> {
      try {
        return task.call();
      } catch (Exception e) {
        throw new java.util.concurrent.CompletionException(e);
      }
    }, context.io()).whenComplete((r, err) -> Platform.runLater(() -> {
      if (err == null) {
        onSuccess.accept(r);
      } else {
        Throwable c = err.getCause() != null ? err.getCause() : err;
        LOG.log(Level.WARNING, errorMessage + " (" + c.getClass().getSimpleName() + ")");
        Dialogs.error(stage, "Error", errorMessage + "\n" + c.getMessage());
      }
    }));
  }

  private static boolean trashSupported() {
    try {
      return java.awt.Desktop.isDesktopSupported() && java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.MOVE_TO_TRASH);
    } catch (Throwable t) {
      return false;
    }
  }

  /** Prefer the Recycle Bin (recoverable); otherwise delete permanently. */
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

  // ------------------------------------------------------------------ lifecycle
  /** Window close: resolve unsaved changes. Returns false if the user cancelled. */
  public boolean confirmExit() {
    if (dirty && currentFile != null) {
      if (settings().autosave) {
        save(false);
      } else {
        Optional<ButtonType> c = Dialogs.unsavedChanges(stage, currentFile.getFileName().toString());
        if (c.isEmpty()) return false;
        if (c.get() == Dialogs.SAVE) save(true);
      }
    }
    return true;
  }

  /** Application stop: stop the gesture worker (no orphan processes); pending saves are flushed by AppContext. */
  public void shutdown() {
    if (scrollTimer != null) scrollTimer.stop();
    if (gestures != null) {
      try {
        CompletableFuture.runAsync(gestures::close).get(8, TimeUnit.SECONDS);
      } catch (Exception e) {
        LOG.warning("gesture worker did not stop cleanly: " + e.getClass().getSimpleName());
      }
    }
    if (context != null) context.saveSettingsAsync();
  }
}
