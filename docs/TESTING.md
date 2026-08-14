# Testing

## Commands

```powershell
# Java (app): unit + integration tests, including a real Python-worker end-to-end test
.\mvnw.cmd -B verify

# Python (worker + ML tooling)
cd gesture-worker
.venv\Scripts\python -m pytest

# Worker smoke checks
.venv\Scripts\python -m skrib_worker --self-test             # model loads, MediaPipe runs on a blank frame
.venv\Scripts\python -m skrib_worker --simulate demo --fast  # prints the protocol stream for a synthetic session

# Streaming evaluation (false activations/min, misses, repeats, latency)
.venv\Scripts\python -m skrib_ml.evaluate --help
```

CI (`.github/workflows/ci.yml`) runs both suites on `windows-latest` for every push and pull request.

## Latest results (2026-12-23, Windows 11, JDK 21.0.7, CPython 3.12)

| Suite | Result |
|---|---|
| Java (`mvnw -B verify`) | **66 tests, 0 failures, 0 errors, 0 skipped** |
| Python (`pytest`) | **103 passed**, 0 failed, 0 skipped (torch and scikit-learn installed) |

## Inventory

### Java (`test/java`): 55 test methods, 66 executions including parameterised cases

| Class | Test methods | Covers |
|---|---|---|
| `skrib.worker.WorkerManagerTest` | 10 | Lifecycle with a fake worker: handshake, heartbeat and graceful stop, crash → restarts → FAILED after budget, fatal exit code not retried, handshake timeout, hung worker detected by liveness, incompatible protocol, malformed/duplicate/out-of-order messages dropped, force kill of a worker that ignores shutdown plus its child processes, missing worker |
| `skrib.worker.WorkerLaunchTest` | 3 | Packaged-worker resolution (jpackage layout) |
| `skrib.worker.PythonWorkerIntegrationTest` | 1 | Real `python -m skrib_worker --simulate` → `WorkerManager` → gesture events |
| `skrib.gesture.GestureTest` | 10 | Scroll controller (speed bound, immediate stop, watchdog, acceleration, dead zone), dispatcher (profile mapping, rate limit / pending collapse, disabled / paused / blocked ignored, continuous scroll and inversion), worker config from profile |
| `skrib.ipc.ProtocolTest` | 5 | Valid gestures, malformed and oversize lines, seq guard (duplicates / out of order), command envelope |
| `skrib.notes.NotesTest` | 15 | Atomic writes, backups (interval, limit, reversible restore), name validation / path traversal, no-overwrite naming, vault scan and sorting, neighbour navigation, search with snippets, word count, export / import |
| `skrib.settings.SettingsTest` | 11 | Defaults, legacy Preferences import, round trip, corrupt file preserved, unversioned file migrated with backup, sanitising invalid values, binding kind / conflict checks, shortcut validation, profiles |

### Python (`gesture-worker/tests`)

| File | Covers |
|---|---|
| `test_worker_core.py` | Config validation, protocol encode/decode, feature encodings, hand selection, kinematic recognizer (swipes, scroll, rejections: slow / vertical / fist / teleport / gap), policy state machine (single trigger, cooldown, neutral re-arm, return suppression, hand loss ends scroll, pause/reset), simulated scenarios end to end |
| `test_worker_process.py` | Worker as a subprocess: stdout is protocol-only with hello first, demo scenario events, ping/pause/resume/shutdown/bad command, stdin EOF → prompt exit, bad config fatal, missing model → `model_error`, simulated crash exit code, self-test |
| `test_ml_data.py` | Clip writer/reader round trip and validation (ids, labels, path escape, timestamps), manifest schema, group split (disjoint, deterministic, ≥ 3 groups, leak detection), windowing without leakage, synthetic marking in reports |
| `test_ml_models.py` | Bundle metadata validation (feature schema, classes, shapes), deterministic inference, sklearn and torch → numpy parity, trained bundle inside the temporal recognizer, legacy bundle |

## Manual / system checks performed

| Check | Result |
|---|---|
| Jar smoke run, simulated gestures, isolated home | Window shown 4.3 s after JVM start, worker RUNNING in about 1 s, Next/Previous note actions executed, working set ~300 MB |
| Graceful exit | Worker stopped within ~50 ms, no leftover processes |
| App force-killed | Worker exits on stdin EOF, no orphan |
| Packaged app image, PATH without Java/Python, `SKRIB_HOME` isolated | Packaged worker used, handshake ~1.1 s, gesture actions executed, `%APPDATA%` untouched, graceful and forced exit leave no processes |
| Frozen worker `--self-test` | OK (bundled model) |

## Not yet tested (honest gaps)

- **Real camera**: no camera session was run during this upgrade. Camera capture, reconnect and
  real-hand recognition are covered only by unit tests with synthetic landmarks and the simulated
  input.
- **Real-world false-activation rate**: all streaming metrics are synthetic (see
  [MODEL.md](MODEL.md), [reports/streaming_eval_synthetic.md](reports/streaming_eval_synthetic.md)).
- **Visual UI review**: the workstation was locked during the automated runs, so layout was not
  inspected on screen. Function was verified through logs and behaviour.
- **MSI installer**: not built (WiX 3 not installed).
