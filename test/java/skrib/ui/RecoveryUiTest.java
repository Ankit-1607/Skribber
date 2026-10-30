package skrib.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static skrib.ui.SkribHarness.onFx;
import static skrib.ui.SkribHarness.runFx;
import static skrib.ui.SkribHarness.waitFor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.DialogPane;
import javafx.scene.control.TabPane;
import javafx.scene.input.KeyCode;
import javafx.stage.Stage;
import javafx.stage.Window;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import skrib.actions.ActionRegistry;
import skrib.notes.DraftStore;
import skrib.ui.main.NoteTab;

/** Acceptance: unsaved edits survive a crash as drafts and are restored as unsaved changes. */
@Tag("ui")
class RecoveryUiTest {
  @TempDir Path tmp;
  SkribHarness h;

  @AfterEach
  void close() throws Exception {
    if (h != null) h.close();
  }

  private NoteTab current() {
    return onFx(() -> (NoteTab) ((TabPane) h.scene().lookup("#noteTabs")).getSelectionModel().getSelectedItem());
  }

  private DialogPane dialog() {
    return onFx(() -> Window.getWindows().stream().filter(w -> w.isShowing() && w instanceof Stage s && s.getScene() != null
        && s.getScene().getRoot() instanceof DialogPane).map(w -> (DialogPane) ((Stage) w).getScene().getRoot()).reduce((a, b) -> b).orElse(null));
  }

  private void press(String text) throws Exception {
    waitFor(15, () -> dialog() != null && dialog().getButtonTypes().stream().anyMatch(b -> b.getText().equals(text)));
    runFx(() -> {
      DialogPane d = dialog();
      d.getButtonTypes().stream().filter(b -> b.getText().equals(text)).findFirst().ifPresent(b -> ((Button) d.lookupButton(b)).fire());
    });
  }

  private long draftCount() throws Exception {
    Path dir = h.home.resolve("drafts");
    if (!Files.isDirectory(dir)) return 0;
    try (Stream<Path> s = Files.list(dir)) {
      return s.filter(p -> p.toString().endsWith(".json")).count();
    }
  }

  private String settings(Path v) {
    return SkribHarness.json("{'schemaVersion':2,'vaults':[{'path':'" + SkribHarness.path(v) + "'}],'openVaults':['" + SkribHarness.path(v)
        + "'],'activeVault':'" + SkribHarness.path(v) + "','theme':'light','openTabs':[{'vault':'" + SkribHarness.path(v)
        + "','note':'n.html'}],'activeTab':0}");
  }

  @Test
  void unsavedEditSurvivesCrashAndIsRestoredAsUnsaved() throws Exception {
    Path v = Files.createDirectories(tmp.resolve("V"));
    Path note = v.resolve("n.html");
    Files.writeString(note, "<html><body><p>original</p></body></html>");
    h = SkribHarness.start(tmp, settings(v));
    waitFor(15, () -> current() != null && current().editor().readyProperty().get());
    h.focus();
    runFx(() -> current().editor().focusEditor());
    Node web = onFx(() -> current().editor().node().lookup(".web-view"));
    h.robot().clickOn(web);
    h.robot().press(KeyCode.CONTROL).type(KeyCode.END).release(KeyCode.CONTROL);
    h.robot().write(" DRAFTED");
    waitFor(5, () -> current().isDirty());
    waitFor(10, () -> draftCount() == 1);
    try (Stream<Path> s = Files.list(h.home.resolve("drafts"))) {
      assertTrue(Files.readString(s.findFirst().orElseThrow()).contains("DRAFTED"));
    }

    // "crash": the app stops without resolving unsaved changes (no exit prompt, no save)
    h.close();
    h = null;
    assertEquals("<html><body><p>original</p></body></html>", Files.readString(note), "the note file was never touched");

    h = SkribHarness.start(tmp, null);
    press("Restore");
    waitFor(15, () -> current() != null && current().isDirty() && current().editor().getContent().contains("DRAFTED"));
    assertEquals("<html><body><p>original</p></body></html>", Files.readString(note), "restoring does not write the file");
    assertEquals(1, draftCount(), "the draft stays until the note is saved");

    runFx(() -> h.window().actionsForTest().run("note.save", ActionRegistry.Source.MENU));
    waitFor(10, () -> Files.readString(note).contains("DRAFTED") && !current().isDirty());
    waitFor(10, () -> draftCount() == 0);
  }

  @Test
  void draftOfADeletedNoteBecomesANewNoteNeverOverwriting() throws Exception {
    Path v = Files.createDirectories(tmp.resolve("V"));
    Files.writeString(v.resolve("n.html"), "<p>n</p>");
    Files.writeString(v.resolve("gone (recovered).html"), "<p>an unrelated existing note</p>");
    new DraftStore(tmp.resolve("home")).write(v.resolve("gone.html"), v, "<p>lost text</p>");
    h = SkribHarness.start(tmp, settings(v));
    press("Restore");
    Path created = v.resolve("gone (recovered) (2).html");
    waitFor(15, () -> Files.exists(created) && current() != null && current().file().getFileName().toString().equals(created.getFileName().toString()));
    assertEquals("<p>lost text</p>", Files.readString(created));
    assertEquals("<p>an unrelated existing note</p>", Files.readString(v.resolve("gone (recovered).html")));
    assertFalse(Files.exists(v.resolve("gone.html")));
    waitFor(5, () -> draftCount() == 0);
  }

  @Test
  void decideLaterKeepsDraftsAndDiscardNeedsConfirmation() throws Exception {
    Path v = Files.createDirectories(tmp.resolve("V"));
    Files.writeString(v.resolve("n.html"), "<p>n</p>");
    new DraftStore(tmp.resolve("home")).write(v.resolve("n.html"), v, "<p>draft</p>");
    h = SkribHarness.start(tmp, settings(v));
    press("Decide later");
    waitFor(5, () -> dialog() == null);
    assertEquals(1, draftCount());
    h.restart();
    press("Discard…");
    press("Cancel"); // second confirmation declined: nothing is deleted
    assertEquals(1, draftCount());
    h.restart();
    press("Discard…");
    press("Discard");
    waitFor(5, () -> draftCount() == 0);
    assertEquals("<p>n</p>", Files.readString(v.resolve("n.html")));
  }
}
