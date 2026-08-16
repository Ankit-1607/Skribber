"""Hand-landmark geometry: normalisation, hand scale, palm centre and finger/pose state.

Coordinate convention (used everywhere in Skrib):
  * landmarks are a float32 array of shape [21, 3] in MediaPipe image-normalised units
    (x, y in [0, 1] of the frame, z relative depth) in USER VIEW (see tracker.to_user_view):
    +x is always the user's own right and +y is down, regardless of the preview mirror setting.
  * "hand units" = distances divided by the hand scale (wrist -> middle-finger MCP), which
    makes motion thresholds independent of the distance between hand and camera.
"""

from __future__ import annotations

import numpy as np

NUM_LANDMARKS = 21
WRIST = 0
THUMB_CMC, THUMB_MCP, THUMB_IP, THUMB_TIP = 1, 2, 3, 4
INDEX_MCP, INDEX_PIP, INDEX_DIP, INDEX_TIP = 5, 6, 7, 8
MIDDLE_MCP, MIDDLE_PIP, MIDDLE_DIP, MIDDLE_TIP = 9, 10, 11, 12
RING_MCP, RING_PIP, RING_DIP, RING_TIP = 13, 14, 15, 16
PINKY_MCP, PINKY_PIP, PINKY_DIP, PINKY_TIP = 17, 18, 19, 20
PALM_POINTS = (WRIST, INDEX_MCP, MIDDLE_MCP, RING_MCP, PINKY_MCP)
FINGERS = {
    "index": (INDEX_PIP, INDEX_TIP),
    "middle": (MIDDLE_PIP, MIDDLE_TIP),
    "ring": (RING_PIP, RING_TIP),
    "pinky": (PINKY_PIP, PINKY_TIP),
}

POSE_OPEN = "open_palm"
POSE_TWO = "two_finger"
POSE_FIST = "fist"
POSE_POINT = "point"
POSE_OTHER = "other"

_EPS = 1e-6


def as_landmarks(arr) -> np.ndarray:
    a = np.asarray(arr, dtype=np.float32)
    if a.shape != (NUM_LANDMARKS, 3):
        raise ValueError(f"expected landmarks of shape (21, 3), got {a.shape}")
    return a


def hand_scale(lm: np.ndarray) -> float:
    """Wrist -> middle MCP distance in the image plane (robust to depth noise)."""
    return float(max(np.linalg.norm(lm[MIDDLE_MCP, :2] - lm[WRIST, :2]), _EPS))


def palm_center(lm: np.ndarray) -> np.ndarray:
    return lm[list(PALM_POINTS), :2].mean(axis=0)


def normalize(lm: np.ndarray) -> np.ndarray:
    """Wrist-relative, hand-scale-normalised landmarks (translation & scale invariant)."""
    lm = as_landmarks(lm)
    return (lm - lm[WRIST]) / hand_scale(lm)


def finger_extended(lm: np.ndarray, ratio: float = 1.15) -> dict[str, bool]:
    """A finger is extended when its tip is clearly farther from the wrist than its PIP joint."""
    wrist = lm[WRIST, :2]
    out = {}
    for name, (pip, tip) in FINGERS.items():
        d_tip = np.linalg.norm(lm[tip, :2] - wrist)
        d_pip = np.linalg.norm(lm[pip, :2] - wrist)
        out[name] = bool(d_tip > d_pip * ratio)
    return out


def classify_pose(lm: np.ndarray, ratio: float = 1.15) -> str:
    ext = finger_extended(lm, ratio)
    n = sum(ext.values())
    if n == 4:
        return POSE_OPEN
    if ext["index"] and ext["middle"] and not ext["ring"] and not ext["pinky"]:
        return POSE_TWO
    if ext["index"] and n == 1:
        return POSE_POINT
    if n == 0:
        return POSE_FIST
    return POSE_OTHER
