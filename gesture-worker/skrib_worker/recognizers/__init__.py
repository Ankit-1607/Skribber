"""Recognizer registry."""

from __future__ import annotations

from ..config import WorkerConfig
from ..models_np import load_bundle
from .base import CONTINUOUS, DISCRETE, Candidate, Hand, Observation, Recognizer
from .kinematic import KinematicRecognizer

__all__ = ["create", "Recognizer", "Candidate", "Hand", "Observation", "DISCRETE", "CONTINUOUS"]


def create(cfg: WorkerConfig) -> Recognizer:
    kind = cfg.recognizer.kind
    if kind in ("kinematic", "pose_controls"):
        return KinematicRecognizer(cfg.kinematic, cfg.policy.sensitivity, pose_controls=kind == "pose_controls")
    bundle = load_bundle(cfg.recognizer.model_path)
    if kind == "temporal":
        from .temporal import TemporalRecognizer

        return TemporalRecognizer(bundle, cfg.kinematic, cfg.recognizer.temporal_stride, cfg.policy.sensitivity)
    if kind == "legacy_static":
        from .static_legacy import LegacyStaticRecognizer

        return LegacyStaticRecognizer(bundle, True)  # landmarks are always user view; the legacy model expects raw camera view
    raise ValueError(f"unknown recognizer kind {kind!r}")
