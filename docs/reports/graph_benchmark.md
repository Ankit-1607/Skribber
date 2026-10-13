# Links / graph engine benchmark

Measured 2026-12-24 with `GraphBenchmark` (JUnit, tag `bench`, excluded from normal runs):

```
mvnw test -Dtest=GraphBenchmark -Dui.excluded=none -Dsurefire.failIfNoSpecifiedTests=false
```

Raw output: `target/bench/graph_benchmark.md`, `target/bench/graph_benchmark_memory.md`.

## Environment

| | |
|---|---|
| CPU | 13th Gen Intel Core i7-1365U (10 cores / 12 threads, laptop, mixed P/E cores) |
| RAM | 31.4 GB |
| Disk | NVMe SSD (KIOXIA KBG50ZNS1T02, 1 TB) |
| OS | Windows 11 Enterprise 10.0.26200 (corporate endpoint security active) |
| JDK | Temurin 21.0.7, default heap, surefire fork |
| Load | Other Maven/pytest builds were running on the same machine at the same time, so treat numbers as indicative (repeat runs varied by up to ~2×). |

## Datasets (`VaultFixtures`, deterministic seed)

- **1,000 notes** (2 MB) and **10,000 notes** (25 MB), plus a second 100-note vault for cross-vault links.
- 10 top-level areas with nested topic folders; 70 % HTML and 30 % TXT notes.
- 3–8 links per note: plain, `|display`, `#heading` and path-qualified links; 2 % unresolved,
  1 % cross-vault.
- Duplicate titles (every 97th note); 1–3 tags per note; 1 % large notes (~200 KB each).
- Graph with placeholders: 1,197 nodes / 5,129 edges (1k) and 10,767 nodes / 54,324 edges (10k).

## Results

"runs" is the number of measurements. p95 is only reported for 10 or more runs. Timings in ms.

| notes | metric | runs | median ms | p95 ms | notes |
|---|---|---|---|---|---|
| 1,000 | fixture size | 1 | - | - | 1000 notes, 2 MB on disk |
| 1,000 | index build from disk: scan + parse + resolve (run 1 = first read) | 5 | 428.228 | - | runs ms: [41650, 274, 346, 428, 549] |
| 1,000 | index heap (approx, GC delta) | 1 | - | - | 2 MB |
| 1,000 | incremental update of one note (content change) | 300 | 0.044 | 0.117 |  |
| 1,000 | add + remove a note (re-resolves links to its title) | 100 | 0.019 | 0.077 |  |
| 1,000 | backlinks query | 300 | 0.028 | 0.073 |  |
| 1,000 | autocomplete suggest (20 results) | 100 | 3.322 | 5.015 | linear scan over titles |
| 1,000 | rename: plan + move + rewrite linking notes + reindex | 20 | 125.877 | 327.585 | avg 3 links rewritten per rename (plan computed twice) |
| 1,000 | index snapshot | 7 | 8.849 | - |  |
| 1,000 | global graph model build (with placeholders) | 7 | 7.767 | - | 1197 nodes, 5129 edges |
| 1,000 | filtered graph build (title + tag) | 7 | 8.461 | - |  |
| 1,000 | global layout, defaults (300 it / 3 s budget) | 3 | 415.000 | - | 300 iterations, converged=false |
| 1,000 | per-iteration cost (50 iterations, no budget) | 1 | 3.620 | - |  |
| 1,000 | local graph depth 1 (build + layout) | 7 | 32.179 | - | avg 9 nodes |
| 1,000 | local graph depth 2 (build + layout) | 7 | 50.546 | - | avg 82 nodes |
| 1,000 | incremental layout after one edit (warm start, changed nodes move) | 5 | 13.149 | - | 6 changed nodes |
| 10,000 | fixture size | 1 | - | - | 10000 notes, 25 MB on disk |
| 10,000 | index build from disk: scan + parse + resolve (run 1 = first read) | 5 | 4724.222 | - | runs ms: [499928, 5567, 4535, 4346, 4724] |
| 10,000 | index heap (approx, GC delta) | 1 | - | - | 28 MB |
| 10,000 | incremental update of one note (content change) | 300 | 0.027 | 0.044 |  |
| 10,000 | add + remove a note (re-resolves links to its title) | 100 | 0.013 | 0.019 |  |
| 10,000 | backlinks query | 300 | 0.014 | 0.038 |  |
| 10,000 | autocomplete suggest (20 results) | 100 | 11.782 | 29.743 | linear scan over titles |
| 10,000 | rename: plan + move + rewrite linking notes + reindex | 20 | 264.493 | 413.947 | avg 5 links rewritten per rename (plan computed twice) |
| 10,000 | index snapshot | 7 | 341.843 | - |  |
| 10,000 | global graph model build (with placeholders) | 7 | 286.692 | - | 10767 nodes, 54324 edges |
| 10,000 | filtered graph build (title + tag) | 7 | 115.128 | - |  |
| 10,000 | global layout, defaults (300 it / 3 s budget) | 3 | 3019.000 | - | 96 iterations, converged=false |
| 10,000 | per-iteration cost (50 iterations, no budget) | 1 | 35.260 | - |  |
| 10,000 | local graph depth 1 (build + layout) | 7 | 128.492 | - | avg 11 nodes |
| 10,000 | local graph depth 2 (build + layout) | 7 | 124.795 | - | avg 112 nodes |
| 10,000 | incremental layout after one edit (warm start, changed nodes move) | 5 | 205.102 | - | 11 changed nodes |

