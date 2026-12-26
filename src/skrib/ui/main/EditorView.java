package skrib.ui.main;

import java.nio.file.Path;
import javafx.beans.property.ReadOnlyBooleanProperty;
import javafx.beans.property.ReadOnlyIntegerProperty;
import javafx.beans.property.ReadOnlyStringProperty;
import javafx.scene.Node;

/** What a note tab needs from an editor component (implemented by the WebView note editor). */
public interface EditorView {
  Node node();

  /** @param plainText true for .txt notes (never interpreted as markup) */
  void load(String content, boolean plainText, Path noteFile, Path vaultRoot);

  ReadOnlyBooleanProperty readyProperty();

  /** Serialized content, FX thread. */
  String getContent();

  ReadOnlyBooleanProperty dirtyProperty();

  long version();

  /** Clears dirty only if no edit happened after {@code version}. */
  void markSaved(long version);

  ReadOnlyIntegerProperty wordCountProperty();

  void setZoom(double z);

  double getZoom();

  void scrollBy(double px);

  double scrollFraction();

  boolean isAtEnd();

  void setDark(boolean dark);

  void showFind(boolean replace);

  void focusEditor();

  void insertInternalLink(String target, String display);

  void editInternalLink();

  boolean reveal(String kind, String value);

  boolean isReadOnly();

  ReadOnlyStringProperty bannerProperty();

  default void dispose() {}

  /** Treat the loaded content as unsaved (crash-recovery draft). */
  default void markRecovered() {}
}
