package skrib.notes;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import skrib.app.AtomicFiles;

/**
 * Whole-vault operations: ZIP backup (verified), attachment copy for exports, and finding
 * attachments no note refers to. All read-only on the vault except where stated; nothing here
 * deletes files.
 */
public final class VaultTools {
  private VaultTools() {}

  public record ZipResult(int files, long bytes, Path zip) {}

  /** A fresh folder "<base> (2)", "<base> (3)"... inside {@code parent}; created, never reused. */
  public static Path freshFolder(Path parent, String base) throws IOException {
    Path p = NoteFiles.uniqueSibling(parent.resolve(base));
    return Files.createDirectory(p);
  }

  public static String datedName(String vaultName, String what) {
    return vaultName.replaceAll("[\\\\/:*?\"<>|]", "_") + " " + what + " " + LocalDate.now();
  }

  /** Files of a vault for backup: everything except Skrib's own temp files. */
  static List<Path> backupFiles(Path root, BooleanSupplier cancelled) throws IOException {
    List<Path> out = new ArrayList<>();
    Files.walkFileTree(root, new SimpleFileVisitor<>() {
      @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) {
        if (cancelled.getAsBoolean()) throw new CancellationException();
        return FileVisitResult.CONTINUE;
      }

      @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
        if (a.isRegularFile() && !f.getFileName().toString().startsWith(AtomicFiles.TEMP_PREFIX)) out.add(f);
        return FileVisitResult.CONTINUE;
      }

      @Override public FileVisitResult visitFileFailed(Path f, IOException e) {
        throw new java.io.UncheckedIOException("cannot read " + root.relativize(f), e);
      }
    });
    out.sort(null);
    return out;
  }

  /**
   * Write the whole vault (notes, folders, attachments, so [[links]] and images keep working) to
   * {@code zip}. Written to a temporary file next to it, verified by re-reading every entry (CRC),
   * then moved into place. A failed or cancelled backup leaves no partial ZIP behind.
   */
  public static ZipResult zipVault(Path root, Path zip, BiConsumer<Integer, Integer> progress, BooleanSupplier cancelled) throws IOException {
    Path absRoot = root.toAbsolutePath().normalize();
    Path absZip = zip.toAbsolutePath().normalize();
    if (absZip.startsWith(absRoot)) throw new IOException("the backup file must be outside the vault");
    List<Path> files;
    try {
      files = backupFiles(absRoot, cancelled);
    } catch (java.io.UncheckedIOException e) {
      throw e.getCause();
    }
    Path tmp = absZip.resolveSibling(AtomicFiles.TEMP_PREFIX + absZip.getFileName() + "." + System.nanoTime());
    long bytes = 0;
    List<Long> crcs = new ArrayList<>(files.size());
    try {
      try (OutputStream os = Files.newOutputStream(tmp); ZipOutputStream zos = new ZipOutputStream(os, StandardCharsets.UTF_8)) {
        byte[] buf = new byte[64 * 1024];
        for (int i = 0; i < files.size(); i++) {
          if (cancelled.getAsBoolean()) throw new CancellationException();
          Path f = files.get(i);
          ZipEntry e = new ZipEntry(absRoot.relativize(f).toString().replace('\\', '/'));
          e.setLastModifiedTime(Files.getLastModifiedTime(f));
          zos.putNextEntry(e);
          CRC32 crc = new CRC32();
          try (InputStream in = Files.newInputStream(f)) {
            int n;
            while ((n = in.read(buf)) > 0) {
              zos.write(buf, 0, n);
              crc.update(buf, 0, n);
              bytes += n;
            }
          }
          zos.closeEntry();
          crcs.add(crc.getValue());
          if (progress != null && (i % 25 == 0 || i == files.size() - 1)) progress.accept(i + 1, files.size());
        }
      }
      verify(tmp, absRoot, files, crcs);
      Files.move(tmp, absZip, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      return new ZipResult(files.size(), bytes, absZip);
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  private static void verify(Path zip, Path root, List<Path> files, List<Long> crcs) throws IOException {
    try (ZipFile zf = new ZipFile(zip.toFile(), StandardCharsets.UTF_8)) {
      if (zf.size() != files.size()) throw new IOException("backup verification failed: entry count");
      byte[] buf = new byte[64 * 1024];
      for (int i = 0; i < files.size(); i++) {
        ZipEntry e = zf.getEntry(root.relativize(files.get(i)).toString().replace('\\', '/'));
        if (e == null) throw new IOException("backup verification failed: missing entry");
        CRC32 crc = new CRC32();
        try (InputStream in = zf.getInputStream(e)) {
          int n;
          while ((n = in.read(buf)) > 0) crc.update(buf, 0, n);
        }
        if (crc.getValue() != crcs.get(i)) throw new IOException("backup verification failed: content mismatch");
      }
    }
  }

  /** Copy {@code <vault>/attachments} into {@code target/attachments} (target is a fresh folder). */
  public static int copyAttachments(Path root, Path target) throws IOException {
    Path src = root.resolve(Attachments.FOLDER);
    if (!Files.isDirectory(src)) return 0;
    int[] n = {0};
    Files.walkFileTree(src, new SimpleFileVisitor<>() {
      @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) throws IOException {
        Files.createDirectories(target.resolve(root.relativize(dir).toString()));
        return FileVisitResult.CONTINUE;
      }

      @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
        if (a.isRegularFile() && !f.getFileName().toString().startsWith(AtomicFiles.TEMP_PREFIX)) {
          Files.copy(f, target.resolve(root.relativize(f).toString()), StandardCopyOption.COPY_ATTRIBUTES); // no replace
          n[0]++;
        }
        return FileVisitResult.CONTINUE;
      }
    });
    return n[0];
  }

  private static final Pattern REF = Pattern.compile("(?i)(?:src|href)\\s*=\\s*[\"']([^\"']+)[\"']|\\]\\(([^)\\s]+)\\)");

  /** Attachment files under {@code <vault>/attachments} that no note refers to (relative refs only). */
  public static List<Path> unusedAttachments(Path root, List<Path> notes, NoteReader reader) throws IOException {
    Path dir = root.resolve(Attachments.FOLDER);
    if (!Files.isDirectory(dir)) return List.of();
    Set<String> used = new HashSet<>();
    for (Path note : notes) {
      String text;
      try {
        text = reader.read(note);
      } catch (IOException e) {
        return null; // cannot be sure anything is unused
      }
      Matcher m = REF.matcher(text);
      while (m.find()) {
        String ref = m.group(1) != null ? m.group(1) : m.group(2);
        ref = percentDecode(HtmlText.unescape(ref));
        int cut = ref.indexOf('?');
        if (cut >= 0) ref = ref.substring(0, cut);
        cut = ref.indexOf('#');
        if (cut >= 0) ref = ref.substring(0, cut);
        Path p = Attachments.resolveInVault(root, note, ref);
        if (p != null) used.add(key(p));
      }
    }
    List<Path> unused = new ArrayList<>();
    try (var s = Files.walk(dir)) {
      s.filter(Files::isRegularFile).filter(f -> !f.getFileName().toString().startsWith(AtomicFiles.TEMP_PREFIX))
          .filter(f -> !used.contains(key(f))).sorted().forEach(unused::add);
    }
    return unused;
  }

  @FunctionalInterface
  public interface NoteReader {
    String read(Path note) throws IOException;
  }

  private static String key(Path p) {
    return p.toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT);
  }

  static String percentDecode(String s) {
    if (s.indexOf('%') < 0) return s;
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    byte[] b = s.getBytes(StandardCharsets.UTF_8);
    for (int i = 0; i < b.length; i++) {
      if (b[i] == '%' && i + 2 < b.length && hex(b[i + 1]) >= 0 && hex(b[i + 2]) >= 0) {
        out.write(hex(b[i + 1]) * 16 + hex(b[i + 2]));
        i += 2;
      } else {
        out.write(b[i]);
      }
    }
    return out.toString(StandardCharsets.UTF_8);
  }

  private static int hex(byte c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
  }
}
