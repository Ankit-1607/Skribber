package skrib.links;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LinkIndexTest {
  LinkIndex idx;
  static final String A = "va";
  static final String B = "vb";

  @BeforeEach
  void setUp() {
    idx = new LinkIndex();
    idx.openVault(A, "Alpha", Path.of("alpha"));
    idx.openVault(B, "Beta", Path.of("beta"));
  }

  static NoteKey k(String v, String p) {
    return new NoteKey(v, p);
  }

  private Resolution res(NoteKey from, String text) {
    return idx.outgoing(from).stream().filter(l -> l.ref().raw().equals(text)).findFirst().orElseThrow().resolution();
  }

  @Test
  void keysAreCaseInsensitiveButPreserveCase() {
    NoteKey a = k("VA", "Folder\\My Note.HTML");
    assertEquals(k("va", "folder/my note.html"), a);
    assertEquals(a.hashCode(), k("va", "folder/my note.html").hashCode());
    assertEquals("My Note", a.title());
    assertEquals("Folder", a.folder());
    assertEquals("Folder/My Note", a.pathWithoutExtension());
  }

  @Test
  void resolvesTitlesCaseInsensitivelyAndBacklinks() {
    idx.put(k(A, "Home.html"), "go [[target note]] and [[Missing]]");
    idx.put(k(A, "Target Note.txt"), "back to [[home]]");
    assertEquals(new Resolution.Resolved(k(A, "Target Note.txt"), List.of()), res(k(A, "Home.html"), "[[target note]]"));
    assertInstanceOf(Resolution.Unresolved.class, res(k(A, "Home.html"), "[[Missing]]"));
    assertEquals(List.of(k(A, "Home.html")), idx.backlinks(k(A, "target note.txt")).stream().map(LinkIndex.Link::from).toList());
    assertEquals(1, idx.problems().stream().filter(LinkIndex.BrokenLink::isBroken).count());
  }

  @Test
  void incrementalAddRemoveAndRename() {
    idx.put(k(A, "Home.html"), "[[Later]]");
    assertInstanceOf(Resolution.Unresolved.class, res(k(A, "Home.html"), "[[Later]]"));
    idx.put(k(A, "Later.html"), "");
    assertTrue(res(k(A, "Home.html"), "[[Later]]").isResolved(), "adding the target resolves existing links");
    idx.rename(k(A, "Later.html"), k(A, "Sub/Renamed.html"));
    assertInstanceOf(Resolution.Unresolved.class, res(k(A, "Home.html"), "[[Later]]"));
    assertTrue(idx.backlinks(k(A, "Sub/Renamed.html")).isEmpty());
    idx.put(k(A, "Home.html"), "[[Renamed]]"); // external change: re-index one note
    assertTrue(idx.outgoing(k(A, "Home.html")).get(0).resolution().isResolved());
    assertEquals(1, idx.backlinks(k(A, "Sub/Renamed.html")).size());
    idx.remove(k(A, "Sub/Renamed.html"));
    assertInstanceOf(Resolution.Unresolved.class, res(k(A, "Home.html"), "[[Renamed]]"));
    assertFalse(idx.contains(k(A, "Sub/Renamed.html")));
  }

  @Test
  void duplicateTitlesPreferSameFolderThenShortestPathElseAmbiguous() {
    idx.put(k(A, "x/Dup.html"), "");
    idx.put(k(A, "y/Dup.html"), "");
    idx.put(k(A, "x/From.html"), "[[Dup]]");
    idx.put(k(A, "z/From2.html"), "[[Dup]]");
    idx.put(k(A, "Dup.txt"), "");
    Resolution same = res(k(A, "x/From.html"), "[[Dup]]");
    assertEquals(k(A, "x/Dup.html"), ((Resolution.Resolved) same).target());
    assertEquals(2, ((Resolution.Resolved) same).alternatives().size());
    Resolution shortest = res(k(A, "z/From2.html"), "[[Dup]]");
    assertEquals(k(A, "Dup.txt"), ((Resolution.Resolved) shortest).target());
    idx.remove(k(A, "Dup.txt"));
    Resolution amb = res(k(A, "z/From2.html"), "[[Dup]]");
    assertInstanceOf(Resolution.Ambiguous.class, amb);
    assertEquals(2, ((Resolution.Ambiguous) amb).candidates().size());
    assertTrue(idx.problems().stream().anyMatch(p -> p.reason() == LinkIndex.Reason.AMBIGUOUS));
    assertTrue(idx.problems().stream().anyMatch(p -> p.reason() == LinkIndex.Reason.DUPLICATE_TITLE));
  }

  @Test
  void pathQualifiedExactThenSuffix() {
    idx.put(k(A, "a/b/Plan.html"), "");
    idx.put(k(A, "c/Plan.html"), "");
    idx.put(k(A, "From.html"), "[[a/b/Plan]] [[b/plan]] [[c/Plan.html]] [[q/Plan]]");
    assertEquals(k(A, "a/b/Plan.html"), ((Resolution.Resolved) res(k(A, "From.html"), "[[a/b/Plan]]")).target());
    assertEquals(k(A, "a/b/Plan.html"), ((Resolution.Resolved) res(k(A, "From.html"), "[[b/plan]]")).target());
    assertEquals(k(A, "c/Plan.html"), ((Resolution.Resolved) res(k(A, "From.html"), "[[c/Plan.html]]")).target());
    assertInstanceOf(Resolution.Unresolved.class, res(k(A, "From.html"), "[[q/Plan]]"));
  }

  @Test
  void crossVaultAndClosedVault() {
    idx.put(k(B, "Shared.html"), "");
    idx.put(k(A, "Home.html"), "[[beta:Shared]] [[Shared]] [[Gamma:Thing]]");
    assertEquals(k(B, "Shared.html"), ((Resolution.Resolved) res(k(A, "Home.html"), "[[beta:Shared]]")).target());
    assertInstanceOf(Resolution.Unresolved.class, res(k(A, "Home.html"), "[[Shared]]"), "bare links stay in the same vault");
    assertEquals(new Resolution.VaultNotOpen("Gamma"), res(k(A, "Home.html"), "[[Gamma:Thing]]"));
    LinkIndex.BrokenLink closed = idx.problems().stream().filter(p -> p.reason() == LinkIndex.Reason.VAULT_NOT_OPEN).findFirst().orElseThrow();
    assertFalse(closed.isBroken());
    idx.closeVault(B);
    assertEquals(new Resolution.VaultNotOpen("beta"), res(k(A, "Home.html"), "[[beta:Shared]]"));
    assertTrue(idx.backlinks(k(B, "Shared.html")).isEmpty());
    idx.openVault(B, "Beta", Path.of("beta"));
    idx.put(k(B, "Shared.html"), "");
    assertTrue(res(k(A, "Home.html"), "[[beta:Shared]]").isResolved(), "reopening resolves again");
  }

  @Test
  void lineLinkKeepsBacklinkAndEdgeButRequiresUnambiguousVault() {
    NoteKey home = k(A, "Home.html");
    NoteKey shared = k(B, "docs/Shared.html");
    String raw = "[[|line=2|Beta:Shared|the line]]";
    idx.put(shared, "");
    idx.put(home, raw);
    assertEquals(raw, idx.backlinks(shared).getFirst().ref().raw());
    assertTrue(idx.snapshot().edges().contains(new LinkIndex.Edge(home, shared, 1)));
    idx.openVault("duplicate", "bEtA", Path.of("another-beta"));
    assertInstanceOf(Resolution.AmbiguousVault.class, res(home, raw));
    assertTrue(idx.backlinks(shared).isEmpty());
    assertTrue(idx.suggest("Beta:Sha", home, 10).isEmpty());
    idx.closeVault("duplicate");
    assertEquals(shared, idx.suggest("Beta:Sha", home, 10).getFirst().key());
  }

  @Test
  void cyclesSelfLinksAndIsolated() {
    idx.put(k(A, "One.html"), "[[Two]] [[#Top]] [[One]]");
    idx.put(k(A, "Two.html"), "[[One]]");
    idx.put(k(A, "Alone.html"), "no links");
    assertEquals(k(A, "One.html"), ((Resolution.Resolved) res(k(A, "One.html"), "[[#Top]]")).target());
    assertEquals(2, idx.backlinks(k(A, "One.html")).stream().map(LinkIndex.Link::from).distinct().count());
    assertTrue(idx.backlinks(k(A, "Alone.html")).isEmpty());
    LinkIndex.Snapshot s = idx.snapshot();
    assertEquals(3, s.notes().size());
    assertTrue(s.edges().stream().anyMatch(e -> e.from().equals(k(A, "One.html")) && e.to().equals(k(A, "One.html")) && e.count() == 2));
  }

  @Test
  void tagsAndSuggestions() {
    idx.put(k(A, "Project Plan.html"), "#work #Q1");
    idx.put(k(A, "Planning.html"), "#work");
    idx.put(k(A, "My plan.html"), "");
    idx.put(k(B, "Plan.html"), "");
    assertEquals(Set.of("work", "q1"), idx.tags(k(A, "Project Plan.html")));
    assertEquals(2, idx.allTags().get("work"));
    List<LinkIndex.Suggestion> s = idx.suggest("plan", A, 10);
    assertEquals(List.of("Planning", "My plan", "Project Plan", "Plan"), s.stream().map(LinkIndex.Suggestion::title).toList());
    assertEquals("Beta:Plan", s.get(3).linkText());
    assertEquals(2, idx.suggest("plan", A, 2).size());
  }

  @Test
  void duplicateTitleSuggestionUsesPath() {
    idx.put(k(A, "x/Dup.html"), "");
    idx.put(k(A, "y/Dup.html"), "");
    assertEquals(List.of("x/Dup", "y/Dup"), idx.suggest("dup", A, 5).stream().map(LinkIndex.Suggestion::linkText).toList());
  }

  @Test
  void concurrentReadsAndWritesDoNotCorrupt() throws Exception {
    Thread w = new Thread(() -> {
      for (int i = 0; i < 2000; i++) idx.put(k(A, "n" + (i % 50) + ".html"), "[[n" + ((i + 1) % 50) + "]]");
    });
    w.start();
    for (int i = 0; i < 2000; i++) {
      idx.backlinks(k(A, "n1.html"));
      idx.snapshot();
    }
    w.join();
    for (int i = 0; i < 50; i++) assertEquals(1, idx.backlinks(k(A, "n" + i + ".html")).size());
  }
}
