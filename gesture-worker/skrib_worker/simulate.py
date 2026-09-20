"""Deterministic synthetic hand-landmark source (no camera required).

Used by: worker ``--simulate`` mode (Java integration tests, demos), unit tests, and the
synthetic-data path of the training tools. Synthetic data is ONLY for testing the pipeline;
it is never a substitute for real recordings and must not be used to claim accuracy.

A scenario is a list of segments, executed in order at ``fps`` with timestamp jitter:
  {"type": "absent", "ms": 300}
  {"type": "hold",   "ms": 500, "pose": "open_palm", "at": [0.5, 0.5]}
  {"type": "move",   "ms": 250, "pose": "open_palm", "to": [0.2, 0.5]}   # eased motion
  {"type": "wander", "ms": 2000, "pose": "other", "amp": 0.04}             # everyday motion
  {"type": "talk",   "ms": 4000, "amp": 0.08}       # conversational gesticulation (oscillating
                                                     # arcs at 0.8-1.8 Hz, pose changes, beats)
  {"type": "typing", "ms": 3000, "amp": 0.008}      # fast small finger/hand micro-motion
Optional per-segment keys: "scale" (hand size in frame units, default 0.12), "dropout"
(probability a frame loses tracking), "noise" (landmark jitter, default 0.003), "fps" (frame
rate for this segment), "jitter" (frame-interval std as a fraction of the interval, default 0.05).

Poses: open_palm, two_finger, point, fist, other (index+middle+ring), relaxed (all fingers loosely
curled), relaxed3 (index+middle+ring loosely, pinky curled), pinch (thumb touches index tip, others
extended: "OK" sign), pinch_closed (pinch with the other fingers curled), fist_thumb (fist with the
thumb resting on the curled index finger - a pinch confuser).
"""

from __future__ import annotations

import json
import math
import os
from typing import Iterator

import numpy as np

from .landmarks import POSE_FIST, POSE_OPEN, POSE_OTHER, POSE_PINCH, POSE_POINT, POSE_RELAXED, POSE_TWO

# Hand-local template: wrist at origin, wrist->middle MCP = 1, fingers pointing up (-y).
_OPEN = np.array(
    [
        [0.00, 0.00],
        [-0.35, -0.25], [-0.60, -0.45], [-0.80, -0.65], [-0.95, -0.85],
        [-0.30, -0.95], [-0.35, -1.35], [-0.37, -1.60], [-0.38, -1.80],
        [0.00, -1.00], [0.00, -1.45], [0.00, -1.72], [0.00, -1.95],
        [0.25, -0.95], [0.28, -1.35], [0.30, -1.58], [0.31, -1.78],
        [0.48, -0.85], [0.55, -1.15], [0.58, -1.33], [0.60, -1.50],
    ],
    dtype=np.float32,
)
_FINGER_IDX = {"index": (5, 6, 7, 8), "middle": (9, 10, 11, 12), "ring": (13, 14, 15, 16), "pinky": (17, 18, 19, 20)}
_POSE_FINGERS = {
    POSE_OPEN: {"index", "middle", "ring", "pinky"},
    POSE_TWO: {"index", "middle"},
    POSE_POINT: {"index"},
    POSE_FIST: set(),
    POSE_OTHER: {"index", "middle", "ring"},
}


_SPECIAL_POSES = {POSE_RELAXED, "relaxed3", POSE_PINCH, "pinch_closed", "fist_thumb"}


def _relax(pts: np.ndarray, names, k: float = 0.35) -> None:
    """Loosely curl fingers: DIP/tip pulled towards the PIP (tip/PIP ratio ~1.05-1.12)."""
    for name in names:
        mcp, pip, dip, tip = _FINGER_IDX[name]
        pts[dip] = pts[pip] + (pts[dip] - pts[pip]) * 0.6
        pts[tip] = pts[pip] + (pts[tip] - pts[pip]) * k


def _curl(pts: np.ndarray, names) -> None:
    for name in names:
        mcp, pip, dip, tip = _FINGER_IDX[name]
        base = pts[mcp].copy()
        pts[pip] = base * 1.08 + np.array([0.0, 0.05])
        pts[dip] = base * 0.92
        pts[tip] = base * 0.78


