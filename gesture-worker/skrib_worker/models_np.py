"""Versioned model bundles with pure-numpy, CPU-friendly inference.

Bundle = one ``.npz`` file loaded with ``allow_pickle=False`` (no arbitrary code execution,
unlike pickle). It contains weight arrays plus a ``metadata`` JSON string recording the model
type, feature schema version, encoding, window, class mapping, training configuration and
evaluation results - everything needed to validate compatibility before use.

Supported model types: linear (softmax regression), mlp, random_forest, tcn, gru.
Training (skrib_ml) may use scikit-learn / PyTorch; the runtime needs only numpy.
"""

from __future__ import annotations

import json
from dataclasses import dataclass
from typing import Any

import numpy as np

from .features import ENCODINGS, FEATURE_SCHEMA_VERSION

BUNDLE_FORMAT = "skrib-model"
BUNDLE_FORMAT_VERSION = 1
MODEL_TYPES = ("linear", "mlp", "random_forest", "tcn", "gru")
EXTRA_ENCODINGS = ("legacy_xy42",)


class ModelCompatibilityError(ValueError):
    pass


def validate_metadata(meta: dict[str, Any]) -> None:
    problems = []
    if meta.get("format") != BUNDLE_FORMAT:
        problems.append(f"format must be '{BUNDLE_FORMAT}'")
    if meta.get("format_version") != BUNDLE_FORMAT_VERSION:
        problems.append(f"unsupported bundle format_version {meta.get('format_version')}")
    if meta.get("model_type") not in MODEL_TYPES:
        problems.append(f"unknown model_type {meta.get('model_type')!r}")
    enc = meta.get("encoding")
    if enc not in ENCODINGS + EXTRA_ENCODINGS:
        problems.append(f"unknown encoding {enc!r}")
    if enc in ENCODINGS and meta.get("feature_schema_version") != FEATURE_SCHEMA_VERSION:
        problems.append(
            f"feature_schema_version {meta.get('feature_schema_version')} != runtime {FEATURE_SCHEMA_VERSION}; retrain the model"
        )
    classes = meta.get("classes")
    if not isinstance(classes, list) or not classes or len(set(classes)) != len(classes) or not all(isinstance(c, str) for c in classes):
        problems.append("classes must be a non-empty list of unique strings")
    shape = meta.get("input_shape")
    if not isinstance(shape, list) or not all(isinstance(d, int) and d > 0 for d in shape):
        problems.append("input_shape must be a list of positive ints")
    if enc in ENCODINGS and enc != "engineered":
        if not isinstance(meta.get("window_steps"), int) or not isinstance(meta.get("window_ms"), (int, float)):
            problems.append("sequence models require integer window_steps and numeric window_ms")
    if problems:
        raise ModelCompatibilityError("; ".join(problems))


def save_bundle(path: str, meta: dict[str, Any], arrays: dict[str, np.ndarray]) -> None:
    meta = dict(meta)
    meta.setdefault("format", BUNDLE_FORMAT)
    meta.setdefault("format_version", BUNDLE_FORMAT_VERSION)
    meta.setdefault("feature_schema_version", FEATURE_SCHEMA_VERSION)
    validate_metadata(meta)
    if "metadata" in arrays:
        raise ValueError("'metadata' is reserved")
    np.savez(path, metadata=np.array(json.dumps(meta, sort_keys=True)), **{k: np.asarray(v) for k, v in arrays.items()})


@dataclass
class ModelBundle:
    meta: dict[str, Any]
    arrays: dict[str, np.ndarray]

    @property
    def classes(self) -> list[str]:
        return list(self.meta["classes"])

    def predict_proba(self, x: np.ndarray) -> np.ndarray:
        """x: single sample shaped like meta['input_shape'] (or a batch with leading dim)."""
        x = np.asarray(x, dtype=np.float32)
        shape = tuple(self.meta["input_shape"])
        single = x.shape == shape
        if single:
            x = x[None]
        if x.shape[1:] != shape:
            raise ModelCompatibilityError(f"input shape {x.shape[1:]} != model input_shape {shape}")
        if "norm_mean" in self.arrays:
            x = (x - self.arrays["norm_mean"]) / self.arrays["norm_std"]
        fn = _FORWARD[self.meta["model_type"]]
        p = fn(self.arrays, x)
        return p[0] if single else p


