package skrib.editor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Pure helpers of NoteEditor (no toolkit needed). */
class NoteEditorUnitTest {
  @TempDir Path tmp;

  @Test
  void dominantLineEnding() {
    assertTrue(NoteEditor.dominantCrlf("a\r\nb\r\nc\n"));
    assertFalse(NoteEditor.dominantCrlf("a\nb\r\nc\n"));
    assertFalse(NoteEditor.dominantCrlf("no newline"));
  }

  @Test
  void imagesResolveOnlyInsideTheVault() throws Exception {
    Path vault = Files.createDirectories(tmp.resolve("vault"));
    Path notes = Files.createDirectories(vault.resolve("notes"));
    Path att = Files.createDirectories(vault.resolve("attachments"));
    byte[] png = {(byte) 0x89, 'P', 'N', 'G'};
    Files.write(att.resolve("a b.png"), png);
    Files.write(att.resolve("x&y.png"), png);
    Files.write(tmp.resolve("secret.png"), png);
    Files.write(att.resolve("notes.txt"), png);
    String html = "<img src=\"../attachments/a%20b.png\"><img src='../attachments/x&amp;y.png'>"
        + "<img src=\"../../secret.png\"><img src=\"https://example.com/t.png\"><img src=\"../attachments/notes.txt\">"
        + "<IMG alt=x SRC=../attachments/missing.png><img src=\"data:image/png;base64,AAAA\">";
    Map<String, String> m = NoteEditor.resolveImages(html, notes.resolve("n.html"), vault);
    assertEquals(2, m.size(), m.keySet().toString());
    assertTrue(m.get("../attachments/a%20b.png").startsWith("data:image/png;base64,"));
    assertTrue(m.containsKey("../attachments/x&y.png"), "entity-decoded key matches the DOM attribute value");
    assertFalse(m.containsKey("../../secret.png"), "path traversal outside the vault is not loaded");
  }

  @Test
  void imageTypes() {
    assertTrue(NoteEditor.isImageExtension("png"));
    assertTrue(NoteEditor.isImageExtension("jpeg"));
    assertFalse(NoteEditor.isImageExtension("svg"));
    assertFalse(NoteEditor.isImageExtension("exe"));
  }
}
