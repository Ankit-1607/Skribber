# Skrib

Skrib is a local-first desktop app for linked notes (JavaFX), with optional **hands-free
control** through your webcam. Notes are ordinary `.html` / `.txt` files in folders you choose.
Gesture recognition runs entirely on your machine in a separate Python worker process. Camera
frames and hand landmarks never leave the device, and Skrib makes no network connections.

Every gesture action also has a keyboard shortcut or menu entry (press **F1** for Help), so Skrib
works fully without a camera.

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

| | |
|---|---|
| ![Two vaults, light theme](docs/screenshots/workspace-two-vaults-light.png) | ![Two vaults, dark theme](docs/screenshots/workspace-two-vaults-dark.png) |
| ![Graph view](docs/screenshots/graph-light.png) | ![Offline Help](docs/screenshots/help-dark.png) |
| ![Gesture profiles in Settings](docs/screenshots/settings-gestures.png) | |

## Install

Download the portable ZIP or installer from [GitHub Releases](https://github.com/Ankit-1607/Skribber/releases).
Extract the ZIP and run `Skrib.exe`, or run the installer. Packaged builds include Java and the
gesture worker, so you do not need to install either.

## Run from source

Install JDK 21, then run:

```powershell
.\mvnw.cmd javafx:run
```

For webcam gestures in a development run, set up Python 3.12 and the worker as described in the
[Windows build guide](docs/BUILDING.md).

## Help and build

- In-app Help: press **F1**. The offline Help source is in [docs/help/](docs/help/).
- [Troubleshooting](docs/TROUBLESHOOTING.md) covers common app, camera and worker issues.
- [Windows build, installer and checksum instructions](docs/BUILDING.md).
- [Testing instructions](docs/TESTING.md).
- [Release notes](RELEASE_NOTES.md).
