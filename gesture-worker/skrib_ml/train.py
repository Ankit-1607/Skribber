"""Train and compare compact gesture models on identical session-group splits.

    python -m skrib_ml.train --root datasets/synthetic --out models/temporal.npz \
        --report docs/reports/train_synthetic [--window-ms 600 --steps 24] [--sweep 400,600,800]

Candidates (all evaluated on the SAME train/val/test groups):
  logreg_engineered  engineered features + softmax regression
  rf_engineered      engineered features + random forest
  mlp_seq_xyz        flattened [T,66] normalised landmarks + palm trajectory, MLP
  mlp_seq_xyz_vel    flattened [T,132] (+ velocities), MLP
  mlp_motion         flattened T x 21 motion matrix, MLP
  tcn_seq_xyz_vel    compact dilated TCN on [T,132]            (torch)
  tcn_motion         compact dilated TCN on the motion matrix  (torch)
  gru_seq_xyz_vel    compact GRU on [T,132]                    (torch)

Selection: best validation macro-F1, ties broken by numpy inference latency. Test metrics are
reported for every candidate but never used for selection.
"""

from __future__ import annotations

import argparse
import json
import os
import platform
import tempfile
import time
import uuid
import warnings
from typing import Any, Callable

import numpy as np

from skrib_worker.models_np import load_bundle, save_bundle

from .clips import utc_now
from .dataset import build_windows, default_label_map, group_of, group_split, load_dataset

DEFAULT_CLASSES = ["swipe_left", "swipe_right", "idle"]
TRAIN_JITTER = (-90, -60, -30, 0, 30, 60, 90)
SEQ_ENCODINGS = ("seq_xyz", "seq_xyz_vel", "motion")


def _versions() -> dict[str, str]:
    import sklearn

    v = {"python": platform.python_version(), "numpy": np.__version__, "scikit-learn": sklearn.__version__}
    try:
        import torch

        v["torch"] = torch.__version__
    except ImportError:
        pass
    return v


def _metrics(y_true: np.ndarray, y_pred: np.ndarray, classes: list[str]) -> dict[str, Any]:
    from sklearn.metrics import confusion_matrix, precision_recall_fscore_support

    k = list(range(len(classes)))
    p, r, f, s = precision_recall_fscore_support(y_true, y_pred, labels=k, average=None, zero_division=0)
    return {
        "accuracy": round(float((y_true == y_pred).mean()), 4),
        "macro_f1": round(float(np.mean(f)), 4),
        "per_class": {c: {"precision": round(float(p[i]), 4), "recall": round(float(r[i]), 4), "f1": round(float(f[i]), 4), "support": int(s[i])} for i, c in enumerate(classes)},
        "confusion_matrix": confusion_matrix(y_true, y_pred, labels=k).tolist(),
    }


def _macro_f1(y_true, y_pred) -> float:
    from sklearn.metrics import f1_score

    return float(f1_score(y_true, y_pred, average="macro", zero_division=0))


