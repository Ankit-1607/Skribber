package skrib.notes;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import skrib.app.AtomicFiles;

class VaultToolsTest {
  @TempDir Path tmp;

  private Path vault() throws Exception {
    Path v = Files.createDirectories(tmp.resolve("Vault ✓"));
    Files.createDirectories(v.resolve("Sub/Deep"));
    Files.createDirectories(v.resolve("attachments"));
    Files.writeString(v.resolve("Home.html"), "<p>[[Sub/Deep/Ünïcode 😀]] <img src=\"attachments/a.png\" alt=\"A\"></p>");
    Files.writeString(v.resolve("Sub/Deep/Ünïcode 😀.html"), "<p><img src=\"../../attachments/b%20c.png\"> <img src=\"../../attachments/R&amp;D.png\"></p>");
    Files.writeString(v.resolve("Sub/plain.txt"), "see ![x](../attachments/d.png) and [[Home]]");
    for (String n : List.of("a.png", "b c.png", "R&D.png", "d.png", "unused.png")) Files.write(v.resolve("attachments/" + n), new byte[] {1, 2, (byte) n.length()});
    Files.writeString(v.resolve(AtomicFiles.TEMP_PREFIX + "half-written"), "x");
    return v;
  }

  @Test
  void zipContainsEveryVaultFileExceptTempFilesAndIsVerified() throws Exception {
    Path v = vault();
    Path zip = tmp.resolve("backup.zip");
    int[] last = {0};
    VaultTools.ZipResult r = VaultTools.zipVault(v, zip, (d, t) -> last[0] = d, () -> false);
    assertEquals(8, r.files());
    assertEquals(8, last[0]);
    try (ZipFile zf = new ZipFile(zip.toFile(), StandardCharsets.UTF_8)) {
      assertEquals(8, zf.size());
      assertArrayEquals(Files.readAllBytes(v.resolve("Sub/Deep/Ünïcode 😀.html")),
          zf.getInputStream(zf.getEntry("Sub/Deep/Ünïcode 😀.html")).readAllBytes());
      assertTrue(zf.getEntry("attachments/R&D.png") != null);
      assertTrue(zf.stream().noneMatch(e -> e.getName().contains(AtomicFiles.TEMP_PREFIX)));
    }
    try (var s = Files.list(tmp)) {
      assertTrue(s.noneMatch(p -> p.getFileName().toString().startsWith(AtomicFiles.TEMP_PREFIX)), "no temp file left");
    }
  }

  @Test
  void zipInsideTheVaultIsRefusedAndCancelLeavesNothing() throws Exception {
    Path v = vault();
    assertThrows(java.io.IOException.class, () -> VaultTools.zipVault(v, v.resolve("x.zip"), null, () -> false));
    Path zip = tmp.resolve("c.zip");
    assertThrows(CancellationException.class, () -> VaultTools.zipVault(v, zip, null, () -> true));
    assertFalse(Files.exists(zip));
    try (var s = Files.list(tmp)) {
      assertTrue(s.noneMatch(p -> p.getFileName().toString().startsWith(AtomicFiles.TEMP_PREFIX)));
    }
  }

  @Test
  void unusedAttachmentsResolveRelativeEncodedAndMarkdownReferences() throws Exception {
    Path v = vault();
    List<Path> notes = List.of(v.resolve("Home.html"), v.resolve("Sub/Deep/Ünïcode 😀.html"), v.resolve("Sub/plain.txt"));
    List<Path> unused = VaultTools.unusedAttachments(v, notes, Files::readString);
    assertEquals(List.of(v.resolve("attachments/unused.png")), unused);
    // an unreadable note means "unknown", never "everything is unused"
    assertEquals(null, VaultTools.unusedAttachments(v, notes, p -> {
      throw new java.io.IOException("locked");
    }));
  }

  @Test
  void freshFolderNeverReusesAndAttachmentsAreCopied() throws Exception {
    Path v = vault();
    Path a = VaultTools.freshFolder(tmp, "Export");
    Path b = VaultTools.freshFolder(tmp, "Export");
    assertNotEquals(a, b);
    assertEquals(5, VaultTools.copyAttachments(v, a));
    assertArrayEquals(Files.readAllBytes(v.resolve("attachments/b c.png")), Files.readAllBytes(a.resolve("attachments/b c.png")));
  }

  @Test
  void markdownExportKeepsImagesCodeAndLinks() {
    String md = NoteExporter.toMarkdown("<h1>T</h1><p>See [[Other note]] <img alt=\"Chart\" src=\"attachments/my chart.png\"></p>"
        + "<pre><code>if (a &lt; b) {}</code></pre><p>Use <code>x &amp; y</code></p>");
    assertTrue(md.contains("[[Other note]]"), md);
    assertTrue(md.contains("![Chart](attachments/my%20chart.png)"), md);
    assertTrue(md.contains("```\nif (a < b) {}\n```"), md);
    assertTrue(md.contains("`x & y`"), md);
  }
}
