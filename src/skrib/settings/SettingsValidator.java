package skrib.settings;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javafx.scene.input.KeyCombination;
import skrib.gesture.GestureAction;
import skrib.gesture.Gestures;

/**
 * Validates settings. {@link #validate} reports every problem (used by the Settings dialog before
 * saving); {@link #sanitize} repairs a loaded file in place so a bad value never stops the app
 * from starting.
 */
public final class SettingsValidator {
  private static final Map<String, String> OPPOSITE = Map.of(
      Gestures.SWIPE_LEFT, Gestures.SWIPE_RIGHT,
      Gestures.NEXT_NOTE, Gestures.PREV_NOTE,
      Gestures.ZOOM_IN, Gestures.ZOOM_OUT);
  public static final List<String> RECOGNIZERS = List.of("kinematic", "pose_controls", "temporal", "legacy_static");

  private SettingsValidator() {}

  public static boolean requiresRecognizerModel(String recognizer) {
    return "temporal".equals(recognizer) || "legacy_static".equals(recognizer);
  }

  public static List<String> validate(Settings s) {
    List<String> p = new ArrayList<>();
    range(p, "autosaveDelayMs", s.autosaveDelayMs, 250, 60_000);
    range(p, "backupsPerNote", s.backupsPerNote, 0, 500);
    range(p, "backupMinIntervalSec", s.backupMinIntervalSec, 0, 86_400);
    range(p, "scrollMaxSpeedPx", s.scrollMaxSpeedPx, 50, 5000);
    range(p, "cameraIndex", s.cameraIndex, 0, 16);
    range(p, "workerMaxRestarts", s.workerMaxRestarts, 0, 20);
    range(p, "logRetentionDays", s.logRetentionDays, 0, 3650);
    if (s.zoom < 0.25 || s.zoom > 5.0) p.add("zoom must be between 0.25 and 5.0");
    if (!validAppZoom(s.appZoom)) p.add("appZoom must be between " + Settings.MIN_APP_ZOOM + " and " + Settings.MAX_APP_ZOOM);
    if (!Set.of("NAME", "NAME_DESC", "MODIFIED").contains(s.sortMode)) p.add("sortMode must be NAME, NAME_DESC or MODIFIED");
    if (!Set.of("any", "left", "right").contains(s.preferredHand)) p.add("preferredHand must be any, left or right");
    if (s.recognizer == null || !RECOGNIZERS.contains(s.recognizer)) p.add("recognizer must be " + String.join(", ", RECOGNIZERS));
    if (requiresRecognizerModel(s.recognizer) && (s.recognizerModel == null || s.recognizerModel.isBlank())) {
      p.add("recognizer '" + s.recognizer + "' requires a model file");
    }

    p.addAll(validateProfiles(s.profiles, s.activeProfile));
    p.addAll(validateShortcuts(s.shortcuts));
    return p;
  }

  private static boolean validAppZoom(double zoom) {
    return zoom >= Settings.MIN_APP_ZOOM && zoom <= Settings.MAX_APP_ZOOM;
  }

  public static List<String> validateProfiles(List<GestureProfile> profiles, String active) {
    List<String> p = new ArrayList<>();
    if (profiles == null || profiles.isEmpty()) {
      p.add("at least one gesture profile is required");
      return p;
    }
    Set<String> names = new HashSet<>();
    for (GestureProfile prof : profiles) {
      if (prof.name == null || prof.name.isBlank()) p.add("profile names must not be empty");
      else if (!names.add(prof.name)) p.add("duplicate profile name '" + prof.name + "'");
      p.addAll(validateProfile(prof));
    }
    if (!names.contains(active)) p.add("active profile '" + active + "' does not exist");
    return p;
  }

  public static List<String> validateProfile(GestureProfile prof) {
    List<String> p = new ArrayList<>();
    String n = prof.name;
    if (prof.sensitivity < 0.5 || prof.sensitivity > 2.0) p.add(n + ": sensitivity must be between 0.5 and 2.0");
    if (prof.bindings == null) {
      p.add(n + ": bindings missing");
      return p;
    }
    for (Map.Entry<String, GestureProfile.Binding> e : prof.bindings.entrySet()) {
      String g = e.getKey();
      GestureProfile.Binding b = e.getValue();
      Gestures.Info info = Gestures.info(g);
      if (info == null) {
        p.add(n + ": unknown gesture '" + g + "'");
        continue;
      }
      if (b == null || b.action == null) {
        p.add(n + ": gesture '" + g + "' has no action");
        continue;
      }
      if (b.action != GestureAction.NONE && b.action.kind() != info.kind()) {
        p.add(n + ": " + info.label() + " is a " + info.kind().name().toLowerCase()
            + " gesture and cannot trigger '" + b.action.label() + "'");
      }
      if (b.cooldownMs != null && (b.cooldownMs < 0 || b.cooldownMs > 10_000)) {
        p.add(n + ": cooldown for " + info.label() + " must be 0..10000 ms");
      }
    }
    // conflicting commands: opposite gestures that do the same thing
    for (Map.Entry<String, String> e : OPPOSITE.entrySet()) {
      GestureProfile.Binding a = prof.bindings.get(e.getKey());
      GestureProfile.Binding b = prof.bindings.get(e.getValue());
      if (a != null && b != null && a.enabled && b.enabled && a.action != null
          && a.action != GestureAction.NONE && a.action == b.action) {
        p.add(n + ": " + Gestures.info(e.getKey()).label() + " and " + Gestures.info(e.getValue()).label()
            + " both trigger '" + a.action.label() + "' (conflicting directions)");
      }
    }
    return p;
  }

