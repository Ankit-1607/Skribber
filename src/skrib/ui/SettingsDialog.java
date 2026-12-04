package skrib.ui;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Slider;
import javafx.scene.control.Spinner;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Window;
import skrib.app.AppPaths;
import skrib.app.Log;
import skrib.gesture.GestureAction;
import skrib.gesture.Gestures;
import skrib.settings.GestureProfile;
import skrib.settings.Settings;
import skrib.settings.SettingsStore;
import skrib.settings.SettingsValidator;
import skrib.settings.Shortcuts;

/**
 * Settings editor. Works on a deep copy; OK is disabled while the settings are invalid, and the
 * reason is shown, so a broken configuration can never be saved.
 */
public final class SettingsDialog {
  private final Settings s;
  private final AppPaths paths;
  private final Label errors = new Label();
  private final ComboBox<String> profileBox = new ComboBox<>();
  private final VBox gestureRows = new VBox(6);
  private final Slider sensitivity = new Slider(0.5, 2.0, 1.0);
  private Button okButton;

  private SettingsDialog(Settings original, AppPaths paths) {
    this.s = SettingsStore.deepCopy(original);
    this.paths = paths;
  }

  public static Optional<Settings> show(Window owner, Settings current, AppPaths paths, int initialTab) {
    return new SettingsDialog(current, paths).run(owner, initialTab);
  }

  private Optional<Settings> run(Window owner, int initialTab) {
    Dialog<ButtonType> d = new Dialog<>();
    d.initOwner(owner);
    d.setTitle("Skrib settings");
    d.setResizable(true);
    TabPane tabs = new TabPane(
        tab("Gestures", gesturesTab()),
        tab("Camera & engine", cameraTab()),
        tab("Notes & editor", editorTab()),
        tab("Keyboard", shortcutsTab()),
        tab("Privacy", privacyTab()));
    tabs.getSelectionModel().select(Math.max(0, Math.min(initialTab, tabs.getTabs().size() - 1)));
    errors.getStyleClass().add("validation-error");
    errors.setWrapText(true);
    VBox root = new VBox(8, tabs, errors);
    root.setPrefSize(720, 560);
    d.getDialogPane().setContent(root);
    d.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
    okButton = (Button) d.getDialogPane().lookupButton(ButtonType.OK);
    revalidate();
    return d.showAndWait().filter(b -> b == ButtonType.OK).map(b -> s);
  }

  private static Tab tab(String name, Node content) {
    ScrollPane sp = new ScrollPane(content);
    sp.setFitToWidth(true);
    Tab t = new Tab(name, sp);
    t.setClosable(false);
    return t;
  }

  private void revalidate() {
    List<String> problems = SettingsValidator.validate(s);
    errors.setText(problems.isEmpty() ? "" : "Please fix: " + String.join("; ", problems));
    if (okButton != null) okButton.setDisable(!problems.isEmpty());
  }

