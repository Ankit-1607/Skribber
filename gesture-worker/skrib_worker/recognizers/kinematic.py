"""Training-free dynamic gesture recognizer based on timestamped palm kinematics.

Gestures
  * swipe_left / swipe_right (discrete): a complete, mostly-horizontal OPEN-PALM stroke.
    Strokes are segmented explicitly: onset (palm speed rises above swipe_onset_speed) ->
    end (speed falls below swipe_end_ratio * peak). The complete stroke is then classified by
    duration (<= swipe_max_duration_ms), distance (>= swipe_min_distance hand units), direction
    dominance, peak speed, open-palm ratio and an onset-from-rest check. Classifying the whole
    stroke - rather than a sliding window mid-motion - is what rejects slow pans: they simply
    last too long. Cost: the event fires at stroke end (~50-100 ms after the hand stops).
  * scroll (continuous): hold a TWO-FINGER pose (index + middle extended). The palm position
    at activation becomes an anchor; vertical offset beyond a dead zone maps to a smoothed
    control value in [-1, 1] (positive = scroll up). Releasing the pose or losing the hand ends
    scrolling immediately (enforced by the policy).

Distances are in hand units (see landmarks.py) and speeds use real timestamps, so behaviour
is independent of camera distance and frame rate. Frame-to-frame jumps faster than
max_plausible_speed are tracking discontinuities and reset the motion history.
"""

from __future__ import annotations

from collections import deque
from dataclasses import dataclass

import numpy as np

from ..config import KinematicConfig
from ..landmarks import POSE_OPEN, POSE_TWO, classify_pose, hand_scale, palm_center
from .base import CONTINUOUS, DISCRETE, Candidate, Observation, Recognizer


@dataclass
class _Stroke:
    t0: int
    x0: float
    y0: float
    peak: float = 0.0
    samples: int = 0
    open_samples: int = 0
    too_long: bool = False


