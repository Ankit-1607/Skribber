# Skrib 2.1.0

## What changed

- **Multiple vaults:** Open several note folders at once, search across them, and restore the
  previous vaults, tabs and theme on startup.
- **Editor:** Adds tables, checklists, images, find and replace, and Unicode/emoji support.
  Plain-text notes remain plain text, and reading without editing preserves the original file.
- **Linked notes:** Adds backlinks, tags, broken-link views, an interactive graph, and an option to
  update links when renaming a note.
- **Recovery and backup:** Adds crash-recovery drafts, protection against overwriting external
  edits, verified vault ZIP backups, and Markdown export with attachments.
- **Gestures:** Adds relaxed-hand swipes, pinch selection and graph panning, plus opt-in pause
  gestures. Gestures are limited to the active Skrib context and do not confirm destructive
  actions.

  **Validation note:** Gesture evaluation used synthetic data and injected events. A separate
  real-camera check was reported on 2026-12-27 using a laptop's built-in camera; the user reported
  all gestures working. Synthetic results do not establish camera recognition accuracy. See
  [the test results](docs/TESTING.md) and [the real-camera checklist](docs/REAL_CAMERA_CHECKS.md).
  Every gesture action also has a keyboard shortcut or menu alternative.

## Fixed

- Corrected editor height, physical-hand selection, and collision-safe new-note naming.
- Fixed graph dismissal on note open, link completion, large-text gutter performance, rich paste,
  search result navigation, and right-arrow navigation at the end of a note.

## Upgrading from 2.0

- Settings migrate automatically; the notes folder becomes the first vault. Note files are not
  changed, and the previous settings file is backed up.
- Existing custom shortcuts are kept. New shortcuts are assigned only when their key combination
  is free.
- Existing gesture profiles gain the new bindings. *Palm, then fist* remains off until enabled.
- The restore command is now *File › Restore current note from backup…*.
- For portable ZIP and installer instructions, see [Install](README.md#install).

---

# Skrib 2.0.0

## What changed

- Rebuilt the optional gesture worker on the current MediaPipe Tasks API with supervised startup,
  restart and shutdown.
- Added atomic saves, versioned backups, optional autosave, search, recent and pinned notes,
  import/export, zoom, reduced motion and configurable shortcuts.
- Windows packaged builds include their Java runtime and gesture worker.

## Upgrading from 1.x

- Skrib imports the existing notes folder automatically. Notes remain in their `.html` or `.txt`
  format and are not moved.
- Settings now live in `%APPDATA%\Skrib\settings.json`.
- The notes-list shortcut changed from `Ctrl+B` to `Ctrl+Shift+L`.
- Gesture setup, including the privacy notice and camera check, is required the first time gestures
  are enabled.
