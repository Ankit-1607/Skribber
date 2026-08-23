package skrib.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static skrib.ui.SkribHarness.onFx;
import static skrib.ui.SkribHarness.runFx;
import static skrib.ui.SkribHarness.waitFor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import javafx.scene.Node;
import javafx.scene.control.ListView;
import javafx.scene.control.TabPane;
import javafx.scene.input.KeyCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import skrib.ui.main.NoteTab;

/** Acceptance: two vaults, tabs with vault identity, save, close, session restore. */
@Tag("ui")
class WorkspaceUiTest {
  @TempDir Path tmp;
  SkribHarness h;

  @AfterEach
  void close() throws Exception {
    if (h != null) h.close();
  }

  private TabPane tabs() {
    return onFx(() -> (TabPane) h.scene().lookup("#noteTabs"));
  }

  private int tabCount() {
    return onFx(() -> tabs().getTabs().size());
  }

  private NoteTab current() {
    return onFx(() -> (NoteTab) tabs().getSelectionModel().getSelectedItem());
  }

  private Node treeCell(String text) throws Exception {
    waitFor(10, () -> h.scene().getRoot().lookupAll(".tree-cell").stream()
        .anyMatch(n -> text.equals(((javafx.scene.control.TreeCell<?>) n).getText())));
    return onFx(() -> h.scene().getRoot().lookupAll(".tree-cell").stream()
        .filter(n -> text.equals(((javafx.scene.control.TreeCell<?>) n).getText())).findFirst().orElseThrow());
  }

  private Node vaultCell(String name) throws Exception {
    waitFor(10, () -> h.scene().getRoot().lookupAll(".vault-cell").stream()
        .anyMatch(n -> n instanceof javafx.scene.control.ListCell<?> c && c.getItem() != null && c.getAccessibleText() != null
            && c.getAccessibleText().startsWith("Vault " + name + ",")));
    return onFx(() -> h.scene().getRoot().lookupAll(".vault-cell").stream()
        .filter(n -> n instanceof javafx.scene.control.ListCell<?> c && c.getItem() != null && c.getAccessibleText() != null
            && c.getAccessibleText().startsWith("Vault " + name + ",")).findFirst().orElseThrow());
  }

  @Test
  void twoVaultsTabsSaveCloseAndRestore() throws Exception {
    Path a = Files.createDirectories(tmp.resolve("Alpha"));
    Path b = Files.createDirectories(tmp.resolve("Beta"));
    Files.writeString(a.resolve("a1.html"), "<html><body><p>alpha one</p></body></html>");
    Files.createDirectories(a.resolve("Folder"));
    Files.writeString(a.resolve("Folder/a2.txt"), "plain <b>not bold</b>");
    Files.writeString(b.resolve("b1.html"), "<html><body><p>beta one</p></body></html>");
    h = SkribHarness.start(tmp, SkribHarness.json("{'schemaVersion':2,'vaults':[{'path':'" + SkribHarness.path(a) + "'},{'path':'"
        + SkribHarness.path(b) + "'}],'openVaults':['" + SkribHarness.path(a) + "','" + SkribHarness.path(b) + "'],'activeVault':'"
        + SkribHarness.path(a) + "','theme':'light'}"));
    waitFor(10, () -> ((ListView<?>) h.scene().lookup("#vaultList")).getItems().size() == 2);
    h.focus();

    // open a1 from the Alpha tree
    h.robot().clickOn(treeCell("a1.html"));
    try {
      waitFor(15, () -> tabCount() == 1 && current().editor().readyProperty().get());
    } catch (Exception e) {
      h.screenshot("debug-workspace-open");
      throw new AssertionError("tabs=" + tabCount() + " sel=" + onFx(() -> String.valueOf(((javafx.scene.control.TreeView<?>) h.scene().lookup("#notesTree")).getSelectionModel().getSelectedItem())), e);
    }
    assertEquals("Alpha", current().vault().name());

    // edit + Ctrl+S -> file on disk changes
    runFx(() -> current().editor().focusEditor());
    Node web = onFx(() -> current().editor().node().lookup(".web-view"));
    h.robot().clickOn(web);
    h.robot().press(KeyCode.CONTROL).type(KeyCode.END).release(KeyCode.CONTROL);
    h.robot().write(" EDITED");
    waitFor(5, () -> current().isDirty());
    assertTrue(onFx(() -> h.stage.getTitle().startsWith("•")), "unsaved marker in title");
    h.robot().press(KeyCode.CONTROL).type(KeyCode.S).release(KeyCode.CONTROL);
    waitFor(10, () -> !current().isDirty());
    waitFor(5, () -> Files.readString(a.resolve("a1.html")).contains("EDITED"));

    // switch to Beta and open b1 -> second tab with Beta identity
    h.robot().clickOn(vaultCell("Beta"));
    h.robot().clickOn(treeCell("b1.html"));
    waitFor(15, () -> tabCount() == 2 && "Beta".equals(current().vault().name()));
    h.screenshot("workspace-two-vaults-light");

    // the same folder via another spelling is not opened twice
    Path variant = Path.of(a.toString().toUpperCase(Locale.ROOT));
    runFx(() -> h.window().openVault(variant));
    assertEquals(2, (int) onFx(() -> h.window().workspace().vaults().size()));

    // dark theme applies live to the main surfaces
    runFx(() -> h.window().run("view.theme.dark", skrib.actions.ActionRegistry.Source.PALETTE));
    waitFor(5, () -> h.scene().getRoot().getStyleClass().contains("theme-dark"));
    h.screenshot("workspace-two-vaults-dark");

    // restart: vaults, tabs and the selected tab come back
    h.restart();
    waitFor(15, () -> tabCount() == 2);
    waitFor(10, () -> current() != null && "b1".equals(current().title()));
    assertEquals(List.of("Alpha", "Beta"), onFx(() -> h.window().workspace().vaults().stream().map(v -> v.name()).toList()));
    assertTrue(Files.readString(a.resolve("a1.html")).contains("EDITED"));
    assertTrue(onFx(() -> h.scene().getRoot().getStyleClass().contains("theme-dark")), "theme persisted");

    // closing a vault removes its tabs but never its folder
    runFx(() -> h.window().closeVault(h.window().workspace().byPath(a).orElseThrow()));
    waitFor(5, () -> tabCount() == 1);
    assertTrue(Files.isRegularFile(a.resolve("a1.html")));
    assertEquals(1, (int) onFx(() -> h.window().workspace().vaults().size()));
  }

  @Test
  void missingVaultIsShownNotDropped() throws Exception {
    Path gone = tmp.resolve("Gone");
    Path ok = Files.createDirectories(tmp.resolve("Here"));
    h = SkribHarness.start(tmp, SkribHarness.json("{'schemaVersion':2,'openVaults':['" + SkribHarness.path(gone) + "','"
        + SkribHarness.path(ok) + "'],'activeVault':'" + SkribHarness.path(gone) + "','theme':'light'}"));
    waitFor(10, () -> ((ListView<?>) h.scene().lookup("#vaultList")).getItems().size() == 2);
    Node cell = vaultCell("Gone");
    assertTrue(onFx(() -> ((javafx.scene.control.ListCell<?>) cell).getAccessibleText().contains("Folder not found")));
    assertEquals("Here", onFx(() -> h.window().workspace().active().orElseThrow().name()), "a usable vault becomes active");
    h.screenshot("workspace-missing-vault");
  }
}
