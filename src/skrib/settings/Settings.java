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

  // ---- workspace (schema 2): several vaults can be open at once
  /** Known vaults (open and recently closed), with per-vault navigation state. */
  public List<VaultEntry> vaults = new ArrayList<>();
  /** Paths of the vaults open in the workspace, in sidebar order. */
  public List<String> openVaults = new ArrayList<>();
  public String activeVault;
  /** Session: open tabs and the selected tab, restored at startup. */
  public List<TabEntry> openTabs = new ArrayList<>();
  public int activeTab = -1;
  /** light | dark | system */
  public String theme = "system";
  /** vault | all */
  public String searchScope = "vault";
  public double sidebarDivider = 0.24;

  public static class VaultEntry {
    public String path;
    public String name;               // display name override (null = folder name)
    public List<String> expanded = new ArrayList<>(); // folders expanded in the tree (relative, '/')
    public String selected;           // last selected item (relative, '/')
    public Map<String, GraphPosition> graphPositions = new LinkedHashMap<>();

    public VaultEntry() {}

    public VaultEntry(String path) { this.path = path; }
  }

  public record GraphPosition(double x, double y) {}

  public static class TabEntry {
    public String vault;  // vault path
    public String note;   // note path relative to the vault, '/'

    public TabEntry() {}

    public TabEntry(String vault, String note) {
      this.vault = vault;
      this.note = note;
    }
  }

  // ---- notes
  /** Schema 1 single vault. Kept in sync with the active vault so older Skrib versions still open it. */
  public String vaultPath;
  public boolean autosave = false;
  public int autosaveDelayMs = 1500;
  public int backupsPerNote = 20;
  public int backupMinIntervalSec = 120;
  public String sortMode = "NAME"; // NAME | NAME_DESC | MODIFIED
  /** Recently opened notes across all vaults (absolute paths, newest first). */
  public List<String> recentNotes = new ArrayList<>();
  /** Favourites (absolute paths). */
  public List<String> pinnedNotes = new ArrayList<>();

  // ---- view / accessibility
  public static final double MIN_APP_ZOOM = 0.75;
  public static final double MAX_APP_ZOOM = 1.5;
  public double appZoom = 1.0;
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