  // ------------------------------------------------------------------ gestures
  private Node gesturesTab() {
    profileBox.setItems(FXCollections.observableArrayList(s.profiles.stream().map(p -> p.name).toList()));
    profileBox.setValue(s.activeProfile().name);
    profileBox.setOnAction(e -> {
      if (profileBox.getValue() != null) {
        s.activeProfile = profileBox.getValue();
        rebuildGestureRows();
      }
    });
    Button dup = new Button("Duplicate…");
    dup.setOnAction(e -> Dialogs.text(dup.getScene().getWindow(), "New profile", "Name for the new profile:", s.activeProfile + " copy")
        .filter(n -> !n.isBlank() && s.profile(n) == null).ifPresent(n -> {
          s.profiles.add(s.activeProfile().copy(n));
          s.activeProfile = n;
          profileBox.getItems().add(n);
          profileBox.setValue(n);
        }));
    Button rename = new Button("Rename…");
    rename.setOnAction(e -> Dialogs.text(rename.getScene().getWindow(), "Rename profile", "New name:", s.activeProfile)
        .filter(n -> !n.isBlank() && s.profile(n) == null).ifPresent(n -> {
          s.activeProfile().name = n;
          s.activeProfile = n;
          profileBox.setItems(FXCollections.observableArrayList(s.profiles.stream().map(p -> p.name).toList()));
          profileBox.setValue(n);
        }));
    Button delete = new Button("Delete");
    delete.setOnAction(e -> {
      if (s.profiles.size() <= 1) return;
      s.profiles.remove(s.activeProfile());
      s.activeProfile = s.profiles.get(0).name;
      profileBox.setItems(FXCollections.observableArrayList(s.profiles.stream().map(p -> p.name).toList()));
      profileBox.setValue(s.activeProfile);
    });
    Button reset = new Button("Restore built-in profiles");
    reset.setOnAction(e -> {
      for (GestureProfile def : GestureProfile.defaults()) {
        s.profiles.removeIf(p -> p.name.equals(def.name));
        s.profiles.add(def);
      }
      profileBox.setItems(FXCollections.observableArrayList(s.profiles.stream().map(p -> p.name).toList()));
      profileBox.setValue(s.activeProfile().name);
      rebuildGestureRows();
    });
    sensitivity.setShowTickLabels(true);
    sensitivity.setMajorTickUnit(0.5);
    sensitivity.setBlockIncrement(0.1);
    sensitivity.valueProperty().addListener((o, a, b) -> {
      s.activeProfile().sensitivity = Math.round(b.doubleValue() * 20) / 20.0;
      revalidate();
    });
    sensitivity.setTooltip(new Tooltip("Lower = stricter (fewer accidental triggers), higher = more lenient"));
    Button resetOne = new Button("Reset this profile");
    resetOne.setTooltip(new Tooltip("Restore the built-in settings of Work, Study or Presentation"));
    resetOne.setOnAction(e -> GestureProfile.defaults().stream().filter(d -> d.name.equals(s.activeProfile)).findFirst().ifPresent(d -> {
      int i = s.profiles.indexOf(s.activeProfile());
      s.profiles.set(i, d);
      rebuildGestureRows();
    }));
    profileDescription.setWrapText(true);
    profileDescription.getStyleClass().add("muted");
    profileBox.valueProperty().addListener((o, a, n) -> resetOne.setDisable(GestureProfile.defaults().stream().noneMatch(d -> d.name.equals(n))));
    resetOne.setDisable(GestureProfile.defaults().stream().noneMatch(d -> d.name.equals(s.activeProfile)));
    VBox box = new VBox(10,
        new HBox(8, new Label("Profile:"), profileBox, dup, rename, delete, resetOne),
        profileDescription,
        new HBox(8, new Label("Sensitivity:"), sensitivity, new Label("(strict ← → lenient)")),
        new Label("Gesture → action (every action also has a keyboard shortcut):"),
        gestureRows, reset);
    box.setPadding(new Insets(10));
    rebuildGestureRows();
    return box;
  }

  private final Label profileDescription = new Label();

  /** Built-in profile descriptions; copies and renamed profiles are "custom". */
  static String describe(String name) {
    return switch (name) {
      case "Work" -> "Work: swipes move between notes or list items, finger flicks scroll, pinch tap opens, pinch and drag moves the graph.";
      case "Study" -> "Study: for reading. Swipes are off so notes never switch by accident; scrolling and pinch stay on. Slightly stricter detection.";
      case "Presentation" -> "Presentation: scrolling is off, and swipes wait longer (1.2 s) between moves so a note never skips twice.";
      default -> "Custom profile. Choose which gestures are on and what they do; every action also has a keyboard shortcut.";
    };
  }

