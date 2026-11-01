package skrib.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static skrib.ui.SkribHarness.onFx;
import static skrib.ui.SkribHarness.runFx;
import static skrib.ui.SkribHarness.waitFor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javafx.embed.swing.SwingFXUtils;
import javafx.scene.control.Menu;
import javafx.scene.control.MenuBar;
import javafx.scene.control.MenuItem;
import javafx.scene.control.SeparatorMenuItem;
import javafx.scene.input.KeyCode;
import javafx.stage.Stage;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import skrib.help.HelpContent;
import skrib.settings.Shortcuts;
import skrib.ui.main.HelpWindow;

/** Acceptance: offline Help opens with F1, searches, highlights, follows topic links, and matches the real menus. */
@Tag("ui")
class HelpUiTest {
  @TempDir Path tmp;
  SkribHarness h;

  @AfterEach
  void close() throws Exception {
    if (h != null) h.close();
  }

  private HelpWindow help() {
    return onFx(() -> h.window().helpWindow());
  }

  private String pageHtml() {
    return onFx(() -> (String) help().engine().executeScript("document.body.innerHTML"));
  }

  @Test
  void f1OpensSearchableHelpThatFollowsLinks() throws Exception {
    Path v = h_vault();
    h = SkribHarness.start(tmp, SkribHarness.json("{'schemaVersion':2,'vaults':[{'path':'" + SkribHarness.path(v)
        + "'}],'openVaults':['" + SkribHarness.path(v) + "'],'activeVault':'" + SkribHarness.path(v) + "','theme':'dark',"
        + "'shortcuts':{'" + Shortcuts.SAVE + "':'Shortcut+Alt+S'}}"));
    h.focus();
    // a real click first, so OS keyboard focus is in the Skrib window before the F1 key press
    waitFor(10, () -> h.scene().lookup("#vaultList") != null);
    h.robot().clickOn((javafx.scene.Node) h.lookup("#vaultList"));
    // real key input: the OS may still be moving focus to the window, so a lost key press is retried
    boolean shown = false;
    for (int attempt = 0; attempt < 3 && !shown; attempt++) {
      try {
        waitFor(3, () -> h.stage.isFocused());
      } catch (java.util.concurrent.TimeoutException e) {
        h.focus();
        h.robot().clickOn((javafx.scene.Node) h.lookup("#vaultList"));
      }
      h.robot().press(KeyCode.F1).release(KeyCode.F1);
      try {
        waitFor(4, () -> help() != null && help().stage().isShowing());
        shown = true;
      } catch (java.util.concurrent.TimeoutException e) {
        // retry
      }
    }
    assertTrue(shown, "F1 opens Help");
    Stage stage = onFx(() -> help().stage());
    assertFalse(onFx(() -> stage.getModality() != javafx.stage.Modality.NONE), "help is not modal");
    waitFor(10, () -> pageHtml().contains("Getting started"));
    assertEquals("getting-started", onFx(() -> help().shownTopic().id()));
    assertEquals(new HelpContent(List.of()).topics().size() + HelpContent.manifest().size(), onFx(() -> help().list().getItems().size()));

    // search: hits are sections, Enter opens the best one with the words highlighted
    runFx(() -> help().searchField().setText("attachments"));
    waitFor(5, () -> !help().list().getItems().isEmpty() && help().list().getItems().get(0).detail() != null);
    assertTrue(onFx(() -> help().list().getItems().stream().anyMatch(e -> e.topic().id().equals("editor"))));
    String best = onFx(() -> help().list().getItems().get(0).topic().id());
    runFx(() -> help().show("privacy")); // move away so Enter must navigate
    runFx(() -> { help().stage().toFront(); help().searchField().requestFocus(); });
    h.robot().press(KeyCode.ENTER).release(KeyCode.ENTER);
    waitFor(10, () -> best.equals(help().shownTopic().id()) && pageHtml().contains("<mark>attachments</mark>"));

    // the shortcuts topic shows the user's own assignment
    runFx(() -> help().searchField().clear());
    runFx(() -> help().show(HelpContent.SHORTCUTS));
    waitFor(10, () -> pageHtml().contains("Ctrl+Alt+S"));

    // a topic link is followed through the page's own click handler
    runFx(() -> help().show("getting-started"));
    waitFor(10, () -> pageHtml().contains("help:vaults"));
    runFx(() -> help().engine().executeScript("document.querySelector('a[href=\"help:vaults\"]').click()"));
    waitFor(10, () -> "vaults".equals(help().shownTopic().id()) && pageHtml().contains("Unavailable vaults"));
    // no navigation away from the generated page
    assertTrue(onFx(() -> help().engine().getLocation() == null || help().engine().getLocation().isEmpty()
        || help().engine().getLocation().startsWith("about:")), onFx(() -> help().engine().getLocation()));

    Path dir = Paths.get(System.getProperty("skrib.uiShots", "target/ui-shots"));
    Files.createDirectories(dir);
    var img = onFx(() -> stage.getScene().snapshot(null));
    ImageIO.write(SwingFXUtils.fromFXImage(img, null), "png", dir.resolve("help-dark.png").toFile());

    // Esc closes (first clears a search)
    runFx(() -> help().searchField().setText("vault"));
    runFx(() -> { stage.toFront(); help().searchField().requestFocus(); });
    h.robot().press(KeyCode.ESCAPE).release(KeyCode.ESCAPE);
    waitFor(5, () -> help().searchField().getText().isEmpty());
    h.robot().press(KeyCode.ESCAPE).release(KeyCode.ESCAPE);
    waitFor(5, () -> !help().stage().isShowing());
  }

