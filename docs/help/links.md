# Links between notes

## Writing a link

Type `[[` and a note name, for example `[[Meeting notes]]`. Suggestions appear as you type
(**↑/↓** to choose, **Enter** or **Tab** to accept, **Esc** to close). A link
is stored as that literal text, so it stays readable in any other program.

| You type | Links to |
|---|---|
| `[[Note]]` | a note named *Note* in the same vault (the same folder is preferred) |
| `[[Folder/Note]]` | a note in a specific folder |
| `[[Note#Heading]]` | a heading inside a note |
| `[[Note\|shown text]]` | *Note*, displayed as *shown text* |
| `[[Vault name:Note]]` | a note in another open vault |

`Ctrl+click` a link, or press `Ctrl+Enter` with the cursor inside it, to open it. If the note does not exist, Skrib
asks before creating it. If the link points into a vault that is not open, Skrib tells you and
changes nothing.

## Web links

Web links (`http`, `https`) and `mailto:` addresses open in your browser or mail program after
you confirm. Other kinds of links are not opened.
