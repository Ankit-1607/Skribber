"""Streaming evaluation: recognizer + GesturePolicy over continuous sessions.

Reports per recognizer: false activations per minute, missed gestures, repeated triggers and
latency from the gesture end-mark to the published event. Runs on
  * built-in scenarios from skrib_worker.simulate.BUILTIN (expected events known),
  * generated SYNTHETIC continuous sessions (skrib_ml.synthetic.continuous_session),
  * recorded continuous sessions (manifest label "continuous" + events.jsonl).

    python -m skrib_ml.evaluate [--bundle models/temporal.npz] [--dataset datasets/real]
        [--synthetic-sessions 6] [--report docs/reports/streaming_eval]
"""

from __future__ import annotations

import argparse
import json
import os
from dataclasses import dataclass, field
from typing import Any, Iterable

import numpy as np

from skrib_worker.config import WorkerConfig
from skrib_worker.models_np import load_bundle
from skrib_worker.policy import GesturePolicy
from skrib_worker.recognizers.base import Hand, Observation
from skrib_worker.recognizers.kinematic import KinematicRecognizer
from skrib_worker.simulate import BUILTIN, run_scenario

# match windows relative to the end-mark (ms)
WINDOWS = {"swipe": (-400, 800), "scroll": (-1200, 1000)}
BUILTIN_EXPECTED = {
    "swipe_left": ["swipe_left"], "swipe_right": ["swipe_right"], "swipe_with_return": ["swipe_left"],
    "scroll_up": ["scroll_up"], "scroll_down": ["scroll_down"], "scroll_hand_lost": ["scroll_up"], "idle": [],
    "demo": ["swipe_left", "swipe_right", "scroll_up", "scroll_down"],
    "relaxed_swipe_left": ["swipe_left"], "relaxed_swipe_right": ["swipe_right"],
    "pinch_pan": [],  # continuous pan is not scored by this evaluator (see skrib_ml.gesture_eval)
    "select": ["select"], "pause_toggle": ["pause_toggle"],
    "vocabulary": ["swipe_left", "swipe_right", "scroll_up", "select", "pause_toggle"],
}


@dataclass
class Session:
    name: str
    frames: list[tuple[int, np.ndarray | None]]
    marks: list[tuple[int, str]] = field(default_factory=list)  # (t_ms, label); empty list = no gestures expected
    expected: list[str] | None = None  # for built-ins without timestamps: expected label sequence


def frames_from_segments(segments: list[dict], seed: int, fps: float = 30.0) -> tuple[list, list]:
    frames, marks = [], []
    prev_seg, prev_t = None, None
    for t, lm, seg in run_scenario(segments, fps=fps, seed=seed, start_ms=10_000):
        if prev_seg is not None and seg is not prev_seg and prev_seg.get("mark"):
            marks.append((prev_t, prev_seg["mark"]))
        frames.append((t, lm))
        prev_seg, prev_t = seg, t
    if prev_seg is not None and prev_seg.get("mark"):
        marks.append((prev_t, prev_seg["mark"]))
    return frames, marks


def make_recognizer(kind: str, bundle_path: str | None, cfg: WorkerConfig):
    if kind == "kinematic":
        return KinematicRecognizer(cfg.kinematic, cfg.policy.sensitivity)
    from skrib_worker.recognizers.temporal import TemporalRecognizer

    return TemporalRecognizer(load_bundle(bundle_path), cfg.kinematic, cfg.recognizer.temporal_stride, cfg.policy.sensitivity)


def run_session(recognizer, policy: GesturePolicy, frames) -> list[tuple[int, str]]:
    """Return published activations as (t_ms, label) with scroll resolved to scroll_up/down."""
    recognizer.reset()
    policy.reset()
    out: list[tuple[int, str]] = []
    scroll_start, scroll_peak = None, 0.0
    for t, lm in frames:
        hand = None if lm is None else Hand(lm, "right", 0.95)
        cands = recognizer.update(Observation(t, hand))
        for ev in policy.update(t, hand is not None, cands, getattr(recognizer, "last_speed", 0.0)):
            if ev.phase == "trigger":
                out.append((t, ev.gesture))
            elif ev.phase == "start" and ev.gesture == "scroll":
                scroll_start, scroll_peak = t, ev.value
            elif ev.phase == "update" and ev.gesture == "scroll" and abs(ev.value) > abs(scroll_peak):
                scroll_peak = ev.value
            elif ev.phase == "end" and ev.gesture == "scroll" and scroll_start is not None:
                if abs(scroll_peak) > 0.05:
                    out.append((scroll_start, "scroll_up" if scroll_peak > 0 else "scroll_down"))
                scroll_start, scroll_peak = None, 0.0
    return out