  /** Every "*Menu › Item*" path quoted in the help names a real menu item, so the help cannot drift from the UI. */
  @Test
  void menuPathsInHelpExist() throws Exception {
    h = SkribHarness.start(tmp, null);
    Map<String, Set<String>> menus = onFx(() -> {
      Map<String, Set<String>> m = new HashMap<>();
      MenuBar bar = (MenuBar) h.scene().getRoot().lookup(".menu-bar");
      for (Menu top : bar.getMenus()) collect(norm(top.getText()), top, m);
      return m;
    });
    assertTrue(menus.containsKey("file") && menus.containsKey("hands free"), menus.keySet().toString());
    HelpContent c = HelpContent.load(Map.of());
    Pattern path = Pattern.compile("\\*([^*\\n]+? › [^*\\n]+?)\\*");
    List<String> bad = new ArrayList<>();
    int checked = 0;
    for (HelpContent.Topic t : c.topics()) {
      Matcher mm = path.matcher(t.markdown());
      while (mm.find()) {
        String[] parts = mm.group(1).split(" › ");
        String top = norm(parts[0]);
        if (!menus.containsKey(top)) continue; // e.g. "Settings › Tab" is checked in HelpContentTest
        checked++;
        String parent = top;
        for (int i = 1; i < parts.length; i++) {
          String item = norm(parts[i]);
          if (!menus.getOrDefault(parent, Set.of()).contains(item)) {
            bad.add(t.id() + ": " + mm.group(1));
            break;
          }
          parent = parent + "/" + item;
        }
      }
    }
    assertTrue(checked >= 8, "menu paths checked: " + checked);
    assertTrue(bad.isEmpty(), "help names menu items that do not exist: " + bad);
  }

  private static void collect(String key, Menu menu, Map<String, Set<String>> out) {
    Set<String> items = out.computeIfAbsent(key, k -> new HashSet<>());
    for (MenuItem mi : menu.getItems()) {
      if (mi instanceof SeparatorMenuItem || mi.getText() == null) continue;
      items.add(norm(mi.getText()));
      if (mi instanceof Menu sub) collect(key + "/" + norm(sub.getText()), sub, out);
    }
  }

  private static String norm(String s) {
    return s.replace("_", "").replace("…", "").replace("...", "").strip().toLowerCase(Locale.ROOT);
  }

  private Path h_vault() throws Exception {
    Path v = Files.createDirectories(tmp.resolve("V"));
    Files.writeString(v.resolve("n.html"), "<p>n</p>");
    return v;
  }
}
