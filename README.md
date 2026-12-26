# Skrib

Skrib is a local-first desktop app for linked notes (JavaFX), with optional **hands-free
control** through your webcam. Notes are ordinary `.html` / `.txt` files in folders you choose.
Gesture recognition runs entirely on your machine in a separate Python worker process. Camera
frames and hand landmarks never leave the device, and Skrib makes no network connections.

Every gesture action also has a keyboard shortcut or menu entry (press **F1** for Help), so Skrib
works fully without a camera.

**Start here:** [Customer guide](docs/CUSTOMER_GUIDE.md) ·
[Developer and QA handbook](docs/DEVELOPER_QA_GUIDE.md)

## Features

- **Several vaults at once.** Each vault is a folder; the sidebar shows them with colour and
  status (missing drives stay listed). Opening the same folder twice, or a folder nested in an
  open vault, is refused. Tabs show which vault a note belongs to, and the session (vaults, tabs,
  theme) is restored at start.
- **Editor** (local, no CDN): headings, lists, checklists, quotes, code, tables, links, images
  (copied into `<vault>/attachments`), find & replace, full Unicode and emoji. Unedited notes are
  saved byte-for-byte; plain-text notes stay plain text; notes with scripts open read-only.
- **Linked notes**: `[[Note]]`, `[[Folder/Note#Heading|text]]`, cross-vault `[[Vault:Note]]`, with
  autocomplete. Backlinks panel, `#tags`, broken-links view, rename with link update (asks first,
  backs up every changed note), and an interactive graph (global or local, filters, keyboard and
  list alternatives).
- **Your notes are safe**: atomic writes, versioned backups outside the vault, external-change
  conflict detection (never overwrites edits made by other programs), crash-recovery drafts,
  collision-safe naming (`New Skrib (2)`), deletion only to the Recycle Bin after confirmation,
  verified ZIP backup of a whole vault, Markdown export with attachments.
- **Modern UI**: light, dark or follow-Windows theme (live), command palette (`Ctrl+Shift+P`),
  quick switcher (`Ctrl+P`), search in one or all vaults (`Ctrl+F`), configurable shortcuts, zoom,
  reduced motion, searchable offline Help (`F1`).
- **Hand gestures** (*Hands Free* menu), acting only inside Skrib and only on the context shown in
  the status bar (editor, notes list, search, vaults, backlinks, graph):
  - **Swipe left / right** (open or relaxed hand): next / previous item. Each swipe triggers once;
    the return stroke is ignored.
  - **Flick and hold fingertips** with a still wrist to scroll, then bring them back to stop.
    For slower, held movements, opt into `pose_controls`.
  - **Pinch tap**: open the highlighted item, accept the editor's active link suggestion, or open
    a graph node. **Pinch and drag**: pan the graph. **Palm, then fist**: pause/resume (opt-in).
  - Never deletes, never discards unsaved changes, never acts behind a dialog or when Skrib is not
    the focused window. Pause key `F8`, guided setup, diagnostics with latency breakdown.
  - The worker is supervised (handshake, heartbeat, restart with backoff, clean stop) and never
    left running after Skrib exits.

## Screenshots

Taken by the UI tests (`target/ui-shots`) from isolated test vaults:

| | |
|---|---|
| ![Two vaults, light theme](docs/screenshots/workspace-two-vaults-light.png) | ![Two vaults, dark theme](docs/screenshots/workspace-two-vaults-dark.png) |
| ![Graph view](docs/screenshots/graph-light.png) | ![Offline Help](docs/screenshots/help-dark.png) |
| ![Gesture profiles in Settings](docs/screenshots/settings-gestures.png) | |

## Quick start (development)

Requirements: Windows 10/11 x64, **JDK 21**, and **Python 3.12** (only needed for gestures in
development; packaged builds bundle everything).

```powershell
# 1. Gesture worker environment (once)
cd gesture-worker
py -3.12 -m venv .venv                      # or: uv venv --seed --python 3.12 .venv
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
.\mvnw.cmd -B verify                               # Java unit and process integration tests
.\mvnw.cmd -B test -Pui-tests                       # also include JavaFX/TestFX desktop tests
cd gesture-worker; .venv\Scripts\python -m pytest -q  # Python: worker + ML tooling tests
```

See [docs/TESTING.md](docs/TESTING.md) for the test inventory and the latest results.

## Packaging (Windows)

```powershell
powershell -ExecutionPolicy Bypass -File packaging\package.ps1            # app image + zip
powershell -ExecutionPolicy Bypass -File packaging\package.ps1 -SkipWorker # reuse an existing frozen worker
powershell -ExecutionPolicy Bypass -File packaging\package.ps1 -Installer  # also an EXE installer (WiX 3)
```

Output: `dist\Skrib\Skrib.exe`, a self-contained app image with its own Java runtime and the
frozen gesture worker, plus `dist\Skrib-<version>-windows-x64.zip` with a SHA-256 hash. It needs no
Java or Python installed. See the [release runbook](docs/DEVELOPER_QA_GUIDE.md#4-build-the-windows-distributions)
for the installer-only/MSI commands and verification steps.

## Documentation

| Document | Contents |
|---|---|
| [Customer guide](docs/CUSTOMER_GUIDE.md) | Install or extract, learn the app, use gestures, protect your notes |
| [Developer and QA handbook](docs/DEVELOPER_QA_GUIDE.md) | Architecture, source map, build and release commands, QA runbook |
| [Test catalog](docs/TEST_CATALOG.md) | Every automated test family and case, source files, what each proves |
| [Implementation history](docs/IMPLEMENTATION_HISTORY.md) | Hurdles from project chats, decisions and validation gaps |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | Modules, threads, worker lifecycle, persistence, risks |
| [docs/help/](docs/help/) | User help: the same files are shown in the app (`F1`) |
| [docs/EDITOR.md](docs/EDITOR.md) | Editor choice, formats, links, security, limitations |
| [docs/LINKS.md](docs/LINKS.md) | Link syntax, resolution, identity, renames, tags, graph |
| [docs/GESTURES.md](docs/GESTURES.md) | Gesture vocabulary, parameters, evaluation, safety |
| [docs/REAL_CAMERA_CHECKS.md](docs/REAL_CAMERA_CHECKS.md) | Manual checks that need a real camera |
| [docs/PROTOCOL.md](docs/PROTOCOL.md) | App ↔ worker IPC contract (`skrib-ipc` v1) |
| [docs/CONFIGURATION.md](docs/CONFIGURATION.md) | Settings, worker config, system properties / env vars, file locations |
| [docs/MODEL.md](docs/MODEL.md) | Recognizers, dataset recording, training, evaluation |
| [docs/BASELINE.md](docs/BASELINE.md) | Pre-upgrade audit and measured baseline vs. now |
| [docs/TESTING.md](docs/TESTING.md) | How to test, test inventory, results |
| [docs/TROUBLESHOOTING.md](docs/TROUBLESHOOTING.md) | Camera, worker, packaging and data problems |
| [RELEASE_NOTES.md](RELEASE_NOTES.md) | What changed in 2.1.0 and 2.0.0, known limitations |

## Privacy

- Camera frames are processed in memory by the local worker and then discarded. They are never
  written to disk or sent anywhere. The diagnostics preview shows only derived landmark data.
- Logs (`%APPDATA%\Skrib\logs`) contain no note content or camera data. They are deleted after the
  retention period (Settings › Privacy, default 14 days).
- The optional dataset recorder (`skrib_ml.record`, a developer tool) stores **landmarks only**,
  in a local folder you choose.
