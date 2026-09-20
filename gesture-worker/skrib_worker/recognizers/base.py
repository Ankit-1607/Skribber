"""Recognizer extension point.

A recognizer turns a stream of per-frame observations into per-frame *candidates*. It never
dispatches actions: candidates go through the GesturePolicy state machine, which decides
whether (and when) an event is published to the app.

To add a gesture recognizer: subclass Recognizer, declare ``gestures`` (name -> kind), and
register it in ``skrib_worker.recognizers.create``.
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Optional

import numpy as np

DISCRETE = "discrete"  # one-shot (swipe)
CONTINUOUS = "continuous"  # control signal with a value (scroll)


@dataclass(frozen=True)
class Hand:
    landmarks: np.ndarray  # [21, 3], image-normalised, user view (+x = user's right)
    handedness: str  # "left" | "right" (user's physical hand) | "unknown"
    score: float


@dataclass(frozen=True)
class Observation:
    t_ms: int  # monotonic capture timestamp
    hand: Optional[Hand]


@dataclass(frozen=True)
class Candidate:
    name: str
    kind: str
    confidence: float  # in [0, 1]
    margin: float = 1.0  # confidence minus best competing class
    value: float = 0.0  # continuous control value in [-1, 1]
    # additive per-gesture payload published with the event (e.g. pinch_pan dx/dy)
    extra: Optional[dict] = field(default=None, compare=False, hash=False)
    # diagnostics only (never published as-is): e.g. {"motion_start": t_ms, "motion_peak": t_ms}
    meta: Optional[dict] = field(default=None, compare=False, hash=False)


class Recognizer:
    name = "base"
    gestures: dict[str, str] = {}

    def update(self, obs: Observation) -> list[Candidate]:  # pragma: no cover - interface
        raise NotImplementedError

    def reset(self) -> None:
        pass

    def set_sensitivity(self, sensitivity: float) -> None:
        pass

    def info(self) -> dict:
        return {"name": self.name, "gestures": dict(self.gestures)}
