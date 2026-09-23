# Writing notes

## Formatting

The formatting bar above each note offers bold, italic, underline, strike-through, headings
(H1–H3), paragraph, bulleted, numbered and task lists, quote, code block, inline code, alignment,
horizontal rule, links, undo/redo, clear formatting and images. The usual shortcuts work:
`Ctrl+B`, `Ctrl+I`, `Ctrl+U`, `Ctrl+Z`, `Ctrl+Y`.

Notes are saved as HTML (`.html`) or plain text (`.txt`). Plain-text notes stay plain text: Skrib
does not convert them.

Unicode text, including accented letters, non-Latin scripts and emoji, is saved exactly as you
type it (UTF-8).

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
