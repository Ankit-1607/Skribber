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
  public static final String COMMAND_PALETTE = "commandPalette";
  public static final String QUICK_SWITCHER = "quickSwitcher";
  public static final String FIND_IN_NOTE = "findInNote";
  public static final String NEXT_TAB = "nextTab";
  public static final String PREV_TAB = "prevTab";
  public static final String OPEN_VAULT = "openVault";
  public static final String GRAPH = "graph";
  public static final String BACKLINKS = "backlinks";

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
    put(d, l, ZOOM_IN, "Shortcut+Equals", "Zoom in (focused area)");
    put(d, l, ZOOM_OUT, "Shortcut+Minus", "Zoom out (focused area)");
    put(d, l, ZOOM_RESET, "Shortcut+0", "Reset zoom (focused area)");
    put(d, l, TOGGLE_NOTES_LIST, "Shortcut+Shift+L", "Show/hide notes list");
    put(d, l, TOGGLE_GESTURES, "Shortcut+Shift+G", "Turn hand gestures on/off (camera)");
    put(d, l, PAUSE_GESTURES, "F8", "Pause/resume gesture control");
    put(d, l, SETTINGS, "Shortcut+Comma", "Settings");
    put(d, l, DIAGNOSTICS, "Shortcut+Shift+D", "Diagnostics");
    put(d, l, HELP, "F1", "Help");
    put(d, l, COMMAND_PALETTE, "Shortcut+Shift+P", "Command palette");
    put(d, l, QUICK_SWITCHER, "Shortcut+P", "Quick switcher (open note by name)");
    put(d, l, FIND_IN_NOTE, "Shortcut+H", "Find & replace in note");
    put(d, l, NEXT_TAB, "Ctrl+Tab", "Next tab");
    put(d, l, PREV_TAB, "Ctrl+Shift+Tab", "Previous tab");
    put(d, l, OPEN_VAULT, "Shortcut+Shift+O", "Open vault");
    put(d, l, GRAPH, "Shortcut+G", "Graph view");
    put(d, l, BACKLINKS, "Shortcut+Shift+B", "Show/hide backlinks panel");
    DEFAULTS = Collections.unmodifiableMap(d);
    LABELS = Collections.unmodifiableMap(l);
  }

  private Shortcuts() {}

  private static void put(Map<String, String> d, Map<String, String> l, String id, String combo, String label) {
    d.put(id, combo);
    l.put(id, label);
  }
}
