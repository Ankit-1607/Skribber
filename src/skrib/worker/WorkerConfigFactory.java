package skrib.worker;

import java.util.LinkedHashMap;
import java.util.Map;
import skrib.gesture.Gestures;
import skrib.settings.GestureProfile;
import skrib.settings.Settings;
import skrib.settings.SettingsValidator;

/** Builds the worker configuration (see gesture-worker/skrib_worker/config.py) from settings. */
public final class WorkerConfigFactory {
  private WorkerConfigFactory() {}

  /** Full startup configuration (written to a JSON file passed via --config). */
  public static Map<String, Object> startup(Settings s) {
    return startup(s, true);
  }

  public static Map<String, Object> startup(Settings s, boolean cameraInput) {
    Map<String, Object> cfg = new LinkedHashMap<>();
    cfg.put("camera", Map.of("index", s.cameraIndex, "mirror", s.mirrorCamera, "source_mirrored", s.cameraSourceMirrored));
    cfg.put("tracker", Map.of("preferred_hand", s.preferredHand));
    Map<String, Object> rec = new LinkedHashMap<>();
    rec.put("kind", s.recognizer);
    if (SettingsValidator.requiresRecognizerModel(s.recognizer)) rec.put("model_path", s.recognizerModel);
    cfg.put("recognizer", rec);
    boolean fingerMotion = fingerMotion(s, cameraInput);
    if ("kinematic".equals(s.recognizer)) cfg.put("kinematic", Map.of("finger_motion", fingerMotion));
    cfg.put("policy", policy(s.activeProfile(), fingerMotion));
    cfg.put("debug_overlay", s.debugOverlay);
    return cfg;
  }

  /** Live-updatable part (sent with the 'configure' command when a profile changes). */
  public static Map<String, Object> live(GestureProfile p) {
    return live(p, false);
  }

  /**
   * @param fingerMotion whether the running worker was started with finger_motion; the policy must
   *     match it, or a settings change would bring back the scroll hold the recognizer already does
   */
  public static Map<String, Object> live(GestureProfile p, boolean fingerMotion) {
    return Map.of("policy", policy(p, fingerMotion));
  }

  /** True when {@link #startup(Settings, boolean)} enables finger_motion for these settings. */
  public static boolean fingerMotion(Settings s, boolean cameraInput) {
    return cameraInput && "kinematic".equals(s.recognizer);
  }

  private static Map<String, Object> policy(GestureProfile p, boolean fingerMotion) {
    Map<String, Map<String, Object>> rules = new LinkedHashMap<>();
    p.bindings.forEach((gesture, b) -> {
      if (!Gestures.isKnown(gesture)) return;
      Map<String, Object> r = new LinkedHashMap<>();
      r.put("enabled", b.enabled && b.action != null && b.action != skrib.gesture.GestureAction.NONE);
      if (b.cooldownMs != null) r.put("cooldown_ms", b.cooldownMs);
      rules.put(gesture, r);
    });
    if (fingerMotion) {
      // The recognizer already confirms motion over several frames; don't require another hold.
      var scroll = rules.computeIfAbsent(Gestures.SCROLL, key -> new LinkedHashMap<>());
      scroll.put("min_frames", 1);
      scroll.put("min_ms", 0);
    }
    Map<String, Object> pol = new LinkedHashMap<>();
    pol.put("sensitivity", p.sensitivity);
    pol.put("rules", rules);
    return pol;
  }
}
