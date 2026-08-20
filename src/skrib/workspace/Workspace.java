package skrib.workspace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * The set of vaults open at the same time (pure model, no JavaFX, FX-thread confined by the UI).
 *
 * <p>Identity: a vault is identified by its canonical path ({@link #canonical}) compared
 * case-insensitively on Windows, so the same folder reached through a different spelling, a
 * relative path, "..", a junction or a symbolic link is never opened twice. Overlapping vaults
 * (one folder inside another open vault) are refused because their notes would be indexed twice
 * and note identity would become ambiguous. Closing a vault only removes it from the workspace -
 * its folder is never modified or deleted.
 */
public final class Workspace {

  public enum Status {
    AVAILABLE("Available"),
    READ_ONLY("Read-only"),
    MISSING("Folder not found"),
    INACCESSIBLE("Folder cannot be read");

    public final String label;

    Status(String label) { this.label = label; }

    public boolean usable() { return this == AVAILABLE || this == READ_ONLY; }
  }

  /** An open vault. */
  public static final class Vault {
    private Path root;
    private String key;
    private String name;
    private Status status;

    Vault(Path root, String name, Status status) {
      relocate(root);
      this.name = name;
      this.status = status;
    }

    private void relocate(Path newRoot) {
      this.root = newRoot;
      this.key = Workspace.key(newRoot);
    }

    public Path root() { return root; }

    /** Stable comparison key (canonical path, lower-cased on Windows). */
    public String key() { return key; }

    public String name() { return name != null ? name : defaultName(root); }

    public boolean hasCustomName() { return name != null; }

    public void rename(String displayName) {
      this.name = displayName == null || displayName.isBlank() ? null : displayName.strip();
    }

    public Status status() { return status; }

    public boolean contains(Path path) {
      Path c = canonical(path);
      return isInside(root, c) && !Workspace.key(c).equals(key);
    }

    @Override public String toString() { return name() + " (" + root + ")"; }
  }

  /** Outcome of {@link #open}. */
  public sealed interface OpenResult permits Opened, AlreadyOpen, Overlaps, Unavailable {}

  public record Opened(Vault vault) implements OpenResult {}

  public record AlreadyOpen(Vault vault) implements OpenResult {}

  /** {@code nestedInExisting}: the new folder is inside {@code other}; otherwise it contains it. */
  public record Overlaps(Vault other, boolean nestedInExisting) implements OpenResult {}

  public record Unavailable(Path path, Status status) implements OpenResult {}

  private final List<Vault> vaults = new ArrayList<>();
  private Vault active;

  public List<Vault> vaults() { return Collections.unmodifiableList(vaults); }

  public Optional<Vault> active() { return Optional.ofNullable(active); }

  public void setActive(Vault v) {
    if (v != null && !vaults.contains(v)) throw new IllegalArgumentException("not open: " + v);
    active = v;
  }

  /** Open a folder as a vault (user action). Refuses duplicates, overlaps and unusable folders. */
  public OpenResult open(Path folder, String displayName) {
    Path root = canonical(folder);
    Status st = probe(root);
    if (!st.usable()) return new Unavailable(root, st);
    Optional<OpenResult> conflict = conflict(root);
    if (conflict.isPresent()) return conflict.get();
    Vault v = new Vault(root, displayName, st);
    vaults.add(v);
    if (active == null) active = v;
    return new Opened(v);
  }

  /**
   * Restore a vault from the saved session. Unlike {@link #open}, a missing or unreadable folder is
   * kept (with its status) so the user can locate or remove it explicitly instead of it silently
   * disappearing. Duplicates and overlaps are still refused.
   */
  public OpenResult restore(Path folder, String displayName) {
    Path root = canonical(folder);
    Optional<OpenResult> conflict = conflict(root);
    if (conflict.isPresent()) return conflict.get();
    Vault v = new Vault(root, displayName, probe(root));
    vaults.add(v);
    if (active == null && v.status.usable()) active = v;
    return new Opened(v);
  }

  private Optional<OpenResult> conflict(Path root) {
    String k = key(root);
    for (Vault v : vaults) {
      if (v.key.equals(k)) return Optional.of(new AlreadyOpen(v));
    }
    for (Vault v : vaults) {
      if (isInside(v.root, root)) return Optional.of(new Overlaps(v, true));
      if (isInside(root, v.root)) return Optional.of(new Overlaps(v, false));
    }
    return Optional.empty();
  }

  /** Remove a vault from the workspace. Never touches the folder. Returns the new active vault. */
  public Optional<Vault> close(Vault v) {
    int i = vaults.indexOf(v);
    if (i < 0) return active();
    vaults.remove(i);
    if (active == v) {
      active = vaults.stream().filter(x -> x.status.usable()).findFirst().orElse(vaults.isEmpty() ? null : vaults.get(0));
    }
    return active();
  }

  /** Point a missing/moved vault at its new location (keeps its position and display name). */
  public OpenResult relocate(Vault v, Path newFolder) {
    Path root = canonical(newFolder);
    Status st = probe(root);
    if (!st.usable()) return new Unavailable(root, st);
    int idx = vaults.indexOf(v);
    vaults.remove(v);
    Optional<OpenResult> conflict = conflict(root);
    vaults.add(Math.max(0, idx), v);
    if (conflict.isPresent()) return conflict.get();
    v.relocate(root);
    v.status = st;
    return new Opened(v);
  }

  public void move(Vault v, int newIndex) {
    if (!vaults.remove(v)) return;
    vaults.add(Math.max(0, Math.min(newIndex, vaults.size())), v);
  }

  /** Re-check every vault's folder (e.g. after an I/O error or when the window regains focus). */
  public List<Vault> refreshStatus() {
    List<Vault> changed = new ArrayList<>();
    for (Vault v : vaults) {
      Status st = probe(v.root);
      if (st != v.status) {
        v.status = st;
        changed.add(v);
      }
    }
    return changed;
  }

  public Optional<Vault> byKey(String key) {
    return vaults.stream().filter(v -> v.key.equals(key)).findFirst();
  }

  public Optional<Vault> byPath(Path folder) {
    return byKey(key(canonical(folder)));
  }

  /** The open vault containing {@code path} (note or folder), if any. */
  public Optional<Vault> vaultFor(Path path) {
    Path c = canonical(path);
    return vaults.stream().filter(v -> isInside(v.root, c) || v.key.equals(key(c))).findFirst();
  }

  /** Case-insensitive match of a vault's display name (used by cross-vault links). */
  public Optional<Vault> byName(String name) {
    if (name == null) return Optional.empty();
    String n = name.strip().toLowerCase(Locale.ROOT);
    return vaults.stream().filter(v -> v.name().toLowerCase(Locale.ROOT).equals(n)).findFirst();
  }

  // ------------------------------------------------------------------ identity helpers
  /**
   * Canonical form: {@link Path#toRealPath} when the folder exists (resolves links, junctions,
   * 8.3 short names and the on-disk letter case); otherwise the absolute, normalised path.
   */
  public static Path canonical(Path p) {
    Path abs = p.toAbsolutePath().normalize();
    try {
      return abs.toRealPath();
    } catch (IOException | SecurityException e) {
      // missing: canonicalise the longest existing parent so case/links still match later
      Path parent = abs.getParent();
      if (parent != null && !parent.equals(abs)) {
        Path cp = canonical(parent);
        return cp.resolve(abs.getFileName().toString());
      }
      return abs;
    }
  }

  public static String key(Path canonical) {
    String s = canonical.toString();
    return WINDOWS ? s.toLowerCase(Locale.ROOT) : s;
  }

  /** True if {@code child} is strictly inside {@code root} (both canonical). */
  public static boolean isInside(Path root, Path child) {
    String r = key(root);
    String c = key(child);
    String sep = root.getFileSystem().getSeparator();
    String rs = r.endsWith(sep) ? r : r + sep;
    return c.startsWith(rs) && c.length() > rs.length();
  }

  public static Status probe(Path root) {
    try {
      if (!Files.exists(root)) return Status.MISSING;
      if (!Files.isDirectory(root) || !Files.isReadable(root)) return Status.INACCESSIBLE;
      try (var s = Files.list(root)) {
        Objects.requireNonNull(s.findFirst());
      }
      return Files.isWritable(root) ? Status.AVAILABLE : Status.READ_ONLY;
    } catch (IOException | SecurityException | java.io.UncheckedIOException e) {
      return Status.INACCESSIBLE;
    }
  }

  static String defaultName(Path root) {
    Path f = root.getFileName();
    return f != null ? f.toString() : root.toString();
  }

  private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
}
