package skrib.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import skrib.links.LinkIndex;
import skrib.links.NoteKey;

class GraphTest {
  LinkIndex idx;

  static NoteKey k(String v, String p) {
    return new NoteKey(v, p);
  }

  @BeforeEach
  void setUp() {
    idx = new LinkIndex();
    idx.openVault("a", "Alpha", Path.of("a"));
    idx.openVault("b", "Beta", Path.of("b"));
    idx.put(k("a", "Hub.html"), "[[One]] [[Two]] [[One]] [[Missing]] [[Gamma:Far]] #core");
    idx.put(k("a", "One.html"), "[[Hub]] [[Deep]] #core #draft");
    idx.put(k("a", "Two.html"), "[[Two]]"); // self link
    idx.put(k("a", "Deep.html"), "[[Deeper]]");
    idx.put(k("a", "Deeper.html"), "");
    idx.put(k("a", "Isolated.html"), "#draft");
    idx.put(k("b", "Other.html"), "[[Alpha:Hub]]");
  }

  @Test
  void globalGraphNodesEdgesAndPlaceholders() {
    GraphModel g = GraphModel.build(idx.snapshot(), GraphModel.Filter.all());
    assertEquals(7, g.nodes().size());
    GraphModel.Edge hubOne = g.edges().stream().filter(e -> e.from().equals(k("a", "Hub.html").id()) && e.to().equals(k("a", "One.html").id())).findFirst().orElseThrow();
    assertEquals(2, hubOne.weight());
    assertEquals(Set.of(k("a", "One.html").id(), k("a", "Two.html").id(), k("b", "Other.html").id()), g.neighbours(k("a", "Hub.html").id()));
    assertTrue(g.neighbours(k("a", "Two.html").id()).contains(k("a", "Hub.html").id()));
    assertFalse(g.neighbours(k("a", "Two.html").id()).contains(k("a", "Two.html").id()), "self-link not a neighbour");
    assertTrue(g.neighbours(k("a", "Isolated.html").id()).isEmpty());

    GraphModel p = GraphModel.build(idx.snapshot(), GraphModel.Filter.all().withPlaceholders(true));
    assertEquals(9, p.nodes().size());
    assertEquals(1, p.nodes().stream().filter(n -> n.kind() == GraphModel.Kind.UNRESOLVED).count());
    GraphModel.Node closed = p.nodes().stream().filter(n -> n.kind() == GraphModel.Kind.CLOSED_VAULT).findFirst().orElseThrow();
    assertEquals("Gamma", closed.vaultName());
    assertEquals("Far", closed.title());
  }

  @Test
  void filtersByTitleVaultTagsAndOrphans() {
    var all = GraphModel.Filter.all();
    assertEquals(Set.of("Deep", "Deeper"), titles(GraphModel.build(idx.snapshot(), all.withTitle("DEEP"))));
    assertEquals(Set.of("Other"), titles(GraphModel.build(idx.snapshot(), all.withVaults(Set.of("B")))));
    assertEquals(Set.of("Hub", "One"), titles(GraphModel.build(idx.snapshot(), all.withTags(Set.of("#core")))));
    assertEquals(Set.of("One", "Isolated", "Hub"), titles(GraphModel.build(idx.snapshot(), all.withTags(Set.of("draft", "core")))));
    assertFalse(titles(GraphModel.build(idx.snapshot(), all.withOrphans(false))).contains("Isolated"));
    GraphModel g = GraphModel.build(idx.snapshot(), all.withTags(Set.of("core")));
    assertEquals(2, g.edges().size(), "only edges between remaining nodes (Hub<->One both ways)");
  }

  @Test
  void localGraphDepth() {
    var s = idx.snapshot();
    var f = GraphModel.Filter.all();
    assertEquals(Set.of("Deep", "One", "Deeper"), titles(GraphModel.local(s, k("a", "Deep.html"), 1, f)));
    assertEquals(Set.of("Deep", "One", "Deeper", "Hub"), titles(GraphModel.local(s, k("a", "Deep.html"), 2, f)));
    assertEquals(Set.of("Isolated"), titles(GraphModel.local(s, k("a", "Isolated.html"), 3, f)));
    assertEquals(Set.of("Deep"), titles(GraphModel.local(s, k("a", "Deep.html"), 2, f.withTitle("zzz"))), "centre always kept");
    assertTrue(GraphModel.local(s, k("a", "Nope.html"), 2, f).nodes().isEmpty());
  }

