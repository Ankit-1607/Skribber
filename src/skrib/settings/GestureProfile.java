package skrib.settings;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import skrib.gesture.GestureAction;
import skrib.gesture.Gestures;

/**
 * A named gesture profile (e.g. Work / Study / Presentation): which gestures are enabled, what
 * they do, and how sensitive they are. Serialised with Gson; keep fields simple.
 */
public class GestureProfile {
  public String name = "Work";
  /** 0.5 (strict) .. 2.0 (lenient). */
  public double sensitivity = 1.0;
  public Map<String, Binding> bindings = new LinkedHashMap<>();

  public static class Binding {
    public boolean enabled = true;
    public GestureAction action = GestureAction.NONE;
    /** Null = use the worker default for this gesture. */
    public Integer cooldownMs;

    public Binding() {}

    public Binding(boolean enabled, GestureAction action, Integer cooldownMs) {
      this.enabled = enabled;
      this.action = action;
      this.cooldownMs = cooldownMs;
    }

    Binding copy() { return new Binding(enabled, action, cooldownMs); }
  }

  public GestureProfile copy(String newName) {
    GestureProfile p = new GestureProfile();
    p.name = newName;
    p.sensitivity = sensitivity;
    bindings.forEach((k, v) -> p.bindings.put(k, v.copy()));
    return p;
  }

  public Binding binding(String gesture) { return bindings.get(gesture); }

  // ------------------------------------------------------------------ built-in profiles
  public static GestureProfile work() {
    GestureProfile p = new GestureProfile();
    p.name = "Work";
    p.bindings.put(Gestures.SWIPE_LEFT, new Binding(true, GestureAction.NEXT_NOTE, null));
    p.bindings.put(Gestures.SWIPE_RIGHT, new Binding(true, GestureAction.PREV_NOTE, null));
    p.bindings.put(Gestures.SCROLL, new Binding(true, GestureAction.SCROLL, null));
    p.bindings.put(Gestures.NEXT_NOTE, new Binding(true, GestureAction.NEXT_NOTE, null));
    p.bindings.put(Gestures.PREV_NOTE, new Binding(true, GestureAction.PREV_NOTE, null));
    p.bindings.put(Gestures.ZOOM_IN, new Binding(true, GestureAction.ZOOM_IN, null));
    p.bindings.put(Gestures.ZOOM_OUT, new Binding(true, GestureAction.ZOOM_OUT, null));
    p.bindings.put(Gestures.PINCH_PAN, new Binding(true, GestureAction.PAN, null));
    p.bindings.put(Gestures.SELECT, new Binding(true, GestureAction.SELECT, null));
    // opt-in: a palm-then-fist is easy to make by accident while talking
    p.bindings.put(Gestures.PAUSE_TOGGLE, new Binding(false, GestureAction.PAUSE_TOGGLE, null));
    return p;
  }

  /** Reading-focused: scrolling only, a little stricter to avoid accidental note switches. */
  public static GestureProfile study() {
    GestureProfile p = work().copy("Study");
    p.sensitivity = 0.8;
    p.bindings.get(Gestures.SWIPE_LEFT).enabled = false;
    p.bindings.get(Gestures.SWIPE_RIGHT).enabled = false;
    return p;
  }

  /** Presenting: swipes only, with a longer cooldown so slides/notes never skip twice. */
  public static GestureProfile presentation() {
    GestureProfile p = work().copy("Presentation");
    p.bindings.get(Gestures.SCROLL).enabled = false;
    p.bindings.get(Gestures.SWIPE_LEFT).cooldownMs = 1200;
    p.bindings.get(Gestures.SWIPE_RIGHT).cooldownMs = 1200;
    return p;
  }

  public static List<GestureProfile> defaults() {
    List<GestureProfile> l = new ArrayList<>();
    l.add(work());
    l.add(study());
    l.add(presentation());
    return l;
  }
}
