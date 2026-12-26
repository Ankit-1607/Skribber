"""Training-free dynamic gesture recognizer based on timestamped palm kinematics.

Gestures
  * swipe_left / swipe_right (discrete): a complete, mostly-horizontal OPEN-PALM stroke.
    Strokes are segmented explicitly: onset (palm speed rises above swipe_onset_speed) ->
    end (the hand slows down or clearly reverses). The complete stroke is then classified by
    duration (<= swipe_max_duration_ms), distance (>= swipe_min_distance hand units), direction
    dominance, peak speed, open-palm ratio and an onset-from-rest check. Classifying the whole
    stroke - rather than a sliding window mid-motion - is what rejects slow pans: they simply
    last too long. Cost: the event fires at stroke end (~50-100 ms after the hand stops).
  * scroll (continuous): hold a TWO-FINGER pose (index + middle extended). The palm position
    at activation becomes an anchor; vertical offset beyond a dead zone maps to a smoothed
    control value in [-1, 1] (positive = scroll up). Pose loss stops scrolling immediately.
    A brief ambiguous pose keeps the original anchor so returning to neutral cannot reverse scroll.

  * pinch_pan (continuous): pinch (thumb tip on index tip) and move. Movement of the pinch point
    beyond ``pan_dead_zone`` starts panning; events carry cumulative, smoothed ``dx``/``dy`` (hand
    units, +x = user's right, +y = down) relative to where panning started. A still pinch never pans.
  * select (discrete): a STILL pinch held >= select_hold_ms, then released. Never after a pan,
    never for brief accidental pinches. Fires pinch_release_ms after the release begins.
  * pause_toggle (discrete): open palm held still >= pause_palm_hold_ms, then closed into a fist
    within pause_grab_window_ms and held still >= pause_fist_ms ("show palm, then grab"). Evaluated
    by the policy even while paused, so it can resume control.

Hand states come from landmarks.hand_state (pinch > open_palm/two_finger/point > relaxed >
fist/other), so swipe (open/relaxed), scroll (two_finger) and pinch gestures are mutually
exclusive by pose. A relaxed, partially curled hand swipes like an open palm (relaxed_swipe).

With ``finger_motion`` (desktop camera), scrolling is done with the fingers while the wrist stays
still: a quick vertical flick of any finger(s) relative to their bases starts scrolling (flick up =
scroll down, flick down = scroll up) and holding the fingers there keeps it going at a steady speed.
As soon as the fingers start coming back (by finger_return_margin / finger_return_ratio from their
furthest point) scrolling stops. The fingers must then be still for finger_settle_ms before another
flick counts, so the return movement can never start an opposite scroll. Hand loss, a pinch, or
moving/rotating the whole hand also stops it. Swipes map opposite the stroke without a palm-facing rule.

Distances are in hand units (see landmarks.py) and speeds use real timestamps measured over at
least ``speed_span_ms``, so behaviour is independent of camera distance and frame rate. Frame-to-frame jumps faster than
max_plausible_speed are tracking discontinuities and reset the motion history.
"""

from __future__ import annotations

from collections import deque
from dataclasses import dataclass

import numpy as np

from ..config import KinematicConfig
from ..landmarks import (FINGERS, INDEX_MCP, INDEX_TIP, POSE_FIST, POSE_OPEN, POSE_OTHER, POSE_PINCH,
                         POSE_POINT, POSE_RELAXED, POSE_TWO, THUMB_TIP, hand_scale, hand_state,
                         palm_center, pinch_point)
from .base import CONTINUOUS, DISCRETE, Candidate, Observation, Recognizer

_PALM_POINTS = [0, 5, 9, 13, 17]
_FINGER_BASES = [1, 5, 9, 13, 17]
_FINGERTIPS = [4, 8, 12, 16, 20]


@dataclass
class _Stroke:
    t0: int
    x0: float
    y0: float
    ox: float | None = None  # displacement origin (rest position before the onset)
    oy: float | None = None
    peak: float = 0.0
    t_peak: int = 0
    max_step: float = 0.0  # largest single frame-to-frame displacement (hand units)
    samples: int = 0
    open_samples: int = 0
    too_long: bool = False
    tip: tuple[int, float, float, float, str] | None = None


@dataclass
class _Pinch:
    t0: int
    ax: float  # anchor (pinch point, frame units)
    ay: float
    moved: bool = False
    ox: float = 0.0  # offset (hand units) at the moment panning started
    oy: float = 0.0
    sx: float = 0.0  # smoothed pan offset
    sy: float = 0.0
    max_drift: float = 0.0
    off_since: int | None = None
    fx: float = 0.0  # smoothed pinch point (frame units)
    fy: float = 0.0
    still_since: int = 0  # arming: pinch held still since
    armed: bool = False
    last_t: int = 0
    last_off: tuple[float, float] = (0.0, 0.0)
    path: list = None  # recent (t, offx, offy) of the smoothed pinch point


