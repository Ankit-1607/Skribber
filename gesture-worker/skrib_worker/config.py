"""Validated worker configuration.

All tunables live here (no magic numbers scattered in the pipeline). A config is loaded from
JSON (written by the Java app or by hand), merged over defaults, and validated. Unknown keys
are reported as errors so typos do not silently fall back to defaults.
"""

from __future__ import annotations

import copy
import json
from dataclasses import asdict, dataclass, field, fields, is_dataclass
from typing import Any


class ConfigError(ValueError):
    """Raised when a configuration is invalid. ``problems`` lists every issue found."""

    def __init__(self, problems: list[str]):
        super().__init__("; ".join(problems))
        self.problems = problems


@dataclass
class CameraConfig:
    index: int = 0
    width: int = 640
    height: int = 480
    fps: int = 30
    backend: str = "auto"  # auto | dshow | msmf | any
    mirror: bool = True  # PREVIEW/overlay only: show a selfie (mirror) view. Recognition always uses user view.
    source_mirrored: bool = False  # the camera/driver already delivers mirrored frames
    reconnect_initial_ms: int = 500
    reconnect_max_ms: int = 5000
    max_consecutive_failures: int = 15


@dataclass
class TrackerConfig:
    model_path: str = ""  # empty -> resolved relative to the worker install
    max_hands: int = 2
    min_detection_confidence: float = 0.6
    min_presence_confidence: float = 0.5
    min_tracking_confidence: float = 0.5
    min_hand_score: float = 0.6  # handedness score below this is treated as "no hand"
    preferred_hand: str = "any"  # any | left | right (user's physical hand)