def score(session: Session, acts: list[tuple[int, str]]) -> dict[str, Any]:
    duration_min = (session.frames[-1][0] - session.frames[0][0]) / 60000.0
    if session.expected is not None and not session.marks:
        got = [a[1] for a in acts]
        exp = list(session.expected)
        hits = 0
        remaining = list(got)
        for e in exp:
            if e in remaining:
                remaining.remove(e)
                hits += 1
        return {"expected": len(exp), "hits": hits, "missed": len(exp) - hits, "repeated": sum(1 for g in remaining if g in exp),
                "false": sum(1 for g in remaining if g not in exp), "latencies": [], "minutes": duration_min}
    used = set()
    hits, latencies, repeated = 0, [], 0
    for mt, label in session.marks:
        lo, hi = WINDOWS["swipe" if label.startswith("swipe") else "scroll"]
        matches = [i for i, (t, g) in enumerate(acts) if g == label and mt + lo <= t <= mt + hi and i not in used]
        if matches:
            hits += 1
            latencies.append((label.split("_")[0], acts[matches[0]][0] - mt))
            used.add(matches[0])
            repeated += len(matches) - 1
            used.update(matches[1:])
    false = len(acts) - len(used)
    return {"expected": len(session.marks), "hits": hits, "missed": len(session.marks) - hits, "repeated": repeated,
            "false": false, "latencies": latencies, "minutes": duration_min}


def aggregate(rows: Iterable[dict]) -> dict[str, Any]:
    rows = list(rows)
    lat_sw = [l for r in rows for k, l in r["latencies"] if k == "swipe"]
    lat_sc = [l for r in rows for k, l in r["latencies"] if k == "scroll"]
    minutes = sum(r["minutes"] for r in rows)
    expected = sum(r["expected"] for r in rows)
    false = sum(r["false"] for r in rows)
    return {
        "sessions": len(rows), "minutes": round(minutes, 2), "expected": expected, "hits": sum(r["hits"] for r in rows),
        "missed": sum(r["missed"] for r in rows), "repeated": sum(r["repeated"] for r in rows), "false_activations": false,
        "false_per_min": round(false / minutes, 3) if minutes else None,
        "recall": round(sum(r["hits"] for r in rows) / expected, 4) if expected else None,
        "swipe_latency_ms_p50": round(float(np.percentile(lat_sw, 50)), 1) if lat_sw else None,
        "swipe_latency_ms_p95": round(float(np.percentile(lat_sw, 95)), 1) if lat_sw else None,
        "scroll_latency_ms_p50": round(float(np.percentile(lat_sc, 50)), 1) if lat_sc else None,
    }


def builtin_sessions(seeds=(0, 1, 2)) -> list[Session]:
    out = []
    for name, segs in BUILTIN.items():
        for s in seeds:
            frames, _ = frames_from_segments(segs, seed=s)
            out.append(Session(f"builtin:{name}:{s}", frames, [], BUILTIN_EXPECTED.get(name, [])))
    return out


def synthetic_sessions(n: int, seed: int = 100) -> tuple[list[Session], list[Session]]:
    """Mixed sessions with marks, plus idle-only sessions (wander + confusers, no gestures)."""
    from .synthetic import _session_style, clip_segments, continuous_session

    mixed, idle = [], []
    for i in range(n):
        rng = np.random.default_rng(seed + i)
        style = _session_style(rng)
        frames, marks = frames_from_segments(continuous_session(rng, style, 12), seed=seed + i, fps=style["fps"])
        mixed.append(Session(f"synthetic-mixed:{i}", frames, marks))
        segs = []
        for _ in range(10):
            kind = str(rng.choice(["idle_wander", "slow_horizontal", "fist_swipe", "vertical_swipe", "hand_entry"]))
            segs += clip_segments(kind, rng, style)[1]
        frames, _ = frames_from_segments(segs, seed=seed + 50 + i, fps=style["fps"])
        idle.append(Session(f"synthetic-idle:{i}", frames, [], []))
    return mixed, idle


