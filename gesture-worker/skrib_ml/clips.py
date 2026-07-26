"""On-disk clip format and manifest (camera-independent, unit-testable).

Layout::

    <root>/manifest.jsonl                  one JSON object per clip
    <root>/<session_id>/<clip_id>.npz      landmarks [N,21,3] float32 (NaN = no hand),
                                           t_ms [N] int64 (monotonic), handedness [N] str,
                                           score [N] float32
    <root>/<session_id>/events.jsonl       continuous sessions only: user-marked gestures
                                           {"clip_id", "t_ms", "label"}

Clip .npz files are loaded with allow_pickle=False.
"""

from __future__ import annotations

import json
import os
import re
import uuid
from dataclasses import dataclass, field
from datetime import datetime, timezone
from typing import Any, Iterable

import numpy as np

from . import CONTINUOUS_LABEL, DATASET_SCHEMA_VERSION, GESTURE_LABELS

_ID_RE = re.compile(r"^[A-Za-z0-9_.-]{1,64}$")
REQUIRED_FIELDS = ("label", "session_id", "participant_id", "clip_id", "path", "schema_version", "created_utc")


def _check_id(name: str, value: str) -> None:
    if not _ID_RE.match(value or ""):
        raise ValueError(f"{name} must match {_ID_RE.pattern}: {value!r}")


def utc_now() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


@dataclass
class Clip:
    meta: dict[str, Any]
    landmarks: np.ndarray
    t_ms: np.ndarray
    handedness: np.ndarray
    score: np.ndarray

    @property
    def label(self) -> str:
        return self.meta["label"]

    @property
    def duration_ms(self) -> float:
        return float(self.t_ms[-1] - self.t_ms[0]) if len(self.t_ms) > 1 else 0.0


@dataclass
class ClipBuffer:
    """Accumulates frames for one clip."""

    t_ms: list[int] = field(default_factory=list)
    landmarks: list[np.ndarray] = field(default_factory=list)
    handedness: list[str] = field(default_factory=list)
    score: list[float] = field(default_factory=list)

    def add(self, t_ms: int, landmarks: np.ndarray | None, handedness: str = "unknown", score: float = 0.0) -> None:
        if self.t_ms and t_ms <= self.t_ms[-1]:
            t_ms = self.t_ms[-1] + 1  # keep strictly increasing
        self.t_ms.append(int(t_ms))
        if landmarks is None:
            self.landmarks.append(np.full((21, 3), np.nan, np.float32))
            self.handedness.append("none")
            self.score.append(0.0)
        else:
            lm = np.asarray(landmarks, np.float32)
            if lm.shape != (21, 3):
                raise ValueError(f"landmarks must be (21, 3), got {lm.shape}")
            self.landmarks.append(lm)
            self.handedness.append(handedness)
            self.score.append(float(score))

    def __len__(self) -> int:
        return len(self.t_ms)


class ClipWriter:
    """Writes clips + manifest lines under a dataset root."""

    def __init__(self, root: str, session_id: str, participant_id: str, capture: dict[str, Any] | None = None, synthetic: bool = False):
        _check_id("session_id", session_id)
        _check_id("participant_id", participant_id)
        self.root = root
        self.session_id = session_id
        self.participant_id = participant_id
        self.capture = dict(capture or {})
        self.synthetic = synthetic
        os.makedirs(os.path.join(root, session_id), exist_ok=True)

    def write(self, label: str, buf: ClipBuffer, notes: str = "", clip_id: str | None = None, extra: dict | None = None) -> dict[str, Any]:
        if label not in GESTURE_LABELS and label != CONTINUOUS_LABEL:
            raise ValueError(f"unknown label {label!r}")
        if len(buf) < 2:
            raise ValueError("clip needs at least 2 frames")
        clip_id = clip_id or f"{label}-{uuid.uuid4().hex[:10]}"
        _check_id("clip_id", clip_id)
        rel = f"{self.session_id}/{clip_id}.npz"
        t = np.asarray(buf.t_ms, np.int64)
        lm = np.stack(buf.landmarks).astype(np.float32)
        hand = np.asarray(buf.handedness, dtype="<U8")
        np.savez(os.path.join(self.root, rel), landmarks=lm, t_ms=t, handedness=hand, score=np.asarray(buf.score, np.float32))
        tracked = hand[hand != "none"]
        dominant = "unknown"
        if len(tracked):
            vals, counts = np.unique(tracked, return_counts=True)
            dominant = str(vals[int(np.argmax(counts))])
        dur = float(t[-1] - t[0]) / 1000.0
        meta = {
            "label": label,
            "session_id": self.session_id,
            "participant_id": self.participant_id,
            "clip_id": clip_id,
            "path": rel,
            "frames": int(len(t)),
            "duration_s": round(dur, 3),
            "fps_measured": round((len(t) - 1) / dur, 2) if dur > 0 else None,
            "handedness": dominant,
            "tracking_ratio": round(float((hand != "none").mean()), 4),
            "schema_version": DATASET_SCHEMA_VERSION,
            "created_utc": utc_now(),
            "synthetic": self.synthetic,
            "notes": notes,
            **self.capture,
        }
        if extra:
            meta.update(extra)
        with open(os.path.join(self.root, "manifest.jsonl"), "a", encoding="utf-8") as fh:
            fh.write(json.dumps(meta, sort_keys=True) + "\n")
        return meta

    def write_events(self, events: Iterable[dict[str, Any]]) -> None:
        path = os.path.join(self.root, self.session_id, "events.jsonl")
        with open(path, "a", encoding="utf-8") as fh:
            for ev in events:
                if ev.get("label") not in GESTURE_LABELS:
                    raise ValueError(f"bad event label {ev.get('label')!r}")
                fh.write(json.dumps({"clip_id": ev["clip_id"], "t_ms": int(ev["t_ms"]), "label": ev["label"]}) + "\n")


def read_manifest(root: str) -> list[dict[str, Any]]:
    path = os.path.join(root, "manifest.jsonl")
    out = []
    with open(path, "r", encoding="utf-8") as fh:
        for n, line in enumerate(fh, 1):
            line = line.strip()
            if not line:
                continue
            meta = json.loads(line)
            missing = [f for f in REQUIRED_FIELDS if f not in meta]
            if missing:
                raise ValueError(f"manifest line {n}: missing {missing}")
            if meta["schema_version"] != DATASET_SCHEMA_VERSION:
                raise ValueError(f"manifest line {n}: unsupported schema_version {meta['schema_version']}")
            out.append(meta)
    return out


def load_clip(root: str, meta: dict[str, Any]) -> Clip:
    path = os.path.normpath(os.path.join(root, meta["path"]))
    if not path.startswith(os.path.normpath(root)):
        raise ValueError("clip path escapes dataset root")
    with np.load(path, allow_pickle=False) as z:
        lm, t, hand, score = z["landmarks"], z["t_ms"], z["handedness"], z["score"]
    if lm.ndim != 3 or lm.shape[1:] != (21, 3) or len(t) != len(lm):
        raise ValueError(f"{meta['clip_id']}: bad array shapes {lm.shape} / {t.shape}")
    if np.any(np.diff(t) <= 0):
        raise ValueError(f"{meta['clip_id']}: timestamps not strictly increasing")
    return Clip(meta, lm.astype(np.float32), t.astype(np.int64), hand, score)


def read_events(root: str, session_id: str) -> list[dict[str, Any]]:
    path = os.path.join(root, session_id, "events.jsonl")
    if not os.path.isfile(path):
        return []
    with open(path, "r", encoding="utf-8") as fh:
        return [json.loads(l) for l in fh if l.strip()]
