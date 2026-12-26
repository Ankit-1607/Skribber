"""Retrain the original Skrib static-pose RandomForest and export a versioned numpy bundle.

The shipped ``src/application/Find_Gesture/model.p`` cannot be unpickled by current
scikit-learn and carries no metadata. This rebuilds an equivalent classifier from the original
``data.pickle`` (read-only; neither file is modified) and exports it in the safe bundle format
(encoding ``legacy_xy42``) used by skrib_worker.recognizers.static_legacy.

CAVEAT: data.pickle has no session/participant ids, so the held-out accuracy below is a random
FRAME split - neighbouring frames of the same recording land on both sides. It is optimistic
and must not be read as real-world accuracy.

    python -m skrib_ml.legacy [--data ../src/application/Find_Gesture/data.pickle] [--out models/legacy_static.npz]
"""

from __future__ import annotations

import argparse
import os
import pickle

import numpy as np

from skrib_worker.models_np import load_bundle, save_bundle

from .clips import utc_now
from .export import export_random_forest

HERE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DEFAULT_DATA = os.path.join(HERE, "..", "src", "application", "Find_Gesture", "data.pickle")
DEFAULT_OUT = os.path.join(HERE, "models", "legacy_static.npz")


def load_legacy_data(path: str) -> tuple[np.ndarray, np.ndarray]:
    # data.pickle is the project's own training file (plain lists of floats and strings)
    with open(path, "rb") as fh:
        d = pickle.load(fh)  # noqa: S301 - trusted, repository-local file
    rows = [(r, l) for r, l in zip(d["data"], d["labels"]) if len(r) == 42]
    X = np.asarray([r for r, _ in rows], np.float32)
    y = np.asarray([l for _, l in rows])
    return X, y


def train(data: str, out: str, seed: int = 0, n_estimators: int = 100) -> dict:
    import sklearn
    from sklearn.ensemble import RandomForestClassifier
    from sklearn.metrics import accuracy_score, f1_score
    from sklearn.model_selection import train_test_split

    X, y = load_legacy_data(data)
    classes = sorted(set(y.tolist()))
    yi = np.asarray([classes.index(v) for v in y])
    Xtr, Xte, ytr, yte = train_test_split(X, yi, test_size=0.2, shuffle=True, stratify=yi, random_state=seed)
    rf = RandomForestClassifier(n_estimators=n_estimators, random_state=seed, n_jobs=1).fit(Xtr, ytr)
    pred = rf.predict(Xte)
    acc = float(accuracy_score(yte, pred))
    f1 = float(f1_score(yte, pred, average="macro"))
    arrays = export_random_forest(rf)
    meta = {
        "model_type": "random_forest", "encoding": "legacy_xy42", "classes": classes, "input_shape": [42],
        "model_version": f"legacy-static-rf-{utc_now()[:10]}", "created_utc": utc_now(), "synthetic": False,
        "training": {"source": "src/application/Find_Gesture/data.pickle", "samples": int(len(X)), "n_estimators": n_estimators,
                     "seed": seed, "split": "random frame split 80/20 (stratified)",
                     "caveat": "no session ids in the original data; held-out accuracy is optimistic (adjacent frames leak across the split)"},
        "metrics": {"heldout_accuracy_random_frame_split": round(acc, 4), "heldout_macro_f1_random_frame_split": round(f1, 4)},
        "trainer": {"scikit-learn": sklearn.__version__, "numpy": np.__version__},
        "coordinates": "raw image x,y of 21 landmarks, UNMIRRORED frames",
    }
    os.makedirs(os.path.dirname(out) or ".", exist_ok=True)
    save_bundle(out, meta, arrays)
    bundle = load_bundle(out)
    sk = rf.predict_proba(Xte)
    npy = bundle.predict_proba(Xte)
    diff = float(np.abs(sk - npy).max())
    if diff > 1e-5:
        raise AssertionError(f"numpy RF parity failed: {diff}")
    return {"samples": int(len(X)), "classes": classes, "accuracy": acc, "macro_f1": f1, "parity_max_abs_diff": diff,
            "size_kb": round(os.path.getsize(out) / 1024, 1), "out": out}


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--data", default=DEFAULT_DATA)
    ap.add_argument("--out", default=DEFAULT_OUT)
    ap.add_argument("--seed", type=int, default=0)
    args = ap.parse_args(argv)
    r = train(args.data, args.out, args.seed)
    from skrib_worker.recognizers.static_legacy import LegacyStaticRecognizer

    LegacyStaticRecognizer(load_bundle(args.out), mirror=True)  # compatibility check
    print(f"legacy RF: samples={r['samples']} classes={r['classes']}")
    print(f"held-out (RANDOM FRAME split, optimistic): accuracy={r['accuracy']:.4f} macro_f1={r['macro_f1']:.4f}")
    print(f"numpy/sklearn parity max abs diff={r['parity_max_abs_diff']:.2e}; bundle {r['size_kb']} KB -> {r['out']}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
