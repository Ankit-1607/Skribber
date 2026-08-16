"""MediaPipe hand tracking in VIDEO (streaming) mode plus deterministic hand selection.

VIDEO mode keeps tracking state between frames (palm detection only runs when tracking is
lost), unlike per-frame IMAGE mode. Timestamps passed to MediaPipe must be strictly
increasing; we derive them from the monotonic capture clock.
"""

from __future__ import annotations

import logging
import os
import sys
from typing import Optional

import numpy as np

from .config import TrackerConfig
from .landmarks import hand_scale, palm_center
from .recognizers.base import Hand

log = logging.getLogger("skrib.tracker")
MODEL_FILENAME = "hand_landmarker.task"


def default_model_path() -> str:
    """Resolve the bundled hand model relative to the installation (dev or frozen)."""
    base = getattr(sys, "_MEIPASS", None) or os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    return os.path.join(base, "models", MODEL_FILENAME)


_INVERT = {"left": "right", "right": "left"}


def to_user_view(raw: np.ndarray, raw_label: str, source_mirrored: bool) -> tuple[np.ndarray, str]:
    """Convert one MediaPipe Tasks result into Skrib's canonical hand representation.

    Facts (MediaPipe Tasks ``HandLandmarkerResult`` docs, verified against the installed 1.5 API):
    handedness labels refer to the *subject's physical* hands for an ordinary, non-mirrored camera
    image; feeding a horizontally mirrored image inverts the labels.

    Canonical output, independent of any preview setting:
      * ``label`` - the user's physical hand (``left`` / ``right``);
      * coordinates in *user view* (like looking into a mirror): +x is the user's own right, so
        "swipe left" always means a movement towards the user's left.

    ``source_mirrored`` is True only when the camera/driver itself delivers mirrored frames.
    """
    label = (raw_label or "unknown").lower()
    lm = np.array(raw, dtype=np.float32, copy=True)
    if source_mirrored:
        label = _INVERT.get(label, label)  # mirrored input inverted MediaPipe's labels; image already user view
    else:
        lm[:, 0] = 1.0 - lm[:, 0]  # raw camera view -> user view
    return lm, label


def select_hand(hands: list[Hand], preferred: str, previous_center: Optional[np.ndarray], min_score: float) -> Optional[Hand]:
    """Deterministically choose the controlling hand.

    Order: (1) drop hands below min_score; (2) if a controlling hand is set (``left`` / ``right``),
    ONLY that physical hand may control - the other hand is ignored even when it is the only one
    visible; (3) prefer the hand closest to the previously tracked hand (continuity); (4) otherwise
    the largest (closest to camera); ties broken by leftmost x for full determinism.
    """
    cands = [h for h in hands if h.score >= min_score]
    if preferred in ("left", "right"):
        cands = [h for h in cands if h.handedness == preferred]
    if not cands:
        return None
    if previous_center is not None and len(cands) > 1:
        def dist(h: Hand) -> float:
            return float(np.linalg.norm(palm_center(h.landmarks) - previous_center))

        best = min(cands, key=lambda h: (round(dist(h), 4), float(h.landmarks[0, 0])))
        if dist(best) < 0.25:
            return best
    return max(cands, key=lambda h: (round(hand_scale(h.landmarks), 4), -float(h.landmarks[0, 0])))


class HandTracker:
    def __init__(self, cfg: TrackerConfig, source_mirrored: bool = False):
        from mediapipe.tasks.python import BaseOptions, vision

        path = cfg.model_path or default_model_path()
        if not os.path.isfile(path):
            raise FileNotFoundError(f"hand landmark model not found: {path} (run scripts/fetch_models.py)")
        options = vision.HandLandmarkerOptions(
            base_options=BaseOptions(model_asset_path=path),
            running_mode=vision.RunningMode.VIDEO,
            num_hands=cfg.max_hands,
            min_hand_detection_confidence=cfg.min_detection_confidence,
            min_hand_presence_confidence=cfg.min_presence_confidence,
            min_tracking_confidence=cfg.min_tracking_confidence,
        )
        self._landmarker = vision.HandLandmarker.create_from_options(options)
        self.source_mirrored = source_mirrored
        self._last_ts = -1
        self.model_path = path

    def detect(self, image_bgr: np.ndarray, t_ms: int) -> list[Hand]:
        import cv2
        import mediapipe as mp

        rgb = cv2.cvtColor(image_bgr, cv2.COLOR_BGR2RGB)  # never flipped: labels stay physical (see to_user_view)
        ts = t_ms if t_ms > self._last_ts else self._last_ts + 1
        self._last_ts = ts
        result = self._landmarker.detect_for_video(mp.Image(image_format=mp.ImageFormat.SRGB, data=rgb), ts)
        hands: list[Hand] = []
        for i, lms in enumerate(result.hand_landmarks):
            raw = np.array([[p.x, p.y, p.z] for p in lms], dtype=np.float32)
            raw_label, score = "unknown", 0.0
            if i < len(result.handedness) and result.handedness[i]:
                cat = result.handedness[i][0]
                raw_label, score = cat.category_name, float(cat.score)
            arr, label = to_user_view(raw, raw_label, self.source_mirrored)
            hands.append(Hand(arr, label, score))
        return hands

    def close(self) -> None:
        try:
            self._landmarker.close()
        except Exception:  # pragma: no cover
            pass
