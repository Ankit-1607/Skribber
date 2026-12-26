"""Model bundles: class ordering, compatibility rejection, determinism, export parity."""

import os

import numpy as np
import pytest

from skrib_worker.features import FEATURE_SCHEMA_VERSION
from skrib_worker.models_np import ModelCompatibilityError, load_bundle, save_bundle

HERE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
LEGACY = os.path.join(HERE, "models", "legacy_static.npz")


def _meta(classes, shape, **kw):
    m = {"model_type": "linear", "encoding": "engineered", "classes": classes, "input_shape": shape}
    m.update(kw)
    return m


def _linear_arrays(k, d, seed=0):
    rng = np.random.default_rng(seed)
    return {"W": rng.normal(size=(k, d)).astype(np.float32), "b": rng.normal(size=k).astype(np.float32)}


def test_class_order_preserved(tmp_path):
    classes = ["idle", "swipe_right", "swipe_left"]  # deliberately not sorted
    p = str(tmp_path / "m.npz")
    save_bundle(p, _meta(classes, [5]), _linear_arrays(3, 5))
    b = load_bundle(p)
    assert b.classes == classes
    x = np.zeros(5, np.float32)
    x[0] = 1
    assert b.predict_proba(x).shape == (3,)


def test_rejects_wrong_feature_schema(tmp_path):
    p = str(tmp_path / "m.npz")
    np.savez(p, metadata=np.array('{"format":"skrib-model","format_version":1,"model_type":"linear","encoding":"engineered",'
                                  f'"feature_schema_version":{FEATURE_SCHEMA_VERSION + 1},"classes":["a","idle"],"input_shape":[3]}}'),
             **_linear_arrays(2, 3))
    with pytest.raises(ModelCompatibilityError, match="feature_schema_version"):
        load_bundle(p)


@pytest.mark.parametrize("classes", [["a", "a"], [], ["a", 3]])
def test_rejects_bad_classes(tmp_path, classes):
    with pytest.raises(ModelCompatibilityError):
        save_bundle(str(tmp_path / "m.npz"), _meta(classes, [3]), _linear_arrays(2, 3))


def test_rejects_class_count_mismatch(tmp_path):
    p = str(tmp_path / "m.npz")
    save_bundle(p, _meta(["a", "b", "idle"], [3]), _linear_arrays(2, 3))  # 2 outputs, 3 classes
    with pytest.raises(ModelCompatibilityError):
        load_bundle(p)


def test_rejects_wrong_input_shape(tmp_path):
    p = str(tmp_path / "m.npz")
    save_bundle(p, _meta(["a", "idle"], [3]), _linear_arrays(2, 3))
    with pytest.raises(ModelCompatibilityError):
        load_bundle(p).predict_proba(np.zeros(4, np.float32))


def test_deterministic_inference(tmp_path):
    p = str(tmp_path / "m.npz")
    save_bundle(p, _meta(["a", "b", "idle"], [6]), _linear_arrays(3, 6, seed=4))
    x = np.random.default_rng(1).normal(size=6).astype(np.float32)
    a = load_bundle(p).predict_proba(x)
    b = load_bundle(p).predict_proba(x)
    assert np.array_equal(a, b)
    assert abs(a.sum() - 1) < 1e-5


def test_sklearn_exports_match_sklearn(tmp_path):
    from sklearn.ensemble import RandomForestClassifier
    from sklearn.linear_model import LogisticRegression
    from sklearn.neural_network import MLPClassifier

    from skrib_ml.export import export_linear, export_mlp, export_random_forest

    rng = np.random.default_rng(0)
    X = rng.normal(size=(150, 6)).astype(np.float32)
    y = (X[:, 0] > 0).astype(int) + (X[:, 1] > 0.5).astype(int)
    classes = ["a", "b", "idle"]
    for name, model, exp, mt in [
        ("lr", LogisticRegression(max_iter=500).fit(X, y), export_linear, "linear"),
        ("rf", RandomForestClassifier(n_estimators=10, random_state=0).fit(X, y), export_random_forest, "random_forest"),
        ("mlp", MLPClassifier(hidden_layer_sizes=(8,), max_iter=300, random_state=0).fit(X, y), export_mlp, "mlp"),
    ]:
        p = str(tmp_path / f"{name}.npz")
        save_bundle(p, _meta(classes, [6], model_type=mt), exp(model))
        diff = np.abs(load_bundle(p).predict_proba(X) - model.predict_proba(X)).max()
        assert diff < 1e-4, (name, diff)


