"""Convert trained scikit-learn / PyTorch models to skrib_worker.models_np array layouts."""

from __future__ import annotations

import numpy as np


def export_random_forest(rf) -> dict[str, np.ndarray]:
    """sklearn RandomForestClassifier -> concatenated node arrays (classes in rf.classes_ order)."""
    lefts, rights, feats, thrs, vals, offsets = [], [], [], [], [], []
    base = 0
    for est in rf.estimators_:
        tr = est.tree_
        left = tr.children_left.astype(np.int64)
        right = tr.children_right.astype(np.int64)
        lefts.append(np.where(left >= 0, left + base, -1))
        rights.append(np.where(right >= 0, right + base, -1))
        feats.append(np.maximum(tr.feature, 0).astype(np.int64))
        thrs.append(tr.threshold.astype(np.float64))
        v = tr.value[:, 0, :].astype(np.float64)
        v = v / np.maximum(v.sum(axis=1, keepdims=True), 1e-12)
        # trees may have seen a subset of classes; map to forest class order
        full = np.zeros((len(v), len(rf.classes_)))
        cls_idx = np.searchsorted(rf.classes_, est.classes_) if hasattr(est, "classes_") else np.arange(v.shape[1])
        full[:, cls_idx] = v
        vals.append(full)
        offsets.append(base)
        base += tr.node_count
    return {
        "left": np.concatenate(lefts), "right": np.concatenate(rights), "feature": np.concatenate(feats),
        "threshold": np.concatenate(thrs), "value": np.concatenate(vals).astype(np.float32), "offsets": np.asarray(offsets, np.int64),
    }


def export_linear(lr) -> dict[str, np.ndarray]:
    W = np.asarray(lr.coef_, np.float32)
    b = np.asarray(lr.intercept_, np.float32)
    if W.shape[0] == 1:  # binary logistic -> equivalent 2-class softmax
        W = np.vstack([-W / 2, W / 2])
        b = np.array([-b[0] / 2, b[0] / 2], np.float32)
    return {"W": W, "b": b}


def export_mlp(mlp) -> dict[str, np.ndarray]:
    if mlp.out_activation_ != "softmax" or mlp.activation != "relu":
        raise ValueError("only relu/softmax sklearn MLPs are supported")
    out = {"n_layers": np.array(len(mlp.coefs_))}
    for i, (w, b) in enumerate(zip(mlp.coefs_, mlp.intercepts_)):
        out[f"W{i}"] = np.asarray(w.T, np.float32)
        out[f"b{i}"] = np.asarray(b, np.float32)
    return out


def export_tcn(model) -> dict[str, np.ndarray]:
    out = {"n_blocks": np.array(len(model.convs))}
    for i, conv in enumerate(model.convs):
        out[f"conv{i}_w"] = conv.weight.detach().cpu().numpy().astype(np.float32)
        out[f"conv{i}_b"] = conv.bias.detach().cpu().numpy().astype(np.float32)
        out[f"conv{i}_dilation"] = np.array(int(conv.dilation[0]))
    out["fc_w"] = model.fc.weight.detach().cpu().numpy().astype(np.float32)
    out["fc_b"] = model.fc.bias.detach().cpu().numpy().astype(np.float32)
    return out


def export_gru(model) -> dict[str, np.ndarray]:
    g = model.gru
    return {
        "w_ih": g.weight_ih_l0.detach().cpu().numpy().astype(np.float32),
        "w_hh": g.weight_hh_l0.detach().cpu().numpy().astype(np.float32),
        "b_ih": g.bias_ih_l0.detach().cpu().numpy().astype(np.float32),
        "b_hh": g.bias_hh_l0.detach().cpu().numpy().astype(np.float32),
        "fc_w": model.fc.weight.detach().cpu().numpy().astype(np.float32),
        "fc_b": model.fc.bias.detach().cpu().numpy().astype(np.float32),
    }
