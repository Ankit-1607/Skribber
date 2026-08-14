# Skrib

Skrib is a desktop note-taking app (JavaFX) with optional **hands-free control**. You can swipe to
switch notes and use a two-finger gesture to scroll, all through your webcam. Gesture recognition
runs entirely on your machine in a separate Python worker process. Camera frames and hand landmarks
never leave the device, and nothing is sent to a cloud service.

Every gesture action also has a keyboard shortcut (press **F1** in the app), so Skrib works fully
without a camera.

## Features

- Notes stored as plain `.html` / `.txt` files in a folder you choose (your "vault"), with folders.
- Crash-safe saving: atomic writes, optional autosave, versioned backups outside the vault
  (*File › Restore current Skrib from backup…*).
- Search across all notes (`Ctrl+F`), recent and pinned notes, sorting, import / export (Markdown, text, HTML).
- Zoom, reduced motion, and configurable keyboard shortcuts.
- Hand gestures (*Hands Free* menu):
  - **Swipe left / right** with an open palm moves to the next / previous note. Each swipe
    triggers once, and the return stroke is ignored.
  - **Two raised fingers held up or down** scrolls continuously. Scrolling stops as soon as the
    fingers relax or the hand leaves the frame.
  - Profiles: **Work** (swipes and scroll), **Study** (scroll only, less sensitive),
    **Presentation** (swipes only, longer cooldown).
  - Guided onboarding and calibration (privacy notice, camera check, hand preference, sensitivity),
    a pause key (`F8`), and a diagnostics window (`Ctrl+Shift+D`).
  - The worker is supervised: start, handshake, heartbeat, automatic restart with backoff, and a
    clean stop. It is never left running after Skrib exits.

## Quick start (development)

Requirements: Windows 10/11 x64, **JDK 21**, and **Python 3.12** (only needed for gestures in
development; packaged builds bundle everything).

```powershell
# 1. Gesture worker environment (once)
cd gesture-worker
py -3.12 -m venv .venv                      # or: uv venv --python 3.12 .venv
.venv\Scripts\python -m pip install -r requirements-dev.txt
.venv\Scripts\python scripts\fetch_models.py  # downloads hand_landmarker.task, verifies SHA-256
.venv\Scripts\python -m skrib_worker --self-test
cd ..

# 2. Run the app (Maven wrapper downloads Maven and OpenJFX)
.\mvnw.cmd javafx:run
```

Without a camera, try the simulated gesture stream:

```powershell
$env:SKRIB_SIMULATE="demo"; $env:SKRIB_AUTOSTART_GESTURES="true"   # works for any launch method,
.\mvnw.cmd javafx:run                                              # including the packaged Skrib.exe
```

(The equivalent system properties are `-Dskrib.simulate=demo -Dskrib.autostartGestures=true`.)
Onboarding still appears the first time you turn gestures on. Until you finish it, gestures are
blocked.

To keep test runs away from your real settings, point Skrib at a scratch folder with
`-Dskrib.home=DIR` or `SKRIB_HOME=DIR`.

## Tests

```powershell
.\mvnw.cmd -B verify                               # Java: 66 tests (incl. a real Python-worker end-to-end test)
cd gesture-worker; .venv\Scripts\python -m pytest -q  # Python: worker + ML tooling tests
```

See [docs/TESTING.md](docs/TESTING.md) for the test inventory and the latest results.

## Packaging (Windows)

```powershell
powershell -ExecutionPolicy Bypass -File packaging\package.ps1            # app image + zip
powershell -ExecutionPolicy Bypass -File packaging\package.ps1 -SkipWorker # reuse an existing frozen worker
powershell -ExecutionPolicy Bypass -File packaging\package.ps1 -Installer  # also an .msi (needs WiX 3 on PATH)
```

Output: `dist\Skrib\Skrib.exe`, a self-contained app image with its own Java runtime and the
frozen gesture worker, plus `dist\Skrib-<version>-windows-x64.zip` with a SHA-256 hash. It needs no
Java or Python installed.

## Documentation

| Document | Contents |
|---|---|
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | Modules, threads, worker lifecycle, persistence, risks |
| [docs/PROTOCOL.md](docs/PROTOCOL.md) | App ↔ worker IPC contract (`skrib-ipc` v1) |
| [docs/CONFIGURATION.md](docs/CONFIGURATION.md) | Settings, worker config, system properties / env vars, file locations |
| [docs/MODEL.md](docs/MODEL.md) | Recognizers, dataset recording, training, evaluation |
| [docs/BASELINE.md](docs/BASELINE.md) | Pre-upgrade audit and measured baseline vs. now |
| [docs/TESTING.md](docs/TESTING.md) | How to test, test inventory, results |
| [docs/TROUBLESHOOTING.md](docs/TROUBLESHOOTING.md) | Camera, worker, packaging and data problems |
| [RELEASE_NOTES.md](RELEASE_NOTES.md) | What changed in 2.0.0, known limitations |

## Privacy

- Camera frames are processed in memory by the local worker and then discarded. They are never
  written to disk or sent anywhere. The diagnostics preview shows only derived landmark data.
- Logs (`%APPDATA%\Skrib\logs`) contain no note content or camera data. They are deleted after the
  retention period (Settings › Privacy, default 14 days).
- The optional dataset recorder (`skrib_ml.record`, a developer tool) stores **landmarks only**,
  in a local folder you choose.
