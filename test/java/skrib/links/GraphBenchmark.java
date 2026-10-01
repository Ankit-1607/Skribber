package skrib.links;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import skrib.graph.ForceLayout;
import skrib.graph.GraphModel;

/**
 * Benchmark (tag "bench", excluded by default). Run:
 * {@code mvnw test -Dtest=GraphBenchmark -Dui.excluded=none -Dsurefire.failIfNoSpecifiedTests=false}
 * Writes target/bench/graph_benchmark.md (copied into docs/reports by hand).
 */
@Tag("bench")
class GraphBenchmark {
  @TempDir Path tmp;
  private final StringBuilder md = new StringBuilder();

  @Test
  void run() throws Exception {
    md.append("| notes | metric | runs | median ms | p95 ms | notes |\n|---|---|---|---|---|---|\n");
    for (int n : new int[] {1_000, 10_000}) bench(n);
    Path out = Paths.get("target", "bench", "graph_benchmark.md");
    Files.createDirectories(out.getParent());
    Files.writeString(out, md.toString());
    System.out.println(md);
  }

  /** CPU-only index build (no disk): text extraction + parsing + resolution. */
  @Test
  void inMemory() throws Exception {
    md.append("| notes | metric | runs | median ms | p95 ms | notes |\n|---|---|---|---|---|---|\n");
    for (int n : new int[] {1_000, 10_000}) {
      Map<String, String> files = VaultFixtures.generate(n, "Other", 7);
      List<Double> t = new ArrayList<>();
      for (int run = 0; run < 7; run++) {
        long t0 = System.nanoTime();
        LinkIndex idx = new LinkIndex();
        idx.openVault("main", "Main", tmp);
        List<LinkIndex.NoteInfo> infos = new ArrayList<>(files.size());
        files.forEach((rel, content) -> infos.add(LinkIndex.parse(new NoteKey("main", rel),
            NoteText.extract(rel.substring(rel.lastIndexOf('/') + 1), content))));
        idx.putAll(infos);
        t.add(ms(t0));
      }
      row(n, "index build in memory (extract + parse + resolve, no disk)", 7, t, "");
    }
    Path out = Paths.get("target", "bench", "graph_benchmark_memory.md");
    Files.createDirectories(out.getParent());
    Files.writeString(out, md.toString());
  }

