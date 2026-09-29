package skrib.links;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import skrib.notes.NoteFiles;

/**
 * Reads a vault from disk into a {@link LinkIndex}. Runs on a background thread; reports progress
 * and stops promptly when cancelled. Skips {@code .skrib/}, the vault-root {@code attachments/}
 * folder, hidden files/folders and Skrib temp files. Never writes anything.
 */
public final class NoteScanner {

  /** Progress callback: {@code done} of {@code total} notes read. */
  @FunctionalInterface
  public interface Progress {
    void update(int done, int total);
  }

  /** Scan outcome. */
  public record Result(int notes, int unreadable, long millis) {}

  private NoteScanner() {}

  /** All note files of a vault (sorted), excluding the folders described above. */
  public static List<Path> listNotes(Path root, BooleanSupplier cancelled) throws IOException {
    List<Path> out = new ArrayList<>();
    Files.walkFileTree(root, new SimpleFileVisitor<>() {
      @Override
      public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
        if (cancelled.getAsBoolean()) throw new CancellationException();
        if (dir.equals(root)) return FileVisitResult.CONTINUE;
        String name = dir.getFileName().toString();
        if (NoteFiles.isHidden(dir) || name.equalsIgnoreCase(VaultMeta.DIR)) return FileVisitResult.SKIP_SUBTREE;
        if (dir.getParent().equals(root) && name.equalsIgnoreCase("attachments")) return FileVisitResult.SKIP_SUBTREE;
        return FileVisitResult.CONTINUE;
      }

      @Override
      public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
        if (attrs.isRegularFile() && NoteFiles.isNote(file) && !NoteFiles.isHidden(file)) out.add(file);
        return FileVisitResult.CONTINUE;
      }

      @Override
      public FileVisitResult visitFileFailed(Path file, IOException exc) {
        return FileVisitResult.CONTINUE; // unreadable entry: skip, keep scanning
      }
    });
    out.sort(null);
    return out;
  }

  /**
   * Scan {@code root} and replace the vault's notes in {@code index} (the vault must already be
   * registered with {@link LinkIndex#openVault}). Notes no longer on disk are removed.
   *
   * @throws CancellationException if {@code cancelled} became true (the index is left unchanged)
   */
  public static Result scan(LinkIndex index, String vaultId, Path root, Progress progress, BooleanSupplier cancelled)
      throws IOException {
    long t0 = System.nanoTime();
    List<Path> files = listNotes(root, cancelled);
    List<LinkIndex.NoteInfo> infos = new ArrayList<>(files.size());
    int unreadable = 0;
    for (int i = 0; i < files.size(); i++) {
      if (cancelled.getAsBoolean()) throw new CancellationException();
      Path f = files.get(i);
      NoteKey key = new NoteKey(vaultId, root.relativize(f).toString());
      String text;
      try {
        text = NoteText.extract(f.getFileName().toString(), read(f));
      } catch (IOException e) {
        unreadable++;
        text = ""; // still a node: the note exists, its links are unknown
      }
      infos.add(LinkIndex.parse(key, text));
      if (progress != null && (i % 50 == 0 || i == files.size() - 1)) progress.update(i + 1, files.size());
    }
    if (cancelled.getAsBoolean()) throw new CancellationException();
    java.util.Set<NoteKey> present = new java.util.HashSet<>();
    infos.forEach(n -> present.add(n.key()));
    for (NoteKey old : index.notesIn(vaultId)) {
      if (!present.contains(old)) index.remove(old);
    }
    index.putAll(infos);
    return new Result(infos.size(), unreadable, (System.nanoTime() - t0) / 1_000_000);
  }

  /** Re-read one note after an edit or external change. Removes it if the file is gone. */
  public static void reindex(LinkIndex index, NoteKey key) throws IOException {
    Path f = index.file(key).orElse(null);
    if (f == null || !Files.isRegularFile(f)) {
      index.remove(key);
      return;
    }
    index.put(key, NoteText.extract(f.getFileName().toString(), read(f)));
  }

  /** UTF-8 with a legacy-charset fallback (same rule as {@code NoteStore.read}). */
  public static String read(Path f) throws IOException {
    byte[] bytes = Files.readAllBytes(f);
    try {
      return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
    } catch (CharacterCodingException e) {
      String legacy = System.getProperty("native.encoding", "windows-1252");
      Charset cs = Charset.isSupported(legacy) ? Charset.forName(legacy) : Charset.forName("windows-1252");
      return new String(bytes, cs);
    }
  }
}
