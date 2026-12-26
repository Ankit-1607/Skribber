# Skrib 2.1.0: release notes

## Highlights

- **Several vaults at once.** Open any number of folders as vaults; each keeps its own folders,
  colour and expanded state. Tabs show the vault they belong to, search covers one or all vaults,
  and Skrib reopens your vaults, tabs and theme at start. A vault whose drive is missing stays in
  the list instead of being forgotten.
- **New editor.** Faster and fully local: headings, lists, checklists, quotes, code, tables,
  images (stored in the vault's `attachments` folder), find & replace (`Ctrl+H`), Unicode and
  emoji. It fills the whole window (the old editor used only about 60 % of the height). Notes you
  only read are saved byte-for-byte; plain-text notes stay plain text.
- **Linked notes.** Write `[[Note]]` (with autocomplete), see **backlinks** and **#tags** in a side
  panel (`Ctrl+Shift+B`), find **broken links**, and explore an interactive **graph** (`Ctrl+G`).
  Link to a numbered line, drag nodes to retain their positions, or create a link from the graph.
  Renaming a note offers to update the links to it, and backs up every note it changes.
- **Modern look.** Light, dark or follow-Windows theme, toolbar, command palette
  (`Ctrl+Shift+P`), quick switcher (`Ctrl+P`), searchable offline Help (`F1`).
- **Gestures that feel more natural.** Relaxed-hand swipes, scrolling that stops the instant you
  return your fingers, opt-in slower pose controls, *pinch tap* to open a highlighted item or
  accept a link suggestion, *pinch and drag* to move the graph, and an
  optional *palm, then fist* to pause or resume. Gestures act only on the part of the window named
  in the status bar, and never delete, discard or confirm anything.
- **Safer data.** Crash-recovery drafts of unsaved changes, protection against overwriting edits
  made by other programs, verified ZIP backup of a whole vault, Markdown export that keeps images.

## Fixed

- The editor filled only about 60 % of the window height.
- The left and right hands were swapped (mirrored camera images); the controlling-hand setting is
  now strict and based on your physical hand.
- Creating a note could produce a confusing or colliding name; new notes are now
  `New Skrib`, `New Skrib (2)`, … using the lowest free number, and never overwrite a file.
- Opening a note dismisses the graph; link completion stays in the source; the line gutter
  avoids measuring every line of a large text note. Right arrow at the end of a note no longer
  changes notes. Rich paste preserves multiline content, and search opens the live content match.

## Upgrading from 2.0

- Settings are migrated automatically (schema 2); your notes folder becomes your first vault. Note
  files are not changed. The previous settings file is backed up first.
- Your custom shortcuts are kept. New shortcuts are only assigned where the key combination is
  free.
- *Settings › Gestures* now explains each profile and gesture, greys out gestures the selected
  recognizer cannot detect, and can reset a built-in profile.
- Existing gesture profiles gain the new gestures; *palm, then fist* stays off until you enable it.
- **Changed menu path:** *File › Restore current note from backup…* (was "Restore current Skrib").
- See the [customer guide](docs/CUSTOMER_GUIDE.md) for portable ZIP and EXE installer instructions.

## Known limitations

- **No real-camera testing in this release cycle.** All gesture accuracy and latency numbers come
  from synthetic data and injected events (see [docs/TESTING.md](docs/TESTING.md) and
  [docs/REAL_CAMERA_CHECKS.md](docs/REAL_CAMERA_CHECKS.md)). The estimated time from the end of a
  swipe to the visible change is about 0.2 s, but it has not been measured with a camera.
- Pinch-to-zoom is not offered: with one hand it cannot be told apart reliably from pinch tap.
  Zoom with `+`/`−`, the mouse wheel, or the graph's zoom buttons.
- The global graph of a very large vault (10,000 notes) takes several seconds to lay out and does
  not fully settle; such vaults open the graph in local mode.
- The first link index of a large vault can take minutes on machines with security scanning of
  files; it runs in the background and can be cancelled from the status bar.
- Renames done outside Skrib (in Explorer) are seen as a deleted and a new note, so links are not
  updated for them.
- Links split by formatting inside the link text are not updated automatically by a rename; they
  are listed for you to fix.
- Screen-reader use has not been tested.
- The bundled gesture engine reports its own version as 2.0.0 in Diagnostics; its protocol is
  unchanged and it is the build shipped with 2.1.0.

---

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