  public static List<String> validateShortcuts(Map<String, String> shortcuts) {
    List<String> p = new ArrayList<>();
    if (shortcuts == null) return p;
    Map<String, String> seen = new HashMap<>();
    for (Map.Entry<String, String> e : shortcuts.entrySet()) {
      if (!Shortcuts.DEFAULTS.containsKey(e.getKey())) {
        p.add("unknown shortcut command '" + e.getKey() + "'");
        continue;
      }
      String combo = e.getValue();
      if (combo == null || combo.isBlank()) continue; // unbound is allowed
      String normalized;
      try {
        normalized = canonical(KeyCombination.valueOf(combo).getName());
      } catch (RuntimeException ex) {
        p.add("invalid shortcut for " + Shortcuts.LABELS.get(e.getKey()) + ": '" + combo + "'");
        continue;
      }
      String prev = seen.putIfAbsent(normalized, e.getKey());
      if (prev != null) {
        p.add("shortcut '" + combo + "' is assigned to both " + Shortcuts.LABELS.get(prev) + " and "
            + Shortcuts.LABELS.get(e.getKey()));
      }
    }
    return p;
  }

  /** "Shortcut" means Ctrl on Windows/Linux and Meta on macOS: compare the physical keys. */
  static String canonical(String name) {
    boolean mac = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("mac");
    return name.replace("Shortcut", mac ? "Meta" : "Ctrl");
  }

