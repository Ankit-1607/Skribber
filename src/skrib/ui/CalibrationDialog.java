package skrib.ui;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import javafx.geometry.Insets;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.RadioButton;
import javafx.scene.control.Slider;
import javafx.scene.control.ToggleGroup;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Window;
import skrib.gesture.GestureService;
import skrib.ipc.Protocol;
import skrib.settings.Settings;
import skrib.settings.SettingsStore;

/**
 * Guided gesture onboarding & calibration:
 * privacy notice + camera check, controlling hand, live tracking/confidence with a sensitivity
 * slider, and practice tasks. The dialog is modal, so practice gestures never act on notes.
 * Returns the adjusted settings when the user finishes.
 */
public final class CalibrationDialog {
  private final GestureService service;
  private final Settings s;
  private final Label camera = new Label("Camera: starting…");
  private final Label hand = new Label("Hand: -");
  private final Label pose = new Label("Pose: -");
  private final ProgressBar swipeConf = new ProgressBar(0);
  private final ProgressBar scrollValue = new ProgressBar(0);
  private final Map<String, Label> tasks = new LinkedHashMap<>();
  private Consumer<Protocol.Message> listener;
  private Consumer<GestureService.Status> statusListener;

  private CalibrationDialog(GestureService service, Settings current) {
    this.service = service;
    this.s = SettingsStore.deepCopy(current);
  }

  public static java.util.Optional<Settings> show(Window owner, GestureService service, Settings current) {
    return new CalibrationDialog(service, current).run(owner);
  }

  private java.util.Optional<Settings> run(Window owner) {
    Dialog<ButtonType> d = new Dialog<>();
    d.initOwner(owner);
    d.setTitle("Hand gesture setup");
    ButtonType finish = new ButtonType("Finish", ButtonBar.ButtonData.OK_DONE);
    d.getDialogPane().getButtonTypes().addAll(finish, ButtonType.CANCEL);

    Label privacy = new Label("""
        Skrib uses your webcam only while hand gestures are on. Frames are analysed on this computer by the \
        local gesture engine; nothing is recorded, stored or sent anywhere. A red camera indicator in the status \
        bar shows when the camera is on. You can pause gestures any time with F8, and every gesture has a \
        keyboard shortcut.""");
    privacy.setWrapText(true);

    ToggleGroup handGroup = new ToggleGroup();
    HBox hands = new HBox(12);
    for (String h : List.of("any", "right", "left")) {
      RadioButton rb = new RadioButton(h.equals("any") ? "Either hand" : (h.equals("right") ? "Right hand" : "Left hand"));
      rb.setToggleGroup(handGroup);
      rb.setSelected(h.equals(s.preferredHand));
      rb.setOnAction(e -> s.preferredHand = h);
      hands.getChildren().add(rb);
    }

    Slider sens = new Slider(0.5, 2.0, s.activeProfile().sensitivity);
    sens.setShowTickLabels(true);
    sens.setMajorTickUnit(0.5);
    sens.valueProperty().addListener((o, a, b) -> {
      s.activeProfile().sensitivity = Math.round(b.doubleValue() * 20) / 20.0;
      service.applySettings(s); // live: policy thresholds update without restart
    });

    swipeConf.setPrefWidth(220);
    scrollValue.setPrefWidth(220);
    GridPane live = new GridPane();
    live.setHgap(10);
    live.setVgap(6);
    live.addRow(0, camera);
    live.addRow(1, hand, pose);
    live.addRow(2, new Label("Swipe confidence"), swipeConf);
    live.addRow(3, new Label("Scroll strength"), scrollValue);

    VBox practice = new VBox(4);
    for (String[] t : new String[][] {
        {"swipe_left", "Swipe left: open palm, quick stroke to the left, then pause"},
        {"swipe_right", "Swipe right: open palm, quick stroke to the right, then pause"},
        {"scroll_up", "Scroll up: hold index + middle finger up, raise your hand a little"},
        {"scroll_down", "Scroll down: same pose, lower your hand a little"}}) {
      Label l = new Label("○  " + t[1]);
      tasks.put(t[0], l);
      practice.getChildren().add(l);
    }

    Button retry = new Button("Restart camera");
    retry.setOnAction(e -> new Thread(() -> { service.stop(); service.start(); }, "skrib-restart").start());

    VBox root = new VBox(12,
        section("1. Privacy"), privacy,
        section("2. Camera check"), new HBox(10, live, retry),
        section("3. Which hand controls Skrib?"), hands, hint("Takes effect when you click Finish (engine restarts)."),
        section("4. Sensitivity"), sens, hint("Lower = fewer accidental triggers; higher = more responsive."),
        section("5. Practice"), practice,
        hint("Tip: keep your whole hand in view, about an arm's length from the camera, in even light."));
    root.setPadding(new Insets(12));
    root.setPrefWidth(560);
    d.getDialogPane().setContent(root);

    listener = this::onMessage;
    statusListener = st -> camera.setText("Camera: " + st.cameraState() + "  (" + st.workerState() + ")");
    service.addMessageListener(listener);
    service.addStatusListener(statusListener);
    if (!service.isOn()) service.start();
    service.setPreview(true);
    var result = d.showAndWait();
    service.setPreview(false);
    service.removeMessageListener(listener);
    if (result.filter(b -> b == finish).isPresent()) {
      s.onboardingDone = true;
      return java.util.Optional.of(s);
    }
    return java.util.Optional.empty();
  }