CPU-only index build, without disk (text extraction + parsing + resolution over in-memory file
contents):

| notes | metric | runs | median ms | p95 ms | notes |
|---|---|---|---|---|---|
| 1,000 | index build in memory (extract + parse + resolve, no disk) | 7 | 205.835 | - |  |
| 10,000 | index build in memory (extract + parse + resolve, no disk) | 7 | 538.719 | - |  |

## Observations

- **The first scan of freshly written files is dominated by file-open cost**, most likely
  endpoint security scanning each file on first access. The first run took 41.7 s for 1k notes
  and ~500 s for 10k, which is about 40–50 ms per file. Later scans of the same files took
  0.27–0.55 s (1k) and 4.3–5.6 s (10k). The CPU-only build takes 0.21 s / 0.54 s. A real vault
  that the scanner has already seen should behave like the later runs, but the first indexing
  of a large vault on a machine like this can take minutes. The UI must index in the
  background, show progress and allow cancellation, which `NoteScanner` supports.
- Text extraction originally used regex passes (`HtmlText`) and took ~0.75–1.6 s of CPU for
  25 MB. A single-pass HTML scanner (`NoteText.htmlToText`) brought this to ~0.24 s.
- Incremental work stays below 0.2 ms per operation at 10k notes (p95): a note edit, adding or
  removing a note, a backlinks query.
- Autocomplete is a linear scan: about 12 ms median and 30 ms p95 at 10k. Fine per keystroke
  with debouncing. A title trie would be the next step if it becomes noticeable.
- Rename timings (≈0.1–0.4 s) are dominated by disk I/O: moving one file and rewriting about
  3–5 linking notes.
- Snapshot plus graph-model build takes about 0.3 + 0.3 s at 10k. That is acceptable for
  rebuilding the global graph after an edit, if it runs off the FX thread and is debounced.
- **Global layout does not converge within the default budget.** At 10k nodes each iteration
  costs ~20–35 ms, so the 3 s budget allows ~100–140 of 300 iterations. At 1k, all 300
  iterations finish in 0.4–1.6 s, but the strict convergence threshold is still not met. The
  layout is usable but not settled. The UI should draw intermediate results and keep
  refining in the background (warm start), or default to the local graph for large vaults.
- Local graphs (depth 1–2, ~10–110 nodes) take 30–130 ms, mostly building the full graph model
  first. Incremental layout after an edit takes 13 ms (1k) and ~140–200 ms (10k). That cost is
  dominated by rebuilding the quadtree over all nodes on every iteration, even though only a
  few nodes move.
- Index heap is roughly 2 MB (1k) and 28 MB (10k), measured as a GC delta, so approximate.

## Limitations

- Synthetic notes; real vaults have different link densities and note sizes.
- Single machine, concurrent background load, no JMH (simple wall-clock with warm-up by
  repetition).
- Layout quality (edge crossings, readability) is not measured, only time and iteration counts.