@pytest.mark.parametrize("kind", ["tcn", "gru"])
def test_torch_numpy_parity(tmp_path, kind):
    torch = pytest.importorskip("torch")
    from skrib_ml import torch_models as tm
    from skrib_ml.export import export_gru, export_tcn

    torch.manual_seed(0)
    model = (tm.TCN(10, 8, 3) if kind == "tcn" else tm.GRUClassifier(10, 8, 3)).eval()
    X = np.random.default_rng(0).normal(size=(16, 12, 10)).astype(np.float32)
    p = str(tmp_path / "m.npz")
    meta = _meta(["a", "b", "idle"], [12, 10], model_type=kind, encoding="seq_xyz_vel", window_steps=12, window_ms=600)
    save_bundle(p, meta, export_tcn(model) if kind == "tcn" else export_gru(model))
    diff = np.abs(load_bundle(p).predict_proba(X) - tm.predict_proba(model, X)).max()
    assert diff < 1e-4


def test_trained_bundle_runs_in_temporal_recognizer(tmp_path):
    """train.run on a tiny synthetic set exports a bundle the runtime recognizer accepts."""
    from skrib_ml.synthetic import generate
    from skrib_ml.train import run
    from skrib_worker.config import KinematicConfig
    from skrib_worker.recognizers.base import Hand, Observation
    from skrib_worker.recognizers.temporal import TemporalRecognizer
    from skrib_worker.simulate import BUILTIN, run_scenario

    root = str(tmp_path / "ds")
    generate(root, sessions=4, clips_per_class=3, seed=5)
    out = str(tmp_path / "temporal.npz")
    s = run(root, ["swipe_left", "swipe_right", "idle"], 600, 16, "session", 0, ["logreg_engineered"], out=out, verbose=False)
    assert s["synthetic"] is True and s["selected"] == "logreg_engineered"
    b = load_bundle(out)
    assert b.classes == ["swipe_left", "swipe_right", "idle"] and b.meta["synthetic"] is True
    assert b.meta["window_steps"] == 16 and b.meta["split_groups"]["test"]
    rec = TemporalRecognizer(b, KinematicConfig(), stride=2)
    names = set()
    for t, lm, _ in run_scenario(BUILTIN["swipe_left"], seed=0):
        for c in rec.update(Observation(t, None if lm is None else Hand(lm, "right", 0.9))):
            names.add(c.name)
    assert names <= {"swipe_left", "swipe_right", "scroll"}


@pytest.mark.skipif(not os.path.isfile(LEGACY), reason="run python -m skrib_ml.legacy first")
def test_legacy_bundle_loads_and_predicts():
    from skrib_worker.recognizers.base import Hand, Observation
    from skrib_worker.recognizers.static_legacy import LegacyStaticRecognizer
    from skrib_worker.simulate import hand_template, place

    b = load_bundle(LEGACY)
    assert b.meta["encoding"] == "legacy_xy42" and b.meta["input_shape"] == [42]
    assert b.classes == ["next note", "prev note", "scroll down", "scroll up", "zoom in", "zoom out"]
    rec = LegacyStaticRecognizer(b, mirror=True)
    lm = place(hand_template("open_palm"), 0.5, 0.5, 0.12)
    [c] = rec.update(Observation(1000, Hand(lm, "right", 0.9)))
    assert c.name in {"next_note", "prev_note", "zoom_in", "zoom_out", "scroll"} and 0 <= c.confidence <= 1
    p1 = b.predict_proba(lm[:, :2].reshape(-1))
    p2 = b.predict_proba(lm[:, :2].reshape(-1))
    assert np.array_equal(p1, p2)
