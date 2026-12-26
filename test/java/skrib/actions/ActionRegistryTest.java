package skrib.actions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ActionRegistryTest {

  @Test
  void runsEnabledActionsAndSkipsDisabled() {
    ActionRegistry r = new ActionRegistry();
    AtomicInteger n = new AtomicInteger();
    boolean[] enabled = {false};
    r.register(AppAction.of("note.save", "Save note").enabledWhen(() -> enabled[0]).run(n::incrementAndGet));
    assertFalse(r.run("note.save", ActionRegistry.Source.SHORTCUT));
    enabled[0] = true;
    assertTrue(r.run("note.save", ActionRegistry.Source.MENU));
    assertEquals(1, n.get());
    assertFalse(r.run("missing", ActionRegistry.Source.MENU));
  }

  @Test
  void gesturesCanOnlyRunGestureSafeActions() {
    ActionRegistry r = new ActionRegistry();
    AtomicInteger del = new AtomicInteger();
    AtomicInteger next = new AtomicInteger();
    r.register(AppAction.of("note.delete", "Delete note").destructive().run(del::incrementAndGet));
    r.register(AppAction.of("note.next", "Next note").gestureSafe().run(next::incrementAndGet));
    r.register(AppAction.of("view.settings", "Settings").run(() -> { }));
    assertFalse(r.run("note.delete", ActionRegistry.Source.GESTURE));
    assertFalse(r.run("view.settings", ActionRegistry.Source.GESTURE));
    assertTrue(r.run("note.next", ActionRegistry.Source.GESTURE));
    assertEquals(0, del.get());
    assertEquals(1, next.get());
    assertTrue(r.run("note.delete", ActionRegistry.Source.MENU), "menus still work (the action itself confirms)");
  }

  @Test
  void destructiveCannotBeDeclaredGestureSafe() {
    assertThrows(IllegalArgumentException.class, () -> AppAction.of("x", "X").destructive().gestureSafe().run(() -> { }));
  }

  @Test
  void duplicateIdsRejected() {
    ActionRegistry r = new ActionRegistry();
    r.register(AppAction.of("a", "A").run(() -> { }));
    assertThrows(IllegalArgumentException.class, () -> r.register(AppAction.of("a", "B").run(() -> { })));
  }

  @Test
  void paletteSearchRanksLabelMatchesFirst() {
    ActionRegistry r = new ActionRegistry();
    r.register(AppAction.of("note.new", "New note").category("Note").run(() -> { }));
    r.register(AppAction.of("vault.open", "Open vault…").category("Vault").run(() -> { }));
    r.register(AppAction.of("view.theme.dark", "Dark theme").category("View").description("night mode").run(() -> { }));
    r.register(AppAction.of("note.renameNote", "Rename note").category("Note").enabledWhen(() -> false).run(() -> { }));
    assertEquals("note.new", r.search("new", false).get(0).id());
    assertEquals("vault.open", r.search("vault", false).get(0).id());
    assertEquals("view.theme.dark", r.search("night", false).get(0).id());
    assertEquals("note.new", r.search("nn", false).get(0).id());
    assertTrue(r.search("rename", false).isEmpty(), "disabled actions hidden");
    assertEquals(1, r.search("rename", true).size());
    assertEquals(4, r.search("", true).size());
  }
}
