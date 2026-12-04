# Writing notes

## Formatting

The formatting bar above each note offers bold, italic, underline, strike-through, headings
(H1–H3), paragraph, bulleted, numbered and task lists, quote, code block, inline code, alignment,
horizontal rule, links, undo/redo, clear formatting and images. The usual shortcuts work:
`Ctrl+B`, `Ctrl+I`, `Ctrl+U`, `Ctrl+Z`, `Ctrl+Y`.

In HTML notes, select text to change its **Font**, **Size**, **Text** color, or **Highlight**
color. **Style** changes the current paragraph to a title, heading, quote, or code block.
**Layout** includes alignment, indentation, superscript, subscript, and line spacing for the
current paragraph, heading, or quote.

**Style**, **Font**, and **Size** follow the caret and mark the active options in their menus.
If you select text with different styles, fonts, or sizes, the affected menus show **Mixed**.
To set an exact size, select text and choose **Size > Custom size...** (1–200 pixels).

**Page** sets the background color of the whole note. The color is saved with the note.
To remove it, choose **Layout > Reset page color** rather than using text undo.

Choose **Table > Insert table** and enter the number of rows (1–100, including the header)
and columns (1–30). Place the caret in a cell to add or delete a row or column.
Row and column editing requires a rectangular table without merged cells. Use **Delete table**
to remove the whole table, including its last row or column.

Choose **Focus** to hide the formatting tools, and **Exit focus** to show them again. Find
remains available, and switching focus mode does not change the note.

Notes are saved as HTML (`.html`) or plain text (`.txt`). Plain-text notes stay plain text: Skrib
does not convert them or show rich formatting tools for them.

When pasting Markdown text into HTML notes, fenced code blocks use a fixed-width font and
preserve spaces, so diagrams stay aligned. Markdown links with web or email addresses become
clickable links. Existing notes are not converted automatically.

Unicode text, including accented letters, non-Latin scripts and emoji, is saved exactly as you
type it (UTF-8). Supported emoji appear in color without an internet connection. Emoji not in
the bundled set use the system font. Color artwork: Twemoji, by Twitter, Inc. and contributors,
licensed under CC BY 4.0.

The left gutter shows the line numbers used by [line links](help:links). Blank lines count;
soft wraps don't.

## Zoom

With the editor focused, use **Ctrl+Plus**, **Ctrl+Minus**, or **Ctrl+mouse wheel** to resize
note content without editing it. Focus another area, such as the sidebar, to zoom the whole
main window instead. **Ctrl+0** resets the focused area's zoom. The **View** menu also offers
separate editor and app zoom commands. Skrib remembers both levels independently.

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
