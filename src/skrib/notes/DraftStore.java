package skrib.notes;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.logging.Logger;
import skrib.app.AtomicFiles;
import skrib.app.Log;

/**
 * Crash-recovery drafts of unsaved editor content, stored in the user profile
 * ({@code %APPDATA%\Skrib\drafts}), never inside a vault. One file per note, written atomically.
 * A draft is removed when the note is saved or its changes are explicitly discarded; drafts left
 * over at startup mean Skrib ended without resolving unsaved work and are offered for recovery.
 * Draft files contain note text (like backups) and are never logged.
 */
public final class DraftStore {
  private static final Logger LOG = Log.get(DraftStore.class);
  private static final Gson GSON = new Gson();
  public static final int SCHEMA = 1;

  public record Draft(Path note, Path vaultRoot, long savedAt, String content, Path draftFile) {}

  private final Path dir;

  public DraftStore(Path home) {
    this.dir = home.resolve("drafts");
  }

  public Path dir() { return dir; }

  static String fileName(Path note) {
    try {
      byte[] h = MessageDigest.getInstance("SHA-256").digest(note.toAbsolutePath().normalize().toString()
          .toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(h, 0, 16) + ".json";
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  public Path draftFile(Path note) {
    return dir.resolve(fileName(note));
  }

  public void write(Path note, Path vaultRoot, String content) throws IOException {
    Files.createDirectories(dir);
    JsonObject o = new JsonObject();
    o.addProperty("schema", SCHEMA);
    o.addProperty("note", note.toAbsolutePath().toString());
    o.addProperty("vault", vaultRoot == null ? "" : vaultRoot.toAbsolutePath().toString());
    o.addProperty("savedAt", System.currentTimeMillis());
    o.addProperty("content", content);
    AtomicFiles.writeString(draftFile(note), GSON.toJson(o));
  }

  public void delete(Path note) {
    try {
      Files.deleteIfExists(draftFile(note));
    } catch (IOException e) {
      LOG.warning("could not delete a recovery draft: " + e.getClass().getSimpleName());
    }
  }

  public void delete(Draft d) {
    try {
      Files.deleteIfExists(d.draftFile());
    } catch (IOException e) {
      LOG.warning("could not delete a recovery draft: " + e.getClass().getSimpleName());
    }
  }

  public boolean exists(Path note) {
    return Files.isRegularFile(draftFile(note));
  }

  /** All readable drafts, oldest first. Unreadable files are left in place (never deleted silently). */
  public List<Draft> list() {
    List<Draft> out = new ArrayList<>();
    if (!Files.isDirectory(dir)) return out;
    try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.json")) {
      for (Path f : ds) {
        try {
          JsonObject o = JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8)).getAsJsonObject();
          if (!o.has("note") || !o.has("content")) continue;
          String vault = o.has("vault") ? o.get("vault").getAsString() : "";
          out.add(new Draft(Paths.get(o.get("note").getAsString()), vault.isEmpty() ? null : Paths.get(vault),
              o.has("savedAt") ? o.get("savedAt").getAsLong() : 0L, o.get("content").getAsString(), f));
        } catch (IOException | RuntimeException e) {
          LOG.warning("unreadable recovery draft kept: " + f.getFileName());
        }
      }
    } catch (IOException e) {
      LOG.warning("cannot list recovery drafts: " + e.getClass().getSimpleName());
    }
    out.sort((a, b) -> Long.compare(a.savedAt(), b.savedAt()));
    return out;
  }
}
