package skrib.notes;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Set;
import skrib.app.AtomicFiles;

/**
 * Managed attachments: images live in {@code <vault>/attachments/}, created lazily on first use,
 * and notes reference them with a path relative to the note's folder ('/' separators), so a vault
 * stays portable when it is moved or synced. Only raster image types are accepted (SVG can carry
 * scripts); names never overwrite existing files.
 */
public final class Attachments {
  public static final String FOLDER = "attachments";
  public static final Set<String> IMAGE_EXTENSIONS = Set.of("png", "jpg", "jpeg", "gif", "webp", "bmp");
  public static final long MAX_BYTES = 25L * 1024 * 1024;
  private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

  private Attachments() {}

  /** Store image bytes; returns the reference relative to {@code noteFile}'s folder. */
  public static String store(Path vaultRoot, Path noteFile, byte[] data, String extension) throws IOException {
    String ext = extension == null ? "" : extension.toLowerCase(Locale.ROOT).replaceFirst("^\\.", "");
    if (!IMAGE_EXTENSIONS.contains(ext)) throw new IOException("unsupported attachment type: " + extension);
    if (data.length > MAX_BYTES) throw new IOException("image is larger than 25 MB");
    Path root = vaultRoot.toAbsolutePath().normalize();
    Path note = noteFile.toAbsolutePath().normalize();
    if (!note.startsWith(root)) throw new IOException("note is outside the vault");
    Path dir = root.resolve(FOLDER);
    Files.createDirectories(dir);
    String base = "img-" + LocalDateTime.now().format(STAMP);
    for (int i = 1; i < 10_000; i++) {
      Path target = dir.resolve(base + (i == 1 ? "" : "-" + i) + "." + ext);
      try {
        AtomicFiles.createNew(target, data);
        return relativeRef(note, target);
      } catch (FileAlreadyExistsException taken) {
        // try the next suffix
      }
    }
    throw new IOException("no free attachment name");
  }

  /** '/'-separated path of {@code target} relative to the folder of {@code noteFile}. */
  public static String relativeRef(Path noteFile, Path target) {
    return noteFile.toAbsolutePath().normalize().getParent().relativize(target.toAbsolutePath().normalize()).toString().replace('\\', '/');
  }

  /**
   * Resolve a reference found in a note to a file INSIDE the vault, or null if it escapes the vault,
   * is absolute/remote, or is malformed (path traversal protection for display and export).
   */
  public static Path resolveInVault(Path vaultRoot, Path noteFile, String ref) {
    if (ref == null || ref.isBlank() || ref.contains(":") || ref.startsWith("/") || ref.startsWith("\\")) return null;
    try {
      Path root = vaultRoot.toAbsolutePath().normalize();
      Path p = noteFile.toAbsolutePath().normalize().getParent().resolve(ref.replace('/', java.io.File.separatorChar)).normalize();
      return p.startsWith(root) && !p.equals(root) ? p : null;
    } catch (RuntimeException e) {
      return null;
    }
  }
}