  /** Physical-hand wording; explains why a visible hand may not be the controlling one. */
  static String handText(Protocol.Message m, boolean controllingPresent) {
    if (controllingPresent) {
      return "Tracking your " + m.str("handedness", "?") + " hand (" + Math.round(m.num("score", 0) * 100) + "%)";
    }
    var det = m.body().getAsJsonArray("detected");
    if (det != null && det.size() > 0) {
      String seen = det.get(0).getAsJsonObject().get("handedness").getAsString();
      return "Your " + seen + " hand is visible but ignored: controlling hand is set to " + m.str("controlling_hand", "?");
    }
    return "No hand visible";
  }

  private void onMessage(Protocol.Message m) {
    switch (m.type()) {
      case "preview" -> {
        boolean present = m.bool("hand", false);
        hand.setText(handText(m, present));
        pose.setText("Pose: " + (present ? m.str("pose", "-").replace('_', ' ') : "-"));
        double swipe = 0;
        double scroll = 0;
        var c = m.body().getAsJsonArray("candidates");
        if (c != null) {
          for (var e : c) {
            var o = e.getAsJsonObject();
            String n = o.get("name").getAsString();
            if (n.startsWith("swipe")) swipe = Math.max(swipe, o.get("confidence").getAsDouble());
            if (n.equals("scroll")) scroll = Math.abs(o.get("value").getAsDouble());
          }
        }
        swipeConf.setProgress(swipe);
        scrollValue.setProgress(scroll);
      }
      case "status" -> camera.setText("Camera: " + m.str("state", "?").replace('_', ' '));
      case "gesture" -> {
        String g = m.str("gesture", "");
        String phase = m.str("phase", "");
        if (phase.equals("trigger")) done(g);
        if (g.equals("scroll") && (phase.equals("update") || phase.equals("start"))) {
          double v = m.num("value", 0);
          if (v > 0.3) done("scroll_up");
          if (v < -0.3) done("scroll_down");
        }
      }
      default -> { }
    }
  }

  private void done(String task) {
    Label l = tasks.get(task);
    if (l != null && l.getText().startsWith("○")) {
      l.setText("✔" + l.getText().substring(1));
      l.getStyleClass().add("task-done");
    }
  }

  private static Label section(String t) {
    Label l = new Label(t);
    l.getStyleClass().add("section-title");
    return l;
  }

  private static Label hint(String t) {
    Label l = new Label(t);
    l.setWrapText(true);
    l.getStyleClass().add("hint");
    return l;
  }
}