def _special_template(pose: str) -> np.ndarray:
    pts = _OPEN.copy()
    if pose == POSE_RELAXED:
        _relax(pts, ("index", "middle", "ring", "pinky"))
    elif pose == "relaxed3":
        _relax(pts, ("index", "middle", "ring"), k=0.45)
        _curl(pts, ("pinky",))
    elif pose in (POSE_PINCH, "pinch_closed"):
        # index bent towards the thumb; thumb tip meets the index tip in front of the palm
        pts[6] = [-0.36, -1.30]
        pts[7] = [-0.47, -1.45]
        pts[8] = [-0.52, -1.42]
        pts[3] = [-0.72, -0.85]
        pts[4] = [-0.56, -1.36]
        if pose == "pinch_closed":
            _curl(pts, ("middle", "ring", "pinky"))
    elif pose == "fist_thumb":
        _curl(pts, ("index", "middle", "ring", "pinky"))
        pts[3] = [-0.50, -0.70]
        pts[4] = [-0.27, -0.80]  # thumb resting across the curled index finger
    lm = np.zeros((21, 3), dtype=np.float32)
    lm[:, :2] = pts
    lm[:, 2] = -0.02 * np.linalg.norm(pts, axis=1)
    return lm


def hand_template(pose: str) -> np.ndarray:
    if pose in _SPECIAL_POSES:
        return _special_template(pose)
    if pose not in _POSE_FINGERS:
        raise ValueError(f"unknown pose {pose!r}")
    pts = _OPEN.copy()
    extended = _POSE_FINGERS[pose]
    for name, (mcp, pip, dip, tip) in _FINGER_IDX.items():
        if name in extended:
            continue
        base = pts[mcp].copy()
        pts[pip] = base * 1.08 + np.array([0.0, 0.05])
        pts[dip] = base * 0.92
        pts[tip] = base * 0.78
    lm = np.zeros((21, 3), dtype=np.float32)
    lm[:, :2] = pts
    lm[:, 2] = -0.02 * np.linalg.norm(pts, axis=1)
    return lm


def place(template: np.ndarray, cx: float, cy: float, scale: float, angle: float = 0.0) -> np.ndarray:
    """Place a hand template so that its palm centre is at (cx, cy) in frame units."""
    c, s = math.cos(angle), math.sin(angle)
    rot = np.array([[c, -s], [s, c]], dtype=np.float32)
    pts = template[:, :2] @ rot.T * scale
    palm = pts[[0, 5, 9, 13, 17]].mean(axis=0)
    out = template.copy()
    out[:, :2] = pts - palm + np.array([cx, cy], dtype=np.float32)
    out[:, 2] = template[:, 2] * scale
    return out


def _ease(u: float) -> float:
    return 0.5 - 0.5 * math.cos(math.pi * min(1.0, max(0.0, u)))


