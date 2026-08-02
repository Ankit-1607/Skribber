package skrib.notes;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;
import skrib.app.AtomicFiles;
import skrib.app.Log;

/**
 * Reads and writes note files. Format is unchanged from Skrib 1.x (HTML/text files in the
 * vault), so no data migration is needed. Writes are atomic and preceded by a versioned backup.
 * All methods do blocking I/O: call them from a background executor, never the FX thread.
 */
public final class NoteStore {
  private static final Logger LOG = Log.get(NoteStore.class);
  private final BackupManager backups;

  public NoteStore(BackupManager backups) {
    this.backups = backups;
  }

  public BackupManager backups() { return backups; }

  /**
   * Read a note as UTF-8; files written by 1.x on an older JDK may use the Windows ANSI code
   * page, so fall back to the platform/legacy charset instead of corrupting characters.
   */
  public String read(Path note) throws IOException {
    byte[] bytes = Files.readAllBytes(note);
    try {
      return StandardCharsets.UTF_8.newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
    } catch (CharacterCodingException e) {
      String legacy = System.getProperty("native.encoding", "windows-1252");
      Charset cs = Charset.isSupported(legacy) ? Charset.forName(legacy) : Charset.forName("windows-1252");
      LOG.info("note is not valid UTF-8; decoded with " + cs.name());
      return new String(bytes, cs);
    }
  }

  /** Back up the previous version (if due) and atomically replace the note. */
  public void write(Path vault, Path note, String content) throws IOException {
    if (vault != null && Files.exists(note)) {
      try {
        backups.backupIfDue(vault, note, false);
      } catch (IOException e) {
        // a failed backup must not block saving the user's current work
        LOG.warning("backup failed before save: " + e.getMessage());
      }
    }
    AtomicFiles.writeString(note, content);
  }

  /** Restore a backup: the current content is backed up first, so a restore is reversible. */
  public void restore(Path vault, Path note, BackupManager.Backup backup) throws IOException {
    String content = backups.read(backup);
    if (Files.exists(note)) backups.backupIfDue(vault, note, true);
    AtomicFiles.writeString(note, content);
  }
}
