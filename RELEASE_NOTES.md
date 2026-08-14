# Skrib 2.0.0: release notes

## Highlights

- **Hand gestures work again and are more reliable.** The gesture engine was rebuilt on the current
  MediaPipe Tasks API and now runs as a supervised local worker process.
  - Swipe left / right switches notes and fires **once** per swipe. The return movement is ignored.
  - Hold two fingers up or down to scroll smoothly. Scrolling **stops immediately** when you relax
    or your hand leaves the view.
  - Gesture profiles: Work, Study, Presentation. Pause key `F8`. Guided setup and practice.
    Diagnostics window.
  - Recognition is fully on-device. Camera images are never stored or sent anywhere.
- **Your notes are safer.** Every save is atomic, so a crash mid-save cannot corrupt a note.
  Earlier versions are kept as backups outside your notes folder and can be restored from
  *File › Restore current Skrib from backup…*. Optional autosave. Saving no longer freezes the
  window.
- **Search** across all notes with snippets (`Ctrl+F`), recent and pinned notes, sorting,
  Markdown/text/HTML import and export, zoom, reduced motion, configurable shortcuts.
- **No Java or Python install needed.** The Windows build bundles its own runtime and gesture engine.

## Upgrading from 1.x

- Your notes folder is imported automatically from the old settings. Note files are not changed or
  moved (same `.html` / `.txt` format).
- Settings now live in `%APPDATA%\Skrib\settings.json`.
- **Changed shortcut:** show/hide notes list is now `Ctrl+Shift+L` (was `Ctrl+B`).
- The "saved" pop-up after every save was replaced by a status-bar message.
- Gestures need a one-time setup (privacy notice and camera check) the first time you turn them on.

## For developers

- Maven build (`mvnw`) with OpenJFX 21 LTS and JDK 21. No preview features. CI on GitHub Actions.
- Versioned JSON-lines protocol (`skrib-ipc` v1) with handshake, heartbeat, restart with backoff,
  and no orphaned processes ([docs/PROTOCOL.md](docs/PROTOCOL.md)).
- Pinned Python dependencies. Runtime models are numpy-only bundles (no pickle). Dataset recorder,
  training (scikit-learn / PyTorch), and streaming evaluation tooling ([docs/MODEL.md](docs/MODEL.md)).
- Tests: 66 Java tests and 103 Python tests ([docs/TESTING.md](docs/TESTING.md)).

## Known limitations

- **Gesture accuracy has only been measured on synthetic data.** The default recognizer
  (kinematic) reaches 0 false activations/min on synthetic idle sessions. No real-world recordings
  exist yet, and no camera session was run during this release cycle. Please report misses and
  accidental triggers.
- A swipe that leaves the camera view mid-stroke may be missed.
- No trained temporal model ships. The `temporal` recognizer needs a model you train from your own
  recordings.
- Windows x64 only. The MSI installer is not built by default (needs WiX 3). The release is a
  portable zip (219 MB; ~500 MB unpacked, mostly the gesture engine).
- Tags are not implemented (out of scope for this release).
