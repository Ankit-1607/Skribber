package skrib.gesture;

/**
 * Application actions that a gesture (or any other input provider) can trigger. Every action
 * also has a keyboard / menu equivalent - gestures are never the only way to do something.
 */
public enum GestureAction {
  NONE("Do nothing", Kind.DISCRETE),
  NEXT_NOTE("Next note", Kind.DISCRETE),
  PREV_NOTE("Previous note", Kind.DISCRETE),
  ZOOM_IN("Zoom in", Kind.DISCRETE),
  ZOOM_OUT("Zoom out", Kind.DISCRETE),
  SCROLL_UP_STEP("Scroll up (step)", Kind.DISCRETE),
  SCROLL_DOWN_STEP("Scroll down (step)", Kind.DISCRETE),
  TOGGLE_NOTES_LIST("Show/hide notes list", Kind.DISCRETE),
  SAVE_NOTE("Save note", Kind.DISCRETE),
  NEXT_TAB("Next editor tab", Kind.DISCRETE),
  GRAPH_FIT("Graph: fit to view", Kind.DISCRETE),
  GRAPH_TOGGLE_MODE("Graph: toggle local/global", Kind.DISCRETE),
  GRAPH_CENTER("Graph: center selected node", Kind.DISCRETE),
  /** Continuous: value in [-1, 1], positive scrolls up. */
  SCROLL("Scroll (continuous)", Kind.CONTINUOUS),
  /** Continuous, inverted direction - for users who prefer "natural" scrolling. */
  SCROLL_INVERTED("Scroll (continuous, inverted)", Kind.CONTINUOUS),
  /** Continuous: pan the graph / canvas by the pinch movement (only where the context supports it). */
  PAN("Pan the view (graph)", Kind.CONTINUOUS),
  /** Activate the highlighted item of the focused list or graph, like Enter. Never destructive. */
  SELECT("Open the highlighted item", Kind.DISCRETE),
  /** Pause or resume gesture control (works while paused, so hands-free resume is possible). */
  PAUSE_TOGGLE("Pause/resume gesture control", Kind.DISCRETE);

  public enum Kind { DISCRETE, CONTINUOUS }

  private final String label;
  private final Kind kind;

  GestureAction(String label, Kind kind) {
    this.label = label;
    this.kind = kind;
  }

  public String label() { return label; }
  public Kind kind() { return kind; }

  @Override
  public String toString() { return label; }
}