def recorded_sessions(root: str) -> list[Session]:
    from .clips import load_clip, read_events, read_manifest

    out = []
    for meta in read_manifest(root):
        if meta["label"] != "continuous":
            continue
        clip = load_clip(root, meta)
        frames = [(int(t), None if np.isnan(lm).any() else lm) for t, lm in zip(clip.t_ms, clip.landmarks)]
        marks = [(int(e["t_ms"]), e["label"]) for e in read_events(root, meta["session_id"]) if e["clip_id"] == meta["clip_id"]]
        out.append(Session(f"recorded:{meta['session_id']}/{meta['clip_id']}", frames, marks))
    return out


def evaluate(kinds: list[str], bundle: str | None, groups: dict[str, list[Session]]) -> dict[str, Any]:
    res: dict[str, Any] = {}
    for kind in kinds:
        cfg = WorkerConfig()
        rec = make_recognizer(kind, bundle, cfg)
        # fresh policy per session: GesturePolicy.reset() keeps return-stroke suppression
        # timestamps, which would leak between sessions sharing a timeline
        res[kind] = {g: aggregate(score(s, run_session(rec, GesturePolicy(cfg.policy), s.frames)) for s in sessions) for g, sessions in groups.items() if sessions}
    return res


def report_markdown(res: dict[str, Any], synthetic: bool, bundle: str | None) -> str:
    L = ["# Streaming gesture evaluation", ""]
    if synthetic:
        L += ["> **SYNTHETIC – pipeline validation only, not real-world accuracy.** Sessions are generated by",
              "> `skrib_worker.simulate`; real false-activation rates must be measured on recorded sessions.", ""]
    if bundle:
        L += [f"Temporal bundle: `{bundle}`", ""]
    L += ["| recognizer | session set | sessions | minutes | expected | hits | missed | repeated | false | false/min | swipe latency p50 ms | swipe p95 ms | scroll latency p50 ms |",
          "|---|---|---|---|---|---|---|---|---|---|---|---|---|"]
    for kind, groups in res.items():
        for g, a in groups.items():
            L.append(f"| {kind} | {g} | {a['sessions']} | {a['minutes']} | {a['expected']} | {a['hits']} | {a['missed']} | {a['repeated']} | {a['false_activations']} | {a['false_per_min']} | {a['swipe_latency_ms_p50']} | {a['swipe_latency_ms_p95']} | {a['scroll_latency_ms_p50']} |")
    L += ["", "Latency = published event time minus the gesture end-mark (end of the stroke for swipes, end of the",
          "move into the scroll offset for scroll). Negative = the event fired before the motion finished (kinematic",
          "swipes fire mid-stroke once the distance/speed thresholds are met; scroll starts when the pose is held).",
          "Simulated time only: excludes camera capture, MediaPipe and IPC latency (see docs/BASELINE.md).", ""]
    return "\n".join(L)


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--bundle", default=None, help="temporal model bundle to evaluate alongside the kinematic recognizer")
    ap.add_argument("--dataset", default=None, help="dataset root with recorded continuous sessions")
    ap.add_argument("--synthetic-sessions", type=int, default=6)
    ap.add_argument("--report", default=None)
    args = ap.parse_args(argv)
    groups: dict[str, list[Session]] = {"builtin": builtin_sessions()}
    if args.synthetic_sessions:
        mixed, idle = synthetic_sessions(args.synthetic_sessions)
        groups["synthetic_mixed"] = mixed
        groups["synthetic_idle"] = idle
    if args.dataset:
        groups["recorded"] = recorded_sessions(args.dataset)
    kinds = ["kinematic"] + (["temporal"] if args.bundle else [])
    res = evaluate(kinds, args.bundle, groups)
    synthetic = not args.dataset
    for kind, gs in res.items():
        for g, a in gs.items():
            print(f"{kind:9s} {g:16s} expected={a['expected']} hits={a['hits']} missed={a['missed']} repeated={a['repeated']} false={a['false_activations']} false/min={a['false_per_min']} swipe_lat_p50={a['swipe_latency_ms_p50']} p95={a['swipe_latency_ms_p95']} scroll_lat_p50={a['scroll_latency_ms_p50']}")
    if args.report:
        os.makedirs(os.path.dirname(args.report) or ".", exist_ok=True)
        with open(args.report + ".json", "w", encoding="utf-8") as fh:
            json.dump({"synthetic": synthetic, "bundle": args.bundle, "results": res}, fh, indent=2)
        with open(args.report + ".md", "w", encoding="utf-8") as fh:
            fh.write(report_markdown(res, synthetic, args.bundle))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
