package skrib.links;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import skrib.app.AtomicFiles;

/**
 * Per-vault metadata in {@code <vault>/.skrib/vault.json}: {@code {schemaVersion, id, name}}.
 *
 * <p>Identity rules: a vault's id is the UUID from {@code vault.json} if that file exists (it then
 * survives moving, syncing or renaming the folder); otherwise it is {@code "path:"} followed by the
 * lower-cased canonical path. {@link #read} and {@link #identity} never create anything; only
 * {@link #ensure} writes, and callers invoke it only when a feature actually needs persistent
 * per-vault data.
 */
public record VaultMeta(int schemaVersion, String id, String name) {
  public static final int SCHEMA_VERSION = 1;
  public static final String DIR = ".skrib";
  public static final String FILE = "vault.json";
  private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

  public static Path file(Path vault) {
    return vault.resolve(DIR).resolve(FILE);
  }

  /** Read existing metadata; empty if absent or unreadable (never creates files). */
  public static Optional<VaultMeta> read(Path vault) {
    Path f = file(vault);
    if (!Files.isRegularFile(f)) return Optional.empty();
    try {
      JsonObject o = GSON.fromJson(Files.readString(f, StandardCharsets.UTF_8), JsonObject.class);
      if (o == null || !o.has("id")) return Optional.empty();
      String id = o.get("id").getAsString().trim();
      if (id.isEmpty()) return Optional.empty();
      String name = o.has("name") ? o.get("name").getAsString() : vault.getFileName().toString();
      int v = o.has("schemaVersion") ? o.get("schemaVersion").getAsInt() : SCHEMA_VERSION;
      return Optional.of(new VaultMeta(v, id, name));
    } catch (IOException | JsonParseException | IllegalStateException | UnsupportedOperationException e) {
      return Optional.empty();
    }
  }

  /** Read or create (atomically) the metadata. Creates {@code .skrib/} on first use only. */
  public static synchronized VaultMeta ensure(Path vault, String name) throws IOException {
    Optional<VaultMeta> existing = read(vault);
    if (existing.isPresent()) return existing.get();
    VaultMeta m = new VaultMeta(SCHEMA_VERSION, UUID.randomUUID().toString(),
        name == null || name.isBlank() ? vault.getFileName().toString() : name);
    JsonObject o = new JsonObject();
    o.addProperty("schemaVersion", m.schemaVersion);
    o.addProperty("id", m.id);
    o.addProperty("name", m.name);
    AtomicFiles.writeString(file(vault), GSON.toJson(o));
    return m;
  }

  /** The vault id per the identity rules above (read-only). */
  public static String identity(Path vault) {
    return read(vault).map(VaultMeta::id).orElseGet(() -> "path:" + canonical(vault));
  }

  static String canonical(Path vault) {
    Path p;
    try {
      p = vault.toRealPath();
    } catch (IOException e) {
      p = vault.toAbsolutePath().normalize();
    }
    return p.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
  }
}