def _norm(X: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
    axes = tuple(range(X.ndim - 1))
    mean = X.mean(axis=axes).astype(np.float32)
    std = np.maximum(X.std(axis=axes), 1e-3).astype(np.float32)
    return mean, std


def _oversample(y: np.ndarray, seed: int) -> np.ndarray:
    rng = np.random.default_rng(seed)
    counts = np.bincount(y)
    target = counts.max()
    idx = [np.concatenate([np.where(y == c)[0], rng.choice(np.where(y == c)[0], target - n)]) if 0 < n < target else np.where(y == c)[0] for c, n in enumerate(counts)]
    return rng.permutation(np.concatenate(idx))


# ------------------------------------------------------------------ candidate fitters
# each returns (model_type, arrays, torch_model_or_None); arrays include norm_mean/std if used


def fit_logreg(Xtr, ytr, Xva, yva, k, seed, **_):
    from sklearn.linear_model import LogisticRegression

    from .export import export_linear

    mean, std = _norm(Xtr)
    Xn = ((Xtr - mean) / std).reshape(len(Xtr), -1)
    lr = LogisticRegression(max_iter=2000, class_weight="balanced", random_state=seed).fit(Xn, ytr)
    return "linear", {**export_linear(lr), "norm_mean": mean, "norm_std": std}, None


def fit_rf(Xtr, ytr, Xva, yva, k, seed, **_):
    from sklearn.ensemble import RandomForestClassifier

    from .export import export_random_forest

    rf = RandomForestClassifier(n_estimators=60, max_depth=12, class_weight="balanced", random_state=seed, n_jobs=1).fit(Xtr.reshape(len(Xtr), -1), ytr)
    return "random_forest", export_random_forest(rf), None


def fit_mlp(Xtr, ytr, Xva, yva, k, seed, **_):
    from sklearn.neural_network import MLPClassifier

    from .export import export_mlp

    mean, std = _norm(Xtr)
    Xn = ((Xtr - mean) / std).reshape(len(Xtr), -1)
    idx = _oversample(ytr, seed)
    with warnings.catch_warnings():
        warnings.simplefilter("ignore")
        mlp = MLPClassifier(hidden_layer_sizes=(64,), alpha=1e-3, max_iter=200, random_state=seed, early_stopping=False).fit(Xn[idx], ytr[idx])
    return "mlp", {**export_mlp(mlp), "norm_mean": mean, "norm_std": std}, None


def _fit_torch(kind: str, Xtr, ytr, Xva, yva, k, seed, epochs: int, hidden: int):
    import torch

    from . import torch_models as tm
    from .export import export_gru, export_tcn

    torch.set_num_threads(4)
    mean, std = _norm(Xtr)
    Xn = ((Xtr - mean) / std).astype(np.float32)
    Xvn = ((Xva - mean) / std).astype(np.float32)
    torch.manual_seed(seed)
    cin = Xtr.shape[-1]
    model = tm.TCN(cin, hidden, k) if kind == "tcn" else tm.GRUClassifier(cin, hidden, k)
    tm.fit(model, Xn, ytr, Xvn, yva, k, epochs=epochs, seed=seed, score_fn=_macro_f1)
    arrays = export_tcn(model) if kind == "tcn" else export_gru(model)
    return kind, {**arrays, "norm_mean": mean, "norm_std": std}, model


def fit_tcn(Xtr, ytr, Xva, yva, k, seed, epochs=30, hidden=32, **_):
    return _fit_torch("tcn", Xtr, ytr, Xva, yva, k, seed, epochs, hidden)


def fit_gru(Xtr, ytr, Xva, yva, k, seed, epochs=30, hidden=32, **_):
    return _fit_torch("gru", Xtr, ytr, Xva, yva, k, seed, epochs, hidden)


CANDIDATES: dict[str, tuple[str, Callable, bool]] = {
    # name: (encoding, fitter, needs_torch)
    "logreg_engineered": ("engineered", fit_logreg, False),
    "rf_engineered": ("engineered", fit_rf, False),
    "mlp_seq_xyz": ("seq_xyz", fit_mlp, False),
    "mlp_seq_xyz_vel": ("seq_xyz_vel", fit_mlp, False),
    "mlp_motion": ("motion", fit_mlp, False),
    "tcn_seq_xyz_vel": ("seq_xyz_vel", fit_tcn, True),
    "tcn_motion": ("motion", fit_tcn, True),
    "gru_seq_xyz_vel": ("seq_xyz_vel", fit_gru, True),
}


def torch_available() -> bool:
    try:
        import torch  # noqa: F401

        return True
    except ImportError:
        return False


def _latency(bundle, x: np.ndarray, reps: int = 200) -> tuple[float, float]:
    for _ in range(10):
        bundle.predict_proba(x)
    ts = []
    for _ in range(reps):
        t0 = time.perf_counter()
        bundle.predict_proba(x)
        ts.append((time.perf_counter() - t0) * 1000)
    return round(float(np.percentile(ts, 50)), 4), round(float(np.percentile(ts, 95)), 4)


def _meta(name, enc, model_type, classes, X, window_ms, steps, cfg, split, synthetic) -> dict[str, Any]:
    return {
        "model_type": model_type, "encoding": enc, "classes": classes, "input_shape": list(X.shape[1:]),
        "window_steps": steps, "window_ms": window_ms, "candidate": name, "synthetic": synthetic,
        "model_version": f"{name}-{utc_now()[:10]}-{uuid.uuid4().hex[:6]}", "created_utc": utc_now(),
        "training": cfg, "split_groups": {k: sorted(v) for k, v in split.items()}, "trainer": _versions(),
    }


def run(root: str, classes: list[str], window_ms: float, steps: int, group_by: str, seed: int, candidates: list[str],
        epochs: int = 30, hidden: int = 32, out: str | None = None, verbose: bool = True) -> dict[str, Any]:
    clips = load_dataset(root)
    synthetic = any(c.meta.get("synthetic") for c in clips)
    groups = [group_of(c, group_by) for c in clips]
    split = group_split(groups, seed=seed)
    parts = {name: [c for c, g in zip(clips, groups) if g in split[name]] for name in split}
    lmap = default_label_map(classes)
    encs = tuple(sorted({CANDIDATES[c][0] for c in candidates}))
    with warnings.catch_warnings():
        warnings.simplefilter("ignore", RuntimeWarning)
        ws = {
            "train": build_windows(parts["train"], classes, window_ms, steps, encs, group_by, TRAIN_JITTER, lmap),
            "val": build_windows(parts["val"], classes, window_ms, steps, encs, group_by, (0,), lmap),
            "test": build_windows(parts["test"], classes, window_ms, steps, encs, group_by, (0,), lmap),
        }
    for a in ("train", "val", "test"):  # leakage guard at window level
        for b in ("train", "val", "test"):
            if a < b:
                assert not (set(ws[a].groups) & set(ws[b].groups)), f"group leakage {a}/{b}"
                assert not (set(ws[a].clip_ids) & set(ws[b].clip_ids)), f"clip leakage {a}/{b}"
    cfg = {"window_ms": window_ms, "steps": steps, "group_by": group_by, "seed": seed, "train_jitter_ms": list(TRAIN_JITTER),
           "label_map": lmap, "epochs": epochs, "hidden": hidden}
    counts = {k: np.bincount(v.y, minlength=len(classes)).tolist() for k, v in ws.items()}
    if verbose:
        print(f"windows per split (classes {classes}): {counts}")
    results: dict[str, Any] = {}
    bundles: dict[str, tuple[dict, dict]] = {}
    tmpdir = tempfile.mkdtemp(prefix="skrib-train-")
    for name in candidates:
        enc, fitter, needs_torch = CANDIDATES[name]
        if needs_torch and not torch_available():
            results[name] = {"skipped": "torch not installed"}
            continue
        Xtr, ytr = ws["train"].X[enc], ws["train"].y
        Xva, yva = ws["val"].X[enc], ws["val"].y
        Xte, yte = ws["test"].X[enc], ws["test"].y
        t0 = time.perf_counter()
        model_type, arrays, tmodel = fitter(Xtr, ytr, Xva, yva, len(classes), seed, epochs=epochs, hidden=hidden)
        fit_s = time.perf_counter() - t0
        meta = _meta(name, enc, model_type, classes, Xtr, window_ms, steps, cfg, split, synthetic)
        path = os.path.join(tmpdir, f"{name}.npz")
        save_bundle(path, meta, arrays)
        bundle = load_bundle(path)
        pva = bundle.predict_proba(Xva)
        pte = bundle.predict_proba(Xte)
        r: dict[str, Any] = {
            "encoding": enc, "model_type": model_type, "fit_s": round(fit_s, 2), "size_kb": round(os.path.getsize(path) / 1024, 1),
            "val": _metrics(yva, pva.argmax(1), classes), "test": _metrics(yte, pte.argmax(1), classes),
        }
        r["latency_ms_p50"], r["latency_ms_p95"] = _latency(bundle, Xte[0])
        if tmodel is not None:
            from .torch_models import predict_proba as tp

            mean, std = arrays["norm_mean"], arrays["norm_std"]
            diff = float(np.abs(tp(tmodel, ((Xte[:256] - mean) / std).astype(np.float32)) - pte[:256]).max())
            r["torch_numpy_max_abs_diff"] = diff
            if diff >= 1e-4:
                raise AssertionError(f"{name}: numpy/torch parity failed (max abs diff {diff})")
        results[name] = r
        bundles[name] = (meta, arrays)
        if verbose:
            print(f"{name:18s} val_f1={r['val']['macro_f1']:.4f} test_f1={r['test']['macro_f1']:.4f} size={r['size_kb']}KB p50={r['latency_ms_p50']}ms p95={r['latency_ms_p95']}ms fit={r['fit_s']}s")
    ranked = sorted((n for n in results if "skipped" not in results[n]), key=lambda n: (-results[n]["val"]["macro_f1"], results[n]["latency_ms_p50"]))
    best = ranked[0]
    summary = {"synthetic": synthetic, "classes": classes, "config": cfg, "split_groups": {k: sorted(v) for k, v in split.items()},
               "windows": counts, "results": results, "ranking": ranked, "selected": best, "versions": _versions()}
    if out:
        meta, arrays = bundles[best]
        meta = dict(meta)
        meta["metrics"] = {"val": results[best]["val"], "test": results[best]["test"], "latency_ms_p50": results[best]["latency_ms_p50"]}
        meta["comparison"] = {n: {"val_macro_f1": results[n]["val"]["macro_f1"], "test_macro_f1": results[n]["test"]["macro_f1"]} for n in ranked}
        os.makedirs(os.path.dirname(out) or ".", exist_ok=True)
        save_bundle(out, meta, arrays)
        load_bundle(out)  # validate exported artefact
        summary["exported"] = out
        summary["model_version"] = meta["model_version"]
    return summary


def sweep(root: str, classes, windows_ms: list[float], steps: int, group_by: str, seed: int, epochs: int, hidden: int) -> list[dict]:
    cands = ["logreg_engineered"] + (["tcn_seq_xyz_vel"] if torch_available() else [])
    rows = []
    for w in windows_ms:
        s = run(root, classes, w, steps, group_by, seed, cands, epochs, hidden, out=None, verbose=False)
        for n in cands:
            r = s["results"][n]
            rows.append({"window_ms": w, "candidate": n, "val_macro_f1": r["val"]["macro_f1"], "test_macro_f1": r["test"]["macro_f1"], "latency_ms_p50": r["latency_ms_p50"]})
            print(f"sweep window={w}ms {n}: val_f1={r['val']['macro_f1']} test_f1={r['test']['macro_f1']}")
    return rows


def report_markdown(s: dict[str, Any], sweep_rows: list[dict] | None = None) -> str:
    L = ["# Temporal model comparison", ""]
    if s["synthetic"]:
        L += ["> **SYNTHETIC – pipeline validation only, not real-world accuracy.** These numbers come from the",
              "> synthetic generator in `skrib_ml/synthetic.py` and only show that the training, export and",
              "> inference pipeline works end to end.", ""]
    c = s["config"]
    L += [f"- classes: {s['classes']} (label map: {c['label_map']})", f"- window: {c['window_ms']} ms resampled to {c['steps']} steps",
          f"- split by {c['group_by']}: train={s['split_groups']['train']} val={s['split_groups']['val']} test={s['split_groups']['test']}",
          f"- windows per split [{', '.join(s['classes'])}]: {s['windows']}", f"- versions: {s['versions']}", "",
          "| candidate | encoding | val macro-F1 | test macro-F1 | test acc | size KB | numpy p50 ms | p95 ms | fit s |", "|---|---|---|---|---|---|---|---|---|"]
    for n, r in s["results"].items():
        if "skipped" in r:
            L.append(f"| {n} | - | skipped: {r['skipped']} | | | | | | |")
            continue
        L.append(f"| {n} | {r['encoding']} | {r['val']['macro_f1']} | {r['test']['macro_f1']} | {r['test']['accuracy']} | {r['size_kb']} | {r['latency_ms_p50']} | {r['latency_ms_p95']} | {r['fit_s']} |")
    b = s["selected"]
    rb = s["results"][b]
    L += ["", f"**Selected:** `{b}` (best validation macro-F1, latency tie-break)" + (f", exported to `{s['exported']}` as `{s['model_version']}`" if s.get("exported") else ""), "",
          "## Selected model – test per-class metrics", "", "| class | precision | recall | F1 | support |", "|---|---|---|---|---|"]
    for cls, m in rb["test"]["per_class"].items():
        L.append(f"| {cls} | {m['precision']} | {m['recall']} | {m['f1']} | {m['support']} |")
    L += ["", "Confusion matrix (rows = true, cols = predicted, order " + ", ".join(s["classes"]) + "):", "", "```"]
    L += [" ".join(f"{v:6d}" for v in row) for row in rb["test"]["confusion_matrix"]]
    L += ["```", ""]
    parity = {n: r["torch_numpy_max_abs_diff"] for n, r in s["results"].items() if "torch_numpy_max_abs_diff" in r}
    if parity:
        L += ["Numpy vs PyTorch probability parity (max abs diff on 256 test windows): " + ", ".join(f"{n}={v:.2e}" for n, v in parity.items()), ""]
    if sweep_rows:
        L += ["## Window-length sweep", "", "| window ms | candidate | val macro-F1 | test macro-F1 | p50 ms |", "|---|---|---|---|---|"]
        L += [f"| {r['window_ms']} | {r['candidate']} | {r['val_macro_f1']} | {r['test_macro_f1']} | {r['latency_ms_p50']} |" for r in sweep_rows]
        L.append("")
    return "\n".join(L)


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--root", required=True)
    ap.add_argument("--out", default=None, help="export the selected bundle here (.npz)")
    ap.add_argument("--report", default=None, help="report path prefix (.json / .md)")
    ap.add_argument("--classes", default=",".join(DEFAULT_CLASSES))
    ap.add_argument("--window-ms", type=float, default=600)
    ap.add_argument("--steps", type=int, default=24)
    ap.add_argument("--group-by", choices=("session", "participant"), default="session")
    ap.add_argument("--seed", type=int, default=0)
    ap.add_argument("--epochs", type=int, default=30)
    ap.add_argument("--hidden", type=int, default=32)
    ap.add_argument("--candidates", default=",".join(CANDIDATES))
    ap.add_argument("--sweep", default="", help="comma-separated window lengths (ms) to compare")
    args = ap.parse_args(argv)
    classes = [c.strip() for c in args.classes.split(",") if c.strip()]
    if "idle" not in classes:
        ap.error("classes must include 'idle'")
    cands = [c.strip() for c in args.candidates.split(",") if c.strip()]
    unknown = [c for c in cands if c not in CANDIDATES]
    if unknown:
        ap.error(f"unknown candidates {unknown}")
    if not torch_available():
        print("NOTE: torch not installed - TCN/GRU candidates will be skipped")
    s = run(args.root, classes, args.window_ms, args.steps, args.group_by, args.seed, cands, args.epochs, args.hidden, args.out)
    rows = sweep(args.root, classes, [float(x) for x in args.sweep.split(",")], args.steps, args.group_by, args.seed, args.epochs, args.hidden) if args.sweep else None
    if rows:
        s["sweep"] = rows
    print(f"selected: {s['selected']}" + (f" -> {s.get('exported')}" if s.get("exported") else ""))
    if args.report:
        os.makedirs(os.path.dirname(args.report) or ".", exist_ok=True)
        with open(args.report + ".json", "w", encoding="utf-8") as fh:
            json.dump(s, fh, indent=2)
        with open(args.report + ".md", "w", encoding="utf-8") as fh:
            fh.write(report_markdown(s, rows))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
