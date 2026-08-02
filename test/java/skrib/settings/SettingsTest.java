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
    s.activeProfile = "Study";
    s.profiles.get(0).bindings.get(Gestures.SWIPE_LEFT).cooldownMs = 900;
    store.save(s);
    Settings back = store.load(null);
    assertTrue(back.autosave);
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
    assertEquals(1, s.schemaVersion);
  }

  @Test
  void invalidValuesAreSanitizedOnLoad() throws Exception {
    Path f = dir.resolve("settings.json");
    Files.writeString(f, "{\"schemaVersion\":1,\"autosaveDelayMs\":5,\"zoom\":40,\"activeProfile\":\"Nope\","
        + "\"shortcuts\":{\"save\":\"Shortcut+S\",\"newNote\":\"Shortcut+S\"},\"recognizer\":\"temporal\"}", StandardCharsets.UTF_8);
    Settings s = new SettingsStore(f).load(null);
    assertEquals(1500, s.autosaveDelayMs);
    assertEquals(1.0, s.zoom);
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
