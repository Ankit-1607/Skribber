# Links between notes

## Writing a link

Type `[[` and a note name, for example `[[Meeting notes]]`. Use **↑/↓** to choose a
suggestion, **Enter**, **Tab**, or a click to insert it without leaving the note, and **Esc**
to close the list. The note stores the full link as literal text.

| You type | Links to |
|---|---|
| `[[Note]]` | a note named *Note* in the same vault (the same folder is preferred) |
| `[[Folder/Note]]` | a note in a specific folder |
| `[[Note#Heading]]` | a heading inside a note |
| `[[Note\|shown text]]` | *Note*, with *shown text* emphasized |
| `[[Vault name:Note]]` | a note in another open vault |
| `[[\|line=12\|Note\|Read line 12]]` | logical line 12 of *Note* |

Use *Edit › Insert or edit link…* (or **Ctrl+K** in the editor) to set the target and optional
display text. A completed labeled link shows only the blue, underlined label. Click it to
reveal the original syntax for editing. In line links, a label can start with `label=`; only
the text after `label=` is shown.

Note suggestions appear after `[[` and while composing a line link such as `[[|line=12|`.

Double-click or `Ctrl+click` a link, or press `Ctrl+Enter` with the cursor inside it. If an ordinary linked note does not exist, Skrib
asks before creating it. If the link points into a vault that is not open, Skrib tells you and
changes nothing. Give vaults distinct names to link to them unambiguously.

Use the numbers in the editor's left gutter to write line links. They count from **1**.
In TXT, each newline starts a new line. In rich text, paragraphs
and other standard blocks, explicit line breaks, and preserved newlines start new lines.
Blank lines count; soft wraps don't. Line links scroll to and highlight the line. Inserting or
removing lines can change their destination, so use a heading link for a named section.
`[[Note#line=12]]` still refers to a heading named `line=12`.

## Web links

Web links (`http`, `https`) and `mailto:` addresses open in your browser or mail program after
you confirm. Other kinds of links are not opened.

## Backlinks and tags

*View › Show/hide backlinks panel* (`Ctrl+Shift+B`) shows, for the current note:

- **Linked from**: every note that links here, including notes in other open vaults.
- **Links in this note**, with their status: the target note, *no such note*, *ambiguous* (several
  notes match equally well) or *vault not open*.
- **Tags**: words starting with `#`, such as `#project` or `#todo/later`. Headings, colour codes
  like `#fff`, numbers and web addresses are not tags. Click a tag to see its notes in the graph.

Lists in the panel work with the keyboard: arrow keys to move, **Enter** to open.

## Broken links

*Vault › Broken links…* lists links that lead nowhere or match several notes, with the note they
are in. *Follow / create…* opens the target or offers to create the missing note. Nothing is
changed without asking.

## Renaming a note

When you rename a note (*File › Rename note…*), Skrib lists how many links point to it and asks
whether to update them. Each note that changes is backed up first. Links it cannot update safely,
for example a link split by formatting, are listed so you can fix them by hand. Choose *Rename
only* to leave every other note untouched.

## Graph

*View › Graph view* (`Ctrl+G`, or **Graph** in the toolbar) shows notes as dots and links as
lines. Missing notes appear as dashed circles.

- **Global** shows all open vaults; **Local** shows the notes around the current note, up to the
  chosen depth. Large vaults open in Local mode, because the global layout takes a few seconds.
- Filter by title, tag or vault, and show or hide missing and unlinked notes.
- Mouse: drag to move the view, scroll to zoom, click to select, double-click to open.
- Keyboard: arrow keys move the view, `+` and `−` zoom, `0` fits everything, **Tab** selects the
  next note, **Enter** opens it, **Esc** clears the selection.
- **List** shows the visible notes as a list, which is easier with a keyboard or screen reader.
- Press `Ctrl+G` again, or open a note from a tab, the sidebar, search, backlinks or a graph node
  to return to the editor. Reopening the graph keeps filters and zoom/pan.

Links are found while Skrib indexes a vault. For a large vault this can take a while the first
time; progress is shown in the status bar, and clicking it cancels.
