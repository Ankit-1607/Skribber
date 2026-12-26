"""Dataset loading, leakage-free group splits, window extraction and dataset reports.

Split policy: train/val/test are split by GROUP (recording session by default, or
participant). All windows of a clip - and all clips of a session - land in the same split,
so adjacent frames can never leak across splits. ``group_split`` asserts disjointness.

    python -m skrib_ml.dataset --root datasets/synthetic --report docs/reports/dataset_synthetic
"""

from __future__ import annotations

import argparse
import json
import os
import warnings
from collections import Counter, defaultdict
from dataclasses import dataclass
from typing import Any

import numpy as np

from skrib_worker.features import encode, resample, tracking_ratio
from skrib_worker.landmarks import PALM_POINTS

from .clips import CONTINUOUS_LABEL, Clip, load_clip, read_manifest


def load_dataset(root: str, include_continuous: bool = False) -> list[Clip]:
    clips = []
    for meta in read_manifest(root):
        if meta["label"] == CONTINUOUS_LABEL and not include_continuous:
            continue
        clips.append(load_clip(root, meta))
    if not clips:
        raise ValueError(f"no clips found in {root}")
    return clips


def group_split(groups: list[str], fractions=(0.6, 0.2, 0.2), seed: int = 0, labels: list[str] | None = None) -> dict[str, set[str]]:
    """Deterministically assign whole groups to train/val/test.

    Every split gets at least one group when there are >= 3 groups. Returns
    {"train": {...}, "val": {...}, "test": {...}} with pairwise-disjoint group sets.
    """
    uniq = sorted(set(groups))
    if len(uniq) < 3:
        raise ValueError(f"need >= 3 groups for a train/val/test split, got {len(uniq)}: {uniq}")
    rng = np.random.default_rng(seed)
    order = [str(g) for g in rng.permutation(uniq)]
    n = len(order)
    n_test = max(1, int(round(fractions[2] * n)))
    n_val = max(1, int(round(fractions[1] * n)))
    if n - n_test - n_val < 1:
        n_val = max(1, n - n_test - 1)
    split = {"test": set(order[:n_test]), "val": set(order[n_test : n_test + n_val]), "train": set(order[n_test + n_val :])}
    assert_disjoint(split)
    return split


def assert_disjoint(split: dict[str, set[str]]) -> None:
    names = list(split)
    for i, a in enumerate(names):
        for b in names[i + 1 :]:
            inter = split[a] & split[b]
            if inter:
                raise AssertionError(f"group leakage between {a} and {b}: {sorted(inter)}")


def group_of(clip: Clip, by: str) -> str:
    key = {"session": "session_id", "participant": "participant_id"}[by]
    return str(clip.meta[key])