  /** Repair invalid values in place, returning a description of every repair. */
  public static List<String> sanitize(Settings s) {
    List<String> fixes = new ArrayList<>();
    Settings d = new Settings();
    if (s.autosaveDelayMs < 250 || s.autosaveDelayMs > 60_000) { s.autosaveDelayMs = d.autosaveDelayMs; fixes.add("autosaveDelayMs reset"); }
    if (s.backupsPerNote < 0 || s.backupsPerNote > 500) { s.backupsPerNote = d.backupsPerNote; fixes.add("backupsPerNote reset"); }
    if (s.backupMinIntervalSec < 0 || s.backupMinIntervalSec > 86_400) { s.backupMinIntervalSec = d.backupMinIntervalSec; fixes.add("backupMinIntervalSec reset"); }
    if (s.scrollMaxSpeedPx < 50 || s.scrollMaxSpeedPx > 5000) { s.scrollMaxSpeedPx = d.scrollMaxSpeedPx; fixes.add("scrollMaxSpeedPx reset"); }
    if (s.cameraIndex < 0 || s.cameraIndex > 16) { s.cameraIndex = 0; fixes.add("cameraIndex reset"); }
    if (s.workerMaxRestarts < 0 || s.workerMaxRestarts > 20) { s.workerMaxRestarts = d.workerMaxRestarts; fixes.add("workerMaxRestarts reset"); }
    if (s.logRetentionDays < 0 || s.logRetentionDays > 3650) { s.logRetentionDays = d.logRetentionDays; fixes.add("logRetentionDays reset"); }
    if (s.zoom < 0.25 || s.zoom > 5.0) { s.zoom = 1.0; fixes.add("zoom reset"); }
    if (!validAppZoom(s.appZoom)) { s.appZoom = 1.0; fixes.add("appZoom reset"); }
    if (!Set.of("NAME", "NAME_DESC", "MODIFIED").contains(s.sortMode)) { s.sortMode = "NAME"; fixes.add("sortMode reset"); }
    if (!Set.of("any", "left", "right").contains(s.preferredHand)) { s.preferredHand = "any"; fixes.add("preferredHand reset"); }
    if (s.recognizer == null || !RECOGNIZERS.contains(s.recognizer)
        || (requiresRecognizerModel(s.recognizer) && (s.recognizerModel == null || s.recognizerModel.isBlank()))) {
      s.recognizer = "kinematic";
      fixes.add("recognizer reset to kinematic");
    }
    // workspace (schema 2)
    if (s.vaults == null) s.vaults = new ArrayList<>();
    s.vaults.removeIf(v -> v == null || v.path == null || v.path.isBlank());
    for (Settings.VaultEntry v : s.vaults) {
      if (v.expanded == null) v.expanded = new ArrayList<>();
      if (v.graphPositions == null) v.graphPositions = new java.util.LinkedHashMap<>();
      v.graphPositions.values().removeIf(p -> p == null || !Double.isFinite(p.x()) || !Double.isFinite(p.y()));
    }
    if (s.openVaults == null) s.openVaults = new ArrayList<>();
    s.openVaults.removeIf(p -> p == null || p.isBlank());
    if (s.openTabs == null) s.openTabs = new ArrayList<>();
    s.openTabs.removeIf(t -> t == null || t.vault == null || t.note == null || t.note.isBlank());
    if (s.vaultPath != null && !s.vaultPath.isBlank() && s.vaults.isEmpty() && s.openVaults.isEmpty()) {
      // legacy single-vault value (pre-2.0 Preferences import or a hand-written file)
      s.vaults.add(new Settings.VaultEntry(s.vaultPath));
      s.openVaults.add(s.vaultPath);
      s.activeVault = s.vaultPath;
      fixes.add("legacy vault added to workspace");
    }
    if (s.activeTab < -1 || s.activeTab >= s.openTabs.size()) s.activeTab = s.openTabs.isEmpty() ? -1 : 0;
    if (!Set.of("light", "dark", "system").contains(s.theme)) { s.theme = "system"; fixes.add("theme reset"); }
    if (!Set.of("vault", "all").contains(s.searchScope)) s.searchScope = "vault";
    if (!(s.sidebarDivider > 0.05 && s.sidebarDivider < 0.8)) s.sidebarDivider = d.sidebarDivider;
    if (s.recentNotes == null) s.recentNotes = new ArrayList<>();
    if (s.pinnedNotes == null) s.pinnedNotes = new ArrayList<>();
    if (s.pythonPath == null) s.pythonPath = "";
    if (s.recognizerModel == null) s.recognizerModel = "";
    // shortcuts: fill missing defaults, drop invalid/duplicate entries
    if (s.shortcuts == null) s.shortcuts = new java.util.LinkedHashMap<>();
    s.shortcuts.keySet().removeIf(k -> !Shortcuts.DEFAULTS.containsKey(k));
    if (s.shortcuts.remove(Shortcuts.ZOOM_RESET, "Shortcut+Digit0")) {
      fixes.add("legacy reset zoom shortcut replaced");
    }
    // New commands (added in a later version) get their default only if that key combination is
    // still free, so a user's customised shortcuts are never reset by an upgrade.
    for (Map.Entry<String, String> def : Shortcuts.DEFAULTS.entrySet()) {
      if (s.shortcuts.containsKey(def.getKey())) continue;
      Map<String, String> trial = new java.util.LinkedHashMap<>(s.shortcuts);
      trial.put(def.getKey(), def.getValue());
      boolean free = validateShortcuts(trial).size() <= validateShortcuts(s.shortcuts).size();
      s.shortcuts.put(def.getKey(), free ? def.getValue() : "");
      if (!free) fixes.add("default shortcut for " + def.getKey() + " left unassigned (key already used)");
    }
    if (!validateShortcuts(s.shortcuts).isEmpty()) {
      s.shortcuts = new java.util.LinkedHashMap<>(Shortcuts.DEFAULTS);
      fixes.add("shortcuts reset to defaults");
    }
    // profiles: drop invalid ones, guarantee at least one and a valid active profile
    if (s.profiles == null) s.profiles = new ArrayList<>();
    Set<String> names = new HashSet<>();
    s.profiles.removeIf(pr -> {
      boolean bad = pr == null || pr.name == null || pr.name.isBlank() || !names.add(pr.name) || !validateProfile(pr).isEmpty();
      if (bad) fixes.add("removed invalid profile " + (pr == null ? "null" : pr.name));
      return bad;
    });
    if (s.profiles.isEmpty()) { s.profiles = GestureProfile.defaults(); fixes.add("profiles reset to defaults"); }
    for (GestureProfile pr : s.profiles) {
      // add gestures introduced by newer versions with their default binding
      GestureProfile.work().bindings.forEach((g, b) -> pr.bindings.putIfAbsent(g, b));
    }
    if (s.profile(s.activeProfile) == null) { s.activeProfile = s.profiles.get(0).name; fixes.add("active profile reset"); }
    return fixes;
  }

  private static void range(List<String> p, String name, int v, int lo, int hi) {
    if (v < lo || v > hi) p.add(name + " must be between " + lo + " and " + hi + " (was " + v + ")");
  }
}
