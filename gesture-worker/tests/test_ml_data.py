"""Dataset tooling: clip format round-trip, group splits without leakage, window shapes."""

import json
import os

import numpy as np
import pytest

from skrib_ml.clips import ClipBuffer, ClipWriter, load_clip, read_events, read_manifest
from skrib_ml.dataset import assert_disjoint, build_windows, dataset_report, default_label_map, group_split, load_dataset
from skrib_ml.synthetic import generate
from skrib_worker.features import ENCODINGS
from skrib_worker.simulate import hand_template, place


@pytest.fixture(scope="module")
def tiny_dataset(tmp_path_factory):
    root = str(tmp_path_factory.mktemp("syn"))
    generate(root, sessions=4, clips_per_class=2, seed=3)
    return root


def _buf(n=10, gap_at=None):
    b = ClipBuffer()
    lm = place(hand_template("open_palm"), 0.5, 0.5, 0.12)
    for i in range(n):
        b.add(1000 + 33 * i, None if i == gap_at else lm, "right", 0.9)
    return b


def test_clipwriter_roundtrip(tmp_path):
    w = ClipWriter(str(tmp_path), "s01", "p01", capture={"camera_index": 0, "resolution": [640, 480], "mirror": True})
    meta = w.write("swipe_left", _buf(12, gap_at=3), notes="unit", clip_id="c1")
    w.write_events([{"clip_id": "c1", "t_ms": 1100, "label": "swipe_left"}])
    [m] = read_manifest(str(tmp_path))
    assert m == meta
    assert m["frames"] == 12 and m["session_id"] == "s01" and m["participant_id"] == "p01" and m["mirror"] is True
    assert m["handedness"] == "right" and abs(m["tracking_ratio"] - 11 / 12) < 1e-3
    clip = load_clip(str(tmp_path), m)
    assert clip.landmarks.shape == (12, 21, 3) and clip.landmarks.dtype == np.float32
    assert np.isnan(clip.landmarks[3]).all() and not np.isnan(clip.landmarks[4]).any()
    assert clip.t_ms.dtype == np.int64 and np.all(np.diff(clip.t_ms) > 0)
    assert read_events(str(tmp_path), "s01") == [{"clip_id": "c1", "t_ms": 1100, "label": "swipe_left"}]


def test_clipbuffer_forces_increasing_timestamps():
    b = ClipBuffer()
    b.add(100, None)
    b.add(100, None)
    b.add(90, None)
    assert b.t_ms == [100, 101, 102]


def test_clipwriter_rejects_bad_ids_and_labels(tmp_path):
    with pytest.raises(ValueError):
        ClipWriter(str(tmp_path), "../escape", "p01")
    w = ClipWriter(str(tmp_path), "s01", "p01")
    with pytest.raises(ValueError):
        w.write("wave", _buf())
    with pytest.raises(ValueError):
        w.write("idle", _buf(), clip_id="a/b")


def test_load_clip_rejects_path_escape(tmp_path):
    with pytest.raises(ValueError):
        load_clip(str(tmp_path), {"path": "../outside.npz", "clip_id": "x"})


def test_manifest_schema_version_checked(tmp_path):
    with open(tmp_path / "manifest.jsonl", "w") as fh:
        fh.write(json.dumps({"label": "idle", "session_id": "s", "participant_id": "p", "clip_id": "c", "path": "s/c.npz", "schema_version": 99, "created_utc": "x"}) + "\n")
    with pytest.raises(ValueError, match="schema_version"):
        read_manifest(str(tmp_path))


def test_group_split_disjoint_and_deterministic():
    groups = [f"s{i}" for i in range(10) for _ in range(5)]
    a = group_split(groups, seed=1)
    b = group_split(groups, seed=1)
    assert a == b
    assert_disjoint(a)
    assert set().union(*a.values()) == set(groups)
    assert all(a[k] for k in ("train", "val", "test"))


def test_group_split_needs_three_groups():
    with pytest.raises(ValueError):
        group_split(["a", "a", "b"])


def test_assert_disjoint_detects_leak():
    with pytest.raises(AssertionError):
        assert_disjoint({"train": {"a", "b"}, "test": {"b"}})


def test_windows_shapes_and_no_leakage(tiny_dataset):
    clips = load_dataset(tiny_dataset)
    classes = ["swipe_left", "swipe_right", "idle"]
    groups = [c.meta["session_id"] for c in clips]
    split = group_split(groups, seed=0)
    parts = {k: [c for c, g in zip(clips, groups) if g in v] for k, v in split.items()}
    ws = {k: build_windows(v, classes, 600, 24, ENCODINGS, "session", (0,), default_label_map(classes)) for k, v in parts.items()}
    tr = ws["train"]
    assert tr.X["seq_xyz"].shape[1:] == (24, 66)
    assert tr.X["seq_xyz_vel"].shape[1:] == (24, 132)
    assert tr.X["motion"].shape[1:] == (24, 21)
    assert tr.X["engineered"].ndim == 2
    for e in ENCODINGS:
        assert len(tr.X[e]) == len(tr.y) and np.isfinite(tr.X[e]).all()
    for a in ws:
        for b in ws:
            if a < b:
                assert not set(ws[a].groups) & set(ws[b].groups)
                assert not set(ws[a].clip_ids) & set(ws[b].clip_ids)


def test_dataset_report_marks_synthetic(tiny_dataset):
    rep = dataset_report(load_dataset(tiny_dataset))
    assert rep["synthetic"] is True and rep["sessions"] == 4
    assert set(rep["per_class"]) == {"swipe_left", "swipe_right", "scroll_up", "scroll_down", "idle"}