def load_bundle(path: str) -> ModelBundle:
    with np.load(path, allow_pickle=False) as z:
        if "metadata" not in z:
            raise ModelCompatibilityError("not a Skrib model bundle (missing metadata)")
        meta = json.loads(str(z["metadata"]))
        arrays = {k: z[k] for k in z.files if k != "metadata"}
    validate_metadata(meta)
    bundle = ModelBundle(meta, arrays)
    # smoke-test: a zero input must produce a valid probability vector of the right length
    probe = bundle.predict_proba(np.zeros(tuple(meta["input_shape"]), dtype=np.float32))
    if probe.shape != (len(meta["classes"]),) or not np.isfinite(probe).all():
        raise ModelCompatibilityError("model output does not match class mapping")
    return bundle


# ---------------------------------------------------------------- forward passes
def softmax(z: np.ndarray) -> np.ndarray:
    z = z - z.max(axis=-1, keepdims=True)
    e = np.exp(z)
    return e / e.sum(axis=-1, keepdims=True)


def _flat(x: np.ndarray) -> np.ndarray:
    return x.reshape(len(x), -1)


def _linear(a: dict, x: np.ndarray) -> np.ndarray:
    return softmax(_flat(x) @ a["W"].T + a["b"])


def _mlp(a: dict, x: np.ndarray) -> np.ndarray:
    h = _flat(x)
    n = int(a["n_layers"])
    for i in range(n):
        h = h @ a[f"W{i}"].T + a[f"b{i}"]
        if i < n - 1:
            h = np.maximum(h, 0.0)
    return softmax(h)


def _random_forest(a: dict, x: np.ndarray) -> np.ndarray:
    xs = _flat(x)
    left, right, feat, thr, val, offsets = a["left"], a["right"], a["feature"], a["threshold"], a["value"], a["offsets"]
    out = np.zeros((len(xs), val.shape[1]), dtype=np.float64)
    for s, row in enumerate(xs):
        for root in offsets:
            node = int(root)
            while left[node] != -1:
                node = int(left[node] if row[feat[node]] <= thr[node] else right[node])
            out[s] += val[node]
    out /= len(offsets)
    return out.astype(np.float32)


def _conv1d_same(x: np.ndarray, w: np.ndarray, b: np.ndarray, dilation: int) -> np.ndarray:
    """x [B, T, Cin], w [Cout, Cin, K] (PyTorch layout), 'same' zero padding."""
    bsz, t, cin = x.shape
    cout, _, k = w.shape
    pad = dilation * (k - 1) // 2
    xp = np.pad(x, ((0, 0), (pad, dilation * (k - 1) - pad), (0, 0)))
    out = np.zeros((bsz, t, cout), dtype=np.float32)
    for j in range(k):
        out += xp[:, j * dilation : j * dilation + t, :] @ w[:, :, j].T
    return out + b


def _tcn(a: dict, x: np.ndarray) -> np.ndarray:
    h = x
    n = int(a["n_blocks"])
    for i in range(n):
        y = np.maximum(_conv1d_same(h, a[f"conv{i}_w"], a[f"conv{i}_b"], int(a[f"conv{i}_dilation"])), 0.0)
        h = y + h if (i > 0 and y.shape == h.shape) else y
    pooled = np.concatenate([h.mean(axis=1), h[:, -1, :]], axis=1)
    return softmax(pooled @ a["fc_w"].T + a["fc_b"])


def _sigmoid(z: np.ndarray) -> np.ndarray:
    return 1.0 / (1.0 + np.exp(-z))


def _gru(a: dict, x: np.ndarray) -> np.ndarray:
    """Single-layer GRU, PyTorch gate layout (r, z, n)."""
    w_ih, w_hh, b_ih, b_hh = a["w_ih"], a["w_hh"], a["b_ih"], a["b_hh"]
    hdim = w_hh.shape[1]
    h = np.zeros((x.shape[0], hdim), dtype=np.float32)
    for t in range(x.shape[1]):
        gi = x[:, t, :] @ w_ih.T + b_ih
        gh = h @ w_hh.T + b_hh
        r = _sigmoid(gi[:, :hdim] + gh[:, :hdim])
        z = _sigmoid(gi[:, hdim : 2 * hdim] + gh[:, hdim : 2 * hdim])
        n = np.tanh(gi[:, 2 * hdim :] + r * gh[:, 2 * hdim :])
        h = (1 - z) * n + z * h
    return softmax(h @ a["fc_w"].T + a["fc_b"])


_FORWARD = {"linear": _linear, "mlp": _mlp, "random_forest": _random_forest, "tcn": _tcn, "gru": _gru}
