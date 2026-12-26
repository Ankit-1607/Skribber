package skrib.app;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import java.util.prefs.Preferences;
import skrib.notes.BackupManager;
import skrib.notes.NoteStore;
import skrib.settings.Settings;
import skrib.settings.SettingsStore;

/**
 * Application-wide services, created once at start-up.
 *
 * <p>Thread ownership: {@link #io()} is a single-threaded executor that owns ALL note and
 * settings disk I/O, so writes are serialised in submission order and never run on the JavaFX
 * Application Thread.
 */
public final class AppContext {
  private static final Logger LOG = Log.get(AppContext.class);
  /** Pre-2.0 builds stored the vault path here (Preferences node of the controller class). */
  static final String LEGACY_PREF_NODE = "/application";
  static final String LEGACY_PREF_KEY = "storageDirectoryPath";

  private final AppPaths paths;
  private final SettingsStore settingsStore;
  private volatile Settings settings;
  private final ExecutorService io;
  private volatile NoteStore noteStore;

  public AppContext(AppPaths paths) {
    this.paths = paths;
    try {
      paths.ensureDirectories();
    } catch (IOException e) {
      // fall through: individual operations report their own errors
    }
    this.settingsStore = new SettingsStore(paths.settingsFile());
    this.settings = settingsStore.load(legacyVaultPath());
    Log.configure(paths, settings.logRetentionDays);
    this.io = Executors.newSingleThreadExecutor(r -> {
      Thread t = new Thread(r, "skrib-io");
      t.setDaemon(false); // pending saves must complete before the JVM exits
      return t;
    });
    rebuildNoteStore();
    LOG.info("Skrib " + AppInfo.version() + " starting (java " + System.getProperty("java.version")
        + ", dev=" + AppInfo.isDevMode() + ")");
  }

  static String legacyVaultPath() {
    try {
      return Preferences.userRoot().node(LEGACY_PREF_NODE).get(LEGACY_PREF_KEY, null);
    } catch (SecurityException | IllegalStateException e) {
      return null;
    }
  }

  public void rebuildNoteStore() {
    Settings s = settings;
    noteStore = new NoteStore(new BackupManager(paths.backupsDir(), s.backupsPerNote, s.backupMinIntervalSec * 1000L));
  }

  public AppPaths paths() { return paths; }
  public Settings settings() { return settings; }
  public NoteStore notes() { return noteStore; }
  public ExecutorService io() { return io; }

  public void replaceSettings(Settings s) {
    settings = s;
    rebuildNoteStore();
    saveSettingsAsync();
  }

  /** Persist settings on the I/O thread (never blocks the UI). */
  public void saveSettingsAsync() {
    Settings snapshot = SettingsStore.deepCopy(settings);
    io.execute(() -> {
      try {
        settingsStore.save(snapshot);
      } catch (IOException e) {
        LOG.warning("could not save settings: " + e.getMessage());
      }
    });
  }

  /** Flush pending I/O (saves) before exit. */
  public void shutdown() {
    io.shutdown();
    try {
      if (!io.awaitTermination(10, TimeUnit.SECONDS)) LOG.warning("I/O did not finish within 10 s");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
