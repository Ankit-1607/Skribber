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

Distances are in hand units (see landmarks.py) and speeds use real timestamps measured over at
least ``speed_span_ms``, so behaviour is independent of camera distance and frame rate. Frame-to-frame jumps faster than
max_plausible_speed are tracking discontinuities and reset the motion history.
"""

from __future__ import annotations

from collections import deque
from dataclasses import dataclass

import numpy as np

from ..config import KinematicConfig
from ..landmarks import POSE_FIST, POSE_OPEN, POSE_PINCH, POSE_RELAXED, POSE_TWO, hand_scale, hand_state, palm_center, pinch_point
from .base import CONTINUOUS, DISCRETE, Candidate, Observation, Recognizer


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


class KinematicRecognizer(Recognizer):
    name = "kinematic"
    gestures = {"swipe_left": DISCRETE, "swipe_right": DISCRETE, "scroll": CONTINUOUS,
                "pinch_pan": CONTINUOUS, "select": DISCRETE, "pause_toggle": DISCRETE}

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
        self._pinch: _Pinch | None = None
        self._frame_ms = 33.0  # EMA of the frame interval (frame-rate aware gap tolerance)
        self._last_frame_t: int | None = None
        self._speeds: deque[tuple[int, float]] = deque()  # (t, span speed) history for the rest check
        self._span_start = None  # history sample at the start of the last speed span
        self._palm_still_since: int | None = None
        self._palm_last: int | None = None
        self._grab_t: int | None = None  # fist onset of a valid grab; -1 = fist without valid palm phase
        self._grab_fired = False

    def set_sensitivity(self, sensitivity: float) -> None:
        self.sensitivity = sensitivity

    def reset(self) -> None:
        self._hist.clear()
        self._stroke = None
        self._scroll_anchor = None
        self._scroll_value = 0.0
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
        if self._last_frame_t is not None and 0 < obs.t_ms - self._last_frame_t < 500:
            self._frame_ms = 0.9 * self._frame_ms + 0.1 * (obs.t_ms - self._last_frame_t)
        self._last_frame_t = obs.t_ms
        if obs.hand is None:
            # short dropouts (<= max_gap_ms) keep the motion history so a stroke survives a
            # missed frame; longer losses drop it so a re-entering hand is never a swipe.
            # Scrolling still stops immediately: the policy ends it on any hand loss.
            self._scroll_anchor = None
            self._scroll_value = 0.0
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
        pose = hand_state(lm, c.finger_extension_ratio, c.relaxed_extension_ratio, c.pinch_on_ratio, c.pinch_min_reach,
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
            self.last_speed = 0.0
        else:
            self.last_speed = self._smoothed_speed()
        self._speeds.append((obs.t_ms, self.last_speed))
        while self._speeds and obs.t_ms - self._speeds[0][0] > self.cfg.history_ms:
            self._speeds.popleft()

        out: list[Candidate] = []
        swipe = self._segment_swipe(obs.t_ms, pose)
        if swipe is not None:
            out.append(swipe)
        scroll = self._scroll(pose, cy, scale)
        if scroll is not None:
            out.append(scroll)
        out.extend(self._pinch_gestures(obs.t_ms, pose, lm, scale))
        grab = self._pause_grab(obs.t_ms, pose)
        if grab is not None:
            out.append(grab)
        return out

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
    def _segment_swipe(self, now: int, pose: str) -> Candidate | None:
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
        if len(self._hist) >= 2:
            s.max_step = max(s.max_step, self._step(self._hist[-2], self._hist[-1]))
        if v > s.peak:
            s.peak, s.t_peak = v, now
        s.samples += 1
        s.open_samples += self._swipe_pose(pose)
        if now - s.t0 > c.swipe_max_duration_ms:
            s.too_long = True
        if v >= max(onset, c.swipe_end_ratio * s.peak):
            return None  # still moving
        # ---- stroke complete: classify it
        self._stroke = None
        end = self._hist[-1]
        return self._classify(s, end)

    @staticmethod
    def _step(a, b) -> float:
        return float(np.hypot(b[1] - a[1], b[2] - a[2]) / ((a[3] + b[3]) / 2))

    def _swipe_pose(self, pose: str) -> bool:
        return pose == POSE_OPEN or (self.cfg.relaxed_swipe and pose == POSE_RELAXED)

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
        ox = s.x0 if s.ox is None else s.ox
        oy = s.y0 if s.oy is None else s.oy
        dx = (end[1] - ox) / scale
        dy = (end[2] - oy) / scale
        dist = abs(dx)
        if dist < c.swipe_min_distance / sens:
            return reject("short")
        if dist < c.swipe_dominance * abs(dy):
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
        dom_score = min(1.0, (dist / (abs(dy) + 1e-6)) / (2 * c.swipe_dominance))
        conf = float(0.6 + 0.4 * min(dist_score, dom_score))
        self.last_rejection = None
        name = "swipe_left" if dx < 0 else "swipe_right"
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
