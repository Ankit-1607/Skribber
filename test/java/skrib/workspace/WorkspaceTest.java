package skrib.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceTest {
  @TempDir Path tmp;

  private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

  @Test
  void opensSeveralVaultsAndFirstBecomesActive() throws Exception {
    Path a = Files.createDirectory(tmp.resolve("A"));
    Path b = Files.createDirectory(tmp.resolve("B"));
    Workspace ws = new Workspace();
    var ra = assertInstanceOf(Workspace.Opened.class, ws.open(a, null));
    assertInstanceOf(Workspace.Opened.class, ws.open(b, "Work"));
    assertEquals(2, ws.vaults().size());
    assertSame(ra.vault(), ws.active().orElseThrow());
    assertEquals("A", ws.vaults().get(0).name());
    assertEquals("Work", ws.vaults().get(1).name());
    assertEquals(Workspace.Status.AVAILABLE, ra.vault().status());
  }

  @Test
  void equivalentPathsAreTheSameVault() throws Exception {
    Path a = Files.createDirectories(tmp.resolve("Notes"));
    Files.createDirectories(tmp.resolve("other"));
    Workspace ws = new Workspace();
    var first = assertInstanceOf(Workspace.Opened.class, ws.open(a, null)).vault();
    assertSame(first, assertInstanceOf(Workspace.AlreadyOpen.class, ws.open(tmp.resolve("other/../Notes"), null)).vault());
    assertSame(first, assertInstanceOf(Workspace.AlreadyOpen.class, ws.open(tmp.resolve("Notes/."), null)).vault());
    if (WINDOWS) {
      Path upper = Path.of(a.toString().toUpperCase(Locale.ROOT));
      assertSame(first, assertInstanceOf(Workspace.AlreadyOpen.class, ws.open(upper, null)).vault());
    }
    assertEquals(1, ws.vaults().size());
  }

  @Test
  void junctionToOpenVaultIsDetected() throws Exception {
    assumeTrue(WINDOWS);
    Path a = Files.createDirectories(tmp.resolve("Real"));
    Path link = tmp.resolve("Link");
    Process p = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), a.toString()).redirectErrorStream(true).start();
    p.getInputStream().readAllBytes();
    assumeTrue(p.waitFor() == 0 && Files.isDirectory(link), "junction could not be created");
    Workspace ws = new Workspace();
    ws.open(a, null);
    assertInstanceOf(Workspace.AlreadyOpen.class, ws.open(link, null));
  }

  @Test
  void overlappingVaultsAreRefusedBothWays() throws Exception {
    Path outer = Files.createDirectories(tmp.resolve("Outer"));
    Path inner = Files.createDirectories(outer.resolve("Inner"));
    Path sibling = Files.createDirectories(tmp.resolve("Outer2")); // prefix but not inside
    Workspace ws = new Workspace();
    ws.open(outer, null);
    var o = assertInstanceOf(Workspace.Overlaps.class, ws.open(inner, null));
    assertTrue(o.nestedInExisting());
    assertInstanceOf(Workspace.Opened.class, ws.open(sibling, null));

    Workspace ws2 = new Workspace();
    ws2.open(inner, null);
    assertFalse(assertInstanceOf(Workspace.Overlaps.class, ws2.open(outer, null)).nestedInExisting());
  }

  @Test
  void missingFolderRefusedOnOpenButKeptOnRestore() {
    Path gone = tmp.resolve("gone");
    Workspace ws = new Workspace();
    assertEquals(Workspace.Status.MISSING, assertInstanceOf(Workspace.Unavailable.class, ws.open(gone, null)).status());
    var v = assertInstanceOf(Workspace.Opened.class, ws.restore(gone, "Old")).vault();
    assertEquals(Workspace.Status.MISSING, v.status());
    assertTrue(ws.active().isEmpty(), "an unusable vault is not made active");
  }

  @Test
  void relocateMovedVaultKeepsNameAndPosition() throws Exception {
    Path a = Files.createDirectories(tmp.resolve("A"));
    Workspace ws = new Workspace();
    var missing = assertInstanceOf(Workspace.Opened.class, ws.restore(tmp.resolve("moved-away"), "Research")).vault();
    ws.open(a, null);
    Path newHome = Files.createDirectories(tmp.resolve("Research2"));
    assertInstanceOf(Workspace.Opened.class, ws.relocate(missing, newHome));
    assertEquals("Research", missing.name());
    assertEquals(Workspace.Status.AVAILABLE, missing.status());
    assertSame(missing, ws.vaults().get(0));
    // relocating onto an already open vault is refused and changes nothing
    assertInstanceOf(Workspace.AlreadyOpen.class, ws.relocate(missing, a));
    assertEquals(Workspace.canonical(newHome), missing.root());
  }

  @Test
  void closeNeverDeletesAndPicksNextActive() throws Exception {
    Path a = Files.createDirectories(tmp.resolve("A"));
    Files.writeString(a.resolve("n.html"), "x");
    Path b = Files.createDirectories(tmp.resolve("B"));
    Workspace ws = new Workspace();
    var va = ((Workspace.Opened) ws.open(a, null)).vault();
    var vb = ((Workspace.Opened) ws.open(b, null)).vault();
    assertSame(vb, ws.close(va).orElseThrow());
    assertTrue(Files.exists(a.resolve("n.html")));
    assertTrue(ws.close(vb).isEmpty());
    assertTrue(Files.isDirectory(b));
  }

  @Test
  void vaultForFindsOwningVaultAndStatusRefresh() throws Exception {
    Path a = Files.createDirectories(tmp.resolve("A/sub"));
    Path b = Files.createDirectories(tmp.resolve("B"));
    Workspace ws = new Workspace();
    var va = ((Workspace.Opened) ws.open(tmp.resolve("A"), null)).vault();
    ws.open(b, null);
    assertSame(va, ws.vaultFor(a.resolve("note.html")).orElseThrow());
    assertTrue(ws.vaultFor(tmp.resolve("elsewhere/x.html")).isEmpty());
    assertTrue(va.contains(a.resolve("note.html")));
    assertFalse(va.contains(tmp.resolve("A")));
    assertSame(va, ws.byName("a").orElseThrow());
    // folder removed externally -> MISSING on refresh
    Files.delete(a);
    Files.delete(tmp.resolve("A"));
    assertEquals(1, ws.refreshStatus().size());
    assertEquals(Workspace.Status.MISSING, va.status());
  }

  @Test
  void fileIsNotAVault() throws Exception {
    Path f = Files.writeString(tmp.resolve("f.txt"), "x");
    assertEquals(Workspace.Status.INACCESSIBLE, Workspace.probe(f));
  }
}
