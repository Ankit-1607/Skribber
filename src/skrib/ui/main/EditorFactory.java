package skrib.ui.main;

import skrib.editor.EditorHost;

/** Creates the editor component for a note tab (single place to swap implementations). */
public final class EditorFactory {
  private EditorFactory() {}

  public static EditorView create(EditorHost host) {
    return new NoteEditorView(host);
  }
}