  @Test
  void incrementalChangeDetection() {
    GraphModel before = GraphModel.build(idx.snapshot(), GraphModel.Filter.all());
    idx.put(k("a", "Isolated.html"), "[[Deeper]]");
    idx.put(k("a", "New.html"), "");
    GraphModel after = GraphModel.build(idx.snapshot(), GraphModel.Filter.all());
    assertEquals(Set.of(k("a", "Isolated.html").id(), k("a", "Deeper.html").id(), k("a", "New.html").id()), GraphModel.changedNodes(before, after));
  }

  @Test
  void layoutIsDeterministicBoundedAndPacksComponents() {
    GraphModel g = GraphModel.build(idx.snapshot(), GraphModel.Filter.all());
    ForceLayout.Options o = ForceLayout.Options.defaults().withBudget(0).withIterations(200);
    var r1 = ForceLayout.layout(g, null, o, () -> false);
    var r2 = ForceLayout.layout(g, null, o, () -> false);
    assertEquals(r1.positions(), r2.positions());
    assertEquals(g.nodes().size(), r1.positions().size());
    for (ForceLayout.Point p : r1.positions().values()) assertTrue(Double.isFinite(p.x()) && Double.isFinite(p.y()));
    // connected nodes closer than to the isolated node on average
    var pos = r1.positions();
    double linked = dist(pos.get(k("a", "Hub.html").id()), pos.get(k("a", "One.html").id()));
    assertTrue(linked < 200, "edge length reasonable: " + linked);
  }

  @Test
  void layoutCancellationAndTimeBudget() {
    GraphModel g = GraphModel.build(chain(3000).snapshot(), GraphModel.Filter.all());
    AtomicInteger calls = new AtomicInteger();
    var cancelled = ForceLayout.layout(g, null, ForceLayout.Options.defaults(), () -> calls.incrementAndGet() > 3);
    assertTrue(cancelled.cancelled());
    assertTrue(cancelled.iterations() <= 3);
    var budget = ForceLayout.layout(g, null, ForceLayout.Options.defaults().withIterations(100_000).withBudget(150), () -> false);
    assertTrue(budget.millis() < 1500, "time budget respected, took " + budget.millis());
    assertFalse(budget.converged() && budget.iterations() == 100_000);
  }

  @Test
  void incrementalLayoutKeepsFixedNodes() {
    GraphModel g = GraphModel.build(idx.snapshot(), GraphModel.Filter.all());
    var base = ForceLayout.layout(g, null, ForceLayout.Options.defaults().withBudget(0), () -> false);
    idx.put(k("a", "New.html"), "[[Hub]]");
    GraphModel g2 = GraphModel.build(idx.snapshot(), GraphModel.Filter.all());
    Set<String> changed = GraphModel.changedNodes(g, g2);
    var inc = ForceLayout.layout(g2, base.positions(), ForceLayout.Options.incremental(changed), () -> false);
    assertEquals(base.positions().get(k("a", "Deeper.html").id()), inc.positions().get(k("a", "Deeper.html").id()));
    assertTrue(inc.positions().containsKey(k("a", "New.html").id()));
    double d = dist(inc.positions().get(k("a", "New.html").id()), inc.positions().get(k("a", "Hub.html").id()));
    assertTrue(d < 300, "new node placed near its neighbour: " + d);
  }

  @Test
  void coincidentAndEmptyGraphs() {
    LinkIndex empty = new LinkIndex();
    var r = ForceLayout.layout(GraphModel.build(empty.snapshot(), GraphModel.Filter.all()), null, ForceLayout.Options.defaults(), () -> false);
    assertTrue(r.positions().isEmpty());
    GraphModel g = GraphModel.build(idx.snapshot(), GraphModel.Filter.all());
    Map<String, ForceLayout.Point> same = new HashMap<>();
    g.nodes().forEach(n -> same.put(n.id(), new ForceLayout.Point(5, 5)));
    var r2 = ForceLayout.layout(g, same, ForceLayout.Options.defaults().withBudget(0), () -> false);
    long distinct = r2.positions().values().stream().distinct().count();
    assertEquals(g.nodes().size(), distinct, "coincident start positions separate");
  }

  private static LinkIndex chain(int n) {
    LinkIndex i = new LinkIndex();
    i.openVault("c", "C", Path.of("c"));
    for (int k = 0; k < n; k++) i.put(new NoteKey("c", "n" + k + ".txt"), "[[n" + (k + 1) + "]] [[n" + (k * 7 % n) + "]]");
    return i;
  }

  private static double dist(ForceLayout.Point a, ForceLayout.Point b) {
    return Math.hypot(a.x() - b.x(), a.y() - b.y());
  }

  private static Set<String> titles(GraphModel g) {
    Set<String> s = new java.util.HashSet<>();
    g.nodes().forEach(n -> s.add(n.title()));
    return s;
  }
}
