package skrib.gesture;

import java.util.LinkedHashMap;
import java.util.Map;

/** Catalogue of gestures the worker can publish, with their kind and a user-facing label. */
public final class Gestures {
  public static final String SWIPE_LEFT = "swipe_left";
  public static final String SWIPE_RIGHT = "swipe_right";
  public static final String SCROLL = "scroll";
  public static final String NEXT_NOTE = "next_note";
  public static final String PREV_NOTE = "prev_note";
  public static final String ZOOM_IN = "zoom_in";
  public static final String ZOOM_OUT = "zoom_out";
  public static final String PINCH_PAN = "pinch_pan";
  public static final String SELECT = "select";
  public static final String PAUSE_TOGGLE = "pause_toggle";

  public record Info(String id, String label, GestureAction.Kind kind, String howTo) {}

  private static final Map<String, Info> ALL = new LinkedHashMap<>();

  static {
    add(SWIPE_LEFT, "Swipe left", GestureAction.Kind.DISCRETE, "Move a relaxed, open hand left to right");
    add(SWIPE_RIGHT, "Swipe right", GestureAction.Kind.DISCRETE, "Move a relaxed, open hand right to left");
    add(SCROLL, "Flick and hold (scroll)", GestureAction.Kind.CONTINUOUS,
        "Wrist still: flick fingers up and hold to scroll down, or down and hold to scroll up; bring them back to stop");
    add(PINCH_PAN, "Pinch and drag", GestureAction.Kind.CONTINUOUS,
        "Pinch thumb and index finger, hold still briefly, then move the hand to pan (graph only)");
    add(SELECT, "Pinch tap (select)", GestureAction.Kind.DISCRETE,
        "Pinch thumb and index finger, hold still about a third of a second, then release");
    add(PAUSE_TOGGLE, "Palm, then fist (pause/resume)", GestureAction.Kind.DISCRETE,
        "Hold an open palm still for about a second, then close it into a fist and hold");
    add(NEXT_NOTE, "Legacy pose: next note", GestureAction.Kind.DISCRETE, "Legacy static pose model only");
    add(PREV_NOTE, "Legacy pose: previous note", GestureAction.Kind.DISCRETE, "Legacy static pose model only");
    add(ZOOM_IN, "Legacy pose: zoom in", GestureAction.Kind.DISCRETE, "Legacy static pose model only");
    add(ZOOM_OUT, "Legacy pose: zoom out", GestureAction.Kind.DISCRETE, "Legacy static pose model only");
  }

  private Gestures() {}

  private static void add(String id, String label, GestureAction.Kind kind, String how) {
    ALL.put(id, new Info(id, label, kind, how));
  }

  public static Map<String, Info> all() { return ALL; }

  public static Info info(String id) { return ALL.get(id); }

  public static boolean isKnown(String id) { return ALL.containsKey(id); }
}