  private void bench(int n) throws IOException {
    Path main = tmp.resolve("v" + n);
    Path other = tmp.resolve("other" + n);
    VaultFixtures.Fixture fx = VaultFixtures.write(main, n, "Other", 7);
    VaultFixtures.write(other, 100, null, 8);
    row(n, "fixture size", 1, List.of(0.0), fx.relPaths().size() + " notes, " + fx.bytes() / 1024 / 1024 + " MB on disk");

    // run 1 is the first read of freshly written files (may include endpoint-security scanning); report every run
    List<Double> scan = new ArrayList<>();
    LinkIndex idx = null;
    for (int run = 0; run < 5; run++) {
      System.gc();
      long t0 = System.nanoTime();
      LinkIndex i = new LinkIndex();
      i.openVault("main", "Main", main);
      i.openVault("other", "Other", other);
      NoteScanner.scan(i, "main", main, null, () -> false);
      NoteScanner.scan(i, "other", other, null, () -> false);
      scan.add(ms(t0));
      idx = i;
    }
    row(n, "index build from disk: scan + parse + resolve (run 1 = first read)", 5, scan,
        "runs ms: " + scan.stream().map(d -> String.valueOf(Math.round(d))).toList());

    Runtime rt = Runtime.getRuntime();
    LinkIndex probe = null;
    System.gc();
    long before = rt.totalMemory() - rt.freeMemory();
    probe = new LinkIndex();
    probe.openVault("main", "Main", main);
    NoteScanner.scan(probe, "main", main, null, () -> false);
    System.gc();
    long after = rt.totalMemory() - rt.freeMemory();
    row(n, "index heap (approx, GC delta)", 1, List.of(0.0), Math.max(0, (after - before) / 1024 / 1024) + " MB");
    probe.size();

    Random r = new Random(3);
    List<NoteKey> keys = idx.notesIn("main");
    List<Double> upd = new ArrayList<>();
    for (int k = 0; k < 300; k++) {
      NoteKey key = keys.get(r.nextInt(keys.size()));
      String text = "edited [[Note " + r.nextInt(n) + "]] [[Note " + r.nextInt(n) + "|x]] #tag" + r.nextInt(50);
      long t0 = System.nanoTime();
      idx.put(key, text);
      upd.add(ms(t0));
    }
    row(n, "incremental update of one note (content change)", 300, upd, "");

    List<Double> addRemove = new ArrayList<>();
    for (int k = 0; k < 100; k++) {
      NoteKey key = new NoteKey("main", "New/Note " + r.nextInt(n) + " copy.html");
      long t0 = System.nanoTime();
      idx.put(key, "[[Note 1]]");
      idx.remove(key);
      addRemove.add(ms(t0));
    }
    row(n, "add + remove a note (re-resolves links to its title)", 100, addRemove, "");

    List<Double> back = new ArrayList<>();
    for (int k = 0; k < 300; k++) {
      NoteKey key = keys.get(r.nextInt(keys.size()));
      long t0 = System.nanoTime();
      idx.backlinks(key);
      back.add(ms(t0));
    }
    row(n, "backlinks query", 300, back, "");

    List<Double> sugg = new ArrayList<>();
    for (int k = 0; k < 100; k++) {
      long t0 = System.nanoTime();
      idx.suggest("note " + r.nextInt(100), "main", 20);
      sugg.add(ms(t0));
    }
    row(n, "autocomplete suggest (20 results)", 100, sugg, "linear scan over titles");

    // rename plan + apply on disk (most-linked notes first)
    List<Double> ren = new ArrayList<>();
    int linksUpdated = 0;
    RenameRefactor.NoteWriter w = (note, file, content) -> Files.writeString(file, content);
    List<NoteKey> targets = new ArrayList<>(keys.subList(0, Math.min(keys.size(), 400)));
    for (int k = 0; k < 20; k++) {
      NoteKey from = targets.get(k * 7);
      if (!idx.contains(from)) continue;
      NoteKey to = new NoteKey("main", from.folder() + "/Renamed " + k + ".html");
      long t0 = System.nanoTime();
      RenameRefactor.Plan plan = RenameRefactor.plan(idx, from, to);
      RenameRefactor.renameNote(idx, from, to, w);
      ren.add(ms(t0));
      linksUpdated += plan.linkCount();
    }
    row(n, "rename: plan + move + rewrite linking notes + reindex", ren.size(), ren,
        "avg " + (ren.isEmpty() ? 0 : linksUpdated / ren.size()) + " links rewritten per rename (plan computed twice)");

    List<Double> snap = new ArrayList<>();
    List<Double> model = new ArrayList<>();
    GraphModel g = null;
    for (int k = 0; k < 7; k++) {
      long t0 = System.nanoTime();
      LinkIndex.Snapshot s = idx.snapshot();
      snap.add(ms(t0));
      t0 = System.nanoTime();
      g = GraphModel.build(s, GraphModel.Filter.all().withPlaceholders(true));
      model.add(ms(t0));
    }
    row(n, "index snapshot", 7, snap, "");
    row(n, "global graph model build (with placeholders)", 7, model, g.nodes().size() + " nodes, " + g.edges().size() + " edges");

    List<Double> filt = new ArrayList<>();
    for (int k = 0; k < 7; k++) {
      LinkIndex.Snapshot s = idx.snapshot();
      long t0 = System.nanoTime();
      GraphModel.build(s, GraphModel.Filter.all().withTitle("note 1").withTags(Set.of("tag3")));
      filt.add(ms(t0));
    }
    row(n, "filtered graph build (title + tag)", 7, filt, "");

    ForceLayout.Result lay = null;
    List<Double> layout = new ArrayList<>();
    for (int k = 0; k < 3; k++) {
      lay = ForceLayout.layout(g, null, ForceLayout.Options.defaults(), () -> false);
      layout.add((double) lay.millis());
    }
    row(n, "global layout, defaults (300 it / 3 s budget)", 3, layout,
        lay.iterations() + " iterations, converged=" + lay.converged());
    ForceLayout.Result fixedIt = ForceLayout.layout(g, null, ForceLayout.Options.defaults().withBudget(0).withIterations(50), () -> false);
    row(n, "per-iteration cost (50 iterations, no budget)", 1, List.of(fixedIt.millis() / 50.0), "");

    LinkIndex.Snapshot s = idx.snapshot();
    NoteKey center = keys.get(5);
    for (int depth : new int[] {1, 2}) {
      List<Double> local = new ArrayList<>();
      int nodes = 0;
      for (int k = 0; k < 7; k++) {
        long t0 = System.nanoTime();
        GraphModel lg = GraphModel.local(s, keys.get(k * 11), depth, GraphModel.Filter.all());
        ForceLayout.layout(lg, null, ForceLayout.Options.defaults(), () -> false);
        local.add(ms(t0));
        nodes += lg.nodes().size();
      }
      row(n, "local graph depth " + depth + " (build + layout)", 7, local, "avg " + nodes / 7 + " nodes");
    }

    idx.put(center, "[[Note 1]] [[Note 2]] [[Note 3]]");
    GraphModel g2 = GraphModel.build(idx.snapshot(), GraphModel.Filter.all().withPlaceholders(true));
    Set<String> changed = GraphModel.changedNodes(g, g2);
    List<Double> inc = new ArrayList<>();
    for (int k = 0; k < 5; k++) {
      long t0 = System.nanoTime();
      ForceLayout.layout(g2, lay.positions(), ForceLayout.Options.incremental(changed), () -> false);
      inc.add(ms(t0));
    }
    row(n, "incremental layout after one edit (warm start, changed nodes move)", 5, inc, changed.size() + " changed nodes");
  }

  private void row(int n, String metric, int runs, List<Double> values, String note) {
    List<Double> v = new ArrayList<>(values);
    Collections.sort(v);
    double med = v.get(v.size() / 2);
    double p95 = v.get(Math.min(v.size() - 1, (int) Math.ceil(v.size() * 0.95) - 1));
    boolean info = runs == 1 && values.size() == 1 && values.get(0) == 0.0;
    md.append(String.format("| %,d | %s | %d | %s | %s | %s |%n", n, metric, runs,
        info ? "-" : String.format("%.3f", med), info || runs < 10 ? "-" : String.format("%.3f", p95), note));
  }

  private static double ms(long t0) {
    return (System.nanoTime() - t0) / 1e6;
  }
}