@dataclass
class _PoseControl:
    pose: str
    t0: int
    x: float
    y: float
    scale: float
    armed: bool = False
    fired: bool = False


class KinematicRecognizer(Recognizer):
    name = "kinematic"
    gestures = {"swipe_left": DISCRETE, "swipe_right": DISCRETE, "scroll": CONTINUOUS,
                "pinch_pan": CONTINUOUS, "select": DISCRETE, "pause_toggle": DISCRETE}

    def __init__(self, cfg: KinematicConfig, sensitivity: float = 1.0, *, pose_controls: bool = False):
        self.cfg = cfg
        self.sensitivity = sensitivity
        self.pose_controls = pose_controls
        self._pose_control: _PoseControl | None = None
        self._hist: deque[tuple[int, float, float, float, str]] = deque()  # t, x, y, scale, pose
        self._stroke: _Stroke | None = None
        self._scroll_anchor: float | None = None
        self._scroll_last_pose: int | None = None
        self._scroll_value = 0.0
        self._finger_history: deque[tuple[int, np.ndarray, float, np.ndarray]] = deque()
        self._hold: dict | None = None  # finger_motion scroll hold (see _finger_scroll)
        self._hand_since: int | None = None  # finger_motion: hand continuously tracked since
        self._block_dir = 0.0  # after a stop: flicks in this direction are ignored (the return movement)
        self._block_until = 0
        self._block_limit = 0
        self._returning: dict | None = None  # the stopped hold whose fingers have not come back yet
        self._return_still_since: int | None = None
        # a closing fist is reserved for pause_toggle (palm, then fist) while that gesture is enabled;
        # the worker keeps this in sync with the policy rules
        self.reserve_fist = True
        self.scroll_stop_reason: str | None = None  # why the last finger-scroll hold ended
        self._rejection_t: int | None = None
        self._now = 0
        self.last_pose: str | None = None
        self.last_speed = 0.0  # hand units / s, exposed for the policy's neutral check
        self.last_rejection: str | None = None  # why the last complete stroke was not a swipe
        self._pinch: _Pinch | None = None
        self._frame_ms = 33.0  # EMA of the frame interval (frame-rate aware gap tolerance)
        self._last_frame_t: int | None = None
        self._speeds: deque[tuple[int, float]] = deque()  # (t, span speed) history for the rest check
        self._span_start = None  # history sample at the start of the last speed span
        self._palm_still_since: int | None = None
        self._palm_last: int | None = None
        self._grab_t: int | None = None  # fist onset of a valid grab; -1 = fist without valid palm phase
        self._grab_fired = False

    def info(self) -> dict:
        if self.pose_controls:
            return {**super().info(), "name": "pose_controls", "finger_motion": False}
        return {**super().info(), "finger_motion": bool(self.cfg.finger_motion)}

    def set_sensitivity(self, sensitivity: float) -> None:
        self.sensitivity = sensitivity

    def reset(self) -> None:
        self._hist.clear()
        self._stroke = None
        self._clear_scroll()
        self.last_pose = None
        self.last_speed = 0.0
        self._pinch = None
        self._speeds.clear()
        self._span_start = None
        self._palm_still_since = None
        self._palm_last = None
        self._grab_t = None
        self._grab_fired = False

    def _reset_keep_clock(self) -> None:
        frame_ms, last = self._frame_ms, self._last_frame_t
        self.reset()
        self._frame_ms, self._last_frame_t = frame_ms, last

    def _gap_limit(self) -> float:
        """Tolerated tracking gap: max_gap_ms, but always at least ~2 frame intervals so that a single
        missed frame at a low frame rate (15 fps = 67 ms frames) never resets a gesture."""
        return max(float(self.cfg.max_gap_ms), 2.2 * self._frame_ms)

    # ------------------------------------------------------------------ main update
    def update(self, obs: Observation) -> list[Candidate]:
        self._now = obs.t_ms
        if self._last_frame_t is not None and 0 < obs.t_ms - self._last_frame_t < 500:
            self._frame_ms = 0.9 * self._frame_ms + 0.1 * (obs.t_ms - self._last_frame_t)
        self._last_frame_t = obs.t_ms
        if obs.hand is None:
            self._pose_control = None
            self._return_still_since = None
            # short dropouts (<= max_gap_ms) keep the motion history so a stroke survives a
            # missed frame; longer losses drop it so a re-entering hand is never a swipe.
            # Scrolling still stops immediately: the policy sends value 0 on any hand loss.
            if self.cfg.finger_motion:
                # keep a finger-scroll hold through a single missed frame (the policy resumes it within
                # tracking_loss_ms); a longer loss ends it, so a returning hand never scrolls by itself
                if not self._hist or obs.t_ms - self._hist[-1][0] > 100:
                    self.stop_scroll("hand_lost")
                    self._hand_since = None
            else:
                self._clear_scroll()
            # short dropouts keep pinch / palm-hold state; longer losses reset everything below
            if not self._hist or obs.t_ms - self._hist[-1][0] > self._gap_limit():
                self._reset_keep_clock()
            return []
        if self._hist and obs.t_ms - self._hist[-1][0] > self._gap_limit():
            self._reset_keep_clock()
        lm = obs.hand.landmarks
        scale = hand_scale(lm)
        cx, cy = palm_center(lm)
        c = self.cfg
        pinching = self._pinch is not None and self._pinch.off_since is None
        palm = self._palm_plane(lm) if c.finger_motion or self.pose_controls else None
        if palm is not None:
            scale = float(np.linalg.norm(lm[9] - lm[0]))
        pose_lm = palm if palm is not None else lm
        pose = hand_state(pose_lm, c.finger_extension_ratio, c.relaxed_extension_ratio, c.pinch_on_ratio, c.pinch_min_reach,
                          was_pinching=pinching, pinch_off=c.pinch_off_ratio)
        self.last_pose = pose
        self._hist.append((obs.t_ms, float(cx), float(cy), scale, pose))
        while self._hist and obs.t_ms - self._hist[0][0] > self.cfg.history_ms:
            self._hist.popleft()
        if self._frame_speed() > self.cfg.max_plausible_speed:
            last = self._hist[-1]
            self._hist.clear()
            self._hist.append(last)
            self._stroke = None
            self._clear_scroll()
            self._pose_control = None
            self.last_speed = 0.0
        else:
            self.last_speed = self._smoothed_speed()
        self._speeds.append((obs.t_ms, self.last_speed))
        while self._speeds and obs.t_ms - self._speeds[0][0] > self.cfg.history_ms:
            self._speeds.popleft()

        if self.pose_controls:
            navigation = self._pose_navigation(obs.t_ms, pose, float(cx), float(cy), scale)
            out = [navigation] if navigation is not None else []
        else:
            swipe = self._segment_swipe(obs.t_ms, pose, lm)
            out = [swipe] if swipe is not None else []
            if not c.finger_motion:
                scroll = self._scroll(obs.t_ms, pose, cy, scale)
            elif self._hold is None and (swipe is not None or self._moving_sideways(scale)):
                # Don't use finger movement from a swipe to seed the next scroll.
                self._finger_history.clear()
                scroll = None
            else:
                scroll = self._finger_scroll(obs.t_ms, pose, lm, scale, palm)
            if scroll is not None:
                out.append(scroll)
        out.extend(self._pinch_gestures(obs.t_ms, pose, lm, scale))
        grab = self._pause_grab(obs.t_ms, pose)
        if grab is not None:
            out.append(grab)
        return out

    def _pose_navigation(self, now: int, pose: str, x: float, y: float, scale: float) -> Candidate | None:
        if pose not in (POSE_POINT, POSE_TWO):
            self._pose_control = None
            return None
        control = self._pose_control
        if control is None or control.pose != pose:
            self._pose_control = _PoseControl(pose, now, x, y, scale)
            return None
        dx, dy = (x - control.x) / control.scale, (y - control.y) / control.scale
        if not control.armed:
            if np.hypot(dx, dy) > 0.18:
                self._pose_control = _PoseControl(pose, now, x, y, scale)
            elif now - control.t0 >= 200:
                control.armed = True
            return None
        if pose == POSE_POINT:
            if control.fired or abs(dx) < 0.9 / self.sensitivity or abs(dx) < 1.4 * abs(dy):
                return None
            control.fired = True
            return Candidate("swipe_left" if dx > 0 else "swipe_right", DISCRETE, 0.95, margin=0.95)
        amount = max(0.0, abs(dy) - self.cfg.scroll_dead_zone / self.sensitivity)
        if not amount or abs(dy) < abs(dx):
            return None
        value = float(np.copysign(min(1.0, amount / self.cfg.scroll_full_scale), -dy))
        return Candidate("scroll", CONTINUOUS, 0.95, margin=0.95, value=value)

    @staticmethod
    def _palm_plane(lm: np.ndarray) -> np.ndarray | None:
        n = np.cross(lm[5] - lm[0], lm[17] - lm[0])
        length = float(np.linalg.norm(n))
        along = lm[9] - lm[0]
        width = lm[17] - lm[5]
        if length < 1e-6 or np.linalg.norm(along) < 1e-6:
            return None
        n /= length
        along /= np.linalg.norm(along)
        across = np.cross(along, n)
        if np.dot(across, width) < 0:
            across = -across
        # Measure finger extension in the palm plane, including for edge-on hands.
        return np.column_stack(((lm - lm[0]) @ across, (lm - lm[0]) @ along))

    # ------------------------------------------------------------------ speed estimates
    def _speed_between(self, a, b) -> float:
        dt = (b[0] - a[0]) / 1000.0
        if dt <= 0:
            return 0.0
        return float(np.hypot(b[1] - a[1], b[2] - a[2]) / ((a[3] + b[3]) / 2) / dt)

    def _net_speed(self, window_ms: int) -> float:
        """Net displacement speed over the last ``window_ms`` (robust 'stillness' measure: landmark
        jitter averages out, unlike frame-to-frame speed)."""
        h = self._hist
        if len(h) < 2:
            return 0.0
        last = h[-1]
        first = h[0]
        for x in h:
            if last[0] - x[0] <= window_ms:
                first = x
                break
        return self._speed_between(first, last) if first is not last else 0.0

    def _frame_speed(self) -> float:
        return self._speed_between(self._hist[-2], self._hist[-1]) if len(self._hist) >= 2 else 0.0

    def _smoothed_speed(self) -> float:
        """Speed over the newest span of at least ``speed_span_ms`` (>= 1 frame): frame-rate
        independent smoothing of landmark jitter (60 ms ~ 4 frames at 60 fps, 1 frame at 15 fps)."""
        h = self._hist
        if len(h) < 2:
            self._span_start = h[-1] if h else None
            return 0.0
        last = h[-1]
        start = h[-2]
        for j in range(len(h) - 2, -1, -1):
            start = h[j]
            if last[0] - h[j][0] >= self.cfg.speed_span_ms:
                break
        self._span_start = start
        return self._speed_between(start, last)

    # ------------------------------------------------------------------ swipe segmentation
    def _segment_swipe(self, now: int, pose: str, lm: np.ndarray) -> Candidate | None:
        c = self.cfg
        sens = self.sensitivity
        v = self.last_speed
        onset = c.swipe_onset_speed / sens
        if self._stroke is None:
            if v > onset and len(self._hist) >= 2 and self._span_start is not None:
                start = self._span_start  # the stroke began at the start of the span that crossed onset
                # displacement is measured from where the hand rested just before the onset (the
                # eased, slow beginning of a real stroke is below the onset speed)
                origin = start
                for h in self._hist:
                    if start[0] - self.cfg.swipe_origin_ms <= h[0] <= start[0]:
                        origin = h
                        break
                self._stroke = _Stroke(start[0], start[1], start[2], ox=origin[1], oy=origin[2])
                # include the steps between the origin and the onset frame (a jump AT the onset counts)
                pts = [h for h in self._hist if h[0] >= origin[0]]
                for a_, b in zip(pts, pts[1:]):
                    self._stroke.max_step = max(self._stroke.max_step, self._step(a_, b))
            else:
                return None
        s = self._stroke
        end = self._hist[-1]
        ox = s.x0 if s.ox is None else s.ox
        tip = s.tip
        if tip is not None:
            dx = tip[1] - ox
            retreat = (tip[1] - end[1]) * np.sign(dx) / tip[3]
            min_distance = c.swipe_min_distance / sens
            if (abs(dx) / tip[3] >= min_distance and retreat >= 0.25 * min_distance):
                # The return is a different motion. Do not let it erase the stroke's distance
                # or inflate its peak speed, even when no sampled frame showed a full stop.
                self._stroke = None
                return self._classify(s, tip)
        if tip is None or abs(end[1] - ox) > abs(tip[1] - ox):
            s.tip = end
        if len(self._hist) >= 2:
            s.max_step = max(s.max_step, self._step(self._hist[-2], self._hist[-1]))
        if v > s.peak:
            s.peak, s.t_peak = v, now
        s.samples += 1
        s.open_samples += self._swipe_pose(pose, lm, end[3])
        if now - s.t0 > c.swipe_max_duration_ms:
            s.too_long = True
        if v >= max(onset, c.swipe_end_ratio * s.peak):
            return None  # still moving
        # ---- stroke complete: classify it
        self._stroke = None
        return self._classify(s, s.tip if c.finger_motion else end)

    @staticmethod
    def _step(a, b) -> float:
        return float(np.hypot(b[1] - a[1], b[2] - a[2]) / ((a[3] + b[3]) / 2))

    def _swipe_pose(self, pose: str, lm: np.ndarray, scale: float) -> bool:
        c = self.cfg
        if pose == POSE_OPEN or (c.relaxed_swipe and pose == POSE_RELAXED):
            return True
        if not (c.finger_motion and c.relaxed_swipe):
            return False
        if (np.linalg.norm(lm[THUMB_TIP] - lm[INDEX_TIP]) < c.pinch_off_ratio * scale
                and np.linalg.norm(lm[INDEX_TIP] - lm[INDEX_MCP]) >= c.pinch_min_reach * scale):
            return False
        # A finger can extend out of the palm plane. Check its depth as well, but
        # don't count curled fingers whose tips point back toward their knuckles.
        extended = [
            np.dot(lm[pip] - lm[pip - 1], lm[tip] - lm[pip]) > 0
            and np.linalg.norm(lm[tip] - lm[0]) > c.relaxed_extension_ratio * np.linalg.norm(lm[pip] - lm[0])
            for pip, tip in FINGERS.values()
        ]
        return bool(extended[0] and sum(extended) >= 3)

    def _moving_sideways(self, scale: float) -> bool:
        s = self._stroke
        if s is None or s.too_long:
            return False
        _, x, y, _, _ = self._hist[-1]
        dx, dy = abs(x - s.x0), abs(y - s.y0)
        return dx >= 0.5 * scale and dx >= self._swipe_dominance() * dy

    def _swipe_dominance(self) -> float:
        # Live scroll already requires a stationary palm, so moderately diagonal
        # hand strokes can be accepted without competing with vertical scrolling.
        ratio = self.cfg.swipe_dominance
        return max(1.0, 0.8 * ratio) if self.cfg.finger_motion else ratio

    def _classify(self, s: _Stroke, end) -> Candidate | None:
        c = self.cfg
        sens = self.sensitivity

        def reject(reason: str) -> None:
            self.last_rejection = reason
            self._rejection_t = self._now
            return None

        if s.too_long:
            return reject("too_long")
        scales = [h[3] for h in self._hist if h[0] >= s.t0]
        scale = float(np.median(scales)) if scales else end[3]
        ox = s.x0 if s.ox is None else s.ox
        oy = s.y0 if s.oy is None else s.oy
        dx = (end[1] - ox) / scale
        dy = (end[2] - oy) / scale
        dist = abs(dx)
        if dist < c.swipe_min_distance / sens:
            return reject("short")
        dominance = self._swipe_dominance()
        if dist < dominance * abs(dy):
            return reject("not_horizontal")
        if s.peak < c.swipe_min_speed / sens:
            return reject("slow")
        total = float(np.hypot(dx, dy))
        if total > 0 and s.max_step / total > c.swipe_max_step_ratio:
            return reject("discontinuity")  # one frame carries the whole "stroke": a tracking jump
        if s.samples == 0 or s.open_samples / s.samples < c.swipe_open_palm_ratio:
            return reject("not_open_palm")
        if c.swipe_pre_ms and not self._started_from_rest(s.t0, s.x0, s.y0, scale, s.peak):
            return reject("no_rest_before")
        dist_score = min(1.0, dist / (1.5 * c.swipe_min_distance / sens))
        dom_score = min(1.0, (dist / (abs(dy) + 1e-6)) / (2 * dominance))
        conf = float(0.6 + 0.4 * min(dist_score, dom_score))
        name = "swipe_left" if dx < 0 else "swipe_right"
        if c.finger_motion:
            name = "swipe_right" if dx < 0 else "swipe_left"
        self.last_rejection = None
        self._rejection_t = self._now
        return Candidate(name, DISCRETE, conf, margin=conf, meta={"motion_start": int(s.t0), "motion_peak": int(s.t_peak)})

    def _started_from_rest(self, t_start: float, x_start: float, y_start: float, scale: float, peak: float) -> bool:
        """Net palm speed in the swipe_pre_ms before the stroke must be well below its peak.
        Net displacement (not per-frame speed) is used so landmark jitter does not count as
        motion. Without enough pre-stroke history (hand just appeared) the stroke is rejected."""
        c = self.cfg
        pre = [h for h in self._hist if t_start - c.swipe_pre_ms <= h[0] <= t_start]
        if len(pre) < 2 or t_start - pre[0][0] < c.swipe_pre_ms * 0.5:
            return False
        dt = (t_start - pre[0][0]) / 1000.0
        net = float(np.hypot(x_start - pre[0][1], y_start - pre[0][2])) / scale / dt
        if net >= c.swipe_onset_ratio * peak:
            return False
        # a real rest has low speed throughout; the turnaround of an oscillating (conversational)
        # hand has near-zero NET motion but follows a fast half-stroke. Check the peak span speed
        # in the pre-window, excluding the last 50 ms where a genuine stroke is already ramping up.
        lo, hi = t_start - c.swipe_pre_ms - 50, t_start - 50
        pre_speeds = [v for t, v in self._speeds if lo <= t <= hi]
        return not pre_speeds or max(pre_speeds) < c.swipe_pre_max_ratio * peak

    # ------------------------------------------------------------------ scroll
    def _clear_scroll(self) -> None:
        self._pose_control = None
        self._return_still_since = None
        self._scroll_anchor = None
        self._scroll_last_pose = None
        self._scroll_value = 0.0
        self._finger_history.clear()
        if getattr(self, "_hold", None) is not None:
            self.scroll_stop_reason = "reset"
        self._hold = None
        self._hand_since = None
        # the return block (_returning / _block_*) deliberately survives resets: fingers held through a
        # hand loss still come back later, and that return must not scroll the other way

    def stop_scroll(self, reason: str) -> None:
        """Pause / external stop: end any hold; a new flick (from still fingers) is needed afterwards."""
        self._pose_control = None
        h = self._hold
        if h is not None:
            self.scroll_stop_reason = reason
            # the movement back to the start must never start an opposite scroll
            # until the fingers are back near where the flick started (or 5 s pass): a return after a
            # pause / hand loss / hand movement can come much later than the stop itself
            self._block_dir = -h["direction"]
            self._block_until = self._now + 5000
            self._block_limit = self._now + 5000
            self._returning = h
            self._return_still_since = None
        self._hold = None

    def diagnostics(self) -> dict:
        """Derived state for the practice preview (no landmarks)."""
        d = {"pose": self.last_pose,
             "stroke": "moving" if self._stroke is not None else "idle",
             "swipe_rejection": self.last_rejection}
        if self._rejection_t is not None:
            d["swipe_result_age_ms"] = int(self._now - self._rejection_t)
        if self.cfg.finger_motion:
            blocked = self._now < self._block_until or self._hand_since is None or self._now - self._hand_since < self.cfg.finger_settle_ms
            d["scroll"] = "hold" if self._hold is not None else ("settling" if blocked else "ready")
            d["scroll_stop"] = self.scroll_stop_reason
        return d

    @staticmethod
    def _palm_angle(lm: np.ndarray) -> float:
        v = lm[9, :2] - lm[0, :2]
        return float(np.degrees(np.arctan2(v[1], v[0])))

    def _finger_scroll(self, now: int, pose: str, lm: np.ndarray, scale: float,
                       palm: np.ndarray | None) -> Candidate | None:
        c = self.cfg
        history = self._finger_history
        if palm is None:
            self.stop_scroll("hand_turned")
            self._return_still_since = None
            history.clear()
            return None
        if pose == POSE_PINCH or (pose == POSE_FIST and self.reserve_fist) or scale <= 1e-6:
            if self._hold is not None:
                self.stop_scroll("pinch" if pose == POSE_PINCH else "fist")
            self._return_still_since = None
            history.clear()
            return None
        if self._hand_since is None:
            self._hand_since = now
        tips = (palm[_FINGERTIPS] - palm[_FINGER_BASES]) / scale
        history.append((now, lm, scale, tips))
        while len(history) > 1 and now - history[1][0] >= 75:
            history.popleft()
        start, prev, old_scale, previous_tips = history[0]

        # ---- holding: keep scrolling while the flicked fingers stay displaced
        h = self._hold
        if h is not None:
            raw = float(np.mean((tips[h["fingers"], 1] - h["base"][h["fingers"], 1]) * h["direction"]))
            disp = h["disp"] = 0.5 * h["disp"] + 0.5 * raw  # smoothed: landmark jitter alone must not stop it
            h["peak"] = max(h["peak"], disp)
            back = max(c.finger_return_margin, c.finger_return_ratio * h["peak"])
            cx, cy = palm_center(lm)
            drift = float(np.hypot(cx - h["palm"][0], cy - h["palm"][1])) / scale
            turn = abs((self._palm_angle(lm) - h["angle"] + 180.0) % 360.0 - 180.0)
            reason = None
            if disp <= h["peak"] - back:
                reason = "returned"
            elif drift > c.finger_max_palm_drift:
                reason = "hand_moved"
            elif turn > c.finger_max_palm_turn_deg:
                reason = "hand_turned"
            if reason is None:
                return Candidate("scroll", CONTINUOUS, 0.95, margin=0.95, value=h["value"])
            self.stop_scroll(reason)
            return None

        r = self._returning
        if r is not None:
            back = float(np.mean((tips[r["fingers"], 1] - r["base"][r["fingers"], 1]) * r["direction"]))
            if back <= 0.35 * r["peak"] or now >= self._block_limit:
                self._returning = None  # back near the start: unblock once the return movement has ended
                self._block_until = min(self._block_until, now + c.finger_settle_ms)
                self._block_limit = now + 1000
            elif self.scroll_stop_reason == "returned" and now - start >= 75:
                # A settled partial return is also a deliberate stop. Discard
                # its motion history so it can't become the next flick.
                samples = np.array([offsets[r["fingers"], 1] for _, _, _, offsets in history])
                if np.max(np.ptp(samples, axis=0)) > c.finger_still_motion:
                    self._return_still_since = None
                elif self._return_still_since is None:
                    self._return_still_since = start
                if self._return_still_since is not None and now - self._return_still_since >= c.finger_settle_ms:
                    self._returning = None
                    self._block_dir = 0.0
                    self._block_until = 0
                    history.clear()
                    history.append((now, lm, scale, tips))
                    return None
        elapsed = (now - start) / 1000
        if now - self._hand_since < c.finger_settle_ms or not 0.075 <= elapsed <= 0.18:
            return None

        # Reject translating or rotating the whole palm, not just moving the wrist.
        mean_scale = (scale + old_scale) / 2
        palm_delta = (lm[_PALM_POINTS] - prev[_PALM_POINTS]) / mean_scale
        if np.max(np.linalg.norm(palm_delta[:, :2], axis=1)) > 0.22:
            return None
        if np.max(np.linalg.norm(palm_delta - palm_delta[0], axis=1)) > 0.18:
            return None
        across, along = (tips - previous_tips).T
        speed = along / elapsed
        flicked = (abs(along) >= 0.16) & (abs(along) > 1.4 * abs(across)) & (abs(speed) >= 2.3)
        flicks = speed[flicked]
        if self._block_dir and now < self._block_limit:
            # still coming back from the last hold: extend the block while fingers move that way
            if self._returning is None and np.any(speed * self._block_dir >= 0.5 * 2.3):
                self._block_until = max(self._block_until, now + c.finger_settle_ms)
            if now < self._block_until:
                flicked &= speed * self._block_dir < 0
                flicks = speed[flicked]
        if not len(flicks) or (np.min(flicks) < 0 < np.max(flicks)):
            return None
        # Palm-relative motion decides whether this was a flick. Its actual
        # vertical movement decides direction; a nearly sideways flick is ambiguous.
        screen_offsets = np.array([points[_FINGERTIPS, 1] - points[_FINGER_BASES, 1]
                                   for _, points, _, _ in history])
        edge_frames = 2 if len(history) >= 4 else 1
        screen_motion = (screen_offsets[-edge_frames:].mean(axis=0)
                         - screen_offsets[:edge_frames].mean(axis=0))[flicked] / mean_scale
        screen_delta = float(np.mean(screen_motion))
        min_vertical = max(0.07, 0.2 * abs(float(np.mean(along[flicked]))))
        if abs(screen_delta) < min_vertical or np.any(screen_motion * screen_delta < 0):
            return None
        strongest = float(flicks[np.argmax(abs(flicks))])
        direction = 1.0 if strongest > 0 else -1.0
        value = float(np.copysign(np.clip(abs(strongest) / 4.5, c.finger_hold_min_value, 1.0), screen_delta))
        cx, cy = palm_center(lm)
        start_disp = float(np.mean((tips[flicked, 1] - previous_tips[flicked, 1]) * direction))
        self._hold = {"fingers": np.flatnonzero(flicked), "direction": direction, "base": previous_tips,
                      "peak": start_disp, "disp": start_disp,
                      "value": value, "palm": (float(cx), float(cy)), "angle": self._palm_angle(lm), "t0": now}
        self.scroll_stop_reason = None
        self._returning = None
        self._block_dir = 0.0
        return Candidate("scroll", CONTINUOUS, 0.95, margin=0.95, value=value)

    def _scroll(self, now: int, pose: str, cy: float, scale: float) -> Candidate | None:
        c = self.cfg
        grace = min(150, max(80, 2.2 * self._frame_ms))
        if self._scroll_last_pose is not None and now - self._scroll_last_pose > grace:
            self._clear_scroll()
        if pose != POSE_TWO:
            if pose in (POSE_POINT, POSE_RELAXED, POSE_OTHER):
                self._scroll_value = 0.0
            else:
                self._clear_scroll()
            return None
        self._scroll_last_pose = now
        if self._scroll_anchor is None:
            self._scroll_anchor = cy
        offset = (self._scroll_anchor - cy) / scale  # up = positive
        dead = c.scroll_dead_zone / self.sensitivity
        mag = max(0.0, abs(offset) - dead)
        target = float(np.clip(np.sign(offset) * mag / c.scroll_full_scale, -1.0, 1.0))
        previous = self._scroll_value
        if previous * target <= 0:
            previous = 0.0
            if abs(offset) < 1.35 * dead:
                target = 0.0
        a = c.scroll_smoothing
        self._scroll_value = (1 - a) * previous + a * target
        if abs(self._scroll_value) < 1e-3:
            self._scroll_value = 0.0
        return Candidate("scroll", CONTINUOUS, 0.95, margin=0.95, value=self._scroll_value)

    # ------------------------------------------------------------------ pinch: pan & select
    def _pinch_gestures(self, now: int, pose: str, lm, scale: float) -> list[Candidate]:
        c = self.cfg
        px, py = (float(v) for v in pinch_point(lm))
        if pose == POSE_PINCH:
            p = self._pinch
            if p is None:
                self._pinch = _Pinch(now, px, py, fx=px, fy=py, still_since=now, last_t=now)
                return []
            p.off_since = None
            a = c.pinch_point_smoothing
            p.fx = (1 - a) * p.fx + a * px
            p.fy = (1 - a) * p.fy + a * py
            offx, offy = (p.fx - p.ax) / scale, (p.fy - p.ay) / scale
            drift = float(np.hypot(offx, offy))
            if p.path is None:
                p.path = []
            p.path.append((now, offx, offy))
            while p.path and now - p.path[0][0] > 400:
                p.path.pop(0)
            p.max_drift = max(p.max_drift, drift)
            if not p.moved:
                if not p.armed:
                    # arming: the pinch must first be held still - low drift AND low path speed
                    # (pen grips, typing tremor and idle drift never arm)
                    win = []
                    for q in p.path:  # subsample (>= 40 ms apart): path length of jitter must not grow with fps
                        if now - q[0] <= c.pan_arm_ms and (not win or q[0] - win[-1][0] >= 40 or q is p.path[-1]):
                            win.append(q)
                    path_len = sum(float(np.hypot(b[1] - a_[1], b[2] - a_[2])) for a_, b in zip(win, win[1:]))
                    path_speed = path_len / max(1e-3, (win[-1][0] - win[0][0]) / 1000.0) if len(win) > 1 else 0.0
                    if drift > c.pan_arm_drift or path_speed > c.pan_arm_speed:
                        p.ax, p.ay, p.still_since, p.max_drift = p.fx, p.fy, now, 0.0
                        p.path = [(now, 0.0, 0.0)]
                    elif now - p.still_since >= c.pan_arm_ms:
                        p.armed = True
                    return []
                old_ = [q for q in p.path if now - q[0] >= 100]
                ref = old_[-1] if old_ else p.path[0]
                speed = float(np.hypot(offx - ref[1], offy - ref[2])) / max(1e-3, (now - ref[0]) / 1000.0)
                if drift <= c.pan_dead_zone or speed < c.pan_start_speed:
                    return []
                if c.pan_max_start_ms and now - p.t0 > c.pan_max_start_ms:
                    return []  # a pinch held long without moving is a grip (pen, cup), not a pan intent
                p.moved = True
                p.ox, p.oy = offx, offy
            a = c.pan_smoothing
            p.sx = (1 - a) * p.sx + a * (offx - p.ox)
            p.sy = (1 - a) * p.sy + a * (offy - p.oy)
            return [Candidate("pinch_pan", CONTINUOUS, 0.95, margin=0.95, value=0.0,
                              extra={"dx": round(p.sx, 4), "dy": round(p.sy, 4)}, meta={"motion_start": p.t0})]
        p = self._pinch
        if p is None:
            return []
        if p.off_since is None:
            p.off_since = now
        if now - p.off_since < c.pinch_release_ms:
            return []  # tolerate pinch flicker; the pan's policy grace keeps it alive meanwhile
        self._pinch = None
        held = p.off_since - p.still_since  # still-hold duration (re-anchored whenever the pinch drifted)
        if (not p.moved and p.armed and held >= c.select_hold_ms and p.max_drift <= c.select_max_drift and pose != POSE_FIST):
            return [Candidate("select", DISCRETE, 0.9, margin=0.9, meta={"motion_start": p.off_since})]
        return []

    # ------------------------------------------------------------------ pause_toggle (palm, then grab)
    def _pause_grab(self, now: int, pose: str) -> Candidate | None:
        c = self.cfg
        still = self._net_speed(200) < c.pause_max_speed
        if pose == POSE_OPEN:
            if still:
                if self._palm_still_since is None:
                    self._palm_still_since = now
                self._palm_last = now
            else:
                self._palm_still_since = None
                self._palm_last = None
        if pose != POSE_FIST:
            self._grab_t = None
            self._grab_fired = False
            if pose not in (POSE_OPEN, POSE_RELAXED):  # anything but an opening/closing hand breaks the sequence
                self._palm_still_since = None
            return None
        if self._grab_t is None:
            ok = (self._palm_still_since is not None and self._palm_last is not None
                  and self._palm_last - self._palm_still_since >= c.pause_palm_hold_ms
                  and now - self._palm_last <= c.pause_grab_window_ms)
            self._grab_t = now if ok else -1
            self._palm_still_since = None
            self._palm_last = None
        if self._grab_t < 0 or self._grab_fired:
            return None
        if not still:
            self._grab_t = -1  # the fist moved: not a deliberate grab
            return None
        if now - self._grab_t >= c.pause_fist_ms:
            self._grab_fired = True
            return Candidate("pause_toggle", DISCRETE, 0.9, margin=0.9, meta={"motion_start": self._grab_t})
        return None
