# Skrib editor

Skrib edits notes in its own component, `skrib.editor.NoteEditor`. The component is a JavaFX
`WebView` that hosts a small local page (`src/skrib/editor/editor.html`, `editor.js`,
`editor.css`). It loads no third-party JavaScript, no CDN and no web fonts, and makes no network
access. Notes keep their format: HTML notes stay HTML, text notes stay text. Nothing is converted.

## 1. Evaluation

| Criterion | Native rich text (e.g. RichTextFX) | Bundled JS editor (ProseMirror/TipTap) | **Custom WebView editor (chosen)** |
|---|---|---|---|
| Existing HTML/TXT compatibility | Needs HTML ↔ model conversion (lossy) | Schema normalises HTML; unknown markup dropped unless a raw-HTML fallback is written | HTML edited as HTML; unknown safe markup preserved (tested) |
| Rich text / Markdown | Rich text yes, no HTML | Excellent | Headings, emphasis, lists, checklists, quotes, code, tables, links via `execCommand` |
| Unicode, combining marks, RTL, CJK | Partial; RTL weak | Good (browser engine) | Browser engine (WebKit): RTL with per-block direction, combining marks, CJK preserved (tested) |
| IME composition | Weak | Good | Browser IME. Skrib suspends autocomplete during composition (tested with synthetic composition events) |
| Emoji | Monochrome (Prism text) | Engine-dependent | Bundled color artwork, with native font fallback |
| Images, tables, checklists, code, links | Custom work | Plugins | Custom (small JS), attachments managed by the host |
| Undo/redo | Built in | Built in | Native WebKit undo stack for text and formatting; page color has a separate reset |
| Keyboard accessibility | Good | Good | Browser editing keys plus focusable toolbar buttons |
| Large notes | Good | Good | Good (WebKit DOM). Find/replace scans text nodes in linear time |
| Licensing / maintenance | BSD, active | MIT, needs a Node build toolchain | No new dependency; ~1,000 lines of JS/CSS (37 KB) owned by Skrib |
| Package size | +1–2 MB | +0.3–1 MB plus build tooling | +~40 KB (uncompressed page + classes) |

The custom WebView editor is the simplest option that preserves existing notes losslessly, and
the user approved it.

## 2. Formats

| Format | Editable | Previewable | Importable | Exportable |
|---|---|---|---|---|
| `.html` / `.htm` | Yes (rich text, markup preserved) | Yes (in the editor) | Yes | Yes (HTML, Markdown, text) |
| `.txt` | Yes, as **plain text** (never interpreted as markup) | Yes (monospace) | Yes | Yes |
| `.md` | No direct editing (opened by the host only if it chooses to treat it as text) | — | Yes (converted to a new `.html` note; the original file is untouched) | Yes (from HTML notes) |

Saving rules:
- **Unedited notes are never rewritten.** `getContent()` returns the exact original string when
  no edit has happened since loading (byte-exact round trip).
- Edited HTML notes are re-serialised from the DOM. The `<html>`, `<head>` and `<body>`
  attributes, the head content and the doctype are kept. Fragment notes (no `<html>` tag) stay
  fragments unless a page color is saved, in which case Skrib adds a document body to store it.
  Normalisation the browser applies:
  attribute quoting (`"`), entity spelling (`&amp;` and so on), void elements (`<br>`), attribute
  order for restored resource attributes, and whitespace between tags. The text, elements and
  attributes themselves are preserved. A DOM-canonical comparison of a representative old
  HTMLEditor note is equal before and after (test
  `oldHtmlEditorMarkupSurvivesSerialisationLosslessly`).
- Text notes keep their dominant line ending (CRLF or LF). Mixed line endings are normalised to
  the dominant one when the note is edited. Tabs, trailing spaces and Unicode are preserved.

### Writing toolbar

- HTML notes have paragraph styles, font families, seven relative font sizes, text color,
  text highlighting, alignment, indentation, superscript, and subscript. Place the caret in
  a paragraph, heading, or quote to change that block's line spacing.
- Style, Font, and Size display the formatting at the caret and mark matching menu options.
  A selection that spans different formatting shows **Mixed** for the affected controls.
  **Size > Custom size...** applies an exact size of 1–200 pixels to selected text.
- **Page** sets a saved background for the entire HTML note. Use **Layout > Reset page color**
  to remove it; page color is separate from text undo.
- **Table** prompts for the initial rows (1–100, including the header) and columns (1–30).
  It can also add or delete rows and columns around the current cell.
  Row and column editing requires a rectangular table without merged cells. Use **Delete table**
  to remove the last row or column.
- **Focus** hides formatting controls without changing the note, and keeps Find available.
  TXT notes remain plain text and do not show rich formatting controls.

## 3. Links

- Internal: `[[Note]]`, `[[Note|Display text]]`, cross-vault `[[Vault Name:Note]]`. The colon
  cannot appear in note file names, so the syntax is unambiguous.
- Links are stored as **literal text** in the note. Both editors show just the blue, underlined
  label of a completed labeled link, using a separate display layer. Click the label to put
  the caret in the link and reveal its syntax. Display changes don't alter the note or undo history.
- **Open a link:** double-click, Ctrl+click, or Ctrl+Enter with the caret inside it. A plain click
  places the caret in editable notes. Use Edit › Insert or edit link… (or Ctrl+K) to edit the
  target and label. See [link syntax](LINKS.md) for heading and logical-line links.
