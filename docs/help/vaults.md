# Vaults

A vault is a folder of notes. Skrib can keep several vaults open in the sidebar. The **active**
vault (highlighted) is where new notes, imports and searches in *This vault* go.

## Opening, creating and closing

- *Vault › Open vault…* adds an existing folder. Opening a folder that is already open, through a
  different path, drive-letter case or link, just selects it. Folders nested inside an open vault
  (or containing one) are refused, so a note never appears twice.
- *Vault › New vault (folder)…* creates an empty folder and opens it.
- *Vault › Close active vault* removes it from the sidebar. **The folder and its notes are not
  touched.**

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

## Changes made outside Skrib

If a note changes on disk while you have unsaved edits (for example another program or a sync
tool edited it), Skrib does **not** silently overwrite either version. It asks whether to keep
your version (the disk version is backed up first) or load the disk version (your edits are backed
up first). *Cancel* leaves the note unsaved until you decide.
