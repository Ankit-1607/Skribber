"""Training-free dynamic gesture recognizer based on timestamped palm kinematics.

Gestures
  * swipe_left / swipe_right (discrete): a fast, mostly-horizontal palm stroke with an OPEN
    PALM, covering >= swipe_min_distance hand units within swipe_max_duration_ms.
  * scroll (continuous): hold a TWO-FINGER pose (index + middle extended). The palm position
    at activation becomes an anchor; vertical offset beyond a dead zone maps to a smoothed
    control value in [-1, 1] (positive = scroll up / content moves down). Releasing the pose
    or losing the hand ends scrolling immediately (enforced by the policy).

Distances are in hand units (see landmarks.py) and speeds use real timestamps, so behaviour
is independent of camera distance and frame rate.
"""

from __future__ import annotations

from collections import deque

import numpy as np

from ..config import KinematicConfig
from ..landmarks import POSE_OPEN, POSE_TWO, classify_pose, hand_scale, palm_center
from .base import CONTINUOUS, DISCRETE, Candidate, Observation, Recognizer


class KinematicRecognizer(Recognizer):
    name = "kinematic"
    gestures = {"swipe_left": DISCRETE, "swipe_right": DISCRETE, "scroll": CONTINUOUS}

    def __init__(self, cfg: KinematicConfig, sensitivity: float = 1.0):
        self.cfg = cfg
        self.sensitivity = sensitivity
        self._hist: deque[tuple[int, float, float, float, str]] = deque()  # t, x, y, scale, pose
        self._scroll_anchor: float | None = None
        self._scroll_value = 0.0
        self.last_pose: str | None = None
        self.last_speed = 0.0  # hand units / s, exposed for the policy's neutral check

    def set_sensitivity(self, sensitivity: float) -> None:
        self.sensitivity = sensitivity

    def reset(self) -> None:
        self._hist.clear()
        self._scroll_anchor = None
        self._scroll_value = 0.0
        self.last_pose = None
        self.last_speed = 0.0

    # ------------------------------------------------------------------ main update
    def update(self, obs: Observation) -> list[Candidate]:
        if obs.hand is None:
            # the policy handles loss tolerance; drop motion history so a re-entering hand
            # cannot be mistaken for a swipe
            self.reset()
            return []
        lm = obs.hand.landmarks
        scale = hand_scale(lm)
        cx, cy = palm_center(lm)
        pose = classify_pose(lm, self.cfg.finger_extension_ratio)
        self.last_pose = pose
        self._hist.append((obs.t_ms, float(cx), float(cy), scale, pose))
        while self._hist and obs.t_ms - self._hist[0][0] > self.cfg.history_ms:
            self._hist.popleft()
        self.last_speed = self._recent_speed()

        out: list[Candidate] = []
        swipe = self._detect_swipe(obs.t_ms)
        if swipe is not None:
            out.append(swipe)
        scroll = self._scroll(pose, cy, scale)
        if scroll is not None:
            out.append(scroll)
        return out

    # ------------------------------------------------------------------ helpers
    def _recent_speed(self) -> float:
        if len(self._hist) < 2:
            return 0.0
        (t0, x0, y0, s0, _), (t1, x1, y1, s1, _) = self._hist[-2], self._hist[-1]
        dt = (t1 - t0) / 1000.0
        if dt <= 0:
            return 0.0
        return float(np.hypot(x1 - x0, y1 - y0) / ((s0 + s1) / 2) / dt)

    def _detect_swipe(self, now: int) -> Candidate | None:
        c = self.cfg
        window = [h for h in self._hist if now - h[0] <= c.swipe_max_duration_ms]
        if len(window) < 3:
            return None
        sens = self.sensitivity
        scale = float(np.median([h[3] for h in window]))
        # use the extreme opposite point in the window as the stroke start so the detector
        # does not depend on where the window happens to begin
        xs = np.array([h[1] for h in window])
        ys = np.array([h[2] for h in window])
        ts = np.array([h[0] for h in window], dtype=np.float64)
        x_now, y_now = xs[-1], ys[-1]
        for direction in (-1, 1):  # -1: moving left (x decreasing), +1: right
            start_idx = int(np.argmax(xs)) if direction < 0 else int(np.argmin(xs))
            if start_idx >= len(xs) - 2:
                continue
            dx = (x_now - xs[start_idx]) / scale
            dy = (y_now - ys[start_idx]) / scale
            if dx * direction <= 0:
                continue
            dist = abs(dx)
            if dist < c.swipe_min_distance / sens:
                continue
            if dist < c.swipe_dominance * abs(dy):
                continue
            seg_t = ts[start_idx:] / 1000.0
            seg_x = xs[start_idx:] / scale
            vx = np.diff(seg_x) / np.maximum(np.diff(seg_t), 1e-6)
            peak = float(np.max(vx * direction)) if len(vx) else 0.0
            if peak < c.swipe_min_speed / sens:
                continue
            open_ratio = np.mean([h[4] == POSE_OPEN for h in window[start_idx:]])
            if open_ratio < c.swipe_open_palm_ratio:
                continue
            # confidence grows with how clearly the stroke exceeds the thresholds
            dist_score = min(1.0, dist / (1.5 * c.swipe_min_distance / sens))
            dom_score = min(1.0, (dist / (abs(dy) + 1e-6)) / (2 * c.swipe_dominance))
            conf = float(0.6 + 0.4 * min(dist_score, dom_score))
            # once reported, clear history so the same stroke is not reported twice
            self._hist.clear()
            name = "swipe_left" if direction < 0 else "swipe_right"
            return Candidate(name, DISCRETE, conf, margin=conf)
        return None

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
