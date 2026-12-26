"""Sequence-model recognizer (TCN / GRU / MLP / linear bundles from skrib_ml).

Keeps a time-bounded buffer of observations, resamples the last ``window_ms`` onto
``window_steps`` points using real timestamps, encodes with the bundle's feature encoding and
runs inference every ``stride`` frames (results are held between inferences so the policy sees
a consistent stream). Scrolling remains a kinematic control signal: a classifier is not a good
fit for a continuous, bounded-speed control, so ``scroll`` candidates come from the embedded
KinematicRecognizer.
"""

from __future__ import annotations

from collections import deque

import numpy as np

from ..config import KinematicConfig
from ..features import encode, resample, tracking_ratio
from ..models_np import ModelBundle, ModelCompatibilityError
from .base import CONTINUOUS, DISCRETE, Candidate, Observation, Recognizer
from .kinematic import KinematicRecognizer

IDLE_CLASSES = {"idle", "none", "negative", "background"}
MIN_TRACKING_RATIO = 0.6


class TemporalRecognizer(Recognizer):
    name = "temporal"

    def __init__(self, bundle: ModelBundle, kin_cfg: KinematicConfig, stride: int = 2, sensitivity: float = 1.0):
        meta = bundle.meta
        if meta["encoding"] not in ("seq_xyz", "seq_xyz_vel", "motion", "engineered"):
            raise ModelCompatibilityError(f"encoding {meta['encoding']} is not a temporal encoding")
        self.bundle = bundle
        self.steps = int(meta.get("window_steps") or 0)
        self.window_ms = float(meta.get("window_ms") or 0)
        if self.steps < 4 or self.window_ms < 100:
            raise ModelCompatibilityError("temporal bundle needs window_steps >= 4 and window_ms >= 100")
        self.encoding = meta["encoding"]
        self.stride = stride
        self.classes = bundle.classes
        self.gestures = {c: DISCRETE for c in self.classes if c not in IDLE_CLASSES}
        self.gestures["scroll"] = CONTINUOUS
        self._kin = KinematicRecognizer(kin_cfg, sensitivity)
        self._buf: deque[tuple[int, np.ndarray | None]] = deque()
        self._frame = 0
        self._held: list[Candidate] = []
        self.last_probs: np.ndarray | None = None

    @property
    def last_speed(self) -> float:
        return self._kin.last_speed

    def set_sensitivity(self, sensitivity: float) -> None:
        self._kin.set_sensitivity(sensitivity)

    def reset(self) -> None:
        self._kin.reset()
        self._buf.clear()
        self._held = []
        self._frame = 0

    def info(self) -> dict:
        d = super().info()
        d["model"] = {k: self.bundle.meta.get(k) for k in ("model_type", "encoding", "window_steps", "window_ms", "classes", "model_version", "synthetic")}
        return d

    def update(self, obs: Observation) -> list[Candidate]:
        scroll = [c for c in self._kin.update(obs) if c.name == "scroll"]
        self._buf.append((obs.t_ms, None if obs.hand is None else obs.hand.landmarks))
        while self._buf and obs.t_ms - self._buf[0][0] > self.window_ms * 1.25:
            self._buf.popleft()
        self._frame += 1
        if obs.hand is None:
            self._held = []
            return scroll
        if self._frame % self.stride == 0:
            self._held = self._infer()
        return self._held + scroll

    def _infer(self) -> list[Candidate]:
        if len(self._buf) < 4 or self._buf[-1][0] - self._buf[0][0] < self.window_ms * 0.8:
            return []
        t = np.array([b[0] for b in self._buf], dtype=np.float64)
        lm = np.stack([b[1] if b[1] is not None else np.full((21, 3), np.nan, np.float32) for b in self._buf])
        recent = lm[t >= t[-1] - self.window_ms]
        if tracking_ratio(recent) < MIN_TRACKING_RATIO:
            return []
        seq, grid = resample(lm, t, self.steps, self.window_ms)
        x = encode(self.encoding, seq, grid)
        p = self.bundle.predict_proba(x)
        self.last_probs = p
        order = np.argsort(p)[::-1]
        best, second = int(order[0]), int(order[1]) if len(order) > 1 else int(order[0])
        name = self.classes[best]
        if name in IDLE_CLASSES:
            return []
        margin = float(p[best] - (p[second] if second != best else 0.0))
        return [Candidate(name, DISCRETE, float(p[best]), margin=margin)]
