# Writing notes

## Formatting

The formatting bar above each note offers bold, italic, underline, strike-through, headings
(H1–H3), paragraph, bulleted, numbered and task lists, quote, code block, inline code, alignment,
horizontal rule, links, undo/redo, clear formatting and images. The usual shortcuts work:
`Ctrl+B`, `Ctrl+I`, `Ctrl+U`, `Ctrl+Z`, `Ctrl+Y`.

Notes are saved as HTML (`.html`) or plain text (`.txt`). Plain-text notes stay plain text: Skrib
does not convert them.

Unicode text, including accented letters, non-Latin scripts and emoji, is saved exactly as you
type it (UTF-8). Supported emoji appear in color without an internet connection. Emoji not in
the bundled set use the system font. Color artwork: Twemoji, by Twitter, Inc. and contributors,
licensed under CC BY 4.0.

The left gutter shows the line numbers used by [line links](help:links). Blank lines count;
soft wraps don't.

## Tabs

Right-click a Skrib's tab title to close that tab, close tabs to its left or right, close all
other tabs, or close all tabs. If the affected notes have unsaved edits and autosave is off,
Skrib asks whether to save, discard, or cancel.

## Images

Use **Image…**, paste an image, or drag an image file into the note. The image is copied into the vault's
`attachments/` folder and the note refers to it by a relative path, so it moves with the vault.
Supported: PNG, JPEG, GIF, WebP, BMP, up to 25 MB. Existing attachment files are never
overwritten.

## Find & replace

`Ctrl+H` (or **Find**) opens find & replace for the current note. Matching ignores case and works
across formatting. Replacements can be undone with `Ctrl+Z`.

## Notes with active content

Notes created by other programs can contain scripts or embedded frames. Skrib removes these when
displaying a note and opens it **read-only**, so the active content is not lost by saving. Choose
*Edit anyway* to edit it. Skrib first saves a backup, and the active content is removed when you
next save.

Links between notes are described in [Links between notes](help:links).

## Backups

Each save keeps a versioned backup outside the vault. *File › Restore current note from backup…*
lists them. Restoring also backs up the current version first.

## If Skrib closes unexpectedly

While a note has unsaved changes, Skrib keeps a recovery copy in your user profile
(`%APPDATA%\Skrib\drafts`), about two seconds after you stop typing. The copy is removed when you
save, or when you choose *Don't save*.

If Skrib ends without saving (a crash or power cut), it offers the recovered changes at the next
start:

- **Restore** opens the notes with the recovered text as unsaved changes. Your note files are not
  changed until you save. If the file was changed by another program in the meantime, saving asks
  which version to keep.
- If the note no longer exists, the text is saved as a new note named *… (recovered)*.
- **Decide later** keeps the copies for the next start. **Discard…** deletes them after a second
  confirmation.
