package skrib.worker;

import java.util.LinkedHashMap;
import java.util.Map;
import skrib.gesture.Gestures;
import skrib.settings.GestureProfile;
import skrib.settings.Settings;

/** Builds the worker configuration (see gesture-worker/skrib_worker/config.py) from settings. */
public final class WorkerConfigFactory {
  private WorkerConfigFactory() {}

  /** Full startup configuration (written to a JSON file passed via --config). */
  public static Map<String, Object> startup(Settings s) {
    Map<String, Object> cfg = new LinkedHashMap<>();
    cfg.put("camera", Map.of("index", s.cameraIndex, "mirror", s.mirrorCamera, "source_mirrored", s.cameraSourceMirrored));
    cfg.put("tracker", Map.of("preferred_hand", s.preferredHand));
    Map<String, Object> rec = new LinkedHashMap<>();
    rec.put("kind", s.recognizer);
    if (!"kinematic".equals(s.recognizer)) rec.put("model_path", s.recognizerModel);
    cfg.put("recognizer", rec);
    cfg.put("policy", policy(s.activeProfile()));
    cfg.put("debug_overlay", s.debugOverlay);
    return cfg;
  }

  /** Live-updatable part (sent with the 'configure' command when a profile changes). */
  public static Map<String, Object> live(GestureProfile p) {
    return Map.of("policy", policy(p));
  }

  static Map<String, Object> policy(GestureProfile p) {
    Map<String, Object> rules = new LinkedHashMap<>();
    p.bindings.forEach((gesture, b) -> {
      if (!Gestures.isKnown(gesture)) return;
      Map<String, Object> r = new LinkedHashMap<>();
      r.put("enabled", b.enabled && b.action != null && b.action != skrib.gesture.GestureAction.NONE);
      if (b.cooldownMs != null) r.put("cooldown_ms", b.cooldownMs);
      rules.put(gesture, r);
    });
    Map<String, Object> pol = new LinkedHashMap<>();
    pol.put("sensitivity", p.sensitivity);
    pol.put("rules", rules);
    return pol;
  }
}