- Autocomplete also works while composing a line link: ↑/↓ choose; Enter, Tab, or a mouse click
  completes the link without inserting a newline or leaving the note; Esc closes.
- The left gutter shows the same logical line numbers used by line links. Blank lines count;
  soft wraps don't. On long notes, the gutter only draws numbers near the visible area.
- A sidebar search result scrolls to the first case-insensitive content match in the live editor
  (including unsaved changes), using the query that produced that result. Whitespace in a query
  can span line breaks. Filename-only and stale content hits show a status message instead.
  Search and line highlights are temporary, outside the document, and disappear when editing
  or clicking in the note, or when another reveal replaces them.
- External links (`<a href>`) never navigate the editor. Ctrl+click reports `http`, `https` and
  `mailto` URLs to the host, which asks before opening a browser. All other schemes are ignored.

## 4. Security model

- The editor page is the only page the WebView ever loads. Pop-ups, alert, confirm and prompt are
  disabled, form submission and file drops are blocked, and link clicks are intercepted. A
  location guard reloads the editor if a navigation ever slips through.
- **No native bridge.** No Java object is exposed to JavaScript (`JSObject.setMember` is not used).
  JS → Java messages go through `window.status` as `skrib:{json}`. Java → JS calls pass all data
  as JSON-encoded arguments; note content is never concatenated into script source.
- Notes are parsed with `DOMParser` into an inert document and sanitised **before** they reach the
  live page. Removed: `script`, `iframe`, `object`, `embed`, `frame(set)`, `applet`, `base`,
  `noscript`, `portal`, refresh meta tags, `on*` attributes, and `javascript:` / `vbscript:` /
  `data:text/html` / SVG-data URLs. Nothing from a note executes (tested: a note that sets a
  global in a script, onclick, onerror and a `javascript:` URL leaves it undefined).
- **Active content is never silently removed from a file.** Such a note opens read-only with the
  banner *"This note contains active content (scripts/embedded objects) that Skrib does not run.
  Editing would remove it."* The host can offer "Edit anyway…" (`setOnEnableEditingRequested`),
  back the note up, and then call `enableEditingDespiteActiveContent()`. After that, saving drops
  the active content.
- No remote fetches: `img`, `video`, `audio`, `source`, `track`, `link`, `srcset` and background
  attributes are neutralised before the content goes live. The original values are stashed and
  restored byte-for-byte on save. Local images inside the vault are shown via `data:` URIs that
  Java reads. Images outside the vault and remote images show a dashed placeholder and are saved
  unchanged.
- Pasted HTML passes through the same sanitiser and neutraliser. If the clipboard's HTML
  collapses line breaks but its plain-text version has multiple lines, Skrib pastes the
  plain-text version to preserve the line breaks.

## 5. Images and attachments

Paste (clipboard image or image files), drag-and-drop, and *Image…* all call
`EditorHost.storeAttachment(noteFile, vaultRoot, bytes, ext)`. The host writes the file into the
vault's managed attachments folder and returns a path relative to the note's folder (e.g.
`../attachments/img-1.png`). That relative path is what gets saved (tested). Supported types: PNG,
JPEG, GIF, WebP, BMP, up to 25 MB per image. SVG is not inserted, because it can carry scripts.

## 6. Verified limitations

- **Emoji:** Supported emoji are drawn in color in both editors using bundled
  [Twemoji](https://github.com/jdecked/twemoji/tree/v14.1.0) artwork by Twitter, Inc. and
  contributors, licensed under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/).
  Notes still store the original Unicode, including joined emoji, skin tones and flags.
  Emoji outside the bundle, and text during native selection or IME composition, use
  the system font and may be monochrome or unsupported.
- **IME:** composition is handled by WebKit. Skrib only suspends `[[` autocomplete during
  composition. This was verified with synthetic composition events; a real Japanese/Chinese IME
  session has not been run.
- Checklist ticks are not part of the undo stack (they toggle an attribute; the note is still
  marked unsaved).
- Head `<style>` rules of imported HTML notes are kept on save but not applied in the editor. The
  body `style` attribute is applied.
- Inline-style `url(...)` references are not neutralised. This is rare in notes.
- With dark mode on, notes containing hard-coded dark text colours (e.g. old HTMLEditor colours)
  can have low contrast.
- Copying a decorated link and pasting it elsewhere may carry WebKit's computed link colour as an
  inline style.

## 7. Tests

`test/java/skrib/editor`:

| Class | Covers |
|---|---|
| `NoteEditorUnitTest` (default build) | Line-ending detection, image resolution restricted to the vault (traversal, remote, entities, percent-encoding), image types |
| `NoteEditorContentUiTest` (`@Tag("ui")`) | Byte-exact unedited return, lossless old-HTMLEditor markup, fragments, literal plain text and CRLF, Unicode/emoji/RTL/combining, active content read-only and never executed, link decoration removed on save |
| `NoteEditorBehaviourUiTest` (`@Tag("ui")`) | Ctrl+click and Ctrl+Enter links, real-mouse Ctrl+click (skipped if the OS denies window focus), external link filtering and no navigation, autocomplete, IME composition, checklist persistence, table/heading/code/quote, undo/redo, find/replace (case-insensitive, across formatting, Unicode, text notes), relative images displayed and remote/outside images blocked, attachments saved relative, full-height fill on resize, scroll to the last line and keep editing, dirty/version semantics, light/dark screenshots and emoji evidence |

Run: `./mvnw -B test -Pui-tests -Dtest='NoteEditor*' -Dsurefire.failIfNoSpecifiedTests=false`
