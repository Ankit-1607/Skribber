package skrib.notes;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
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

  /** Default title suggested by File › New Skrib. */
  public static final String DEFAULT_TITLE = "New Skrib";

  /** File name without a note extension ("a.b.html" -> "a.b"); other names are returned unchanged. */
  public static String title(String fileName) {
    String lower = fileName.toLowerCase(Locale.ROOT);
    for (String ext : NOTE_EXTENSIONS) {
      if (lower.endsWith(ext)) return fileName.substring(0, fileName.length() - ext.length());
    }
    return fileName;
  }

  /** Lower-cased names of everything in {@code dir} (Windows file names are case-insensitive). */
  static Set<String> namesLower(Path dir) {
    Set<String> names = new HashSet<>();
    if (dir == null || !Files.isDirectory(dir)) return names;
    try (var s = Files.list(dir)) {
      s.forEach(p -> names.add(p.getFileName().toString().toLowerCase(Locale.ROOT)));
    } catch (IOException ignored) {
      // unreadable folder: suggest the base name; creation still never overwrites
    }
    return names;
  }

  /**
   * True if {@code title} is used in {@code dir} by a note with ANY note extension, or by a file or
   * folder with exactly that name. Same-title notes with different extensions would make
   * {@code [[title]]} links ambiguous, so they count as taken.
   */
  public static boolean isTitleTaken(Path dir, String title) {
    return isTitleTaken(namesLower(dir), title);
  }

  private static boolean isTitleTaken(Set<String> namesLower, String title) {
    String t = title.trim().toLowerCase(Locale.ROOT);
    if (namesLower.contains(t)) return true;
    for (String ext : NOTE_EXTENSIONS) {
      if (namesLower.contains(t + ext)) return true;
    }
    return false;
  }

  /** "base" if free, otherwise the lowest free "base (2)", "base (3)", ... (gaps are reused). */
  public static String suggestTitle(Path dir, String base) {
    Set<String> names = namesLower(dir);
    if (!isTitleTaken(names, base)) return base;
    for (int i = 2; i < 100_000; i++) {
      String candidate = base + " (" + i + ")";
      if (!isTitleTaken(names, candidate)) return candidate;
    }
    throw new IllegalStateException("no free title for " + base);
  }

  /**
   * Create a new note named {@code name} (extension added if missing) in {@code dir}. Never
   * overwrites: throws {@link java.nio.file.FileAlreadyExistsException} if the title is taken, even
   * if the file appeared a moment ago.
   */
  public static Path createNote(Path dir, String name, String content) throws IOException {
    String fileName = withNoteExtension(name);
    if (isTitleTaken(dir, title(fileName))) {
      throw new java.nio.file.FileAlreadyExistsException(dir.resolve(fileName).toString());
    }
    Path target = dir.resolve(fileName);
    AtomicFiles.createNew(target, content.getBytes(StandardCharsets.UTF_8));
    return target;
  }

  /** A non-existing sibling name: "name.ext", "name (2).ext", "name (3).ext", ... (case-insensitive). */
  public static Path uniqueSibling(Path desired) {
    Set<String> names = namesLower(desired.toAbsolutePath().getParent());
    String file = desired.getFileName().toString();
    if (!names.contains(file.toLowerCase(Locale.ROOT)) && !Files.exists(desired)) return desired;
    int dot = file.lastIndexOf('.');
    String stem = dot > 0 ? file.substring(0, dot) : file;
    String ext = dot > 0 ? file.substring(dot) : "";
    for (int i = 2; i < 100_000; i++) {
      Path p = desired.resolveSibling(stem + " (" + i + ")" + ext);
      if (!names.contains(p.getFileName().toString().toLowerCase(Locale.ROOT)) && !Files.exists(p)) return p;
    }
    throw new IllegalStateException("no free name for " + file);
  }
}
