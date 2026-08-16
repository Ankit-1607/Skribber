package skrib.settings;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import skrib.app.AppInfo;

/**
 * User settings persisted as JSON in the per-user app directory. Every field has a safe default
 * so a missing / partial / older file always yields a usable configuration (see SettingsStore).
 */
public class Settings {
  public int schemaVersion = AppInfo.SETTINGS_SCHEMA_VERSION;

  // ---- notes
  public String vaultPath;
  public boolean autosave = false;
  public int autosaveDelayMs = 1500;
  public int backupsPerNote = 20;
  public int backupMinIntervalSec = 120;
  public String sortMode = "NAME"; // NAME | NAME_DESC | MODIFIED
  public List<String> recentNotes = new ArrayList<>();
  public List<String> pinnedNotes = new ArrayList<>();

  // ---- view / accessibility
  public double zoom = 1.0;
  public boolean reducedMotion = false;
  public boolean showNotesList = true;
  public Map<String, String> shortcuts = new LinkedHashMap<>(Shortcuts.DEFAULTS);

  // ---- gestures
  public boolean onboardingDone = false;
  public String activeProfile = "Work";
  public List<GestureProfile> profiles = GestureProfile.defaults();
  public int scrollMaxSpeedPx = 900;
  public String preferredHand = "any"; // any | left | right
  public int cameraIndex = 0;
  /** Preview/overlay only: show a selfie (mirror) view. Recognition and labels never depend on it. */
  public boolean mirrorCamera = true;
  /** The camera driver itself delivers mirrored frames (rare; corrects physical left/right). */
  public boolean cameraSourceMirrored = false;
  public String recognizer = "kinematic"; // kinematic | temporal | legacy_static
  public String recognizerModel = "";
  public boolean debugOverlay = false;

  // ---- worker / runtime
  /** Optional explicit Python interpreter for development mode. */
  public String pythonPath = "";
  public int workerMaxRestarts = 3;

  // ---- privacy
  public int logRetentionDays = 14;

  public GestureProfile activeProfile() {
    for (GestureProfile p : profiles) {
      if (p.name.equals(activeProfile)) return p;
    }
    return profiles.isEmpty() ? GestureProfile.work() : profiles.get(0);
  }

  public GestureProfile profile(String name) {
    for (GestureProfile p : profiles) {
      if (p.name.equals(name)) return p;
    }
    return null;
  }
}
