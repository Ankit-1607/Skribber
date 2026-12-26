# Privacy and your data

Skrib is local-first.

- **Notes** stay in your vault folders as ordinary files.
- **Settings, session state and backups** are stored in your user profile (`%APPDATA%\Skrib`).
- **Camera**: used only while hand gestures are on (indicator in the status bar). Camera frames and
  hand landmarks are processed on this computer by a separate local process, and are never stored,
  logged or transmitted.
- **Network**: Skrib makes no network connections and collects no telemetry. Web links in notes
  open in your browser only after you confirm.
- **Logs** contain states, timings and errors, never note content or camera images. They are
  deleted after the retention period set in *Settings › Privacy*.
- **Deleting** a note or folder moves it to the Windows Recycle Bin, after confirmation.
- **Backups** are kept per note in your user profile. *Settings › Notes & editor* sets how many.
- **Recovery copies** of unsaved changes are kept in your user profile (`%APPDATA%\Skrib\drafts`)
  until you save or discard them.
