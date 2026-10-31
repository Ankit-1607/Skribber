package skrib.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static skrib.ui.SkribHarness.onFx;
import static skrib.ui.SkribHarness.runFx;
import static skrib.ui.SkribHarness.waitFor;

import java.nio.file.Files;
import java.nio.file.Path;
import javafx.application.Platform;
import javafx.scene.control.Button;
import javafx.scene.control.DialogPane;
import javafx.scene.control.TextField;
import javafx.stage.Stage;
import javafx.stage.Window;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import skrib.actions.ActionRegistry;

/** Acceptance (Phase A bug): new notes get the lowest free "New Skrib (N)" and never overwrite. */
@Tag("ui")
class NamingUiTest {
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

  private String suggested() throws Exception {
    waitFor(10, () -> dialog() != null && dialog().lookup(".text-field") != null);
    return onFx(() -> ((TextField) dialog().lookup(".text-field")).getText());
  }

  private void press(String text) throws Exception {
    waitFor(10, () -> dialog() != null && dialog().getButtonTypes().stream().anyMatch(b -> b.getText().equals(text)));
    runFx(() -> {
      DialogPane d = dialog();
      d.getButtonTypes().stream().filter(b -> b.getText().equals(text)).findFirst().ifPresent(b -> ((Button) d.lookupButton(b)).fire());
    });
  }

  private void newNote() {
    Platform.runLater(() -> h.window().actionsForTest().run("note.new", ActionRegistry.Source.MENU));
  }

  @Test
  void newNotesGetLowestFreeNumberCaseInsensitiveAndNeverOverwrite() throws Exception {
    Path v = Files.createDirectories(tmp.resolve("V"));
    Files.writeString(v.resolve("New Skrib.html"), "<p>first</p>");
    Files.writeString(v.resolve("new skrib (3).txt"), "third, other case and type");
    h = SkribHarness.start(tmp, SkribHarness.json("{'schemaVersion':2,'vaults':[{'path':'" + SkribHarness.path(v) + "'}],'openVaults':['"
        + SkribHarness.path(v) + "'],'activeVault':'" + SkribHarness.path(v) + "'}"));
    waitFor(10, () -> h.window().linksForTest() != null);

    newNote();
    assertEquals("New Skrib (2)", suggested());
    press("OK");
    waitFor(10, () -> Files.exists(v.resolve("New Skrib (2).html")));

    newNote();
    assertEquals("New Skrib (4)", suggested(), "(3) is taken by a .txt note with different case");
    press("OK");
    waitFor(10, () -> Files.exists(v.resolve("New Skrib (4).html")));

    // typing an existing name (any case) is refused, nothing is overwritten
    newNote();
    suggested();
    runFx(() -> ((TextField) dialog().lookup(".text-field")).setText("NEW SKRIB"));
    press("OK");
    waitFor(10, () -> dialog() != null && dialog().getContentText() != null && dialog().getContentText().contains("already exists"));
    press("OK");
    assertEquals("NEW SKRIB (5)", suggested());
    press("Cancel");
    assertEquals("<p>first</p>", Files.readString(v.resolve("New Skrib.html")));
    assertEquals("third, other case and type", Files.readString(v.resolve("new skrib (3).txt")));
    try (var s = Files.list(v)) {
      assertEquals(4, s.filter(Files::isRegularFile).count());
    }
    assertTrue(Files.readString(v.resolve("New Skrib (2).html")).contains("<"));
  }
}
