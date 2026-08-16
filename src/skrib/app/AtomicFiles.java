package skrib.app;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * Crash-safe file replacement: write to a temporary sibling, fsync, then atomically rename over
 * the target. A crash or power loss at any point leaves either the complete old file or the
 * complete new file - never a truncated one.
 */
public final class AtomicFiles {
  /** Temp files start with this prefix; the notes tree hides them. */
  public static final String TEMP_PREFIX = ".skrib-tmp-";

  private AtomicFiles() {}

  public static void writeString(Path target, String content) throws IOException {
    write(target, content.getBytes(StandardCharsets.UTF_8));
  }

  public static void write(Path target, byte[] data) throws IOException {
    Path dir = target.toAbsolutePath().getParent();
    if (dir != null) Files.createDirectories(dir);
    Path tmp = Files.createTempFile(dir, TEMP_PREFIX, ".tmp");
    try {
      try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
        ByteBuffer buf = ByteBuffer.wrap(data);
        while (buf.hasRemaining()) ch.write(buf);
        ch.force(true);
      }
      try {
        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
      }
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  /**
   * Create {@code target} with {@code data}, failing with {@link java.nio.file.FileAlreadyExistsException}
   * if anything exists at that path - including a file that appeared after the caller checked. The
   * content is written and fsynced to a temp sibling first, then renamed WITHOUT replace (on Windows
   * {@code MoveFileEx} without {@code MOVEFILE_REPLACE_EXISTING}), so an existing file is never touched.
   */
  public static void createNew(Path target, byte[] data) throws IOException {
    Path dir = target.toAbsolutePath().getParent();
    if (dir != null) Files.createDirectories(dir);
    Path tmp = Files.createTempFile(dir, TEMP_PREFIX, ".tmp");
    try {
      try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
        ByteBuffer buf = ByteBuffer.wrap(data);
        while (buf.hasRemaining()) ch.write(buf);
        ch.force(true);
      }
      Files.move(tmp, target); // no REPLACE_EXISTING, no ATOMIC_MOVE (which would replace on Windows)
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  public static boolean isTempFile(Path p) {
    return p.getFileName() != null && p.getFileName().toString().startsWith(TEMP_PREFIX);
  }
}