class KinematicRecognizer(Recognizer):
    name = "kinematic"
    gestures = {"swipe_left": DISCRETE, "swipe_right": DISCRETE, "scroll": CONTINUOUS}

    def __init__(self, cfg: KinematicConfig, sensitivity: float = 1.0):
        self.cfg = cfg
        self.sensitivity = sensitivity
        self._hist: deque[tuple[int, float, float, float, str]] = deque()  # t, x, y, scale, pose
        self._stroke: _Stroke | None = None
        self._scroll_anchor: float | None = None
        self._scroll_value = 0.0
        self.last_pose: str | None = None
        self.last_speed = 0.0  # hand units / s, exposed for the policy's neutral check
        self.last_rejection: str | None = None  # why the last complete stroke was not a swipe

    def set_sensitivity(self, sensitivity: float) -> None:
        self.sensitivity = sensitivity

    def reset(self) -> None:
        self._hist.clear()
        self._stroke = None
        self._scroll_anchor = None
        self._scroll_value = 0.0
        self.last_pose = None
        self.last_speed = 0.0

    # ------------------------------------------------------------------ main update
    def update(self, obs: Observation) -> list[Candidate]:
        if obs.hand is None:
            # short dropouts (<= max_gap_ms) keep the motion history so a stroke survives a
            # missed frame; longer losses drop it so a re-entering hand is never a swipe.
            # Scrolling still stops immediately: the policy ends it on any hand loss.
            self._scroll_anchor = None
            self._scroll_value = 0.0
            if not self._hist or obs.t_ms - self._hist[-1][0] > self.cfg.max_gap_ms:
                self.reset()
            return []
        if self._hist and obs.t_ms - self._hist[-1][0] > self.cfg.max_gap_ms:
            self.reset()
        lm = obs.hand.landmarks
        scale = hand_scale(lm)
        cx, cy = palm_center(lm)
        pose = classify_pose(lm, self.cfg.finger_extension_ratio)
        self.last_pose = pose
        self._hist.append((obs.t_ms, float(cx), float(cy), scale, pose))
        while self._hist and obs.t_ms - self._hist[0][0] > self.cfg.history_ms:
            self._hist.popleft()
        if self._frame_speed() > self.cfg.max_plausible_speed:
            last = self._hist[-1]
            self._hist.clear()
            self._hist.append(last)
            self._stroke = None
            self.last_speed = 0.0
        else:
            self.last_speed = self._smoothed_speed()

        out: list[Candidate] = []
        swipe = self._segment_swipe(obs.t_ms, pose)
        if swipe is not None:
            out.append(swipe)
        scroll = self._scroll(pose, cy, scale)
        if scroll is not None:
            out.append(scroll)
        return out

    # ------------------------------------------------------------------ speed estimates
    def _speed_between(self, a, b) -> float:
        dt = (b[0] - a[0]) / 1000.0
        if dt <= 0:
            return 0.0
        return float(np.hypot(b[1] - a[1], b[2] - a[2]) / ((a[3] + b[3]) / 2) / dt)

    def _frame_speed(self) -> float:
        return self._speed_between(self._hist[-2], self._hist[-1]) if len(self._hist) >= 2 else 0.0

    def _smoothed_speed(self) -> float:
        """Speed over a 2-frame span: halves the influence of landmark jitter."""
        if len(self._hist) >= 3:
            return self._speed_between(self._hist[-3], self._hist[-1])
        return self._frame_speed()

    # ------------------------------------------------------------------ swipe segmentation
    def _segment_swipe(self, now: int, pose: str) -> Candidate | None:
        c = self.cfg
        sens = self.sensitivity
        v = self.last_speed
        onset = c.swipe_onset_speed / sens
        if self._stroke is None:
            if v > onset and len(self._hist) >= 3:
                start = self._hist[-3]  # the stroke began at the start of the span that crossed onset
                self._stroke = _Stroke(start[0], start[1], start[2])
            else:
                return None
        s = self._stroke
        s.peak = max(s.peak, v)
        s.samples += 1
        s.open_samples += pose == POSE_OPEN
        if now - s.t0 > c.swipe_max_duration_ms:
            s.too_long = True
        if v >= max(onset, c.swipe_end_ratio * s.peak):
            return None  # still moving
        # ---- stroke complete: classify it
        self._stroke = None
        end = self._hist[-1]
        return self._classify(s, end)

    def _classify(self, s: _Stroke, end) -> Candidate | None:
        c = self.cfg
        sens = self.sensitivity

        def reject(reason: str) -> None:
            self.last_rejection = reason
            return None

        if s.too_long:
            return reject("too_long")
        scales = [h[3] for h in self._hist if h[0] >= s.t0]
        scale = float(np.median(scales)) if scales else end[3]
        dx = (end[1] - s.x0) / scale
        dy = (end[2] - s.y0) / scale
        dist = abs(dx)
        if dist < c.swipe_min_distance / sens:
            return reject("short")
        if dist < c.swipe_dominance * abs(dy):
            return reject("not_horizontal")
        if s.peak < c.swipe_min_speed / sens:
            return reject("slow")
        if s.samples == 0 or s.open_samples / s.samples < c.swipe_open_palm_ratio:
            return reject("not_open_palm")
        if c.swipe_pre_ms and not self._started_from_rest(s.t0, s.x0, s.y0, scale, s.peak):
            return reject("no_rest_before")
        dist_score = min(1.0, dist / (1.5 * c.swipe_min_distance / sens))
        dom_score = min(1.0, (dist / (abs(dy) + 1e-6)) / (2 * c.swipe_dominance))
        conf = float(0.6 + 0.4 * min(dist_score, dom_score))
        self.last_rejection = None
        name = "swipe_left" if dx < 0 else "swipe_right"
        return Candidate(name, DISCRETE, conf, margin=conf)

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
        return net < c.swipe_onset_ratio * peak

    # ------------------------------------------------------------------ scroll
    def _scroll(self, pose: str, cy: float, scale: float) -> Candidate | None:
        c = self.cfg
        if pose != POSE_TWO:
            self._scroll_anchor = None
            self._scroll_value = 0.0
            return None
        if self._scroll_anchor is None:
            self._scroll_anchor = cy
        offset = (self._scroll_anchor - cy) / scale  # up = positive
        dead = c.scroll_dead_zone / self.sensitivity
        mag = max(0.0, abs(offset) - dead)
        target = float(np.clip(np.sign(offset) * mag / c.scroll_full_scale, -1.0, 1.0))
        a = c.scroll_smoothing
        self._scroll_value = (1 - a) * self._scroll_value + a * target
        if abs(self._scroll_value) < 1e-3:
            self._scroll_value = 0.0
        return Candidate("scroll", CONTINUOUS, 0.95, margin=0.95, value=self._scroll_value)
