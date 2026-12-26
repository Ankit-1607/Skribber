package skrib.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import skrib.gesture.GestureAction;
import skrib.gesture.Gestures;

class SettingsTest {
  @TempDir Path dir;

  @Test
  void defaultsAreValid() {
    assertEquals(List.of(), SettingsValidator.validate(new Settings()));
  }

  @Test
  void missingFileMigratesLegacyVaultPreference() {
    Settings s = new SettingsStore(dir.resolve("settings.json")).load("C:\\Notes");
    assertEquals("C:\\Notes", s.vaultPath);
    assertEquals("Work", s.activeProfile);
  }

  @Test
  void roundTripPreservesValues() throws Exception {
    SettingsStore store = new SettingsStore(dir.resolve("settings.json"));
    Settings s = new Settings();
    s.vaultPath = dir.toString();
    s.autosave = true;
    s.zoom = 1.4;
    s.appZoom = 0.9;
    s.activeProfile = "Study";
    s.profiles.get(0).bindings.get(Gestures.SWIPE_LEFT).cooldownMs = 900;
    store.save(s);
    Settings back = store.load(null);
    assertTrue(back.autosave);
    assertEquals(1.4, back.zoom);
    assertEquals(0.9, back.appZoom);
    assertEquals("Study", back.activeProfile);
    assertEquals(900, back.profiles.get(0).bindings.get(Gestures.SWIPE_LEFT).cooldownMs);
    assertEquals(dir.toString(), back.vaultPath);
  }

  @Test
  void corruptFileIsPreservedAndDefaultsUsed() throws Exception {
    Path f = dir.resolve("settings.json");
    Files.writeString(f, "{ this is not json", StandardCharsets.UTF_8);
    Settings s = new SettingsStore(f).load("C:\\Legacy");
    assertEquals("C:\\Legacy", s.vaultPath);
    try (Stream<Path> files = Files.list(dir)) {
      assertTrue(files.anyMatch(p -> p.getFileName().toString().startsWith("settings.json.corrupt-")));
    }
  }

  @Test
  void unversionedFileIsMigratedWithBackup() throws Exception {
    Path f = dir.resolve("settings.json");
    Files.writeString(f, "{\"vaultPath\":\"D:/v\",\"autosave\":true}", StandardCharsets.UTF_8);
    Settings s = new SettingsStore(f).load(null);
    assertEquals("D:/v", s.vaultPath);
    assertTrue(s.autosave);
    assertTrue(Files.exists(dir.resolve("settings.json.v0.bak")));
    assertEquals(skrib.app.AppInfo.SETTINGS_SCHEMA_VERSION, s.schemaVersion);
  }

  @Test
  void schema1SingleVaultMigratesToWorkspaceWithoutLosingData() throws Exception {
    Path f = dir.resolve("settings.json");
    String v1 = "{\"schemaVersion\":1,\"vaultPath\":\"C:/Notes\",\"recentNotes\":[\"D:/elsewhere/x.html\",\"C:/Notes/Projects/todo.html\"],"
        + "\"pinnedNotes\":[\"C:/Notes/a.html\"],\"autosave\":true}";
    Files.writeString(f, v1, StandardCharsets.UTF_8);
    Settings s = new SettingsStore(f).load(null);
    assertEquals(2, s.schemaVersion);
    assertEquals("C:/Notes", s.vaultPath, "legacy value kept for older Skrib versions");
    assertEquals(1, s.vaults.size());
    assertEquals("C:/Notes", s.vaults.get(0).path);
    assertEquals(List.of("C:/Notes"), s.openVaults);
    assertEquals("C:/Notes", s.activeVault);
    assertEquals(1, s.openTabs.size(), "most recent note inside the vault becomes the restored tab");
    assertEquals("Projects/todo.html", s.openTabs.get(0).note);
    assertEquals(0, s.activeTab);
    assertEquals(List.of("D:/elsewhere/x.html", "C:/Notes/Projects/todo.html"), s.recentNotes);
    assertEquals(List.of("C:/Notes/a.html"), s.pinnedNotes);
    assertTrue(s.autosave);
    assertEquals("system", s.theme);
    assertTrue(Files.exists(dir.resolve("settings.json.v1.bak")), "original schema-1 file backed up");
    assertEquals(v1, Files.readString(dir.resolve("settings.json.v1.bak")));
  }

  @Test
  void schema1WithoutVaultMigratesToEmptyWorkspace() throws Exception {
    Path f = dir.resolve("settings.json");
    Files.writeString(f, "{\"schemaVersion\":1}", StandardCharsets.UTF_8);
    Settings s = new SettingsStore(f).load(null);
    assertTrue(s.vaults.isEmpty() && s.openVaults.isEmpty() && s.openTabs.isEmpty());
    assertEquals(-1, s.activeTab);
  }

  @Test
  void upgradeNeverResetsCustomShortcuts() throws Exception {
    Path f = dir.resolve("settings.json");
    // a 2.0 user bound Ctrl+P (new default of the quick switcher) to Save
    Files.writeString(f, "{\"schemaVersion\":1,\"shortcuts\":{\"save\":\"Shortcut+P\",\"newNote\":\"Shortcut+N\"}}", StandardCharsets.UTF_8);
    Settings s = new SettingsStore(f).load(null);
    assertEquals("Shortcut+P", s.shortcuts.get(Shortcuts.SAVE));
    assertEquals("", s.shortcuts.get(Shortcuts.QUICK_SWITCHER), "conflicting new default left unassigned");
    assertEquals("Shortcut+Shift+P", s.shortcuts.get(Shortcuts.COMMAND_PALETTE));
    assertEquals(List.of(), SettingsValidator.validateShortcuts(s.shortcuts));
  }

