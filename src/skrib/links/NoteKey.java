package skrib.links;

import java.util.Locale;
import java.util.Objects;

/**
 * Identity of a note inside an open vault: the vault id (see {@link VaultMeta#identity}) plus the
 * vault-relative path with '/' separators, including the file extension.
 *
 * <p>Equality and hashing are case-insensitive (Windows file names are), while the original case
 * is preserved for display. Instances are immutable and safe to share between threads.
 */
public record NoteKey(String vaultId, String relPath) implements Comparable<NoteKey> {
  public NoteKey {
    Objects.requireNonNull(vaultId, "vaultId");
    Objects.requireNonNull(relPath, "relPath");
    relPath = normalize(relPath);
  }

  /** '/' separators, no leading "./" or '/'. */
  public static String normalize(String rel) {
    String r = rel.replace('\\', '/');
    while (r.startsWith("./")) r = r.substring(2);
    while (r.startsWith("/")) r = r.substring(1);
    return r;
  }

  /** File name (last path segment). */
  public String fileName() {
    int i = relPath.lastIndexOf('/');
    return i < 0 ? relPath : relPath.substring(i + 1);
  }

  /** Note title: file name without the note extension. */
  public String title() {
    return skrib.notes.NoteFiles.title(fileName());
  }

  /** Folder part ("" for the vault root). */
  public String folder() {
    int i = relPath.lastIndexOf('/');
    return i < 0 ? "" : relPath.substring(0, i);
  }

  /** Path without the note extension, e.g. "Projects/Plan". */
  public String pathWithoutExtension() {
    String f = folder();
    return f.isEmpty() ? title() : f + "/" + title();
  }

  /** Stable string id, e.g. for graph nodes and session files (lower-cased). */
  public String id() {
    return vaultId.toLowerCase(Locale.ROOT) + "|" + relPath.toLowerCase(Locale.ROOT);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof NoteKey k && vaultId.equalsIgnoreCase(k.vaultId) && relPath.equalsIgnoreCase(k.relPath);
  }

  @Override
  public int hashCode() {
    return id().hashCode();
  }

  @Override
  public int compareTo(NoteKey o) {
    return id().compareTo(o.id());
  }

  @Override
  public String toString() {
    return vaultId + ":" + relPath;
  }
}
