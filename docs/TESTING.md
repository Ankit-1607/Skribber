# Testing

## Commands

```powershell
# Java: unit + integration tests (default build; UI and benchmark tests excluded)
.\mvnw.cmd -B verify

# Java: also the desktop UI acceptance tests (TestFX; real windows, isolated temp vaults and homes)
.\mvnw.cmd -B test -Pui-tests
.\mvnw.cmd -B test -Pui-tests,headless          # same, offscreen (Monocle), for CI agents without a desktop
.\mvnw.cmd -B test -Pui-tests "-Dtest=LinksUiTest"   # one class

# Graph/link benchmark (1k / 10k synthetic notes; slow)
.\mvnw.cmd -B test "-Dtest=GraphBenchmark" "-Dui.excluded=none"

# Python (worker + ML tooling)
cd gesture-worker
.venv\Scripts\python -m pytest

# Worker smoke checks
.venv\Scripts\python -m skrib_worker --self-test             # model loads, MediaPipe runs on a blank frame
.venv\Scripts\python -m skrib_worker --simulate demo --fast  # prints the protocol stream for a synthetic session

# Gesture evaluation (synthetic sessions at 15/30/60 fps, near/mid/far hands; checks targets)
.venv\Scripts\python -m skrib_ml.gesture_eval
```

UI tests use `SkribHarness`: each test gets its own temporary vaults and app home
(`-Dskrib.home`), never touches the real profile, needs no camera or worker (gesture tests inject
real protocol lines into the production parser/dispatcher), and waits on conditions instead of
fixed sleeps. Screenshots are written to `target/ui-shots`. Where a test deliberately asserts that
*nothing* happens (for example no scrolling behind a dialog), it waits a short, documented
interval, because absence cannot be awaited.

CI (`.github/workflows/ci.yml`) runs the default Java build and the Python suite on
`windows-latest` for every push and pull request.

## Latest results (2026-12-25, Windows 11, JDK 21.0.7, CPython 3.12.16)

| Suite | Result |
|---|---|
| Java default (`mvnw -B verify`) | **163 tests, 0 failures, 0 errors, 0 skipped** |
| Java with UI tests (`mvnw -B test -Pui-tests`) | **218 tests, 0 failures, 0 errors, 0 skipped** |
| Python (`pytest`) | **220 passed**, 0 failed |
| Gesture evaluation (synthetic) | all 20 targets met ([reports/gesture_eval_synthetic.md](reports/gesture_eval_synthetic.md)) |

`EditorLayoutUiTest` was also run at Windows display scaling 100 %, 125 % and 150 %
(`-Dglass.win.uiScale`). One flaky case was seen and fixed during this work: `HelpUiTest` sends a
real F1 key press, which can be lost while Windows is still moving focus to the test window; the
test now waits for focus and retries the key press.

## Inventory (Java, `test/java`)

| Class | Tests | Covers |
|---|---|---|
| `workspace.WorkspaceTest` | 9 | Canonical identity (case, `..`, junctions), overlap refusal, status, relocate, restore of missing vaults |
| `settings.SettingsTest` | 15 | Defaults, legacy import, schema 1 → 2 migration, corrupt file preserved, sanitising, profiles, shortcut upgrades never reset custom keys |
| `actions.ActionRegistryTest` | 5 | Destructive vs. gesture-safe, gesture source refused for unsafe actions, palette ranking |
| `notes.NotesTest` | 20 | Atomic writes, backups, names (`New Skrib (N)`, case-insensitive, no overwrite), scan/sort, search, export/import |
| `notes.DraftStoreTest`, `notes.VaultToolsTest` | 2 + 5 | Recovery drafts (Unicode, case-insensitive identity, corrupt kept); verified ZIP backup, cancel leaves nothing, unused attachments (relative/encoded/Markdown refs), export folder never reused, Markdown images/code |
| `links.*` (4 classes), `graph.GraphTest` | 29 + 8 | Link syntax and tags, resolution rules, incremental index, rename planning/applying, read-only operations never write into vaults, graph filters, local graph, layout determinism/cancel |
| `editor.NoteEditor*` (3 classes) | 22 | Byte-exact round trip, legacy markup, Unicode/emoji/RTL, active content read-only, links, autocomplete, IME, checklists, find/replace, images restricted to the vault, full-height fill |
| `help.HelpContentTest` | 6 | Packaged help byte-identical to `docs/help`, links resolve, settings tabs named in help exist, escaping, search ranking, live shortcut table |
| `gesture.GestureTest`, `gesture.GestureDispatchTest` | 10 + 10 | Scroll controller, profiles, rate limit; value-0 stop without tail, pinch-pan deltas (no jump, watchdog), select, opt-in pause toggle (works while paused, never resumes behind a dialog), new event fields, latency stats |
| `ipc.ProtocolTest` | 16 | Message validation, seq guard, command envelope |
| `worker.*` (3 classes) | 14 | Lifecycle with a fake worker (handshake, heartbeat, crash/restart budget, hung worker, kill of child processes), packaged-worker resolution, real Python worker end to end |
| **UI** `ui.EditorLayoutUiTest` | 2 | Editor fills ≥ 97 % of its area at several sizes, maximised, sidebar hidden; last line reachable |
| **UI** `ui.WorkspaceUiTest` | 2 | Two vaults, tabs with vault identity, Ctrl+S to disk, case-variant path not reopened, dark theme, restart restores vaults/tabs/theme, close keeps folder; missing vault shown, not dropped |
| **UI** `ui.NamingUiTest` | 1 | New-note dialog suggests the lowest free `New Skrib (N)` (case-insensitive across types), refuses taken names, never overwrites |
| **UI** `ui.LinksUiTest` | 1 | Backlinks, tags, cross-vault links, broken-links view, rename with link update and backups (code untouched), graph zoom, gesture pan, select-to-open, tag filter |
| **UI** `ui.GestureUiTest` | 1 | Production gesture path: context routing (notes list vs. editor), select ignored in editor, scroll stops on the value-0 update, pan outside graph does nothing, modal dialog blocks everything, opt-in pause; app-side latency measurement pass |
| **UI** `ui.RecoveryUiTest` | 3 | Crash → restore as unsaved → save; draft of a deleted note becomes a new note without overwriting; "decide later" keeps drafts, discard needs a second confirmation |
| **UI** `ui.HelpUiTest` | 2 | F1 opens Help, section search with highlighting, live shortcuts, topic links; every `Menu › Item` path quoted in Help exists in the real menus |

