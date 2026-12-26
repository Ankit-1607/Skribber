package skrib.links;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import skrib.notes.BackupManager;
import skrib.notes.NoteStore;

class RenameRefactorTest {
  @TempDir Path tmp;
  Path va;
  Path vb;
  LinkIndex idx;
  final List<NoteKey> writes = new ArrayList<>();
  RenameRefactor.NoteWriter writer;

  @BeforeEach
  void setUp() throws Exception {
    va = Files.createDirectories(tmp.resolve("alpha"));
    vb = Files.createDirectories(tmp.resolve("beta"));
    idx = new LinkIndex();
    idx.openVault("a", "Alpha", va);
    idx.openVault("b", "Beta", vb);
    writer = (note, file, content) -> {
      writes.add(note);
      Files.writeString(file, content);
    };
  }

  private void note(Path vault, String vid, String rel, String content) throws Exception {
    Path f = vault.resolve(rel);
    Files.createDirectories(f.getParent());
    Files.writeString(f, content);
    NoteScanner.reindex(idx, new NoteKey(vid, rel));
  }

  @Test
  void renameUpdatesLinksPreservingDisplayHeadingAndUnrelatedText() throws Exception {
    note(va, "a", "Old.html", "<p>self [[Old#Top]]</p>");
    note(va, "a", "Home.html", "<p>A [[Old]] B [[old|Shown]] C [[Old#Part|x]] D [[Other]] E Old [[Older]]</p>");
    note(va, "a", "List.txt", "- [[Old]]\n```\n[[Old]] in code\n```\n`[[Old]]`");
    note(vb, "b", "Far.html", "<p>[[Alpha:Old]] [[Old]] [[|line=12|Alpha:Old|Read line 12]]</p>");
    RenameRefactor.ApplyResult r = RenameRefactor.renameNote(idx, new NoteKey("a", "Old.html"), new NoteKey("a", "New Name.html"), writer);
    assertTrue(r.skipped().isEmpty(), r.skipped().toString());
    assertEquals("<p>A [[New Name]] B [[New Name|Shown]] C [[New Name#Part|x]] D [[Other]] E Old [[Older]]</p>",
        Files.readString(va.resolve("Home.html")));
    assertEquals("- [[New Name]]\n```\n[[Old]] in code\n```\n`[[Old]]`", Files.readString(va.resolve("List.txt")), "code untouched");
    assertEquals("<p>[[Alpha:New Name]] [[Old]] [[|line=12|Alpha:New Name|Read line 12]]</p>",
        Files.readString(vb.resolve("Far.html")), "cross-vault updated, unrelated bare link and line suffix kept");
    assertEquals("<p>self [[New Name#Top]]</p>", Files.readString(va.resolve("New Name.html")));
    assertFalse(Files.exists(va.resolve("Old.html")));
    assertEquals(4, idx.backlinks(new NoteKey("a", "New Name.html")).stream().map(LinkIndex.Link::from).distinct().count(), "Home, List, Far and its own self-link");
    assertEquals(List.of("[[Other]]", "[[Older]]", "[[Old]]"), idx.problems().stream().map(p -> p.ref().raw()).toList(),
        "only links that never pointed at the note stay unresolved");
  }

  @Test
  void moveToFolderWithDuplicateTitleBecomesPathQualified() throws Exception {
    note(va, "a", "Plan.html", "");
    note(va, "a", "x/Plan.html", "");
    note(va, "a", "Home.html", "<p>[[Plan]] [[x/Plan]]</p>");
    // Plan.html (root) moves into folder y; "Plan" stays ambiguous-ish (x/Plan exists) -> path-qualified
    RenameRefactor.Plan plan = RenameRefactor.plan(idx, new NoteKey("a", "Plan.html"), new NoteKey("a", "y/Plan.html"));
    assertEquals(1, plan.linkCount());
    assertEquals("[[y/Plan]]", plan.edits().get(0).changes().get(0).after());
    assertTrue(plan.edits().get(0).updated().contains("[[x/Plan]]"));
  }

  @Test
  void splitAndEncodedLinksAreReportedOrHandled() throws Exception {
    note(va, "a", "Q&A.html", "");
    note(va, "a", "Home.html", "<p>[[Q&amp;A]] and [[<b>Q</b>&amp;A]] <a href=\"[[Q&amp;A]]\">x</a></p>");
    RenameRefactor.Plan plan = RenameRefactor.plan(idx, new NoteKey("a", "Q&A.html"), new NoteKey("a", "FAQ.html"));
    assertEquals(1, plan.linkCount(), "escaped form replaced in text, never inside attributes");
    assertEquals(1, plan.skipped().size(), "split link reported");
    assertEquals("<p>[[FAQ]] and [[<b>Q</b>&amp;A]] <a href=\"[[Q&amp;A]]\">x</a></p>", plan.edits().get(0).updated());
  }

  @Test
  void applyIsIdempotentAndNeverOverwritesExternalEdits() throws Exception {
    note(va, "a", "T.html", "");
    note(va, "a", "H1.html", "[[T]]");
    note(va, "a", "H2.html", "[[T]]");
    RenameRefactor.Plan plan = RenameRefactor.plan(idx, new NoteKey("a", "T.html"), new NoteKey("a", "U.html"));
    Files.writeString(va.resolve("H2.html"), "[[T]] edited elsewhere");
    RenameRefactor.ApplyResult first = RenameRefactor.apply(plan, writer);
    assertEquals(List.of(new NoteKey("a", "H1.html")), first.written());
    assertEquals(1, first.skipped().size());
    assertEquals("[[T]] edited elsewhere", Files.readString(va.resolve("H2.html")));
    RenameRefactor.ApplyResult again = RenameRefactor.apply(plan, writer);
    assertTrue(again.written().isEmpty());
    assertEquals("already updated", again.skipped().get(0).reason());
  }

  @Test
  void renameNeverReplacesExistingFileAndRejectsCrossVaultMove() throws Exception {
    note(va, "a", "T.html", "x");
    note(va, "a", "U.html", "keep");
    assertThrows(java.nio.file.FileAlreadyExistsException.class,
        () -> RenameRefactor.renameNote(idx, new NoteKey("a", "T.html"), new NoteKey("a", "U.html"), writer));
    assertEquals("keep", Files.readString(va.resolve("U.html")));
    assertThrows(IllegalArgumentException.class, () -> RenameRefactor.plan(idx, new NoteKey("a", "T.html"), new NoteKey("b", "T.html")));
  }

  @Test
  void storeWriterMakesBackups() throws Exception {
    Path backups = Files.createDirectories(tmp.resolve("backups"));
    NoteStore store = new NoteStore(new BackupManager(backups, 5, 0));
    note(va, "a", "T.html", "");
    note(va, "a", "H.html", "[[T]]");
    RenameRefactor.renameNote(idx, new NoteKey("a", "T.html"), new NoteKey("a", "U.html"), RenameRefactor.storeWriter(store, idx));
    assertEquals("[[U]]", Files.readString(va.resolve("H.html")));
    assertFalse(store.backups().list(va, va.resolve("H.html")).isEmpty(), "previous version backed up");
  }
}
