# Vaults

A vault is a folder of notes. Skrib can keep several vaults open in the sidebar. The **active**
vault (highlighted) is where new notes, imports and searches in *This vault* go.

## Opening, creating and closing

- *Vault › Open vault…* adds an existing folder. Opening a folder that is already open, through a
  different path, drive-letter case or link, just selects it. Folders nested inside an open vault
  (or containing one) are refused, so a note never appears twice.
- *Vault › New vault (folder)…* creates an empty folder and opens it.
- *Vault › Close active vault* removes that vault's notes from the sidebar, search results, graph,
  and editor tabs. For unsaved edits, choose *Save*, *Don't save*, or *Cancel*. If a save fails,
  the vault stays open. Closing never deletes the folder or its files. If the graph shows
  placeholders, links from other open vaults can still point to the closed vault.

## Unavailable vaults

If a vault folder is missing (for example an unplugged drive), it stays in the sidebar marked as
missing. Skrib does not forget it. When the folder comes back, choose *Vault › Refresh*. Read-only
folders open, but notes in them cannot be saved.

## What Skrib stores in a vault

Skrib only adds files when a feature needs them:

- `attachments/` holds images you insert into notes. It is created the first time you insert one.

The link index (backlinks, tags, graph) is kept in memory and rebuilt when a vault is opened, so
it adds nothing to the vault. A `.skrib/` folder is reserved for future per-vault data and is
ignored when listing notes.

Your notes are never rewritten to add metadata. Settings, session state and **backups** live in
your user profile (`%APPDATA%\Skrib`), outside the vault.

## Tabs and sessions

Notes open in tabs. Tabs from different vaults show the vault's colour and name. When you restart
Skrib, it reopens your vaults, tabs and theme.

## Search

The sidebar searches note names and contents in the selected scope. Opening a result scrolls
to and highlights its first case-insensitive content match in the live note, including unsaved
edits. If only the name matched, or the content changed, the status bar says there is no
content match. The highlight is temporary and does not change the note.

## Changes made outside Skrib

If a note changes on disk while you have unsaved edits (for example another program or a sync
tool edited it), Skrib does **not** silently overwrite either version. It asks whether to keep
your version (the disk version is backed up first) or load the disk version (your edits are backed
up first). *Cancel* leaves the note unsaved until you decide.

## Backing up and exporting

- *File › Back up vault as ZIP…* copies the whole active vault, including notes, folders and
  attachments, into one ZIP file outside the vault. Links and images keep working when the ZIP is
  unpacked. The archive is checked after writing; if anything goes wrong, no partial file is left.
- *File › Export vault as Markdown…* writes a Markdown copy of every note into a **new** folder,
  named after the vault and the date, so earlier exports are never overwritten. `[[Links]]` are
  kept as written, and images point to a copy of the `attachments` folder.

## Unused attachments

*Vault › Unused attachments…* lists image files in the vault's `attachments` folder that no note
refers to. You can open the folder, or move the listed files to the Recycle Bin after
confirming. Nothing is deleted permanently.