Python tests (`gesture-worker/tests`) cover config validation, the protocol, handedness and hand
selection, the kinematic recognizer (relaxed swipes, scroll, pinch-pan, select, pause toggle,
rejections; finger-motion replays: flick → sustained hold → stop on return in both directions at
15/30/60 fps and both hands, repeats without hand loss, fast return without reversal, 4 s hold,
stop on hand loss / pause with no self-restart, swipe after scroll release), the policy state machine (release grace, value-0 stop, pause passthrough), the worker
as a subprocess, and the ML tooling.

## Measured performance

| What | Result | Source |
|---|---|---|
| App-side gesture latency (line arrival → action done / next frame) | p50 2.0 / 8.2 ms, p95 2.8 / 14.9 ms (40 swipes) | `GestureUiTest` measurement pass, [reports/gesture_latency.md](reports/gesture_latency.md) |
| Scroll start / stop → frame | p95 34 ms / 14 ms (10 cycles) | same |
| Worker-side delay, end of stroke → event (synthetic, modelled) | ~190 ms p50; detection ~74 ms/frame | [reports/gesture_latency.md](reports/gesture_latency.md) |
| Link index, graph, rename at 1k / 10k notes | see report | [reports/graph_benchmark.md](reports/graph_benchmark.md) |

## Not yet tested (honest gaps)

- **Flick-and-hold scrolling and relaxed swipes on a real webcam**: the replay tests above use
  synthetic landmarks with synthetic jitter. They show the logic is right, not that it works with a
  real hand and camera; that needs G5, G5b, G5c, G12–G14 in REAL_CAMERA_CHECKS.md.
- **Real camera**: no camera session was run during this upgrade. Recognition, handedness with a
  real hand, and the new pinch gestures are verified on synthetic landmarks and injected events
  only. The manual checklist is [REAL_CAMERA_CHECKS.md](REAL_CAMERA_CHECKS.md) (H1–H6, G1–G14, including G5/G5b/G5c for flick-and-hold scrolling).
- **End-to-end latency with a camera** (camera → visible action) is not measured; the app-side and
  worker-side parts are measured separately.
- **Screen readers**: accessible texts are set on lists, tabs and the graph canvas, but no screen
  reader session was run.
- **Packaged build**: `packaging\package.ps1` built `dist\Skrib-2.1.0-windows-x64.zip`
  (230,400,739 bytes, SHA-256 file alongside). Smoke test of the extracted build with an isolated
  `SKRIB_HOME` and simulated gestures: the frozen worker's `--self-test` reports ok; the window
  appeared about 4.3 s after start; the bundled worker was running about 1 s later and its events
  reached the app. After force-closing `Skrib.exe` no Skrib or worker process remained. Not
  checked: a real camera, installation on a clean machine without a JDK. The bundled worker still
  reports its own version as 2.0.0 (protocol v1 unchanged).