  private static final java.util.Set<String> LEGACY = java.util.Set.of(Gestures.NEXT_NOTE, Gestures.PREV_NOTE, Gestures.ZOOM_IN, Gestures.ZOOM_OUT);
  private static final java.util.Set<String> KINEMATIC_ONLY = java.util.Set.of(Gestures.PINCH_PAN, Gestures.SELECT, Gestures.PAUSE_TOGGLE);

  private void rebuildGestureRows() {
    GestureProfile p = s.activeProfile();
    boolean poseControls = "pose_controls".equals(s.recognizer);
    sensitivity.setValue(p.sensitivity);
    profileDescription.setText(poseControls ? "Pose controls use the same profile actions: a pointing slide "
        + "replaces the corresponding swipe, and moving two raised fingers replaces the scroll flick." : describe(p.name));
    gestureRows.getChildren().clear();
    GridPane g = new GridPane();
    g.setHgap(10);
    g.setVgap(6);
    Label[] head = {new Label("On"), new Label("Gesture"), new Label("Action"), new Label("Cooldown (ms)")};
    for (Label l : head) l.setMinWidth(Region.USE_PREF_SIZE);
    g.addRow(0, head);
    int row = 1;
    for (Map.Entry<String, Gestures.Info> e : Gestures.all().entrySet()) {
      Gestures.Info info = e.getValue();
      GestureProfile.Binding b = p.bindings.computeIfAbsent(e.getKey(), k -> new GestureProfile.Binding());
      CheckBox en = new CheckBox();
      en.setSelected(b.enabled);
      en.selectedProperty().addListener((o, x, y) -> { b.enabled = y; revalidate(); });
      Label title = new Label(info.label());
      Label how = new Label(poseControls ? switch (e.getKey()) {
        case Gestures.SWIPE_LEFT -> "Hold up just your index finger, pause, then slide your hand right.";
        case Gestures.SWIPE_RIGHT -> "Hold up just your index finger, pause, then slide your hand left.";
        case Gestures.SCROLL -> "Hold up two fingers, pause, then move your hand up or down. Return to center to stop.";
        default -> info.howTo();
      } : info.howTo());
      how.getStyleClass().add("muted");
      how.setWrapText(true);
      how.setMaxWidth(330);
      how.setMinHeight(Region.USE_PREF_SIZE);
      VBox name = new VBox(1, title, how);
      // gestures the selected recognizer never produces: shown (settings kept) but disabled, with the reason
      String unavailable = LEGACY.contains(e.getKey()) && !"legacy_static".equals(s.recognizer)
          ? "Only with Camera & engine › Recognizer: legacy_static"
          : KINEMATIC_ONLY.contains(e.getKey()) && SettingsValidator.requiresRecognizerModel(s.recognizer)
              ? "Only with Camera & engine › Recognizer: kinematic or pose_controls" : null;
      if (unavailable != null) how.setText(unavailable);
      if (Gestures.PAUSE_TOGGLE.equals(e.getKey())) how.setText(how.getText() + " — off by default; easy to do by accident while talking");
      ComboBox<GestureAction> action = new ComboBox<>(FXCollections.observableArrayList(
          java.util.Arrays.stream(GestureAction.values()).filter(a -> a == GestureAction.NONE || a.kind() == info.kind()).toList()));
      action.setValue(b.action);
      action.setOnAction(x -> { b.action = action.getValue(); revalidate(); });
      Spinner<Integer> cooldown = new Spinner<>(0, 10_000, b.cooldownMs == null ? 0 : b.cooldownMs, 50);
      cooldown.setEditable(true);
      cooldown.setPrefWidth(100);
      cooldown.setTooltip(new Tooltip("0 = engine default"));
      cooldown.valueProperty().addListener((o, x, y) -> { b.cooldownMs = (y == null || y == 0) ? null : y; revalidate(); });
      if (unavailable != null) {
        en.setDisable(true);
        action.setDisable(true);
        cooldown.setDisable(true);
        title.setDisable(true);
      }
      g.addRow(row++, en, name, action, cooldown);
    }
    gestureRows.getChildren().add(g);
    revalidate();
  }

