package skrib.links;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** VaultMeta laziness, scanning and on-disk re-indexing. */
class VaultFilesTest {
  @TempDir Path vault;

  @Test
  void readOnlyOperationsNeverCreateSkribFolder() throws Exception {
    Files.writeString(vault.resolve("a.html"), "[[b]]");
    assertTrue(VaultMeta.read(vault).isEmpty());
    String id = VaultMeta.identity(vault);
    assertTrue(id.startsWith("path:"));
    LinkIndex idx = new LinkIndex();
    idx.openVault(id, "V", vault);
    NoteScanner.scan(idx, id, vault, null, () -> false);
    idx.problems();
    assertFalse(Files.exists(vault.resolve(VaultMeta.DIR)), ".skrib must not be created by reading/indexing");
  }

  @Test
  void ensureCreatesOnceAndIdSurvivesMove() throws Exception {
    VaultMeta m = VaultMeta.ensure(vault, "My Vault");
    assertEquals(m, VaultMeta.ensure(vault, "Other"));
    assertEquals(m.id(), VaultMeta.identity(vault));
    Path moved = vault.resolveSibling(vault.getFileName() + "-moved");
    Files.move(vault, moved);
    try {
      assertEquals(m.id(), VaultMeta.identity(moved));
      assertEquals("My Vault", VaultMeta.read(moved).orElseThrow().name());
    } finally {
      Files.move(moved, vault);
    }
    Files.writeString(VaultMeta.file(vault), "{not json", StandardCharsets.UTF_8);
    assertTrue(VaultMeta.read(vault).isEmpty(), "corrupt metadata falls back to path identity");
  }

  @Test
  void scanSkipsMetaAttachmentsHiddenTempAndReportsProgress() throws Exception {
    Files.createDirectories(vault.resolve("sub"));
    Files.createDirectories(vault.resolve(".skrib"));
    Files.createDirectories(vault.resolve("attachments"));
    Files.createDirectories(vault.resolve(".hidden"));
    Files.writeString(vault.resolve("Home.html"), "<p>[[Sub Note]] [[Gone]]</p>");
    Files.writeString(vault.resolve("sub/Sub Note.txt"), "[[Home]] #tag");
    Files.writeString(vault.resolve("sub/attachments.txt"), "");
    Files.createDirectories(vault.resolve("sub/attachments"));
    Files.writeString(vault.resolve("sub/attachments/Nested.txt"), ""); // only the vault-root folder is skipped
    Files.writeString(vault.resolve(".skrib/x.html"), "");
    Files.writeString(vault.resolve("attachments/y.html"), "");
    Files.writeString(vault.resolve(".hidden/z.html"), "");
    Files.writeString(vault.resolve(".skrib-tmp-123.tmp"), "");
    Files.writeString(vault.resolve("image.png"), "");
    LinkIndex idx = new LinkIndex();
    idx.openVault("v", "V", vault);
    List<int[]> progress = new ArrayList<>();
    NoteScanner.Result r = NoteScanner.scan(idx, "v", vault, (d, t) -> progress.add(new int[] {d, t}), () -> false);
    assertEquals(4, r.notes());
    assertEquals(4, progress.get(progress.size() - 1)[0]);
    assertEquals(1, idx.backlinks(new NoteKey("v", "sub/Sub Note.txt")).size());
    assertTrue(idx.tags(new NoteKey("v", "sub/Sub Note.txt")).contains("tag"));

    // external edit + delete, then single-note re-index and rescan
    Files.writeString(vault.resolve("Home.html"), "<p>nothing</p>");
    NoteScanner.reindex(idx, new NoteKey("v", "Home.html"));
    assertTrue(idx.backlinks(new NoteKey("v", "sub/Sub Note.txt")).isEmpty());
    Files.delete(vault.resolve("sub/attachments.txt"));
    NoteScanner.scan(idx, "v", vault, null, () -> false);
    assertFalse(idx.contains(new NoteKey("v", "sub/attachments.txt")));
    Files.delete(vault.resolve("Home.html"));
    NoteScanner.reindex(idx, new NoteKey("v", "Home.html"));
    assertFalse(idx.contains(new NoteKey("v", "Home.html")));
  }

  @Test
  void scanIsCancellableAndLeavesIndexUnchanged() throws Exception {
    for (int i = 0; i < 300; i++) Files.writeString(vault.resolve("n" + i + ".txt"), "[[n" + (i + 1) + "]]");
    LinkIndex idx = new LinkIndex();
    idx.openVault("v", "V", vault);
    AtomicInteger calls = new AtomicInteger();
    assertThrows(CancellationException.class, () -> NoteScanner.scan(idx, "v", vault, null, () -> calls.incrementAndGet() > 100));
    assertEquals(0, idx.size());
  }

  @Test
  void legacyCharsetFallback() throws Exception {
    Files.write(vault.resolve("old.txt"), "Caf\u00e9 [[Na\u00efve]]".getBytes(java.nio.charset.Charset.forName("windows-1252")));
    LinkIndex idx = new LinkIndex();
    idx.openVault("v", "V", vault);
    NoteScanner.scan(idx, "v", vault, null, () -> false);
    assertEquals("Na\u00efve", idx.outgoing(new NoteKey("v", "old.txt")).get(0).ref().target());
  }
}