@dataclass
class KinematicConfig:
    finger_motion: bool = False  # desktop camera enables finger flicks and reversed swipe mapping
    # finger_motion scroll: a flick starts it, holding the fingers there keeps it going, coming back stops it
    finger_hold_min_value: float = 0.45  # scroll speed while holding, at least this (|value|)
    finger_return_margin: float = 0.12  # fingers moved back this far (hand units) from their furthest point -> stop
    finger_return_ratio: float = 0.25  # ... or this fraction of the flick travel, whichever is larger
    finger_still_motion: float = 0.06  # fingertip movement (hand units per ~75 ms) counted as "still"
    finger_settle_ms: int = 150  # after a stop / reset: fingers still this long before a new flick counts
    finger_max_palm_drift: float = 0.8  # whole hand moved this far (hand units) during a hold -> stop
    finger_max_palm_turn_deg: float = 25.0  # whole hand rotated this much during a hold -> stop
    history_ms: int = 900
    # swipe (one-shot)
    swipe_min_distance: float = 1.6  # in hand-scale units (wrist -> middle MCP)
    swipe_max_duration_ms: int = 600  # complete stroke, onset -> end
    swipe_min_speed: float = 4.5  # hand-units / second (peak)
    swipe_onset_speed: float = 2.5  # speed that starts a stroke
    swipe_end_ratio: float = 0.3  # stroke ends when speed < ratio * peak
    # frame-to-frame palm speed above this is physically implausible for a hand and means a
    # tracking discontinuity (re-acquisition, switch to another hand): motion history is reset
    max_plausible_speed: float = 45.0
    max_gap_ms: int = 120  # tracking dropouts up to this long (and >= ~2 frame intervals) do not break a stroke
    swipe_dominance: float = 2.0  # |dx| / |dy|
    swipe_open_palm_ratio: float = 0.7  # fraction of window samples with open palm
    # onset check: a swipe starts from relative rest. Net palm speed over the swipe_pre_ms
    # before the stroke must be < swipe_onset_ratio * peak stroke speed. Rejects slow pans that
    # are already moving when the stroke window begins (measured: main false-trigger source).
    swipe_pre_ms: int = 150
    swipe_onset_ratio: float = 0.4
    swipe_pre_max_ratio: float = 0.45  # max span speed in the pre-window < ratio * peak (rejects oscillation turnarounds)
    # tracking-jump guard independent of absolute speed: a real stroke spreads its displacement
    # over several frames (even at 15 fps); one frame step carrying > ratio of it is a jump
    swipe_max_step_ratio: float = 0.8
    swipe_origin_ms: int = 100  # stroke displacement is measured from the position this long before the onset
    # scroll (continuous joystick)
    scroll_dead_zone: float = 0.25  # hand units around the anchor
    scroll_full_scale: float = 1.25  # offset (beyond dead zone) mapping to |value| == 1
    scroll_smoothing: float = 0.35  # EMA alpha in (0, 1]; higher = more responsive
    finger_extension_ratio: float = 1.15
    # relaxed swipes: a relaxed / partially curled hand (>= 3 fingers incl. index loosely
    # extended, tip/PIP ratio > relaxed_extension_ratio) counts like an open palm
    relaxed_swipe: bool = True
    relaxed_extension_ratio: float = 1.0
    # speed is measured over at least this time span (frame-rate independent smoothing)
    speed_span_ms: int = 60
    # pinch (thumb tip on index tip, index not curled): hysteresis on/off in hand units
    pinch_on_ratio: float = 0.35
    pinch_off_ratio: float = 0.55
    pinch_min_reach: float = 0.4  # index tip >= this far from its MCP (rejects fists)
    pinch_release_ms: int = 60  # pinch must be released this long to count (flicker tolerance)
    pinch_point_smoothing: float = 0.4  # EMA alpha for the pinch point (fingertip jitter)
    # pinch_pan: the pinch is first held still (drift <= pan_arm_drift for pan_arm_ms: arming),
    # then moving the pinch point beyond pan_dead_zone faster than pan_start_speed starts panning
    pan_arm_ms: int = 150
    pan_arm_drift: float = 0.2
    pan_arm_speed: float = 1.6  # path speed of the pinch point while arming (hand units / s)
    pan_max_start_ms: int = 1500  # pan must start within this time of the pinch onset (0 = no limit): a long still pinch is a grip
    pan_dead_zone: float = 0.25
    pan_start_speed: float = 1.5  # hand units / s (slow idle drift of a pen grip does not pan)
    pan_smoothing: float = 0.5  # EMA alpha for dx/dy
    # select: a still pinch held >= select_hold_ms, then released (never after a pan)
    select_hold_ms: int = 350
    select_max_drift: float = 0.3  # max pinch-point drift (hand units) during the hold
    # pause_toggle: open palm held still >= pause_palm_hold_ms, then closed into a fist within
    # pause_grab_window_ms, fist held still >= pause_fist_ms
    pause_palm_hold_ms: int = 900
    pause_grab_window_ms: int = 450
    pause_fist_ms: int = 400
    pause_max_speed: float = 0.8  # "still" (hand units / s)


@dataclass
class GestureRule:
    enabled: bool = True
    min_confidence: float = 0.7
    min_margin: float = 0.15
    min_frames: int = 1  # consecutive consistent frames before ACTIVE
    min_ms: int = 0  # AND the candidate must have been consistent this long (frame-rate independent)
    cooldown_ms: int = 600
    repeat_ms: int = 0  # >0: re-trigger while held (discrete only)


def _default_rules() -> dict[str, GestureRule]:
    return {
        "swipe_left": GestureRule(min_frames=1, cooldown_ms=700),
        "swipe_right": GestureRule(min_frames=1, cooldown_ms=700),
        # continuous holds are time-based (min_ms) so behaviour does not depend on the frame rate
        "scroll": GestureRule(min_frames=2, min_ms=100, cooldown_ms=150, min_margin=0.0),
        "pinch_pan": GestureRule(min_frames=1, min_ms=0, cooldown_ms=150, min_margin=0.0),
        "select": GestureRule(min_frames=1, cooldown_ms=600, min_confidence=0.8),
        "pause_toggle": GestureRule(min_frames=1, cooldown_ms=1500, min_confidence=0.8),
        # legacy static-pose classes (only produced by the legacy recognizer)
        "next_note": GestureRule(min_frames=6, cooldown_ms=900),
        "prev_note": GestureRule(min_frames=6, cooldown_ms=900),
        "zoom_in": GestureRule(min_frames=6, cooldown_ms=300, repeat_ms=400),
        "zoom_out": GestureRule(min_frames=6, cooldown_ms=300, repeat_ms=400),
        "scroll_up": GestureRule(min_frames=6, cooldown_ms=200),
        "scroll_down": GestureRule(min_frames=6, cooldown_ms=200),
    }


