# Linked notes, backlinks, tags and the graph

Engine: `src/skrib/links` (parsing, index, renames) and `src/skrib/graph` (graph model, layout).
Both packages are pure Java with no JavaFX dependency. They are thread-safe where stated and are
meant to run off the JavaFX thread.

## 1. Link syntax

Links are stored as **literal text** inside notes (HTML or TXT). Skrib never rewrites a note to
add metadata.

| Syntax | Meaning |
|---|---|
| `[[Note]]` | Note titled "Note" in the same vault. The title is the file name without `.html`/`.htm`/`.txt`. |
| `[[Note\|Display text]]` | Same target, with "Display text" emphasized in the editor |
| `[[Folder/Note]]` | Path-qualified: vault-relative path without extension (also matches as a path suffix) |
| `[[Note#Heading]]` | Link to a heading; graph and backlinks still resolve to the note |
| `[[#Heading]]` | Heading in the current note |
| `[[Vault Name:Note]]` | **Explicit cross-vault link** to a note in another open vault |
| `[[Vault Name:Folder/Note#Heading\|Text]]` | All parts combined |
| `[[\|line=12\|New Skrib\|Read line 12]]` | Logical line 12 of "New Skrib", with an optional label |
| `[[\|line=12\|]]` | Line 12 in the current note |

Parsing rules (`LinkParser`):

