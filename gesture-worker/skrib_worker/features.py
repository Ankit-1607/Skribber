"""Temporal feature encodings shared by the runtime recognizers and the training tools.

A *clip* is a sequence of hand observations: landmarks [N, 21, 3] (NaN rows where the hand was
not tracked) plus monotonic timestamps in milliseconds [N]. Clips are resampled onto a fixed
time grid of ``T`` steps using the real timestamps (not frame indices), so variable camera FPS
does not change the representation.

Encodings (benchmarked against each other in skrib_ml; none is assumed best):
  * ``seq_xyz``     : [T, 63]  wrist-relative, hand-scale-normalised landmarks + global palm
                      trajectory (needed: swipes are global motion, normalised shape alone
                      cannot see them) -> [T, 63 + 3]
  * ``seq_xyz_vel`` : seq_xyz plus first derivative computed with true dt     -> [T, 132]
  * ``motion``      : the "T x 21 motion matrix": per-landmark speed magnitude -> [T, 21]
  * ``engineered``  : fixed-length summary statistics of palm kinematics and pose -> [F]

FEATURE_SCHEMA_VERSION must be bumped whenever any encoding changes; model bundles record
it and are rejected on mismatch.
"""

from __future__ import annotations

import numpy as np

from .landmarks import NUM_LANDMARKS, PALM_POINTS, WRIST, MIDDLE_MCP, finger_extended

FEATURE_SCHEMA_VERSION = 1
ENCODINGS = ("seq_xyz", "seq_xyz_vel", "motion", "engineered")
_EPS = 1e-6


def _interp_nan(arr: np.ndarray, t: np.ndarray, grid: np.ndarray) -> np.ndarray:
    """Linear interpolation of arr [N, D] sampled at t onto grid, ignoring NaN rows.
    Rows outside the valid range are held at the nearest valid value. Returns NaN rows if no
    valid samples exist."""
    valid = ~np.isnan(arr).any(axis=1)
    out = np.full((len(grid), arr.shape[1]), np.nan, dtype=np.float32)
    if valid.sum() == 0:
        return out
    tv, av = t[valid], arr[valid]
    for d in range(arr.shape[1]):
        out[:, d] = np.interp(grid, tv, av[:, d])
    return out


def resample(landmarks: np.ndarray, t_ms: np.ndarray, steps: int, duration_ms: float | None = None) -> tuple[np.ndarray, np.ndarray]:
    """Resample a clip onto ``steps`` uniform time points ending at the last timestamp.

    Returns (landmarks [steps, 21, 3], grid_ms [steps]). Missing (NaN) observations are
    interpolated; the fraction of originally-tracked samples is reported by tracking_ratio().
    """
    lm = np.asarray(landmarks, dtype=np.float32)
    t = np.asarray(t_ms, dtype=np.float64)
    if lm.ndim != 3 or lm.shape[1:] != (NUM_LANDMARKS, 3):
        raise ValueError(f"landmarks must be [N, 21, 3], got {lm.shape}")
    if len(t) != len(lm) or len(t) < 2:
        raise ValueError("need >= 2 samples with matching timestamps")
    if np.any(np.diff(t) <= 0):
        raise ValueError("timestamps must be strictly increasing")
    end = t[-1]
    start = end - duration_ms if duration_ms else t[0]
    grid = np.linspace(start, end, steps)
    flat = _interp_nan(lm.reshape(len(lm), -1), t, grid)
    return flat.reshape(steps, NUM_LANDMARKS, 3), grid


def tracking_ratio(landmarks: np.ndarray) -> float:
    lm = np.asarray(landmarks)
    if len(lm) == 0:
        return 0.0
    return float((~np.isnan(lm.reshape(len(lm), -1)).any(axis=1)).mean())


def _scales(seq: np.ndarray) -> np.ndarray:
    return np.maximum(np.linalg.norm(seq[:, MIDDLE_MCP, :2] - seq[:, WRIST, :2], axis=1), _EPS)


def encode_seq_xyz(seq: np.ndarray) -> np.ndarray:
    """[T,21,3] -> [T, 66]: normalised hand shape (63) + palm trajectory in hand units (3).

    The palm trajectory is relative to the window's first palm position and divided by the
    window's median hand scale, making it translation and distance invariant.
    """
    seq = np.nan_to_num(np.asarray(seq, dtype=np.float32))
    scales = _scales(seq)
    shape = (seq - seq[:, WRIST : WRIST + 1, :]) / scales[:, None, None]
    palm = seq[:, list(PALM_POINTS), :].mean(axis=1)
    ref_scale = float(np.median(scales))
    traj = (palm - palm[0]) / ref_scale
    return np.concatenate([shape.reshape(len(seq), -1), traj], axis=1).astype(np.float32)


