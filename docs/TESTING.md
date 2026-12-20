# Testing

For the source of every test and an explanation of its assertions, see the
[QA test catalog](TEST_CATALOG.md). For full setup, packaging and manual release acceptance,
see the [developer and QA handbook](DEVELOPER_QA_GUIDE.md).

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

## Release build results (Windows 11, JDK 21.0.7, CPython 3.12.16)

| Suite | Result |
|---|---|
| Java default (`mvnw -B clean package`, via packaging) | **164 tests, 0 failures, 0 errors, 0 skipped** |
| Java including UI (`mvnw -B test -Pui-tests,headless`) | **220 passed, 1 error, 0 skipped**; `WorkspaceUiTest#twoVaultsTabsSaveCloseAndRestore` timed out waiting for the note to become clean after Ctrl+S |
| Python (`pytest`) | **247 passed**, 0 failed; the estimator export parity test emits a scikit-learn convergence warning |
| Gesture evaluation (synthetic) | all 20 targets met ([reports/gesture_eval_synthetic.md](reports/gesture_eval_synthetic.md)) |
| Portable ZIP smoke | SHA-256 matched; archive extracted, JAR matched the build, and extracted worker self-test reported OK. The packaged app started the bundled worker and received simulated swipes; no worker remained after force-closing the test instance. The session did not expose a window handle, so visible actions and normal window close were not verified. |
| Windows EXE and MSI | Both built and matched their SHA-256 sidecars. The EXE has a Windows executable header; the MSI opened read-only with the expected product name, version and upgrade code. Neither was installed in this session. |

The headless save timeout was also reported on unchanged source in an earlier session. It is not
a passing desktop result; rerun with `-Pui-tests` on a dedicated interactive Windows desktop.
Earlier desktop runs exercised `EditorLayoutUiTest` at 100%, 125% and 150% Windows display scaling.
`HelpUiTest` waits for focus and retries F1 because Windows can lose a key press during focus transfer.

The source-backed [test catalog](TEST_CATALOG.md) lists default Java tests, UI tests, the
benchmark, Python tests, and the manual acceptance matrix.

The 2.1.0 distributions were built from app/worker source revision
`73cff16a69360d69054d964bea1df3684bb7d4d7` with JDK 21.0.7, PyInstaller 6.22.3 and
WiX 3.14.1 (installers). SHA-256 sidecars are in the Git-ignored `dist` directory.

| Artifact | Bytes | SHA-256 |
|---|---:|---|
| `Skrib-2.1.0-windows-x64.zip` | 233,648,496 | `A81704D64C562B06AE57DBD6E4BAEFC62C849289755393F9CA496A56FAECF663` |
| `Skrib-2.1.0.exe` | 235,209,728 | `48BACC8AFF6C294452ED9AC4935F1A84A00F512270CE5FD0F918A59F30F2C366` |
| `Skrib-2.1.0.msi` | 234,641,437 | `DAC73B4895F3D6E44A2DEB30DDDEE01B4442DE989B46663053BDF8AEDBD312F9` |

## Measured performance

| What | Result | Source |
|---|---|---|
| App-side gesture latency (line arrival → action done / next frame) | p50 2.0 / 8.2 ms, p95 2.8 / 14.9 ms (40 swipes) | `GestureUiTest` measurement pass, [reports/gesture_latency.md](reports/gesture_latency.md) |
| Scroll start / stop → frame | p95 34 ms / 14 ms (10 cycles) | same |
| Worker-side delay, end of stroke → event (synthetic, modelled) | ~190 ms p50; detection ~74 ms/frame | [reports/gesture_latency.md](reports/gesture_latency.md) |
| Link index, graph, rename at 1k / 10k notes | see report | [reports/graph_benchmark.md](reports/graph_benchmark.md) |

## Not yet tested (honest gaps)

- **Real camera:** no controlled camera session was run for these results. Replays validate
  recognizer logic and injected events validate UI routing, not recognition of real hands.
  Run [the manual checklist](REAL_CAMERA_CHECKS.md) (H1–H6 and G1–G20), including relaxed
  swipes, flick-and-hold/re-arm, pose controls, and pinch selection in each context.
- **End-to-end latency with a camera** (camera → visible action) is not measured; the app-side and
  worker-side parts are measured separately.
- **Screen readers**: accessible texts are set on lists, tabs and the graph canvas, but no screen
  reader session was run.
- **Clean Windows installation:** install/upgrade/uninstall and portable launch on a machine
  without Java or Python require an isolated Windows test machine. The bundled worker reports
  its own version (2.0.0) independently of the app version; the protocol is still v1.
