package skrib.notes;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import skrib.app.AtomicFiles;

/** File-name rules for notes and folders inside a vault. */
public final class NoteFiles {
  public static final Set<String> NOTE_EXTENSIONS = Set.of(".html", ".htm", ".txt");
  private static final Pattern ILLEGAL = Pattern.compile("[\\\\/:*?\"<>|\\x00-\\x1F]");
  private static final Set<String> RESERVED = Set.of(
      "CON", "PRN", "AUX", "NUL", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
      "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9");

  private NoteFiles() {}

  public static boolean isNote(Path p) {
    String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
    return NOTE_EXTENSIONS.stream().anyMatch(n::endsWith);
  }

  /** Hidden from the tree: dot-files (incl. our temp files) and OS clutter. */
  public static boolean isHidden(Path p) {
    String n = p.getFileName().toString();
    return n.startsWith(".") || AtomicFiles.isTempFile(p) || n.equalsIgnoreCase("desktop.ini") || n.equalsIgnoreCase("Thumbs.db");
  }

  /**
   * Validate a user-supplied name for a new note or folder. Returns an error message, or empty
   * if valid. Rejects path separators and ".." so a name can never escape the target folder.
   */
  public static Optional<String> validateName(String name) {
    if (name == null || name.isBlank()) return Optional.of("Name must not be empty.");
    String t = name.trim();
    if (t.length() > 200) return Optional.of("Name is too long (max 200 characters).");
    if (ILLEGAL.matcher(t).find()) return Optional.of("Name must not contain \\ / : * ? \" < > | or control characters.");
    if (t.equals(".") || t.equals("..") || t.endsWith(".") ) return Optional.of("Name must not be '.' or '..' or end with a dot.");
    String base = t.contains(".") ? t.substring(0, t.indexOf('.')) : t;
    if (RESERVED.contains(base.toUpperCase(Locale.ROOT))) return Optional.of("'" + base + "' is a reserved name on Windows.");
    return Optional.empty();
  }

  /** Append .html unless the name already has a supported note extension. */
  public static String withNoteExtension(String name) {
    String t = name.trim();
    String lower = t.toLowerCase(Locale.ROOT);
    return NOTE_EXTENSIONS.stream().anyMatch(lower::endsWith) ? t : t + ".html";
  }

  /** True if {@code child} is inside {@code root} after normalisation (no traversal). */
  public static boolean isInside(Path root, Path child) {
    Path r = root.toAbsolutePath().normalize();
    Path c = child.toAbsolutePath().normalize();
    return c.startsWith(r) && !c.equals(r);
  }

  /** A non-existing sibling name: "name.ext", "name (1).ext", "name (2).ext", ... */
  public static Path uniqueSibling(Path desired) {
    if (!desired.toFile().exists()) return desired;
    String file = desired.getFileName().toString();
    int dot = file.lastIndexOf('.');
    String stem = dot > 0 ? file.substring(0, dot) : file;
    String ext = dot > 0 ? file.substring(dot) : "";
    for (int i = 1; i < 10_000; i++) {
      Path p = desired.resolveSibling(stem + " (" + i + ")" + ext);
      if (!p.toFile().exists()) return p;
    }
    throw new IllegalStateException("no free name for " + file);
  }
}
