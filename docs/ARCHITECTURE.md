# Skrib architecture

## 1. Overview

```
┌──────────────────────────── Skrib (JavaFX, JDK 21) ────────────────────────────┐
│ application/  NoteApplication · Scene1Controller · scene1.fxml                 │
│      │  implements ActionHandler                                               │
│ skrib.ui        SettingsDialog · CalibrationDialog · DiagnosticsWindow · ...   │
│ skrib.notes     NoteStore · NoteFiles · BackupManager · NoteIndex · Exporter   │
│ skrib.settings  Settings · SettingsStore (schema migration) · Profiles · Keys  │
│ skrib.app       AppContext · AppPaths · AtomicFiles · Log                      │
│ skrib.gesture   GestureService → GestureDispatcher → ActionHandler (UI thread) │
│                                └→ ScrollController (smoothed continuous scroll)│
│ skrib.worker    WorkerManager (lifecycle) · WorkerLaunch · WorkerConfigFactory │
│ skrib.ipc       Protocol (parse/validate skrib-ipc v1)                         │
└──────────────┬──────────────────────────────────────────────▲─────────────────┘
      stdin: commands (JSON lines)                 stdout: events (JSON lines)
               │                                   stderr: diagnostics → app log
┌──────────────▼──────────────────────────────────────────────┴─────────────────┐
│ gesture-worker/skrib_worker (Python 3.12, separate process)                     │
│ camera (thread, latest-frame queue) → tracker (MediaPipe HandLandmarker, VIDEO) │
│   → recognizer (kinematic | temporal | legacy_static) → policy (state machine)  │
│   → protocol writer                                                             │
└─────────────────────────────────────────────────────────────────────────────────┘
```

The gesture engine lives in a separate process for three reasons. If it crashes, hangs, or has a
camera driver problem, the note editor keeps working. Python's CV ecosystem stays out of the JVM.
And the app can restart the engine at any time. The editor has no dependency on the worker: with
gestures off, no Python process exists.

## 2. Java modules

| Package | Responsibility |
|---|---|
| `application` | Entry point (`Launcher` → `NoteApplication`), main window controller. It keeps the original FXML handlers and implements `ActionHandler`, so gestures and keyboard shortcuts run the same code paths. |
| `skrib.app` | `AppPaths` (per-user home), `AppContext` (settings, single `skrib-io` thread for disk writes, orderly shutdown), `AtomicFiles` (temp + fsync + atomic move), `Log` (JUL, session id, rotating files, retention). |
| `skrib.settings` | `Settings` POJO with safe defaults. `SettingsStore` handles load, validate, migrate and save atomically, and does a one-time import from the legacy `java.util.prefs` node. `GestureProfile` and `Shortcuts` hold the profiles and key bindings. |
| `skrib.notes` | Vault file operations, versioned backups outside the vault, search index, export. |
| `skrib.ipc` | Strict parsing and validation of worker messages (protocol name, version, `seq` ordering, types). |
| `skrib.worker` | `WorkerManager`: process lifecycle state machine. `WorkerLaunch` resolves the worker (explicit → packaged → dev venv). `WorkerConfigFactory` maps settings to the worker config JSON. |
| `skrib.gesture` | `GestureService` glues settings, the manager and the dispatcher together. `GestureDispatcher` maps gestures to actions per profile and adds de-duplication, a minimum interval, pause, and modal-dialog blocking. `ScrollController` turns continuous scroll values into smoothed pixel velocity and stops on timeout. |
| `skrib.ui` | Dialogs (settings, calibration/onboarding, diagnostics, backups). |

## 3. Threads (Java)

| Thread | Work |
|---|---|
| JavaFX Application Thread | All UI and all action execution (`ActionHandler.perform`). |
| `skrib-io` (single, non-daemon) | Note saves, backups, settings writes. Writes are serialised, so a later save never overtakes an earlier one. `AppContext.shutdown()` waits for pending writes before exit. |
| `skrib-worker-out` / `skrib-worker-err` readers | Read the worker's pipes line by line. Events are parsed off the UI thread, and only resulting actions are posted to it. |
| `skrib-worker-monitor` (scheduled) | Handshake timeout, heartbeat pings, liveness checks, restart backoff, termination. |
| Vault scan / search | Background tasks (`CompletableFuture`). Stale searches are cancelled by a generation counter, and results are published to the UI thread. |

The UI thread never blocks on the worker or the disk.

## 4. Worker lifecycle (`WorkerManager`)

```
STOPPED ─start→ STARTING ─hello (protocol ok)→ RUNNING ─stop→ STOPPING → STOPPED
              │                               │
              │ handshake timeout / exit       │ exit, liveness timeout (no message for 8 s)
              ▼                               ▼
           RESTARTING (backoff 1 s, 2 s, 4 s … ≤ maxRestarts, default 3) → STARTING
              │ budget exhausted / fatal exit code (2 bad config, 3 model error) / protocol mismatch
              ▼
            FAILED  (user-facing message; app keeps working; "retry" possible)
```

- **Handshake**: the first stdout line must be `hello` with protocol `skrib-ipc` v1, within 45 s.
  The window is generous because a cold start of the frozen worker plus MediaPipe initialisation can
  take several seconds on slow disks.