def run_scenario(segments: list[dict], fps: float = 30.0, seed: int = 0, start_ms: int = 0) -> Iterator[tuple[int, np.ndarray | None, dict]]:
    """Yield (t_ms, landmarks [21,3] or None, segment) frames for a scenario."""
    rng = np.random.default_rng(seed)
    t = float(start_ms)
    pos = np.array([0.5, 0.5], dtype=np.float64)
    for seg in segments:
        kind = seg.get("type", "hold")
        dur = float(seg.get("ms", 500))
        frame_ms = 1000.0 / float(seg.get("fps", fps))
        jitter = float(seg.get("jitter", 0.05))
        pose = seg.get("pose", POSE_OPEN)
        talk_poses = [POSE_OPEN, POSE_RELAXED, "relaxed3", POSE_OTHER, POSE_POINT]
        talk_f = rng.uniform(0.8, 1.8, size=2)
        scale = float(seg.get("scale", 0.12))
        noise = float(seg.get("noise", 0.003))
        dropout = float(seg.get("dropout", 0.0))
        if "at" in seg:
            pos = np.array(seg["at"], dtype=np.float64)
        start = pos.copy()
        target = np.array(seg.get("to", pos), dtype=np.float64)
        phase = rng.uniform(0, 2 * math.pi, size=2)
        n = max(1, int(round(dur / frame_ms)))
        for i in range(n):
            u = (i + 1) / n
            if kind == "move":
                pos = start + (target - start) * _ease(u)
            elif kind == "wander":
                amp = float(seg.get("amp", 0.04))
                tt = (t - start_ms) / 1000.0
                pos = start + amp * np.array([math.sin(1.3 * tt + phase[0]), math.sin(0.9 * tt + phase[1])])
            elif kind == "talk":
                amp = float(seg.get("amp", 0.08))
                tt = i * frame_ms / 1000.0
                pos = start + amp * np.array([math.sin(2 * math.pi * talk_f[0] * tt + phase[0]),
                                              0.6 * math.sin(2 * math.pi * talk_f[1] * tt + phase[1])])
                if i % max(1, int(600 / frame_ms)) == 0:  # change hand shape every ~0.6 s
                    pose = str(rng.choice(talk_poses))
            elif kind == "typing":
                amp = float(seg.get("amp", 0.008))
                tt = i * frame_ms / 1000.0
                pos = start + np.array([amp * math.sin(2 * math.pi * 6.0 * tt + phase[0]) + 0.01 * math.sin(0.5 * tt),
                                        amp * math.sin(2 * math.pi * 7.5 * tt + phase[1])])
            t += max(1.0, frame_ms + rng.normal(0, frame_ms * jitter))
            out_of_frame = not (0.03 <= pos[0] <= 0.97 and 0.03 <= pos[1] <= 0.97)  # palm leaving the view: tracking lost
            if kind == "absent" or out_of_frame or rng.random() < dropout:
                yield int(t), None, seg
                continue
            angle = float(rng.normal(0, 0.05))
            lm = place(hand_template(pose), float(pos[0]), float(pos[1]), scale, angle)
            lm[:, :2] += rng.normal(0, noise, size=(21, 2)).astype(np.float32)
            yield int(t), lm, seg
        if kind in ("wander", "talk", "typing"):
            pos = pos.copy()


# ------------------------------------------------------------------ built-in scenarios
def _swipe(direction: int, y: float = 0.5) -> list[dict]:
    x0, x1 = (0.75, 0.25) if direction < 0 else (0.25, 0.75)
    return [
        {"type": "hold", "ms": 400, "pose": POSE_OPEN, "at": [x0, y]},
        {"type": "move", "ms": 260, "pose": POSE_OPEN, "to": [x1, y]},
        {"type": "hold", "ms": 400, "pose": POSE_OPEN},
    ]


def _scroll(direction: int, hold_ms: int = 1200) -> list[dict]:
    y1 = 0.5 - 0.2 * direction
    return [
        {"type": "hold", "ms": 300, "pose": POSE_TWO, "at": [0.5, 0.5]},
        {"type": "move", "ms": 300, "pose": POSE_TWO, "to": [0.5, y1]},
        {"type": "hold", "ms": hold_ms, "pose": POSE_TWO},
        {"type": "hold", "ms": 300, "pose": POSE_FIST},
    ]


def _relaxed_swipe(direction: int) -> list[dict]:
    x0, x1 = (0.72, 0.36) if direction < 0 else (0.28, 0.64)  # ~2.6 hand units, relaxed hand
    return [
        {"type": "hold", "ms": 400, "pose": POSE_RELAXED, "at": [x0, 0.5]},
        {"type": "move", "ms": 240, "pose": POSE_RELAXED, "to": [x1, 0.5]},
        {"type": "hold", "ms": 400, "pose": POSE_RELAXED},
    ]


def _pinch_pan(dx: float, dy: float) -> list[dict]:
    return [
        {"type": "hold", "ms": 300, "pose": POSE_RELAXED, "at": [0.5, 0.5]},
        {"type": "hold", "ms": 250, "pose": POSE_PINCH},
        {"type": "move", "ms": 500, "pose": POSE_PINCH, "to": [0.5 + dx, 0.5 + dy]},
        {"type": "hold", "ms": 300, "pose": POSE_PINCH},
        {"type": "hold", "ms": 400, "pose": POSE_RELAXED},
    ]


_SELECT = [
    {"type": "hold", "ms": 300, "pose": POSE_RELAXED, "at": [0.5, 0.5]},
    {"type": "hold", "ms": 600, "pose": POSE_PINCH},
    {"type": "hold", "ms": 500, "pose": POSE_RELAXED},
]
_PAUSE = [
    {"type": "hold", "ms": 1200, "pose": POSE_OPEN, "at": [0.5, 0.5]},
    {"type": "hold", "ms": 600, "pose": POSE_FIST},
    {"type": "hold", "ms": 400, "pose": POSE_RELAXED},
]