def derivative(x: np.ndarray, grid_ms: np.ndarray) -> np.ndarray:
    dt = np.diff(np.asarray(grid_ms, dtype=np.float64)) / 1000.0
    d = np.diff(x, axis=0) / np.maximum(dt, _EPS)[:, None]
    return np.vstack([d[:1], d]).astype(np.float32)


def encode_seq_xyz_vel(seq: np.ndarray, grid_ms: np.ndarray) -> np.ndarray:
    base = encode_seq_xyz(seq)
    return np.concatenate([base, derivative(base, grid_ms)], axis=1)


def encode_motion(seq: np.ndarray, grid_ms: np.ndarray) -> np.ndarray:
    """T x 21 motion matrix: per-landmark speed (hand units / s)."""
    seq = np.nan_to_num(np.asarray(seq, dtype=np.float32))
    ref_scale = float(np.median(_scales(seq)))
    pos = seq[:, :, :2] / ref_scale
    dt = np.diff(np.asarray(grid_ms, dtype=np.float64)) / 1000.0
    v = np.linalg.norm(np.diff(pos, axis=0), axis=2) / np.maximum(dt, _EPS)[:, None]
    return np.vstack([v[:1], v]).astype(np.float32)


ENGINEERED_NAMES = (
    "dx", "dy", "path_len", "max_speed", "mean_speed", "dx_abs_ratio", "duration_s",
    "first_half_dx", "second_half_dx", "first_half_dy", "second_half_dy",
    "open_ratio", "two_ratio", "fist_ratio", "scale_change", "vx_min", "vx_max", "vy_min", "vy_max",
)


def encode_engineered(seq: np.ndarray, grid_ms: np.ndarray) -> np.ndarray:
    seq = np.nan_to_num(np.asarray(seq, dtype=np.float32))
    scales = _scales(seq)
    ref = float(np.median(scales))
    palm = seq[:, list(PALM_POINTS), :2].mean(axis=1) / ref
    d = np.diff(palm, axis=0)
    dt = np.maximum(np.diff(np.asarray(grid_ms, dtype=np.float64)) / 1000.0, _EPS)
    vel = d / dt[:, None]
    speed = np.linalg.norm(vel, axis=1)
    half = len(palm) // 2
    poses = [finger_extended(s) for s in seq]
    n = len(poses)
    open_r = sum(all(p.values()) for p in poses) / n
    two_r = sum(p["index"] and p["middle"] and not p["ring"] and not p["pinky"] for p in poses) / n
    fist_r = sum(not any(p.values()) for p in poses) / n
    dx, dy = palm[-1] - palm[0]
    feats = [
        dx, dy, float(np.linalg.norm(d, axis=1).sum()), float(speed.max(initial=0.0)), float(speed.mean() if len(speed) else 0.0),
        abs(dx) / (abs(dx) + abs(dy) + _EPS), (grid_ms[-1] - grid_ms[0]) / 1000.0,
        palm[half, 0] - palm[0, 0], palm[-1, 0] - palm[half, 0], palm[half, 1] - palm[0, 1], palm[-1, 1] - palm[half, 1],
        open_r, two_r, fist_r, float(scales[-1] / max(scales[0], _EPS)),
        float(vel[:, 0].min(initial=0.0)), float(vel[:, 0].max(initial=0.0)), float(vel[:, 1].min(initial=0.0)), float(vel[:, 1].max(initial=0.0)),
    ]
    return np.asarray(feats, dtype=np.float32)


def encode(encoding: str, seq: np.ndarray, grid_ms: np.ndarray) -> np.ndarray:
    if encoding == "seq_xyz":
        return encode_seq_xyz(seq)
    if encoding == "seq_xyz_vel":
        return encode_seq_xyz_vel(seq, grid_ms)
    if encoding == "motion":
        return encode_motion(seq, grid_ms)
    if encoding == "engineered":
        return encode_engineered(seq, grid_ms)
    raise ValueError(f"unknown encoding {encoding!r}; expected one of {ENCODINGS}")


def legacy_xy42(lm: np.ndarray) -> np.ndarray:
    """Feature vector used by the original Skrib RandomForest: raw image x,y of 21 landmarks.

    Note: the original model was trained on UNMIRRORED frames; callers must pass unmirrored
    coordinates (x -> 1 - x of Skrib's user-view landmarks).
    """
    lm = np.asarray(lm, dtype=np.float32)
    return lm[:, :2].reshape(-1)