- **Heartbeat**: the app sends `ping` every 2 s. Any message from the worker counts as liveness.
- **Stop**: send `shutdown`, wait up to 3 s, then kill the process tree (`ProcessHandle.descendants`).
- **Orphan prevention**: the worker treats stdin EOF as "app is gone" and exits. This covers the
  app being force-killed or crashing. It was verified for both the Maven/jar build and the
  packaged app image.
- Generations: every start gets a generation number. Late events from an old process are ignored.

## 5. Worker pipeline (Python)

1. **Camera** (`camera.py`): a capture thread fills a size-1 *latest frame* queue, so stale frames
   are dropped instead of building up latency. It reconnects with exponential backoff
   (500 ms → 5 s) and reports `camera_unavailable` / `camera_lost`. DirectShow on Windows.
2. **Tracker** (`tracker.py`): MediaPipe Tasks `HandLandmarker` in VIDEO mode, with monotonic
   timestamps. It selects one hand deterministically (preferred hand, then score, then size) and
   mirrors the frame if configured.
3. **Recognizer** (`recognizers/`), producing per-frame candidates `{name, confidence, value}`:
   - `kinematic` (default, no training): palm-centre trajectory in hand-size units. It segments
     strokes (onset from rest, then end of stroke) and checks distance, duration, peak speed,
     horizontal dominance and open palm. A teleport guard rejects tracking jumps, and short gaps
     (≤ 120 ms) are tolerated. Two raised fingers act as a scroll joystick with a dead zone,
     smoothing and full-scale range.
   - `temporal`: numpy inference of a trained bundle (`linear`, `mlp`, `random_forest`, `tcn`,
     `gru`) over a landmark window. The metadata (feature schema, encoding, labels) is validated
     at load. See [MODEL.md](MODEL.md).
   - `legacy_static`: the original single-frame classifier, retrained into a numpy bundle, kept
     for compatibility.
4. **Policy** (`policy.py`), the state machine that turns candidates into events:
   - Discrete channel `IDLE → CANDIDATE → ACTIVE → COOLDOWN`, with per-gesture confidence, margin,
     minimum frames and cooldown. **Neutral re-arm**: after a trigger, the hand must settle
     (speed < `neutral_speed` for `neutral_ms`) before the next swipe. **Return-stroke
     suppression**: the opposite swipe is ignored for `return_suppress_ms`.
   - Continuous channel: `start` / `update` (rate-limited, minimum delta) / `end`. Scrolling ends
     **immediately** on hand loss beyond `tracking_loss_ms` or on pose change.
   - `pause` / `resume` / `configure` reset the state safely.
5. **Protocol writer**: one JSON object per line, with a strictly increasing `seq`.

## 6. Persistence and migration

- **Locations**: `%APPDATA%\Skrib\` (`settings.json`, `logs\`, `backups\`, `worker\`).
  This can be overridden with `-Dskrib.home` / `SKRIB_HOME`. Notes stay in the user's vault folder.
- **Settings**: versioned (`schemaVersion`). Unknown or invalid values fall back to defaults with
  a log warning. A corrupt file is renamed to `settings.json.corrupt-<timestamp>` and never silently
  overwritten. The legacy `Preferences` vault path is imported once.
- **Notes**: every save is atomic (temp file in the same directory, fsync, `ATOMIC_MOVE`). Before
  overwriting, the previous version is copied to `backups\` (rate-limited per note, keeping the
  newest *N*). Restoring a backup first backs up the current version. Note file formats are
  unchanged (`.html`, `.txt`), so 1.x vaults open as they are and no data migration is needed.
- **Deletion**: notes and folders are deleted only after confirmation, and go to the Recycle Bin where the OS supports it. Deleting the open vault root is refused.

## 7. Packaging

`packaging/build-worker.ps1` freezes the worker with PyInstaller (onedir, bundled hand model,
excluding training-only packages), then runs `--self-test`. `packaging/package.ps1` runs
`mvn package`, then `jpackage` builds an app image with a bundled runtime, and the frozen worker is
added as app content (`<image>/skrib-worker/`). Finally it zips the image and writes a SHA-256.
`WorkerLaunch` prefers the packaged worker over a development venv.

## 8. Risks and mitigations

| Risk | Mitigation / status |
|---|---|
| Accidental activations while typing or gesturing in conversation | Strict stroke segmentation, open-palm requirement, neutral re-arm, pause key, per-profile enable/disable, modal-dialog blocking. Measured only on **synthetic** sessions so far. |
| Camera driver hangs | Capture on its own thread, latest-frame queue, liveness timeout with restart from the app. |
| Worker or protocol drift between versions | Versioned protocol and handshake check. Incompatible versions → FAILED with a clear message. |
| Data loss | Atomic writes, backups, serialised I/O thread, shutdown waits for writes, no silent deletes. |
| Large package (~500 MB unpacked, 219 MB zip) | Most of it is MediaPipe/OpenCV. Training libraries are excluded. Further trimming is possible (opencv-python-headless, UPX). |
| Real-world accuracy unknown | Recorder and streaming evaluation tooling exist. Real recordings are the next step (see MODEL.md). |
