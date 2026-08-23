package skrib.ui.main;

import javafx.stage.Stage;

/** Creates the editor component for a note tab (single place to swap implementations). */
public final class EditorFactory {
  /** Services the editor needs from the window (attachments, link lookup, navigation). */
  public interface Host {
    Stage stage();
  }

  private EditorFactory() {}

  public static EditorView create(Host host) {
    return new HtmlEditorView();
  }
}