BUILTIN: dict[str, list[dict]] = {
    "swipe_left": [{"type": "absent", "ms": 300}] + _swipe(-1) + [{"type": "absent", "ms": 300}],
    "swipe_right": [{"type": "absent", "ms": 300}] + _swipe(1) + [{"type": "absent", "ms": 300}],
    # swipe followed immediately by the natural return stroke: must trigger exactly once
    "swipe_with_return": [{"type": "absent", "ms": 300}] + _swipe(-1)[:2]
    + [{"type": "move", "ms": 350, "pose": POSE_OPEN, "to": [0.75, 0.5]}, {"type": "hold", "ms": 500, "pose": POSE_OPEN}],
    "scroll_up": [{"type": "absent", "ms": 300}] + _scroll(1) + [{"type": "absent", "ms": 300}],
    "scroll_down": [{"type": "absent", "ms": 300}] + _scroll(-1) + [{"type": "absent", "ms": 300}],
    "scroll_hand_lost": [{"type": "absent", "ms": 300}] + _scroll(1)[:3] + [{"type": "absent", "ms": 500}],
    "idle": [
        {"type": "absent", "ms": 500},
        {"type": "wander", "ms": 6000, "pose": POSE_OTHER, "amp": 0.05, "at": [0.5, 0.55]},
        {"type": "wander", "ms": 4000, "pose": POSE_OPEN, "amp": 0.03},
        {"type": "move", "ms": 900, "pose": POSE_OTHER, "to": [0.3, 0.6]},  # slow reach
        {"type": "wander", "ms": 3000, "pose": POSE_FIST, "amp": 0.04, "dropout": 0.1},
        {"type": "absent", "ms": 500},
    ],
    "relaxed_swipe_left": [{"type": "absent", "ms": 300}] + _relaxed_swipe(-1) + [{"type": "absent", "ms": 300}],
    "relaxed_swipe_right": [{"type": "absent", "ms": 300}] + _relaxed_swipe(1) + [{"type": "absent", "ms": 300}],
    "pinch_pan": [{"type": "absent", "ms": 300}] + _pinch_pan(0.2, -0.1) + [{"type": "absent", "ms": 300}],
    "select": [{"type": "absent", "ms": 300}] + _SELECT + [{"type": "absent", "ms": 300}],
    "pause_toggle": [{"type": "absent", "ms": 300}] + _PAUSE + [{"type": "absent", "ms": 300}],
    # full vocabulary for app-wide demos: swipe, relaxed swipe, scroll, pinch-pan, select, pause
    "vocabulary": [{"type": "absent", "ms": 500}] + _swipe(-1) + [{"type": "absent", "ms": 400}] + _relaxed_swipe(1)
    + [{"type": "absent", "ms": 400}] + _scroll(1, 800) + [{"type": "absent", "ms": 400}] + _pinch_pan(0.2, 0.1)
    + [{"type": "absent", "ms": 400}] + _SELECT + [{"type": "absent", "ms": 400}] + _PAUSE + [{"type": "absent", "ms": 500}],
    "demo": [{"type": "absent", "ms": 500}] + _swipe(-1) + [{"type": "absent", "ms": 400}] + _swipe(1)
    + [{"type": "absent", "ms": 400}] + _scroll(1, 800) + [{"type": "absent", "ms": 400}] + _scroll(-1, 800)
    + [{"type": "absent", "ms": 500}],
}


def load_scenario(name_or_path: str) -> list[dict]:
    if name_or_path in BUILTIN:
        return BUILTIN[name_or_path]
    if os.path.isfile(name_or_path):
        with open(name_or_path, "r", encoding="utf-8") as fh:
            data = json.load(fh)
        segs = data["segments"] if isinstance(data, dict) else data
        if not isinstance(segs, list) or not all(isinstance(s, dict) for s in segs):
            raise ValueError("scenario must be a list of segment objects")
        return segs
    raise ValueError(f"unknown scenario {name_or_path!r}; built-ins: {', '.join(sorted(BUILTIN))}")
