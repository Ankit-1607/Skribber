package skrib.settings;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Default keyboard shortcuts (JavaFX KeyCombination syntax, "Shortcut" = Ctrl on Windows).
 * Users can override any of them in settings; the app validates combinations and conflicts.
 */
public final class Shortcuts {
  public static final String SAVE = "save";
  public static final String NEW_NOTE = "newNote";
  public static final String CLOSE_NOTE = "closeNote";
  public static final String SEARCH = "search";
  public static final String NEXT_NOTE = "nextNote";
  public static final String PREV_NOTE = "prevNote";
  public static final String ZOOM_IN = "zoomIn";
  public static final String ZOOM_OUT = "zoomOut";
  public static final String ZOOM_RESET = "zoomReset";
  public static final String TOGGLE_NOTES_LIST = "toggleNotesList";
  public static final String TOGGLE_GESTURES = "toggleGestures";
  public static final String PAUSE_GESTURES = "pauseGestures";
  public static final String SETTINGS = "settings";
  public static final String DIAGNOSTICS = "diagnostics";
  public static final String HELP = "help";

  public static final Map<String, String> DEFAULTS;
  public static final Map<String, String> LABELS;

  static {
    Map<String, String> d = new LinkedHashMap<>();
    Map<String, String> l = new LinkedHashMap<>();
    put(d, l, SAVE, "Shortcut+S", "Save note");
    put(d, l, NEW_NOTE, "Shortcut+N", "New note");
    put(d, l, CLOSE_NOTE, "Shortcut+W", "Close note");
    put(d, l, SEARCH, "Shortcut+F", "Search notes");
    put(d, l, NEXT_NOTE, "Shortcut+Page Down", "Next note");
    put(d, l, PREV_NOTE, "Shortcut+Page Up", "Previous note");
    put(d, l, ZOOM_IN, "Shortcut+Equals", "Zoom in");
    put(d, l, ZOOM_OUT, "Shortcut+Minus", "Zoom out");
    put(d, l, ZOOM_RESET, "Shortcut+Digit0", "Reset zoom");
    put(d, l, TOGGLE_NOTES_LIST, "Shortcut+Shift+L", "Show/hide notes list");
    put(d, l, TOGGLE_GESTURES, "Shortcut+Shift+G", "Turn hand gestures on/off (camera)");
    put(d, l, PAUSE_GESTURES, "F8", "Pause/resume gesture control");
    put(d, l, SETTINGS, "Shortcut+Comma", "Settings");
    put(d, l, DIAGNOSTICS, "Shortcut+Shift+D", "Diagnostics");
    put(d, l, HELP, "F1", "Keyboard shortcuts");
    DEFAULTS = Collections.unmodifiableMap(d);
    LABELS = Collections.unmodifiableMap(l);
  }

  private Shortcuts() {}

  private static void put(Map<String, String> d, Map<String, String> l, String id, String combo, String label) {
    d.put(id, combo);
    l.put(id, label);
  }
}
