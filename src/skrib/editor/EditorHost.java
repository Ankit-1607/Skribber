package skrib.editor;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import javafx.scene.input.KeyEvent;

/** Services the application provides to a {@link NoteEditor}. All calls happen on the FX thread. */
public interface EditorHost {
  /**
   * Store an image in the vault's managed attachments and return its path RELATIVE TO THE NOTE'S
   * FOLDER using '/' separators (e.g. {@code "../attachments/img-20261224-1.png"}).
   */
  String storeAttachment(Path noteFile, Path vaultRoot, byte[] data, String extension) throws IOException;

  /** Note titles for {@code [[} autocomplete. */
  List<String> suggestLinks(String prefix, int limit);

  /** An internal link was activated; {@code rawTarget} is the text between the brackets (e.g. "Note|Shown"). */
  void openInternalLink(String rawTarget);

  /** An external link was activated (already restricted to http, https and mailto); the host confirms. */
  void openExternalLink(String url);

  /** Optional hook for key presses inside the editor (called before the editor handles them). */
  default void onEditorKey(KeyEvent e) {}
}
