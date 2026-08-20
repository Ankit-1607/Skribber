package skrib.settings;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.logging.Logger;
import skrib.app.AppInfo;
import skrib.app.AtomicFiles;
import skrib.app.Log;

/**
 * Loads and saves {@link Settings}.
 *
 * <ul>
 *   <li>Missing file: defaults, plus migration of the vault path from the pre-2.0 Java
 *       Preferences entry (passed in as {@code legacyVaultPath}).</li>
 *   <li>Corrupt file: preserved as {@code settings.json.corrupt-<timestamp>}, defaults used.</li>
 *   <li>Older schema: migrated forward; the original is kept as {@code settings.json.v<N>.bak}.</li>
 *   <li>Saving is atomic (temp file + rename).</li>
 * </ul>
 */
public final class SettingsStore {
  private static final Logger LOG = Log.get(SettingsStore.class);
  private static final Gson GSON = new GsonBuilder().setPrettyPrinting().serializeNulls().create();

  private final Path file;

  public SettingsStore(Path file) {
    this.file = file;
  }

  public Path file() { return file; }

  public Settings load(String legacyVaultPath) {
    Settings s;
    if (!Files.exists(file)) {
      s = new Settings();
      if (legacyVaultPath != null && !legacyVaultPath.isBlank()) {
        s.vaultPath = legacyVaultPath;
        LOG.info("migrated vault location from legacy preferences");
      }
      SettingsValidator.sanitize(s);
      return s;
    }
    try {
      String json = Files.readString(file, StandardCharsets.UTF_8);
      JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
      int version = obj.has("schemaVersion") ? obj.get("schemaVersion").getAsInt() : 0;
      if (version < AppInfo.SETTINGS_SCHEMA_VERSION) {
        backup(".v" + version + ".bak");
        migrate(obj, version);
      } else if (version > AppInfo.SETTINGS_SCHEMA_VERSION) {
        LOG.warning("settings written by a newer Skrib (schema " + version + "); keeping a backup");
        backup(".v" + version + ".bak");
      }
      s = GSON.fromJson(obj, Settings.class);
      if (s == null) s = new Settings();
      s.schemaVersion = AppInfo.SETTINGS_SCHEMA_VERSION;
    } catch (IOException | JsonParseException | IllegalStateException | ClassCastException e) {
      String suffix = ".corrupt-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
      backup(suffix);
      LOG.warning("settings file unreadable (" + e.getClass().getSimpleName() + "); preserved as *" + suffix + ", using defaults");
      s = new Settings();
      if (legacyVaultPath != null) s.vaultPath = legacyVaultPath;
    }
    List<String> fixes = SettingsValidator.sanitize(s);
    if (!fixes.isEmpty()) LOG.warning("settings repaired: " + String.join(", ", fixes));
    return s;
  }

  /** Schema migrations, one step at a time. v0 = unversioned file (treated like v1 fields). */
  static void migrate(JsonObject obj, int fromVersion) {
    int v = fromVersion;
    if (v < 1) {
      // v0 -> v1: no field renames; stamp the version
      v = 1;
    }
    if (v < 2) {
      // v1 -> v2: single vault -> multi-vault workspace. The previously selected vault becomes the
      // first (active) open vault and its most recent note the first restored tab. Nothing is dropped:
      // vaultPath, recentNotes and pinnedNotes keep their meaning.
      if (obj.has("vaultPath") && obj.get("vaultPath").isJsonPrimitive()) {
        String vp = obj.get("vaultPath").getAsString();
        if (!vp.isBlank()) {
          com.google.gson.JsonArray vaults = new com.google.gson.JsonArray();
          JsonObject entry = new JsonObject();
          entry.addProperty("path", vp);
          vaults.add(entry);
          obj.add("vaults", vaults);
          com.google.gson.JsonArray open = new com.google.gson.JsonArray();
          open.add(vp);
          obj.add("openVaults", open);
          obj.addProperty("activeVault", vp);
          if (obj.has("recentNotes") && obj.get("recentNotes").isJsonArray()) {
            for (var el : obj.getAsJsonArray("recentNotes")) {
              String note = el.getAsString();
              String rel = relativeTo(vp, note);
              if (rel != null) {
                com.google.gson.JsonArray tabs = new com.google.gson.JsonArray();
                JsonObject tab = new JsonObject();
                tab.addProperty("vault", vp);
                tab.addProperty("note", rel);
                tabs.add(tab);
                obj.add("openTabs", tabs);
                obj.addProperty("activeTab", 0);
                break;
              }
            }
          }
        }
      }
      v = 2;
    }
    obj.addProperty("schemaVersion", v);
  }

  /** {@code note} relative to {@code vault} with '/' separators, or null if it is not inside. */
  static String relativeTo(String vault, String note) {
    try {
      Path v = Path.of(vault).toAbsolutePath().normalize();
      Path n = Path.of(note).toAbsolutePath().normalize();
      if (!n.startsWith(v) || n.equals(v)) return null;
      return v.relativize(n).toString().replace('\\', '/');
    } catch (RuntimeException e) {
      return null;
    }
  }

  public synchronized void save(Settings s) throws IOException {
    s.schemaVersion = AppInfo.SETTINGS_SCHEMA_VERSION;
    AtomicFiles.writeString(file, GSON.toJson(s));
  }

  public static Settings deepCopy(Settings s) {
    return GSON.fromJson(GSON.toJson(s), Settings.class);
  }

  private void backup(String suffix) {
    try {
      Files.copy(file, file.resolveSibling(file.getFileName() + suffix), StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      LOG.warning("could not back up settings: " + e.getMessage());
    }
  }
}