  @Test
  void fixesLegacyZoomResetWithoutTakingAnAssignedKey() throws Exception {
    Path f = dir.resolve("settings.json");
    Files.writeString(f, "{\"schemaVersion\":2,\"shortcuts\":{\"zoomReset\":\"Shortcut+Digit0\"}}");
    assertEquals("Shortcut+0", new SettingsStore(f).load(null).shortcuts.get(Shortcuts.ZOOM_RESET));

    Files.writeString(f, "{\"schemaVersion\":2,\"shortcuts\":{\"save\":\"Shortcut+0\",\"zoomReset\":\"Shortcut+Digit0\"}}");
    Settings s = new SettingsStore(f).load(null);
    assertEquals("Shortcut+0", s.shortcuts.get(Shortcuts.SAVE));
    assertEquals("", s.shortcuts.get(Shortcuts.ZOOM_RESET));
  }

  @Test
  void workspaceRoundTripAndSanitizing() throws Exception {
    Path f = dir.resolve("settings.json");
    Settings s = new Settings();
    s.vaults.add(new Settings.VaultEntry("C:/A"));
    s.openVaults.add("C:/A");
    s.openTabs.add(new Settings.TabEntry("C:/A", "n.html"));
    s.openTabs.add(new Settings.TabEntry(null, "broken"));
    s.activeTab = 7;
    s.theme = "neon";
    SettingsValidator.sanitize(s);
    assertEquals(1, s.openTabs.size());
    assertEquals(0, s.activeTab);
    assertEquals("system", s.theme);
    s.theme = "dark";
    new SettingsStore(f).save(s);
    Settings back = new SettingsStore(f).load(null);
    assertEquals("dark", back.theme);
    assertEquals("n.html", back.openTabs.get(0).note);
    assertEquals("C:/A", back.vaults.get(0).path);
  }

  @Test
  void invalidValuesAreSanitizedOnLoad() throws Exception {
    Path f = dir.resolve("settings.json");
    Files.writeString(f, "{\"schemaVersion\":1,\"autosaveDelayMs\":5,\"zoom\":40,\"appZoom\":4,\"activeProfile\":\"Nope\","
        + "\"shortcuts\":{\"save\":\"Shortcut+S\",\"newNote\":\"Shortcut+S\"},\"recognizer\":\"temporal\"}", StandardCharsets.UTF_8);
    Settings s = new SettingsStore(f).load(null);
    assertEquals(1500, s.autosaveDelayMs);
    assertEquals(1.0, s.zoom);
    assertEquals(1.0, s.appZoom);
    assertEquals("Work", s.activeProfile);
    assertEquals("kinematic", s.recognizer);
    assertEquals(Shortcuts.DEFAULTS, s.shortcuts);
    assertEquals(List.of(), SettingsValidator.validate(s));
  }

  @Test
  void kindMismatchIsRejected() {
    GestureProfile p = GestureProfile.work();
    p.bindings.get(Gestures.SCROLL).action = GestureAction.NEXT_NOTE;
    p.bindings.get(Gestures.SWIPE_LEFT).action = GestureAction.SCROLL;
    List<String> errors = SettingsValidator.validateProfile(p);
    assertEquals(2, errors.size(), errors.toString());
  }

  @Test
  void oppositeGesturesWithSameActionConflict() {
    GestureProfile p = GestureProfile.work();
    p.bindings.get(Gestures.SWIPE_RIGHT).action = GestureAction.NEXT_NOTE;
    assertTrue(SettingsValidator.validateProfile(p).stream().anyMatch(e -> e.contains("conflicting")));
    p.bindings.get(Gestures.SWIPE_RIGHT).enabled = false; // disabled -> no conflict
    assertEquals(List.of(), SettingsValidator.validateProfile(p));
  }

  @Test
  void duplicateAndInvalidShortcutsAreRejected() {
    Settings s = new Settings();
    s.shortcuts.put(Shortcuts.NEW_NOTE, "Ctrl+S");
    s.shortcuts.put(Shortcuts.HELP, "Ctrl+Nonsense+");
    List<String> errors = SettingsValidator.validateShortcuts(s.shortcuts);
    assertTrue(errors.stream().anyMatch(e -> e.contains("assigned to both")), errors.toString());
    assertTrue(errors.stream().anyMatch(e -> e.contains("invalid shortcut")), errors.toString());
  }

  @Test
  void profilesValidation() {
    List<GestureProfile> ps = GestureProfile.defaults();
    assertEquals(List.of(), SettingsValidator.validateProfiles(ps, "Work"));
    assertFalse(SettingsValidator.validateProfiles(ps, "Missing").isEmpty());
    ps.add(GestureProfile.work());
    assertTrue(SettingsValidator.validateProfiles(ps, "Work").stream().anyMatch(e -> e.contains("duplicate")));
  }

  @Test
  void builtInProfilesDifferAsDocumented() {
    assertFalse(GestureProfile.study().bindings.get(Gestures.SWIPE_LEFT).enabled);
    assertFalse(GestureProfile.presentation().bindings.get(Gestures.SCROLL).enabled);
    assertEquals(1200, GestureProfile.presentation().bindings.get(Gestures.SWIPE_LEFT).cooldownMs);
  }
}
