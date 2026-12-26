package skrib.notes;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

/**
 * Versioned backups of notes, stored OUTSIDE the vault:
 * {@code <appdata>/backups/<vault-hash>/<relative/path/to/note>/<UTC timestamp>.bak}.
 *
 * <p>A backup of the previous content is taken before a note is overwritten, at most once per
 * {@code minInterval} (so autosave does not create hundreds of copies), keeping the newest
 * {@code keep} versions per note.
 */
public final class BackupManager {
  private static final DateTimeFormatter STAMP =
      DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss.SSS'Z'").withZone(ZoneOffset.UTC);

  private final Path backupsRoot;
  private final int keep;
  private final long minIntervalMs;

  public record Backup(Path file, Instant time, long size) {}

  public BackupManager(Path backupsRoot, int keep, long minIntervalMs) {
    this.backupsRoot = backupsRoot;
    this.keep = keep;
    this.minIntervalMs = minIntervalMs;
  }

  Path dirFor(Path vault, Path note) {
    Path rel = vault.toAbsolutePath().normalize().relativize(note.toAbsolutePath().normalize());
    return backupsRoot.resolve(hash(vault.toAbsolutePath().normalize().toString())).resolve(rel.toString());
  }

  /** Back up the current on-disk content of {@code note} if due. Returns the backup, if made. */
  public synchronized Backup backupIfDue(Path vault, Path note, boolean force) throws IOException {
    if (keep <= 0 || !Files.isRegularFile(note)) return null;
    List<Backup> existing = list(vault, note);
    Instant now = Instant.now();
    if (!force && !existing.isEmpty() && now.toEpochMilli() - existing.get(0).time().toEpochMilli() < minIntervalMs) {
      return null;
    }
    Path dir = dirFor(vault, note);
    Files.createDirectories(dir);
    Path target = dir.resolve(STAMP.format(now) + ".bak");
    Files.copy(note, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    prune(vault, note);
    return new Backup(target, now, Files.size(target));
  }

  /**
   * Store {@code content} (e.g. unsaved editor text the user chose not to write over a file that
   * changed on disk) as a backup of {@code note}, regardless of the rate limit.
   */
  public synchronized Backup backupContent(Path vault, Path note, String content) throws IOException {
    Path dir = dirFor(vault, note);
    Files.createDirectories(dir);
    Instant now = Instant.now();
    Path target = dir.resolve(STAMP.format(now) + ".bak");
    while (Files.exists(target)) {
      now = now.plusMillis(1);
      target = dir.resolve(STAMP.format(now) + ".bak");
    }
    skrib.app.AtomicFiles.writeString(target, content);
    if (keep > 0) prune(vault, note);
    return new Backup(target, now, Files.size(target));
  }

  /** Newest first. */
  public List<Backup> list(Path vault, Path note) throws IOException {
    Path dir = dirFor(vault, note);
    List<Backup> out = new ArrayList<>();
    if (!Files.isDirectory(dir)) return out;
    try (Stream<Path> s = Files.list(dir)) {
      s.filter(p -> p.getFileName().toString().endsWith(".bak")).forEach(p -> {
        try {
          String n = p.getFileName().toString();
          Instant t = Instant.from(STAMP.parse(n.substring(0, n.length() - 4)));
          out.add(new Backup(p, t, Files.size(p)));
        } catch (Exception ignored) {
          // foreign file in backup folder
        }
      });
    }
    out.sort(Comparator.comparing(Backup::time).reversed());
    return out;
  }

  private void prune(Path vault, Path note) throws IOException {
    List<Backup> all = list(vault, note);
    for (int i = keep; i < all.size(); i++) Files.deleteIfExists(all.get(i).file());
  }

  public String read(Backup b) throws IOException {
    return Files.readString(b.file(), StandardCharsets.UTF_8);
  }

  static String hash(String s) {
    try {
      byte[] d = MessageDigest.getInstance("SHA-256").digest(s.toLowerCase().getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(d, 0, 8);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