# ------------------------------------------------------------------ windows
def motion_anchor(clip: Clip) -> int:
    """Timestamp (ms) of peak palm speed - the centre of the gesture in a clip."""
    lm = clip.landmarks
    with np.errstate(all="ignore"), warnings.catch_warnings():
        warnings.simplefilter("ignore", RuntimeWarning)
        palm = np.nanmean(lm[:, list(PALM_POINTS), :2], axis=1)
    t = clip.t_ms.astype(np.float64)
    valid = ~np.isnan(palm).any(axis=1)
    if valid.sum() < 3:
        return int(t[len(t) // 2])
    pv, tv = palm[valid], t[valid]
    sp = np.linalg.norm(np.diff(pv, axis=0), axis=1) / np.maximum(np.diff(tv), 1.0)
    k = int(np.argmax(sp))
    return int((tv[k] + tv[k + 1]) / 2)


@dataclass
class WindowSet:
    X: dict[str, np.ndarray]  # encoding -> [N, ...]
    y: np.ndarray  # class indices
    groups: list[str]
    clip_ids: list[str]


def clip_windows(clip: Clip, window_ms: float, steps: int, label_map: dict[str, str], jitter_ms: tuple[int, ...] = (0,),
                 idle_stride_ms: int = 300, min_tracking: float = 0.6) -> list[tuple[np.ndarray, np.ndarray, str]]:
    """Extract (seq [T,21,3], grid_ms [T], label) windows from one clip.

    Gesture clips (swipes): windows ending ``0.25 * window_ms`` after the motion peak (+jitter).
    Other clips (idle, negatives, scroll holds mapped to idle): sliding windows.
    """
    label = label_map.get(clip.label, clip.label)
    t = clip.t_ms.astype(np.float64)
    ends: list[float] = []
    if clip.label.startswith("swipe"):
        anchor = motion_anchor(clip)
        ends = [anchor + 0.25 * window_ms + j for j in jitter_ms]
    else:
        e = t[0] + window_ms
        while e <= t[-1]:
            ends.append(e)
            e += idle_stride_ms
    out = []
    for end in ends:
        end = min(max(end, t[0] + window_ms * 0.8), t[-1])
        mask = (t >= end - window_ms) & (t <= end)
        if mask.sum() < 4 or tracking_ratio(clip.landmarks[mask]) < min_tracking:
            continue
        # resample within [end - window_ms, end] using samples up to `end`
        upto = t <= end
        try:
            seq, grid = resample(clip.landmarks[upto], t[upto], steps, window_ms)
        except ValueError:
            continue
        if np.isnan(seq).any():
            continue
        out.append((seq, grid, label))
    return out


def build_windows(clips: list[Clip], classes: list[str], window_ms: float, steps: int, encodings: tuple[str, ...],
                  group_by: str = "session", jitter_ms: tuple[int, ...] = (0,), label_map: dict[str, str] | None = None) -> WindowSet:
    label_map = dict(label_map or {})
    idx = {c: i for i, c in enumerate(classes)}
    feats: dict[str, list[np.ndarray]] = {e: [] for e in encodings}
    y, groups, ids = [], [], []
    for clip in clips:
        for seq, grid, label in clip_windows(clip, window_ms, steps, label_map, jitter_ms):
            if label not in idx:
                continue
            for e in encodings:
                feats[e].append(encode(e, seq, grid))
            y.append(idx[label])
            groups.append(group_of(clip, group_by))
            ids.append(f"{clip.meta['session_id']}/{clip.meta['clip_id']}")
    if not y:
        raise ValueError("no windows extracted")
    return WindowSet({e: np.stack(v).astype(np.float32) for e, v in feats.items()}, np.asarray(y, np.int64), groups, ids)


def default_label_map(classes: list[str]) -> dict[str, str]:
    """Labels outside ``classes`` map to 'idle' (e.g. scroll clips when the model only does swipes)."""
    from . import GESTURE_LABELS

    return {lbl: "idle" for lbl in GESTURE_LABELS if lbl not in classes}


# ------------------------------------------------------------------ report
def dataset_report(clips: list[Clip]) -> dict[str, Any]:
    by_class = Counter(c.label for c in clips)
    by_session: dict[str, Counter] = defaultdict(Counter)
    by_participant: dict[str, Counter] = defaultdict(Counter)
    dur: dict[str, list[float]] = defaultdict(list)
    track: dict[str, list[float]] = defaultdict(list)
    for c in clips:
        by_session[c.meta["session_id"]][c.label] += 1
        by_participant[c.meta["participant_id"]][c.label] += 1
        dur[c.label].append(c.duration_ms / 1000.0)
        track[c.label].append(tracking_ratio(c.landmarks))
    return {
        "clips": len(clips),
        "synthetic": any(c.meta.get("synthetic") for c in clips),
        "sessions": len(by_session),
        "participants": len(by_participant),
        "per_class": dict(sorted(by_class.items())),
        "per_session": {k: dict(sorted(v.items())) for k, v in sorted(by_session.items())},
        "per_participant": {k: dict(sorted(v.items())) for k, v in sorted(by_participant.items())},
        "duration_s": {k: {"mean": round(float(np.mean(v)), 3), "min": round(float(np.min(v)), 3), "max": round(float(np.max(v)), 3)} for k, v in sorted(dur.items())},
        "tracking_ratio": {k: round(float(np.mean(v)), 4) for k, v in sorted(track.items())},
    }


def report_markdown(rep: dict[str, Any], title: str = "Dataset report") -> str:
    lines = [f"# {title}", ""]
    if rep["synthetic"]:
        lines += ["> **SYNTHETIC – pipeline validation only, not real-world accuracy.**", ""]
    lines += [f"- clips: {rep['clips']}", f"- sessions: {rep['sessions']}", f"- participants: {rep['participants']}", "",
              "| class | clips | mean dur (s) | min | max | tracking ratio |", "|---|---|---|---|---|---|"]
    for k, n in rep["per_class"].items():
        d = rep["duration_s"][k]
        lines.append(f"| {k} | {n} | {d['mean']} | {d['min']} | {d['max']} | {rep['tracking_ratio'][k]} |")
    lines += ["", "## Clips per session", "", "| session | " + " | ".join(rep["per_class"]) + " |", "|---|" + "---|" * len(rep["per_class"])]
    for s, cnt in rep["per_session"].items():
        lines.append(f"| {s} | " + " | ".join(str(cnt.get(k, 0)) for k in rep["per_class"]) + " |")
    return "\n".join(lines) + "\n"


def write_report(rep: dict[str, Any], path_prefix: str, title: str = "Dataset report") -> None:
    os.makedirs(os.path.dirname(path_prefix) or ".", exist_ok=True)
    with open(path_prefix + ".json", "w", encoding="utf-8") as fh:
        json.dump(rep, fh, indent=2)
    with open(path_prefix + ".md", "w", encoding="utf-8") as fh:
        fh.write(report_markdown(rep, title))


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--root", required=True)
    ap.add_argument("--report", required=True, help="output path prefix (writes .json and .md)")
    args = ap.parse_args(argv)
    clips = load_dataset(args.root)
    rep = dataset_report(clips)
    write_report(rep, args.report)
    print(json.dumps({k: rep[k] for k in ("clips", "sessions", "participants", "per_class", "synthetic")}))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
