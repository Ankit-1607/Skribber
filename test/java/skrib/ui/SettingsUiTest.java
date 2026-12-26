package skrib.ui;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static skrib.ui.SkribHarness.onFx;
import static skrib.ui.SkribHarness.runFx;
import static skrib.ui.SkribHarness.waitFor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import javafx.application.Platform;
import javafx.embed.swing.SwingFXUtils;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.DialogPane;
import javafx.scene.control.Label;
import javafx.stage.Stage;
import javafx.stage.Window;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import skrib.actions.ActionRegistry;

/** Gesture profiles in Settings: descriptions, visible how-to, recognizer-dependent rows, per-profile reset. */
@Tag("ui")
class SettingsUiTest {
  @TempDir Path tmp;
  SkribHarness h;

  @AfterEach
  void close() throws Exception {
    if (h != null) h.close();
  }

  private DialogPane dialog() {
    return onFx(() -> Window.getWindows().stream().filter(w -> w.isShowing() && w instanceof Stage s && s.getScene() != null
        && s.getScene().getRoot() instanceof DialogPane).map(w -> (DialogPane) ((Stage) w).getScene().getRoot()).reduce((a, b) -> b).orElse(null));
  }

  private boolean hasLabel(String text) {
    return onFx(() -> dialog().lookupAll(".label").stream().anyMatch(n -> n instanceof Label l && l.getText() != null && l.getText().startsWith(text)));
  }

  /** The Enabled checkbox in the same grid row as the gesture whose title is {@code title}. */
  private CheckBox enabledFor(String title) {
    return onFx(() -> {
      for (Node n : dialog().lookupAll(".label")) {
        if (n instanceof Label l && title.equals(l.getText()) && l.getParent() != null) {
          Integer row = javafx.scene.layout.GridPane.getRowIndex(l.getParent());
          for (Node c : l.getParent().getParent().getChildrenUnmodifiable()) {
            if (c instanceof CheckBox cb && row != null && row.equals(javafx.scene.layout.GridPane.getRowIndex(c))) return cb;
          }
        }
      }
      return null;
    });
  }

  @Test
  void profilesExplainThemselvesAndInapplicableGesturesAreDisabled() throws Exception {
    h = SkribHarness.start(tmp, null);
    Platform.runLater(() -> h.window().actionsForTest().run("app.settings", ActionRegistry.Source.MENU));
    waitFor(10, () -> dialog() != null && hasLabel("Work: "));
    // legacy pose rows are shown but disabled with the default kinematic recognizer; pinch rows are usable
    assertTrue(hasLabel("Only with Camera & engine › Recognizer: legacy_static"));
    CheckBox nextPose = enabledFor(onFx(() -> skrib.gesture.Gestures.all().get(skrib.gesture.Gestures.NEXT_NOTE).label()));
    CheckBox select = enabledFor(onFx(() -> skrib.gesture.Gestures.all().get(skrib.gesture.Gestures.SELECT).label()));
    assertNotNull(nextPose);
    assertNotNull(select);
    assertTrue(onFx(nextPose::isDisabled));
    assertFalse(onFx(select::isDisabled));
    shot("settings-gestures");

    // switch to Study: description changes; turn a gesture on, then reset restores the built-in
    @SuppressWarnings("unchecked")
    ComboBox<String> profiles = onFx(() -> (ComboBox<String>) dialog().lookupAll(".combo-box").stream().filter(n -> n instanceof ComboBox<?> c
        && c.getItems().contains("Study")).findFirst().orElseThrow());
    runFx(() -> profiles.setValue("Study"));
    waitFor(5, () -> hasLabel("Study: "));
    String swipe = onFx(() -> skrib.gesture.Gestures.all().get(skrib.gesture.Gestures.SWIPE_LEFT).label());
    assertFalse(onFx(() -> enabledFor(swipe).isSelected()));
    runFx(() -> enabledFor(swipe).setSelected(true));
    runFx(() -> dialog().lookupAll(".button").stream().filter(n -> n instanceof Button b && "Reset this profile".equals(b.getText()))
        .map(n -> (Button) n).findFirst().orElseThrow().fire());
    assertFalse(onFx(() -> enabledFor(swipe).isSelected()), "reset restores the built-in Study profile (swipes off)");
    runFx(() -> ((Button) dialog().lookupButton(ButtonType.CANCEL)).fire());
  }

  private void shot(String name) throws Exception {
    Path dir = Paths.get(System.getProperty("skrib.uiShots", "target/ui-shots"));
    Files.createDirectories(dir);
    var img = onFx(() -> dialog().getScene().snapshot(null));
    ImageIO.write(SwingFXUtils.fromFXImage(img, null), "png", dir.resolve(name + ".png").toFile());
  }
}