@dataclass
class PolicyConfig:
    sensitivity: float = 1.0  # 0.5 (strict) .. 2.0 (lenient); scales thresholds
    neutral_ms: int = 150  # hand must be neutral this long before a swipe re-arms
    neutral_speed: float = 1.2  # hand-units/s considered "neutral"
    return_suppress_ms: int = 900  # opposite swipe within this window is a return stroke
    tracking_loss_ms: int = 120  # tolerated gap before treating the hand as lost
    release_grace_ms: int = 60  # continuous gesture: pose released this long -> `end` (value 0 is sent at once)
    scroll_update_hz: float = 20.0  # max rate of scroll update events
    scroll_min_delta: float = 0.03  # only send updates when value changes by this much
    pan_min_delta: float = 0.02  # pinch_pan: send updates when dx/dy change by this much (hand units)
    rules: dict[str, GestureRule] = field(default_factory=_default_rules)


@dataclass
class RecognizerConfig:
    kind: str = "kinematic"  # kinematic | pose_controls | temporal | legacy_static
    model_path: str = ""  # bundle for temporal / legacy_static
    temporal_stride: int = 2  # run temporal inference every N frames


@dataclass
class TelemetryConfig:
    interval_ms: int = 1000
    preview_hz: float = 10.0


@dataclass
class WorkerConfig:
    camera: CameraConfig = field(default_factory=CameraConfig)
    tracker: TrackerConfig = field(default_factory=TrackerConfig)
    kinematic: KinematicConfig = field(default_factory=KinematicConfig)
    policy: PolicyConfig = field(default_factory=PolicyConfig)
    recognizer: RecognizerConfig = field(default_factory=RecognizerConfig)
    telemetry: TelemetryConfig = field(default_factory=TelemetryConfig)
    debug_overlay: bool = False
    heartbeat_timeout_ms: int = 0  # >0: exit if no command/ping from the app in this window

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)


# --------------------------------------------------------------------------- merging


def _merge(obj: Any, data: dict[str, Any], path: str, problems: list[str]) -> None:
    known = {f.name: f for f in fields(obj)}
    for key, value in data.items():
        where = f"{path}.{key}" if path else key
        if key not in known:
            problems.append(f"unknown key '{where}'")
            continue
        current = getattr(obj, key)
        if key == "rules" and isinstance(obj, PolicyConfig):
            if not isinstance(value, dict):
                problems.append(f"'{where}' must be an object")
                continue
            for gname, gdata in value.items():
                if not isinstance(gdata, dict):
                    problems.append(f"'{where}.{gname}' must be an object")
                    continue
                rule = current.get(gname, GestureRule())
                _merge(rule, gdata, f"{where}.{gname}", problems)
                current[gname] = rule
        elif is_dataclass(current):
            if not isinstance(value, dict):
                problems.append(f"'{where}' must be an object")
                continue
            _merge(current, value, where, problems)
        else:
            expected = type(current)
            if expected is float and isinstance(value, int) and not isinstance(value, bool):
                value = float(value)
            if expected is bool and not isinstance(value, bool):
                problems.append(f"'{where}' must be a boolean")
                continue
            if expected is int and (isinstance(value, bool) or not isinstance(value, int)):
                problems.append(f"'{where}' must be an integer")
                continue
            if not isinstance(value, expected):
                problems.append(f"'{where}' must be of type {expected.__name__}")
                continue
            setattr(obj, key, value)


def _check_range(problems: list[str], name: str, value: float, lo: float, hi: float) -> None:
    if not (lo <= value <= hi):
        problems.append(f"'{name}' = {value} out of range [{lo}, {hi}]")