  // ------------------------------------------------------------------ camera
  private Node cameraTab() {
    GridPane g = grid();
    Spinner<Integer> cam = intSpinner(0, 16, s.cameraIndex, v -> s.cameraIndex = v);
    CheckBox mirror = check(s.mirrorCamera, v -> s.mirrorCamera = v);
    CheckBox sourceMirrored = check(s.cameraSourceMirrored, v -> s.cameraSourceMirrored = v);
    ComboBox<String> hand = new ComboBox<>(FXCollections.observableArrayList("any", "right", "left"));
    hand.setValue(s.preferredHand);
    hand.setOnAction(e -> { s.preferredHand = hand.getValue(); revalidate(); });
    ComboBox<String> rec = new ComboBox<>(FXCollections.observableArrayList(SettingsValidator.RECOGNIZERS));
    rec.setValue(s.recognizer);
    TextField model = new TextField(s.recognizerModel);
    model.textProperty().addListener((o, a, b) -> { s.recognizerModel = b.trim(); revalidate(); });
    rec.setOnAction(e -> { s.recognizer = rec.getValue(); rebuildGestureRows(); });
    Button browse = new Button("Browse…");
    browse.setOnAction(e -> {
      FileChooser fc = new FileChooser();
      fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("Skrib model bundle", "*.npz"));
      var f = fc.showOpenDialog(browse.getScene().getWindow());
      if (f != null) model.setText(f.getAbsolutePath());
    });
    CheckBox overlay = check(s.debugOverlay, v -> s.debugOverlay = v);
    TextField python = new TextField(s.pythonPath);
    python.setPromptText("auto (packaged worker, gesture-worker/.venv, or PATH)");
    python.textProperty().addListener((o, a, b) -> { s.pythonPath = b.trim(); revalidate(); });
    Spinner<Integer> restarts = intSpinner(0, 20, s.workerMaxRestarts, v -> s.workerMaxRestarts = v);
    int r = 0;
    g.addRow(r++, new Label("Camera index"), cam);
    g.addRow(r++, new Label("Mirror the preview (selfie view)"), mirror);
    g.addRow(r++, new Label("Camera already mirrors its image"), sourceMirrored);
    g.addRow(r++, new Label("Controlling hand (only this hand controls)"), hand);
    g.addRow(r++, new Label("Recognizer"), rec);
    g.addRow(r++, new Label("Model bundle"), new HBox(6, model, browse));
    g.addRow(r++, new Label("Debug camera overlay"), overlay);
    g.addRow(r++, new Label("Python (development only)"), python);
    g.addRow(r++, new Label("Automatic restarts after a crash"), restarts);
    g.add(note("Changes on this tab restart the gesture engine. 'pose_controls' uses two fingers for scroll and "
        + "point-and-slide for navigation. It needs no model, like 'kinematic'. 'legacy_static' uses "
        + "gesture-worker/models/legacy_static.npz (original pose model). 'temporal' needs a model trained on real recordings "
        + "(see docs/MODEL.md)."), 0, r, 2, 1);
    return g;
  }

  // ------------------------------------------------------------------ editor
  private Node editorTab() {
    GridPane g = grid();
    int r = 0;
    g.addRow(r++, new Label("Autosave"), check(s.autosave, v -> s.autosave = v));
    g.addRow(r++, new Label("Autosave delay after typing (ms)"), intSpinner(250, 60_000, s.autosaveDelayMs, v -> s.autosaveDelayMs = v));
    g.addRow(r++, new Label("Backups kept per note"), intSpinner(0, 500, s.backupsPerNote, v -> s.backupsPerNote = v));
    g.addRow(r++, new Label("Minimum time between backups (s)"), intSpinner(0, 86_400, s.backupMinIntervalSec, v -> s.backupMinIntervalSec = v));
    g.addRow(r++, new Label("Gesture scroll max speed (px/s)"), intSpinner(50, 5000, s.scrollMaxSpeedPx, v -> s.scrollMaxSpeedPx = v));
    g.addRow(r++, new Label("Reduced motion"), check(s.reducedMotion, v -> s.reducedMotion = v));
    g.add(note("Backups are stored in " + paths.backupsDir() + " (outside your vault). Reduced motion removes scroll "
        + "acceleration easing and animated feedback."), 0, r, 2, 1);
    return g;
  }

  // ------------------------------------------------------------------ shortcuts
  private Node shortcutsTab() {
    GridPane g = grid();
    int r = 0;
    for (Map.Entry<String, String> e : Shortcuts.LABELS.entrySet()) {
      TextField f = new TextField(s.shortcuts.getOrDefault(e.getKey(), ""));
      f.setPromptText("unassigned");
      f.textProperty().addListener((o, a, b) -> { s.shortcuts.put(e.getKey(), b.trim()); revalidate(); });
      Button def = new Button("Default");
      def.setOnAction(x -> f.setText(Shortcuts.DEFAULTS.get(e.getKey())));
      g.addRow(r++, new Label(e.getValue()), new HBox(6, f, def));
    }
    g.add(note("Syntax: Shortcut+Shift+G, F8, Alt+Right … ('Shortcut' = Ctrl). Leave empty to unassign. "
        + "Avoid Ctrl+B/I/U: the editor uses them for bold/italic/underline."), 0, r, 2, 1);
    return g;
  }

  // ------------------------------------------------------------------ privacy
  private Node privacyTab() {
    GridPane g = grid();
    g.addRow(0, new Label("Delete logs older than (days, 0 = keep)"), intSpinner(0, 3650, s.logRetentionDays, v -> s.logRetentionDays = v));
    Button open = new Button("Open logs folder");
    open.setOnAction(e -> openFolder(paths.logsDir()));
    Button purge = new Button("Delete old logs now");
    purge.setOnAction(e -> {
      int n = Log.purgeOldLogs(paths.logsDir(), 1);
      Dialogs.info(purge.getScene().getWindow(), "Logs", n + " log file(s) older than one day deleted.");
    });
    g.add(new HBox(8, open, purge), 0, 1, 2, 1);
    g.add(note("""
        • Camera frames and hand landmarks are processed locally by the gesture engine and are never saved, \
        logged or sent anywhere. Skrib makes no network connections.
        • The camera is only on while 'Detect hand gestures' is enabled; the status bar shows a red camera indicator.
        • Logs contain states, timings and error messages only - never note contents, note titles or camera data."""), 0, 2, 2, 1);
    return g;
  }

  // ------------------------------------------------------------------ helpers
  private static GridPane grid() {
    GridPane g = new GridPane();
    g.setHgap(12);
    g.setVgap(8);
    g.setPadding(new Insets(10));
    return g;
  }

  private static Label note(String text) {
    Label l = new Label(text);
    l.setWrapText(true);
    l.setMaxWidth(580);
    l.getStyleClass().add("hint");
    return l;
  }

  private Spinner<Integer> intSpinner(int min, int max, int value, java.util.function.IntConsumer set) {
    Spinner<Integer> sp = new Spinner<>(min, max, Math.max(min, Math.min(max, value)));
    sp.setEditable(true);
    sp.valueProperty().addListener((o, a, b) -> { if (b != null) { set.accept(b); revalidate(); } });
    return sp;
  }

  private CheckBox check(boolean value, java.util.function.Consumer<Boolean> set) {
    CheckBox c = new CheckBox();
    c.setSelected(value);
    c.selectedProperty().addListener((o, a, b) -> { set.accept(b); revalidate(); });
    return c;
  }

  static void openFolder(Path p) {
    try {
      if (java.awt.Desktop.isDesktopSupported()) java.awt.Desktop.getDesktop().open(p.toFile());
    } catch (Exception ignored) {
      // best effort
    }
  }
}
