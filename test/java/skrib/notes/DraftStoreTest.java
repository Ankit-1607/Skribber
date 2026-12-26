package skrib.notes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DraftStoreTest {
  @TempDir Path tmp;

  @Test
  void writeListDeleteAndCaseInsensitiveIdentity() throws Exception {
    DraftStore d = new DraftStore(tmp.resolve("home"));
    Path v = Files.createDirectories(tmp.resolve("Vault"));
    Path note = v.resolve("Note ✓ 日本.html");
    d.write(note, v, "<p>unsaved 😀 text</p>");
    d.write(note, v, "<p>newer 😀 text</p>"); // replaces, atomically
    assertEquals(1, d.list().size());
    DraftStore.Draft dr = d.list().get(0);
    assertEquals(note.toAbsolutePath(), dr.note());
    assertEquals("<p>newer 😀 text</p>", dr.content());
    assertTrue(d.exists(v.resolve("NOTE ✓ 日本.html")), "same note regardless of case (Windows)");
    assertFalse(Files.exists(v.resolve(".skrib")), "nothing is written into the vault");
    d.delete(note);
    assertTrue(d.list().isEmpty());
  }

  @Test
  void corruptDraftsAreKeptNotDeleted() throws Exception {
    DraftStore d = new DraftStore(tmp.resolve("home"));
    Files.createDirectories(d.dir());
    Path bad = d.dir().resolve("0000.json");
    Files.writeString(bad, "{not json");
    assertTrue(d.list().isEmpty());
    assertTrue(Files.exists(bad));
  }
}