def validate(cfg: WorkerConfig) -> list[str]:
    p: list[str] = []
    c = cfg.camera
    _check_range(p, "camera.index", c.index, 0, 16)
    _check_range(p, "camera.width", c.width, 160, 3840)
    _check_range(p, "camera.height", c.height, 120, 2160)
    _check_range(p, "camera.fps", c.fps, 5, 120)
    if c.backend not in ("auto", "dshow", "msmf", "any"):
        p.append("'camera.backend' must be one of auto|dshow|msmf|any")
    _check_range(p, "camera.max_consecutive_failures", c.max_consecutive_failures, 1, 1000)
    t = cfg.tracker
    _check_range(p, "tracker.max_hands", t.max_hands, 1, 4)
    for n in ("min_detection_confidence", "min_presence_confidence", "min_tracking_confidence", "min_hand_score"):
        _check_range(p, f"tracker.{n}", getattr(t, n), 0.0, 1.0)
    if t.preferred_hand not in ("any", "left", "right"):
        p.append("'tracker.preferred_hand' must be any|left|right")
    k = cfg.kinematic
    _check_range(p, "kinematic.history_ms", k.history_ms, 100, 5000)
    _check_range(p, "kinematic.swipe_min_distance", k.swipe_min_distance, 0.2, 10.0)
    _check_range(p, "kinematic.swipe_max_duration_ms", k.swipe_max_duration_ms, 50, k.history_ms)
    _check_range(p, "kinematic.swipe_dominance", k.swipe_dominance, 1.0, 10.0)
    _check_range(p, "kinematic.swipe_open_palm_ratio", k.swipe_open_palm_ratio, 0.0, 1.0)
    _check_range(p, "kinematic.swipe_pre_ms", k.swipe_pre_ms, 0, 1000)
    _check_range(p, "kinematic.swipe_onset_speed", k.swipe_onset_speed, 0.5, 20.0)
    _check_range(p, "kinematic.swipe_end_ratio", k.swipe_end_ratio, 0.05, 0.9)
    _check_range(p, "kinematic.max_gap_ms", k.max_gap_ms, 0, 1000)
    _check_range(p, "kinematic.max_plausible_speed", k.max_plausible_speed, 10.0, 500.0)
    _check_range(p, "kinematic.swipe_onset_ratio", k.swipe_onset_ratio, 0.05, 1.0)
    if k.swipe_pre_ms and k.history_ms < k.swipe_max_duration_ms + k.swipe_pre_ms:
        p.append("'kinematic.history_ms' must be >= swipe_max_duration_ms + swipe_pre_ms")
    _check_range(p, "kinematic.scroll_dead_zone", k.scroll_dead_zone, 0.0, 2.0)
    _check_range(p, "kinematic.scroll_full_scale", k.scroll_full_scale, 0.1, 5.0)
    _check_range(p, "kinematic.scroll_smoothing", k.scroll_smoothing, 0.01, 1.0)
    _check_range(p, "kinematic.relaxed_extension_ratio", k.relaxed_extension_ratio, 0.8, k.finger_extension_ratio)
    _check_range(p, "kinematic.speed_span_ms", k.speed_span_ms, 0, 300)
    _check_range(p, "kinematic.pinch_on_ratio", k.pinch_on_ratio, 0.05, 1.0)
    _check_range(p, "kinematic.pinch_off_ratio", k.pinch_off_ratio, k.pinch_on_ratio, 1.5)
    _check_range(p, "kinematic.pinch_min_reach", k.pinch_min_reach, 0.0, 1.5)
    _check_range(p, "kinematic.pinch_release_ms", k.pinch_release_ms, 0, 500)
    _check_range(p, "kinematic.pan_dead_zone", k.pan_dead_zone, 0.0, 2.0)
    _check_range(p, "kinematic.pan_max_start_ms", k.pan_max_start_ms, 0, 10000)
    _check_range(p, "kinematic.pinch_point_smoothing", k.pinch_point_smoothing, 0.01, 1.0)
    _check_range(p, "kinematic.pan_arm_ms", k.pan_arm_ms, 0, 2000)
    _check_range(p, "kinematic.pan_arm_drift", k.pan_arm_drift, 0.0, 2.0)
    _check_range(p, "kinematic.pan_arm_speed", k.pan_arm_speed, 0.0, 20.0)
    _check_range(p, "kinematic.swipe_pre_max_ratio", k.swipe_pre_max_ratio, 0.05, 2.0)
    _check_range(p, "kinematic.pan_start_speed", k.pan_start_speed, 0.0, 20.0)
    _check_range(p, "kinematic.swipe_origin_ms", k.swipe_origin_ms, 0, 400)
    _check_range(p, "kinematic.swipe_max_step_ratio", k.swipe_max_step_ratio, 0.3, 1.0)
    _check_range(p, "kinematic.pan_smoothing", k.pan_smoothing, 0.01, 1.0)
    _check_range(p, "kinematic.select_hold_ms", k.select_hold_ms, 100, 3000)
    _check_range(p, "kinematic.select_max_drift", k.select_max_drift, 0.0, 2.0)
    _check_range(p, "kinematic.pause_palm_hold_ms", k.pause_palm_hold_ms, 300, 5000)
    _check_range(p, "kinematic.pause_grab_window_ms", k.pause_grab_window_ms, 50, 2000)
    _check_range(p, "kinematic.pause_fist_ms", k.pause_fist_ms, 50, 3000)
    _check_range(p, "kinematic.pause_max_speed", k.pause_max_speed, 0.1, 5.0)
    pol = cfg.policy
    _check_range(p, "policy.sensitivity", pol.sensitivity, 0.5, 2.0)
    _check_range(p, "policy.scroll_update_hz", pol.scroll_update_hz, 1.0, 60.0)
    _check_range(p, "policy.tracking_loss_ms", pol.tracking_loss_ms, 0, 2000)
    _check_range(p, "policy.pan_min_delta", pol.pan_min_delta, 0.0, 1.0)
    _check_range(p, "policy.release_grace_ms", pol.release_grace_ms, 0, 1000)
    for name, r in pol.rules.items():
        _check_range(p, f"policy.rules.{name}.min_confidence", r.min_confidence, 0.0, 1.0)
        _check_range(p, f"policy.rules.{name}.min_margin", r.min_margin, 0.0, 1.0)
        _check_range(p, f"policy.rules.{name}.min_frames", r.min_frames, 1, 120)
        _check_range(p, f"policy.rules.{name}.min_ms", r.min_ms, 0, 5000)
        _check_range(p, f"policy.rules.{name}.cooldown_ms", r.cooldown_ms, 0, 10000)
        _check_range(p, f"policy.rules.{name}.repeat_ms", r.repeat_ms, 0, 10000)
    if cfg.recognizer.kind not in ("kinematic", "pose_controls", "temporal", "legacy_static"):
        p.append("'recognizer.kind' must be kinematic|pose_controls|temporal|legacy_static")
    if cfg.recognizer.kind in ("temporal", "legacy_static") and not cfg.recognizer.model_path:
        p.append(f"'recognizer.model_path' is required for recognizer '{cfg.recognizer.kind}'")
    _check_range(p, "recognizer.temporal_stride", cfg.recognizer.temporal_stride, 1, 30)
    _check_range(p, "telemetry.interval_ms", cfg.telemetry.interval_ms, 100, 60000)
    _check_range(p, "telemetry.preview_hz", cfg.telemetry.preview_hz, 0.5, 30.0)
    return p


def from_dict(data: dict[str, Any] | None, base: WorkerConfig | None = None) -> WorkerConfig:
    cfg = copy.deepcopy(base) if base is not None else WorkerConfig()
    problems: list[str] = []
    if data:
        if not isinstance(data, dict):
            raise ConfigError(["config root must be an object"])
        _merge(cfg, data, "", problems)
    problems.extend(validate(cfg))
    if problems:
        raise ConfigError(problems)
    return cfg


def load(path: str | None) -> WorkerConfig:
    if not path:
        return from_dict(None)
    with open(path, "r", encoding="utf-8") as fh:
        try:
            data = json.load(fh)
        except json.JSONDecodeError as exc:
            raise ConfigError([f"invalid JSON in {path}: {exc}"]) from exc
    return from_dict(data)
