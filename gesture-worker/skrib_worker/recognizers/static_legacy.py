"""Backward-compatible recognizer for the original Skrib static-pose classifier.

The original model (src/application/Find_Gesture/model.p) classified a single frame from raw
image x,y of 21 landmarks. That pickle cannot be loaded by current scikit-learn, so
``python -m skrib_ml.legacy`` retrains it from the original data.pickle and exports a
versioned numpy bundle (encoding ``legacy_xy42``). Its single-frame predictions are NOT
dispatched directly: they become candidates that must pass the policy state machine
(min_frames consecutive frames, cooldown, neutral re-arm).
"""

from __future__ import annotations

import numpy as np

from ..features import legacy_xy42
from ..models_np import ModelBundle, ModelCompatibilityError
from .base import CONTINUOUS, DISCRETE, Candidate, Observation, Recognizer

# original label -> (gesture name, kind, continuous value)
LEGACY_MAP = {
    "next note": ("next_note", DISCRETE, 0.0),
    "prev note": ("prev_note", DISCRETE, 0.0),
    "zoom in": ("zoom_in", DISCRETE, 0.0),
    "zoom out": ("zoom_out", DISCRETE, 0.0),
    "scroll up": ("scroll", CONTINUOUS, 0.5),
    "scroll down": ("scroll", CONTINUOUS, -0.5),
}


class LegacyStaticRecognizer(Recognizer):
    name = "legacy_static"

    def __init__(self, bundle: ModelBundle, mirror: bool):
        if bundle.meta["encoding"] != "legacy_xy42":
            raise ModelCompatibilityError("legacy recognizer requires a legacy_xy42 bundle")
        unknown = [c for c in bundle.classes if c not in LEGACY_MAP]
        if unknown:
            raise ModelCompatibilityError(f"unexpected legacy classes: {unknown}")
        self.bundle = bundle
        self.mirror = mirror
        self.gestures = {LEGACY_MAP[c][0]: LEGACY_MAP[c][1] for c in bundle.classes}
        self.last_speed = 0.0
        self._prev: tuple[int, np.ndarray] | None = None

    def reset(self) -> None:
        self._prev = None
        self.last_speed = 0.0

    def update(self, obs: Observation) -> list[Candidate]:
        if obs.hand is None:
            self.reset()
            return []
        lm = obs.hand.landmarks.copy()
        if self.mirror:
            lm[:, 0] = 1.0 - lm[:, 0]  # the original model was trained on unmirrored frames
        center = lm[:, :2].mean(axis=0)
        if self._prev is not None and obs.t_ms > self._prev[0]:
            self.last_speed = float(np.linalg.norm(center - self._prev[1]) * 8.0 / ((obs.t_ms - self._prev[0]) / 1000.0))
        self._prev = (obs.t_ms, center)
        p = self.bundle.predict_proba(legacy_xy42(lm))
        order = np.argsort(p)[::-1]
        best = int(order[0])
        margin = float(p[best] - p[order[1]]) if len(p) > 1 else float(p[best])
        name, kind, value = LEGACY_MAP[self.bundle.classes[best]]
        return [Candidate(name, kind, float(p[best]), margin=margin, value=value)]
