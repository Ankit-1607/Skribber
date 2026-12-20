package skrib.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static skrib.ui.SkribHarness.onFx;
import static skrib.ui.SkribHarness.runFx;
import static skrib.ui.SkribHarness.waitFor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import javafx.application.Platform;
import javafx.event.Event;
import javafx.scene.Node;
import javafx.scene.control.ButtonType;
import javafx.scene.control.DialogPane;
import javafx.scene.control.ListView;
import javafx.scene.control.Menu;
import javafx.scene.control.MenuItem;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.TreeView;
import javafx.scene.input.ContextMenuEvent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.PickResult;
import javafx.stage.Window;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import skrib.notes.NoteIndex;
import skrib.ui.main.NoteTab;
import skrib.ui.main.NoteEditorView;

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

  private void open(Path file) throws Exception {
    runFx(() -> h.window().noteActivated(file, false));
    waitFor(15, () -> current() != null && current().file().equals(file) && current().editor().readyProperty().get());
  }

  private void startVault(Path vault) throws Exception {
    String path = SkribHarness.path(vault);
    h = SkribHarness.start(tmp, SkribHarness.json("{'schemaVersion':2,'autosave':false,'openVaults':['"
        + path + "'],'activeVault':'" + path + "'}"));
    h.focus();
  }

  private Object js(NoteTab tab, String script) {
    return onFx(() -> ((NoteEditorView) tab.editor()).editor().webView().getEngine().executeScript(script));
  }

  @Test
  void rightArrowMovesCaretButDoesNotSwitchNotesAtTheEnd() throws Exception {
    Path vault = Files.createDirectories(tmp.resolve("Vault"));
    Path rich = Files.writeString(vault.resolve("Rich.html"), "<p>text</p>");
    Path plain = Files.writeString(vault.resolve("Plain.txt"), "text");
    startVault(vault);
    open(rich);
    open(plain);
    for (Path file : List.of(rich, plain)) {
      open(file);
      NoteTab tab = current();
      runFx(() -> tab.editor().focusEditor());
      boolean html = file.equals(rich);
      js(tab, html ? "getSelection().collapse(document.querySelector('#doc p').firstChild,3)"
          : "document.querySelector('#text').setSelectionRange(3,3)");
      String caret = html ? "getSelection().anchorOffset" : "document.querySelector('#text').selectionStart";
      h.robot().type(KeyCode.RIGHT);
      waitFor(5, () -> ((Number) js(tab, caret)).intValue() == 4);
      h.robot().type(KeyCode.RIGHT);
      assertEquals(tab, current());
      assertEquals(4, ((Number) js(tab, caret)).intValue());
    }
  }

  @Test
  void tabContextMenuTargetsTheClickedTabAndProtectsUnsavedEdits() throws Exception {
    Path vault = Files.createDirectories(tmp.resolve("Vault"));
    Path left = Files.writeString(vault.resolve("Left.txt"), "left");
    Path middle = Files.writeString(vault.resolve("Middle.txt"), "middle");
    Path right = Files.writeString(vault.resolve("Right.txt"), "right");
    startVault(vault);
    open(left);
    NoteTab first = current();
    open(middle);
    NoteTab anchor = current();
    open(right);
    chooseTabClose(anchor, "Close Skribs to the right");
    waitFor(5, () -> tabCount() == 2);
    assertEquals(List.of(first, anchor), onFx(() -> List.copyOf(tabs().getTabs())));
    open(middle);
    open(right);
    NoteTab last = current();
    for (NoteTab tab : List.of(first, last)) {
      runFx(() -> tabs().getSelectionModel().select(tab));
      js(tab, "Skrib.focus(); document.execCommand('insertText',false,'edited ')");
    }
    waitFor(5, () -> first.isDirty() && last.isDirty());
    chooseTabClose(anchor, "Close all Skribs but this");
    dismissClosePrompt("Cancel");
    assertEquals(3, tabCount());
    assertTrue(onFx(() -> first.isDirty() && last.isDirty()));
    chooseTabClose(anchor, "Close Skribs to the left");
    dismissClosePrompt("Save");
    waitFor(5, () -> tabCount() == 2);
    assertTrue(Files.readString(left).contains("edited "));
    chooseTabClose(anchor, "Close all Skribs but this");
    dismissClosePrompt("Don't Save");
    waitFor(5, () -> tabCount() == 1 && current() == anchor);
    assertEquals("right", Files.readString(right));
    open(right);
    chooseTabClose(anchor, "Close current Skrib");
    waitFor(5, () -> tabCount() == 1 && current().file().equals(right));
    chooseTabClose(current(), "Close all Skribs");
    waitFor(5, () -> tabCount() == 0);
    assertTrue(Files.isRegularFile(middle));
  }

  private void chooseTabClose(NoteTab tab, String label) throws Exception {
    runFx(() -> {
      Node header = tab.getGraphic();
      var at = header.localToScreen(0, header.getBoundsInLocal().getHeight());
      Event.fireEvent(header, new ContextMenuEvent(ContextMenuEvent.CONTEXT_MENU_REQUESTED, 0, 0,
          at.getX(), at.getY(), false, new PickResult(header, 0, 0)));
    });
    waitFor(5, () -> tab.getContextMenu().isShowing());
    Platform.runLater(() -> {
      var menu = tab.getContextMenu();
      MenuItem action = menu.getItems().stream()
          .flatMap(item -> item instanceof Menu submenu ? submenu.getItems().stream() : java.util.stream.Stream.of(item))
          .filter(item -> label.equals(item.getText())).findFirst().orElseThrow();
      menu.hide();
      action.fire();
    });
  }

  private void dismissClosePrompt(String button) throws Exception {
    waitFor(5, () -> closePrompt() != null && closePrompt().getButtonTypes().stream()
        .anyMatch(b -> b.getText().equalsIgnoreCase(button)));
    DialogPane prompt = onFx(this::closePrompt);
    runFx(() -> {
      ButtonType choice = prompt.getButtonTypes().stream().filter(b -> b.getText().equalsIgnoreCase(button))
          .findFirst().orElseThrow();
      ((javafx.scene.control.Button) prompt.lookupButton(choice)).fire();
    });
    waitFor(5, () -> closePrompt() != prompt);
  }

  private DialogPane closePrompt() {
    return Window.getWindows().stream().filter(Window::isShowing).map(w -> w.getScene().getRoot())
        .filter(DialogPane.class::isInstance).map(DialogPane.class::cast).findFirst().orElse(null);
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
  void closingOneVaultRemovesItsSearchHitsAndGraphNodesOnly() throws Exception {
    Path a = Files.createDirectories(tmp.resolve("Alpha"));
    Path b = Files.createDirectories(tmp.resolve("Beta"));
    Path alpha = Files.writeString(a.resolve("a1.txt"), "alpha one");
    Path beta = Files.writeString(b.resolve("b1.txt"), "beta one");
    h = SkribHarness.start(tmp, SkribHarness.json("{'schemaVersion':2,'openVaults':['" + SkribHarness.path(a) + "','"
        + SkribHarness.path(b) + "'],'activeVault':'" + SkribHarness.path(a) + "'}"));
    open(alpha);
    open(beta);

    TextField search = h.lookup("#searchField");
    var results = h.<ListView<NoteIndex.SearchHit>>lookup("#searchResults");
    runFx(() -> {
      h.scene().getRoot().lookupAll(".toggle-button").stream()
          .filter(n -> n instanceof ToggleButton toggle && toggle.getText().equals("All vaults"))
          .map(ToggleButton.class::cast).findFirst().orElseThrow().fire();
      search.setText("one");
      h.window().run("view.graph", skrib.actions.ActionRegistry.Source.MENU);
    });
    var graph = h.window().graphForTest();
    waitFor(10, () -> results.getItems().size() == 2 && graph.model() != null && graph.model().nodes().size() == 2);

    // Closing Alpha leaves Beta's editor, search hit and graph node in place.
    runFx(() -> {
      h.window().closeVault(h.window().workspace().byPath(a).orElseThrow());
      assertTrue(results.getItems().isEmpty(), "old search results must disappear immediately");
    });
    waitFor(5, () -> tabCount() == 1);
    assertEquals(beta, onFx(() -> current().file()));
    waitFor(10, () -> results.getItems().stream().map(NoteIndex.SearchHit::path).toList().equals(List.of(beta))
        && graph.model() != null && graph.model().nodes().stream().map(n -> n.title()).toList().equals(List.of("b1")));
    runFx(search::clear);
    treeCell("b1.txt");
    assertEquals("alpha one", Files.readString(alpha));
    assertEquals(1, (int) onFx(() -> h.window().workspace().vaults().size()));
  }

  @Test
  void closingLastVaultKeepsDirtyTabUntilSaveSucceeds() throws Exception {
    Path vault = Files.createDirectories(tmp.resolve("Vault"));
    Path file = Files.writeString(vault.resolve("Note.txt"), "original");
    startVault(vault);
    treeCell("Note.txt");
    open(file);
    NoteTab tab = current();
    js(tab, "Skrib.focus(); document.execCommand('insertText',false,'edited ')");
    waitFor(5, () -> tab.isDirty());

    requestCloseActiveVault();
    dismissClosePrompt("Cancel");
    assertEquals(tab, current());
    treeCell("Note.txt");
    assertEquals("original", Files.readString(file));

    Files.writeString(file, "changed externally");
    requestCloseActiveVault();
    dismissClosePrompt("Save");
    waitFor(5, () -> closePrompt() != null && closePrompt().getButtonTypes().stream()
        .anyMatch(b -> b.getText().equals("Keep my version")));
    dismissClosePrompt("Cancel");
    assertEquals(tab, current());
    assertTrue(onFx(tab::isDirty));
    assertEquals("changed externally", Files.readString(file));

    requestCloseActiveVault();
    dismissClosePrompt("Save");
    dismissClosePrompt("Keep my version");
    waitFor(5, () -> tabCount() == 0 && h.window().workspace().vaults().isEmpty());
    assertNull(onFx(() -> h.<TreeView<?>>lookup("#notesTree").getRoot()));
    assertTrue(Files.readString(file).contains("edited "));
  }

  private void requestCloseActiveVault() {
    Platform.runLater(() -> h.window().closeVault(h.window().workspace().active().orElseThrow()));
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