- The first `|` starts the display text. Before it, the first `:` ends the vault name and the
  first `#` starts the heading. Every part is trimmed. `\` is treated as `/`. A trailing note
  extension is ignored (`[[Plan.html]]` = `[[Plan]]`).
- Line links start with the reserved `|line=N|` prefix, followed by a target and optionally
  `|Display text`. The target accepts the same folder and vault qualifiers. The initial pipe
  made these links invalid in earlier releases, so no heading is repurposed:
  `[[Note#line=12]]` still names the heading `line=12`.
- `:` cannot appear in Skrib note or folder names (`NoteFiles.validateName`), so the vault prefix
  is unambiguous.
- A link is on a single line, and its inner text is at most 300 characters.
- With nested or unclosed brackets, the innermost `[[...]]` wins: `[[a [[b]]` links to `b`, and
  `[[[x]]]` links to `x`.
- `\[[not a link]]`: a backslash directly before `[[` disables the link.
- Links in **code** are ignored. In HTML that means `<pre>` and `<code>` elements; in TXT, fenced
  blocks between lines starting with ```` ``` ```` and inline `` `code` ``. Script, style and head
  content is ignored too.
- In HTML, links are parsed from the visible text, so `[[<b>No</b>te]]` is a link to "Note".
  Entities are decoded (`[[Q&amp;A]]` → "Q&A").

### Editing and following

Use **Edit › Insert or edit link…** or **Ctrl+K** inside either editor. With the caret inside
a link, the dialog edits its target and optional display text. For a line link enter, for example,
`|line=12|Work:Projects/New Skrib` in Target. In both editors, a completed link with display
text shows just its blue, underlined label. Click the label to reveal the raw syntax for
editing. In a line link, `label=` is optional: `[[|line=12|Note|label=Read line 12]]` displays
`Read line 12`. The note still stores the full link as literal text.

Double-click, Ctrl+click, or press Ctrl+Enter inside a link to follow it. Suggestions appear
after `[[` or after entering a line number in `[[|line=12`. Continue typing `|` and a note name
to filter the line-link suggestions. Use ↑/↓ to scroll through suggestions, Enter, Tab, or a
click to insert without opening the destination, and Esc to dismiss. An empty list
does not take over ordinary editing keys. Navigation keeps unsaved source and target edits.

### What a line number means

Use the numbers in the editor's left gutter when writing a line link.

- **TXT:** line 1 is the start of the note. Each physical line break begins a new logical line;
  empty lines, including a final empty line after a newline, count. Soft wraps do not count.
- **HTML:** line 1 is the first content line. Standard block elements (paragraphs, headings,
  list items, table cells, and similar blocks) delimit logical lines, not HTML source lines.
  A `<br>` or a preserved newline starts a new line; an empty paragraph (including a lone
  placeholder `<br>`) counts once. Nested block containers add no line of their own unless
  empty; structural lists, table sections and rows add no extra blank line. Inline formatting
  and soft wraps do not count. Custom inline elements styled like blocks are not delimiters.
- The target line is scrolled into view and highlighted without editing the note. Invalid or
  out-of-range numbers get status feedback. Positional links can drift after adding, removing,
  or rearranging lines. Prefer a heading link for a named section (HTML `h1`–`h6` text or
  `id`; TXT Markdown-style `# Heading` through `###### Heading`).

## 2. Resolution

Resolution is done by `LinkIndex`, which uses these rules in order:

1. **Vault.** `[[Vault:…]]` matches the display names of open vaults, case-insensitively. If no
   open vault has that name, the result is *vault not open*. This is informational, not broken:
   the link resolves again when that vault is opened. If multiple open vaults share the same
   name the qualifier is ambiguous; give them distinct display names. Without a prefix, the source
   note's vault is used. Bare links never jump to another vault.
2. **Path-qualified targets** (`Folder/Note`) first match the exact path without extension, then
   any path that ends with `/Folder/Note`.
3. **Bare titles** match note titles case-insensitively.
4. **Duplicate titles**: a single match in the source note's own folder wins. Otherwise the
   shortest path wins (fewest folders, then fewest characters). A remaining tie is **ambiguous**:
   no edge is drawn, and the link appears in the broken-link view with its candidates. A link
   that was resolved by a tie-break is listed as *duplicate title*, which is informational.
5. `[[#Heading]]` resolves to the source note.

Matching is case-insensitive throughout, because Windows file names are.

## 3. Identity

- **Vault id** (`VaultMeta.identity`): the UUID in `<vault>/.skrib/vault.json` if that file
  exists, otherwise `path:` plus the lower-cased canonical path. The UUID survives moving,
  syncing and renaming the folder. `.skrib/vault.json` is created only by `VaultMeta.ensure`,
  which the app calls only when a feature needs persistent per-vault data. Reading, scanning,
  indexing and graph building never create files. A corrupt `vault.json` falls back to the path
  identity.
- **Note identity** (`NoteKey`): vault id plus vault-relative path with `/` separators.
  Comparison is case-insensitive, and the original case is kept for display. `NoteKey.id()` is a
  stable lower-cased string for graph nodes and session files.
- **Renames.** When Skrib renames or moves a note, `LinkIndex.rename` moves the entry to the new
  key and links are rewritten (see below). Tabs and sessions should hold `NoteKey` and update it
  from the rename result. A rename made outside Skrib (in Explorer) looks like a delete plus a
  create. No per-note id file (`.skrib/notes.json`) is kept: it would only help with external
  renames, which it could not detect reliably either, and it would add another file that could
  get out of date. This can be revisited if needed.

## 4. Renaming and moving notes

`RenameRefactor` handles renames and moves within one vault. Moving a note to another vault is
rejected.

1. `plan(index, from, to)` lists every note with links that **currently resolve** to `from`,
   including links from other open vaults and the note's own self-links. Each entry has the
   before/after text and a count.
2. New link text keeps the vault prefix, heading or line number, and display text. A bare `[[Old]]` becomes
   `[[New]]` if the new title is unique in the vault, otherwise `[[Folder/New]]`.
   Path-qualified links get the new path.
3. Only exact, contiguous occurrences of the link text are edited, and only outside code and
   outside HTML markup (attributes are never touched). The HTML-escaped form (`&amp;`) is
   handled too. Occurrences that cannot be edited safely (for example, a link split by formatting
   tags) are listed in `skipped` for manual fixing.
4. `apply(plan, writer)` writes only files that are unchanged since planning. Files edited in
   the meantime are skipped with a reason, so re-applying a plan does nothing. Use
   `storeWriter(NoteStore, index)` so every edited note gets a backup first.
5. `renameNote(...)` does plan → move (never replacing an existing file) → apply → index update.

## 5. Problems view (`LinkIndex.problems()`)

| Reason | Broken? | Meaning |
|---|---|---|
| `UNRESOLVED` | yes | No note with that title or path in the target vault. The app can offer "create note" (with confirmation). |
| `AMBIGUOUS` | yes | Several equally good targets; candidates listed |
| `AMBIGUOUS_VAULT` | yes | More than one open vault shares the requested name |
| `DUPLICATE_TITLE` | no | Resolved by tie-break; other notes share the title |
| `VAULT_NOT_OPEN` | no | `[[Vault:…]]` names a vault that is not open |

## 6. Tags

`#tag` counts as a tag when:
- the `#` is at the start or after whitespace or one of `( [ , ; !`;
- it is followed by a letter or `_`, then letters, digits, `_ - /` (so `#todo/later` works);
- any trailing `-` or `/` is dropped.

Excluded: headings (`# Title`, which has a space after `#`), URL fragments (`page#part`), pure
hex colours of length 3, 6 or 8 (`#fff`, `#a0b0c0`; so `#add` or `#bad` are not tags either),
numbers (`#123`), and anything inside links or code. Tags are case-insensitive and stored in
lower case.

## 7. Graph

- Drag a note node to move it without moving the viewport. Drag the background (or use middle
  drag or pinch-and-drag) to pan. Moved positions persist per vault across restarts. **Fit**
  changes the viewport only; **Graph tools › Reset moved nodes** clears saved positions for open
  vaults and lays out the graph again.
- **Graph tools** can center the selection, show a selected note's neighborhood, or find a
  visible node by title without changing the filters.
- **Graph tools › Link selected note to…** adds a one-way wiki link at the end of the source
  note and saves it after confirmation. Choose a real, visible note as the target. The source
  must be writable and have no pending edits; duplicate and ambiguous links are refused.
- Opening a note from a tab, the sidebar, search, a backlink or a graph node returns to the
  editor. Reopening the graph keeps its filters and zoom/pan; in local mode it is centered on
  the now-current note's neighbourhood.
- `GraphModel.build(snapshot, filter)`: notes are nodes, and resolved links are weighted edges
  (multiplicity = number of occurrences). Self-links are kept as edges but ignored for
  neighbours and layout. Optional placeholder nodes represent unresolved targets (`UNRESOLVED`)
  and links into closed vaults (`CLOSED_VAULT`, labelled with the vault name).
- `Filter`: title substring, vault ids, tags (any-of), placeholders on/off, orphans on/off.
- `GraphModel.local(snapshot, center, depth, filter)`: neighbourhood within *depth* hops,
  ignoring link direction. The centre always stays, even if the filter excludes it.
- `neighbours(id)` for highlighting. `changedNodes(before, after)` for incremental updates.
- `ForceLayout.layout(graph, previousPositions, options, cancelled)`:
  - Fruchterman–Reingold forces with Barnes–Hut repulsion; deterministic for a given seed.
  - Bounded by iterations and a time budget, and cancellable.
  - Warm-starts from previous positions; new nodes are placed next to their neighbours.
  - Components are packed into rows, and isolated nodes form a grid.
  - `Options.incremental(changed)` moves only the changed nodes for cheap updates after edits.

Measured numbers: [reports/graph_benchmark.md](reports/graph_benchmark.md).
