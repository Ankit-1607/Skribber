package skrib.editor;

/** Formatting and editing commands understood by {@link NoteEditor#command(EditorCommand)}. */
public enum EditorCommand {
  BOLD, ITALIC, UNDERLINE, STRIKE, H1, H2, H3, PARAGRAPH, BULLET_LIST, NUMBERED_LIST, CHECKLIST, QUOTE,
  CODE_BLOCK, INLINE_CODE, TABLE, HR, LINK, UNDO, REDO, CLEAR_FORMAT
}
