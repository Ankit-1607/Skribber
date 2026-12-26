"""Gesture vocabulary evaluation on SYNTHETIC streams (recognizer + GesturePolicy).

For every gesture family and every condition (frame rate x hand distance) it reports hits,
misses, duplicates, confusions (other gestures fired during a positive), false activations per
minute on negative sets (idle, conversational gesticulation, typing, confusers), recognition
latency from the end of the motion, continuous start latency and stop latency after pose
release / hand loss / pause.

    python -m skrib_ml.gesture_eval [--report docs/reports/gesture_eval_synthetic] [--reps 6]

SYNTHETIC: landmark streams come from skrib_worker.simulate. Numbers validate the logic and
expose trade-offs; they are NOT real-world accuracy. Real numbers need recorded sessions.
"""

from __future__ import annotations

import argparse
import json
import os
from dataclasses import dataclass, field
from typing import Any

import numpy as np

from skrib_worker.config import WorkerConfig
from skrib_worker.policy import GesturePolicy
from skrib_worker.recognizers.base import Hand, Observation
from skrib_worker.recognizers.kinematic import KinematicRecognizer
from skrib_worker.simulate import run_scenario

CONDITIONS = [(fps, dist, scale) for fps in (15.0, 30.0, 60.0) for dist, scale in (("near", 0.18), ("mid", 0.12), ("far", 0.07))]
DISCRETE_NAMES = ("swipe_left", "swipe_right", "select", "pause_toggle")
CONTINUOUS_NAMES = ("scroll", "pinch_pan")
# recognition / start latency match windows relative to the mark (ms)
WINDOW = {"swipe_left": (-300, 700), "swipe_right": (-300, 700), "select": (-200, 700), "pause_toggle": (-200, 900),
          "scroll_up": (-200, 1500), "scroll_down": (-200, 1500), "pinch_pan": (-200, 1500)}


@dataclass
class Mark:
    label: str  # expected activation label
    t: int  # reference time (end of motion for discrete, pose onset for continuous)
    release: int | None = None  # continuous: time the pose was released / hand lost
    release_kind: str = ""  # "pose" | "loss"


@dataclass
class Stream:
    family: str
    negative: bool
    frames: list[tuple[int, np.ndarray | None]]
    marks: list[Mark] = field(default_factory=list)


# ------------------------------------------------------------------ scenario building
def _s(style: dict, **kw) -> dict:
    d = {"scale": style["scale"], "noise": style["noise"], "dropout": style["dropout"], "fps": style["fps"], "jitter": style["jitter"]}
    d.update(kw)
    return d


def _swipe(rng, style, direction: int, pose: str, units: tuple[float, float] = (1.7, 3.0), ms: tuple[float, float] = (180, 380)) -> list[dict]:
    span = float(rng.uniform(*units)) * style["scale"] * (1 if direction > 0 else -1)
    span = float(np.clip(span, -0.7, 0.7))
    y = float(rng.uniform(0.35, 0.65))
    x0 = float(np.clip(0.5 - span / 2 + rng.normal(0, 0.03), 0.12, 0.88))
    x1 = float(np.clip(x0 + span, 0.05, 0.95))
    label = "swipe_right" if direction > 0 else "swipe_left"
    return [
        _s(style, type="hold", ms=float(rng.uniform(350, 700)), pose=pose, at=[x0, y]),
        _s(style, type="move", ms=float(rng.uniform(*ms)), pose=pose, to=[x1, y + float(rng.normal(0, 0.01))], mark=(label, "end")),
        _s(style, type="hold", ms=float(rng.uniform(400, 700)), pose=pose),
    ]


def positives(family: str, rng, style) -> list[dict]:
    a = [{"type": "absent", "ms": float(rng.uniform(200, 400))}]
    if family in ("swipe_left", "swipe_right"):
        d = -1 if family == "swipe_left" else 1
        return a + _swipe(rng, style, d, str(rng.choice(["open_palm", "relaxed", "relaxed3"])))
    if family in ("swipe_left_short", "swipe_right_short"):  # shorter, relaxed strokes (~12-15 cm)
        d = -1 if family.startswith("swipe_left") else 1
        return a + _swipe(rng, style, d, str(rng.choice(["relaxed", "relaxed3"])), units=(1.3, 1.7), ms=(160, 300))
    if family in ("scroll_up", "scroll_down"):
        d = 1 if family == "scroll_up" else -1
        y0 = float(rng.uniform(0.45, 0.55))
        return a + [
            _s(style, type="hold", ms=float(rng.uniform(250, 450)), pose="relaxed", at=[0.5, y0]),
            _s(style, type="hold", ms=200, pose="two_finger", mark=(family, "start")),
            _s(style, type="move", ms=float(rng.uniform(250, 450)), pose="two_finger", to=[0.5, y0 - d * 0.9 * style["scale"]]),
            _s(style, type="hold", ms=float(rng.uniform(500, 900)), pose="two_finger"),
            _s(style, type="hold", ms=500, pose="relaxed", release="pose"),
        ]
    if family == "scroll_hand_lost":
        return a + [
            _s(style, type="hold", ms=200, pose="two_finger", at=[0.5, 0.5], mark=("scroll_up", "start")),
            _s(style, type="move", ms=300, pose="two_finger", to=[0.5, 0.5 - 0.9 * style["scale"]]),
            _s(style, type="hold", ms=500, pose="two_finger"),
            {"type": "absent", "ms": 500, "release": "loss"},
        ]
    if family == "pinch_pan":
        dx, dy = rng.uniform(-1, 1, size=2)
        n = max(1e-6, float(np.hypot(dx, dy)))
        r = float(rng.uniform(0.8, 1.6)) * style["scale"]
        return a + [
            _s(style, type="hold", ms=float(rng.uniform(300, 500)), pose="relaxed", at=[0.5, 0.5]),
            _s(style, type="hold", ms=200, pose=str(rng.choice(["pinch", "pinch_closed"]))),
            _s(style, type="move", ms=float(rng.uniform(300, 600)), pose="pinch", to=[0.5 + dx / n * r, 0.5 + dy / n * r], mark=("pinch_pan", "start")),
            _s(style, type="hold", ms=300, pose="pinch"),
            _s(style, type="hold", ms=500, pose="relaxed", release="pose"),
        ]
    if family == "select":
        pose = str(rng.choice(["pinch", "pinch_closed"]))
        return a + [
            _s(style, type="hold", ms=float(rng.uniform(300, 500)), pose="relaxed", at=[float(rng.uniform(0.4, 0.6)), 0.5]),
            _s(style, type="hold", ms=float(rng.uniform(450, 800)), pose=pose),
            _s(style, type="hold", ms=600, pose=str(rng.choice(["relaxed", "open_palm"])), mark=("select", "start")),
        ]
    if family == "pause_toggle":
        return a + [
            _s(style, type="hold", ms=float(rng.uniform(1100, 1500)), pose="open_palm", at=[0.5, 0.5]),
            _s(style, type="hold", ms=70, pose="relaxed"),
            _s(style, type="hold", ms=600, pose=str(rng.choice(["fist", "fist_thumb"])), mark=("pause_toggle", "start")),
            _s(style, type="hold", ms=400, pose="relaxed"),
        ]
    raise ValueError(family)


POSITIVE_FAMILIES = ("swipe_left", "swipe_right", "swipe_left_short", "swipe_right_short", "scroll_up", "scroll_down",
                     "scroll_hand_lost", "pinch_pan", "select", "pause_toggle")


def negatives(family: str, rng, style) -> list[dict]:
    a = [{"type": "absent", "ms": 300}]
    if family == "idle":
        segs = list(a)
        for _ in range(4):
            segs.append(_s(style, type="wander", ms=float(rng.uniform(2000, 4000)), amp=float(rng.uniform(0.02, 0.06)),
                           pose=str(rng.choice(["other", "open_palm", "fist", "relaxed", "relaxed3", "fist_thumb", "pinch_closed"])),
                           at=[float(rng.uniform(0.35, 0.65)), float(rng.uniform(0.35, 0.65))]))
        return segs
    if family == "conversational":
        segs = list(a)
        for _ in range(4):
            segs.append(_s(style, type="talk", ms=float(rng.uniform(3000, 6000)), amp=float(rng.uniform(0.6, 1.0)) * style["scale"],
                           at=[float(rng.uniform(0.4, 0.6)), float(rng.uniform(0.45, 0.6))]))
            # natural pauses: hands come to rest open/relaxed, sometimes then close
            segs.append(_s(style, type="hold", ms=float(rng.uniform(300, 1200)), pose=str(rng.choice(["open_palm", "relaxed"]))))
            segs.append(_s(style, type="hold", ms=float(rng.uniform(200, 600)), pose=str(rng.choice(["relaxed", "fist", "relaxed3"]))))
        return segs
    if family == "typing":
        segs = list(a)
        for _ in range(4):
            segs.append(_s(style, type="typing", ms=float(rng.uniform(3000, 6000)), amp=float(rng.uniform(0.005, 0.015)) * style["scale"] / 0.12,
                           pose=str(rng.choice(["fist", "fist_thumb", "relaxed", "other", "pinch_closed"])),
                           at=[float(rng.uniform(0.3, 0.7)), float(rng.uniform(0.7, 0.85))], dropout=0.08))
            segs.append({"type": "absent", "ms": float(rng.uniform(200, 800))})
        return segs
    if family == "confusers":
        segs = list(a)
        sc = style["scale"]
        for kind in rng.permutation(["slow_horizontal", "fist_swipe", "point_swipe", "vertical", "entry", "exit", "pinch_tap",
                                     "palm_hold_no_grab", "brief_grab", "pan_then_release"]):
            if kind == "slow_horizontal":
                segs += _swipe(rng, style, int(rng.choice([-1, 1])), "open_palm", ms=(1100, 1700))
            elif kind == "fist_swipe":
                segs += _swipe(rng, style, int(rng.choice([-1, 1])), str(rng.choice(["fist", "fist_thumb"])))
            elif kind == "point_swipe":
                segs += _swipe(rng, style, int(rng.choice([-1, 1])), "point")
            elif kind == "vertical":
                segs += [_s(style, type="hold", ms=500, pose="open_palm", at=[0.5, 0.5 - 1.2 * sc]),
                         _s(style, type="move", ms=250, pose="open_palm", to=[0.5, 0.5 + 1.2 * sc]), _s(style, type="hold", ms=400, pose="open_palm")]
            elif kind == "entry":
                side = 0.97 if rng.random() < 0.5 else 0.03
                segs += [{"type": "absent", "ms": 400}, _s(style, type="move", ms=float(rng.uniform(250, 600)), pose="relaxed", at=[side, 0.55], to=[0.5, 0.55]),
                         _s(style, type="hold", ms=500, pose="relaxed")]
            elif kind == "exit":
                segs += [_s(style, type="hold", ms=500, pose="relaxed", at=[0.5, 0.55]),
                         _s(style, type="move", ms=float(rng.uniform(200, 400)), pose="relaxed", to=[1.1, 0.55]), {"type": "absent", "ms": 500}]
            elif kind == "pinch_tap":  # brief pinch, not held long enough to be a deliberate select
                segs += [_s(style, type="hold", ms=400, pose="relaxed", at=[0.5, 0.5]), _s(style, type="hold", ms=float(rng.uniform(80, 220)), pose="pinch"),
                         _s(style, type="hold", ms=500, pose="relaxed")]
            elif kind == "palm_hold_no_grab":  # still palm (e.g. before a swipe) without the closing grab
                segs += [_s(style, type="hold", ms=1500, pose="open_palm", at=[0.5, 0.5]), _s(style, type="hold", ms=600, pose="relaxed")]
            elif kind == "brief_grab":  # palm shown only briefly, then a fist
                segs += [_s(style, type="hold", ms=float(rng.uniform(200, 500)), pose="open_palm", at=[0.5, 0.5]), _s(style, type="hold", ms=600, pose="fist")]
            elif kind == "pan_then_release":  # a pan ends with a release: must NOT also select
                # the pan itself is legitimate (marked); only a select at the release would be false
                segs += [_s(style, type="hold", ms=400, pose="relaxed", at=[0.5, 0.5]), _s(style, type="hold", ms=500, pose="pinch"),
                         _s(style, type="move", ms=400, pose="pinch", to=[0.5 + 1.2 * sc, 0.5], mark=("pinch_pan", "start")),
                         _s(style, type="hold", ms=500, pose="relaxed", release="pose")]
            segs.append({"type": "absent", "ms": 300})
        return segs
    raise ValueError(family)


NEGATIVE_FAMILIES = ("idle", "conversational", "typing", "confusers")
# activations that are expected side effects of a positive family (not confusions)
ALLOWED_SIDE = {"pinch_pan": set(), "select": set()}


def build_stream(family: str, negative: bool, fps: float, scale: float, seed: int, reps: int) -> Stream:
    rng = np.random.default_rng(seed)
    style = {"scale": scale, "noise": 0.0025 * scale / 0.12 + 0.0015, "dropout": float(rng.uniform(0.0, 0.04)), "fps": fps,
             "jitter": float(rng.choice([0.05, 0.15, 0.25]))}
    segs: list[dict] = []
    if negative:
        segs = negatives(family, rng, style)
    else:
        for _ in range(reps):
            segs += positives(family, rng, style)
    frames: list[tuple[int, np.ndarray | None]] = []
    marks: list[Mark] = []
    prev, first_t, last_t = None, None, None
    pending: Mark | None = None

    def close(seg, t_first, t_last):
        nonlocal pending
        if seg is None:
            return
        m = seg.get("mark")
        if m:
            label, where = m
            mk = Mark(label, t_last if where == "end" else t_first)
            marks.append(mk)
            if label in ("scroll_up", "scroll_down", "pinch_pan"):
                pending = mk
        rel = seg.get("release")
        if rel and pending is not None:
            pending.release, pending.release_kind = t_first, rel
            pending = None

    for t, lm, seg in run_scenario(segs, fps=fps, seed=seed, start_ms=10_000):
        if seg is not prev:
            close(prev, first_t, last_t)
            prev, first_t = seg, t
        last_t = t
        frames.append((t, lm))
    close(prev, first_t, last_t)
    return Stream(family, negative, frames, marks)


# ------------------------------------------------------------------ running & scoring
@dataclass
class Activation:
    label: str
    t: int
    end: int | None = None  # continuous: end event time
    lat: dict | None = None
    zero_times: list = field(default_factory=list)  # continuous: times of value/delta-zero updates (visible stop)


def run_stream(stream: Stream, cfg: WorkerConfig, pause_at: int | None = None) -> list[Activation]:
    rec = KinematicRecognizer(cfg.kinematic, cfg.policy.sensitivity)
    pol = GesturePolicy(cfg.policy)
    acts: list[Activation] = []
    open_c: dict[str, Activation] = {}
    peak: dict[str, float] = {}
    for t, lm in stream.frames:
        if pause_at is not None and t >= pause_at and not pol.paused:
            for ev in pol.pause():
                if ev.phase == "end" and ev.gesture in open_c:
                    open_c.pop(ev.gesture).end = t
        hand = None if lm is None else Hand(lm, "right", 0.95)
        cands = rec.update(Observation(t, hand))
        for ev in pol.update(t, hand is not None, cands, getattr(rec, "last_speed", 0.0)):
            if ev.phase == "trigger":
                acts.append(Activation(ev.gesture, t, lat={"policy_ms": ev.policy_ms, **(ev.meta or {})}))
            elif ev.phase == "start":
                a = Activation(ev.gesture, t)
                acts.append(a)
                open_c[ev.gesture] = a
                peak[ev.gesture] = ev.value
            elif ev.phase == "update":
                if abs(ev.value) > abs(peak.get(ev.gesture, 0.0)):
                    peak[ev.gesture] = ev.value
                if ev.gesture in open_c and ev.value == 0.0 and ev.gesture == "scroll":
                    open_c[ev.gesture].zero_times.append(t)
            elif ev.phase == "end" and ev.gesture in open_c:
                a = open_c.pop(ev.gesture)
                a.end = t
                if a.label == "scroll":
                    a.label = "scroll_up" if peak.get("scroll", 0.0) > 0 else "scroll_down" if peak.get("scroll", 0.0) < 0 else "scroll_flat"
    for a in open_c.values():
        if a.label == "scroll":
            a.label = "scroll_up" if peak.get("scroll", 0.0) > 0 else "scroll_down"
    return acts


def score_stream(stream: Stream, acts: list[Activation]) -> dict[str, Any]:
    minutes = (stream.frames[-1][0] - stream.frames[0][0]) / 60000.0
    used: set[int] = set()
    hits, dups, rec_lat, stop_lat = 0, 0, [], []
    for m in stream.marks:
        lo, hi = WINDOW[m.label]
        hi_t = m.t + hi if m.release is None else max(m.t + hi, m.release)
        cands = [i for i, a in enumerate(acts) if a.label == m.label and m.t + lo <= a.t <= hi_t and i not in used]
        if not cands:
            continue
        hits += 1
        i = cands[0]
        used.add(i)
        dups += len(cands) - 1
        used.update(cands[1:])
        rec_lat.append(acts[i].t - m.t)
        if m.release is not None and acts[i].end is not None:
            stop_lat.append((m.release_kind, acts[i].end - m.release))
            zeros = [z for z in acts[i].zero_times if z >= m.release]
            vis = min([acts[i].end] + zeros)
            stop_lat.append(("visible_" + m.release_kind, vis - m.release))
    unmatched = [acts[i].label for i in range(len(acts)) if i not in used]
    return {"minutes": minutes, "expected": len(stream.marks), "hits": hits, "dups": dups, "rec_lat": rec_lat,
            "stop_lat": stop_lat, "unmatched": unmatched}


def _pct(v: list[float], q: float):
    return round(float(np.percentile(v, q)), 1) if v else None


def evaluate(reps: int = 6, seed: int = 7, cfg: WorkerConfig | None = None, conditions=CONDITIONS) -> dict[str, Any]:
    cfg = cfg or WorkerConfig()
    pos: dict[str, dict] = {}
    neg: dict[str, dict] = {}
    by_cond: dict[str, dict] = {}
    for ci, (fps, dist, scale) in enumerate(conditions):
        ckey = f"{int(fps)}fps/{dist}"
        cagg = {"expected": 0, "hits": 0, "dups": 0, "false": 0, "neg_minutes": 0.0}
        for fi, fam in enumerate(POSITIVE_FAMILIES):
            st = build_stream(fam, False, fps, scale, seed * 1000 + ci * 50 + fi, reps)
            r = score_stream(st, run_stream(st, cfg))
            g = pos.setdefault(fam, {"expected": 0, "hits": 0, "dups": 0, "confusions": {}, "rec_lat": [], "stop_lat": []})
            g["expected"] += r["expected"]
            g["hits"] += r["hits"]
            g["dups"] += r["dups"]
            g["rec_lat"] += r["rec_lat"]
            g["stop_lat"] += r["stop_lat"]
            for u in r["unmatched"]:
                g["confusions"][u] = g["confusions"].get(u, 0) + 1
            cagg["expected"] += r["expected"]
            cagg["hits"] += r["hits"]
            cagg["dups"] += r["dups"]
        for fi, fam in enumerate(NEGATIVE_FAMILIES):
            for k in range(2):
                st = build_stream(fam, True, fps, scale, seed * 1000 + ci * 50 + 20 + fi * 2 + k, reps)
                r = score_stream(st, run_stream(st, cfg))
                g = neg.setdefault(fam, {"minutes": 0.0, "false": {}, "total_false": 0})
                g["minutes"] += r["minutes"]
                for u in r["unmatched"]:
                    g["false"][u] = g["false"].get(u, 0) + 1
                g["total_false"] += len(r["unmatched"])
                cagg["false"] += len(r["unmatched"])
                cagg["neg_minutes"] += r["minutes"]
        by_cond[ckey] = {"recall": round(cagg["hits"] / cagg["expected"], 4) if cagg["expected"] else None, "dups": cagg["dups"],
                         "false_per_min": round(cagg["false"] / cagg["neg_minutes"], 3) if cagg["neg_minutes"] else None}
    # pause: stop latency of an active scroll when the app pauses the policy
    pause_stop = []
    for ci, (fps, dist, scale) in enumerate(conditions):
        st = build_stream("scroll_up", False, fps, scale, seed + 900 + ci, 1)
        m = st.marks[0]
        t_pause = m.t + 900
        for a in run_stream(st, cfg, pause_at=t_pause):
            if a.label.startswith("scroll") and a.end is not None:
                pause_stop.append(a.end - min(t for t, _ in st.frames if t >= t_pause))
    out_pos = {}
    for fam, g in pos.items():
        loss = [v for k, v in g["stop_lat"] if k == "loss"]
        rel = [v for k, v in g["stop_lat"] if k == "pose"]
        vis = [v for k, v in g["stop_lat"] if k.startswith("visible_")]
        out_pos[fam] = {"expected": g["expected"], "hits": g["hits"], "missed": g["expected"] - g["hits"], "duplicates": g["dups"],
                        "recall": round(g["hits"] / g["expected"], 4) if g["expected"] else None, "confusions": g["confusions"],
                        "latency_ms_p50": _pct(g["rec_lat"], 50), "latency_ms_p95": _pct(g["rec_lat"], 95),
                        "stop_release_ms_p50": _pct(rel, 50), "stop_release_ms_p95": _pct(rel, 95),
                        "stop_loss_ms_p50": _pct(loss, 50), "stop_loss_ms_p95": _pct(loss, 95),
                        "visible_stop_ms_p50": _pct(vis, 50), "visible_stop_ms_p95": _pct(vis, 95)}
    out_neg = {fam: {"minutes": round(g["minutes"], 2), "false_activations": g["total_false"],
                     "false_per_min": round(g["total_false"] / g["minutes"], 3) if g["minutes"] else None, "by_gesture": g["false"]}
               for fam, g in neg.items()}
    return {"synthetic": True, "positives": out_pos, "negatives": out_neg, "by_condition": by_cond,
            "pause_stop_ms_p50": _pct(pause_stop, 50), "pause_stop_ms_p95": _pct(pause_stop, 95),
            "conditions": [f"{int(f)}fps/{d} (hand scale {s})" for f, d, s in conditions]}


# Proposed acceptance targets (SYNTHETIC gate; real-camera targets in docs/GESTURES.md). Each entry:
# (description, getter(res) -> value, comparison, threshold). Short swipes are informational only:
# they sit below the default swipe_min_distance on purpose (raise sensitivity to accept them).
def _neg(res, fam, names_=None):
    a = res["negatives"][fam]
    n = sum(v for k, v in a["by_gesture"].items() if names_ is None or k in names_)
    return round(n / a["minutes"], 3) if a["minutes"] else 0.0


_DISC = DISCRETE_NAMES
TARGETS = [
    ("swipe_left recall", lambda r: r["positives"]["swipe_left"]["recall"], ">=", 0.90),
    ("swipe_right recall", lambda r: r["positives"]["swipe_right"]["recall"], ">=", 0.90),
    ("scroll_up / scroll_down recall (min)", lambda r: min(r["positives"]["scroll_up"]["recall"], r["positives"]["scroll_down"]["recall"]), ">=", 0.95),
    ("pinch_pan recall", lambda r: r["positives"]["pinch_pan"]["recall"], ">=", 0.90),
    ("select recall", lambda r: r["positives"]["select"]["recall"], ">=", 0.95),
    ("pause_toggle recall", lambda r: r["positives"]["pause_toggle"]["recall"], ">=", 0.85),
    ("duplicates (all positives)", lambda r: sum(a["duplicates"] for a in r["positives"].values()), "<=", 0),
    ("discrete false / min, idle", lambda r: _neg(r, "idle", _DISC), "<=", 0.25),
    ("discrete false / min, conversational", lambda r: _neg(r, "conversational", _DISC), "<=", 0.25),
    ("discrete false / min, typing", lambda r: _neg(r, "typing", _DISC), "<=", 0.25),
    ("any false / min, confusers", lambda r: _neg(r, "confusers"), "<=", 0.25),
    ("continuous false starts / min, idle", lambda r: _neg(r, "idle", CONTINUOUS_NAMES), "<=", 0.5),
    ("continuous false starts / min, conversational + typing", lambda r: max(_neg(r, "conversational", CONTINUOUS_NAMES), _neg(r, "typing", CONTINUOUS_NAMES)), "<=", 0.5),
    ("swipe latency p95 after stroke end (ms)", lambda r: max(r["positives"]["swipe_left"]["latency_ms_p95"], r["positives"]["swipe_right"]["latency_ms_p95"]), "<=", 100),
    ("select latency p95 after release onset (ms)", lambda r: r["positives"]["select"]["latency_ms_p95"], "<=", 150),
    ("scroll start p95 after pose onset (ms)", lambda r: max(r["positives"]["scroll_up"]["latency_ms_p95"], r["positives"]["scroll_down"]["latency_ms_p95"]), "<=", 250),
    ("pinch_pan start p95 after movement start (ms)", lambda r: r["positives"]["pinch_pan"]["latency_ms_p95"], "<=", 250),
    ("visible stop p95 after pose release (ms)", lambda r: max(r["positives"][f]["visible_stop_ms_p95"] for f in ("scroll_up", "scroll_down", "pinch_pan")), "<=", 120),
    ("end p95 after hand loss (ms)", lambda r: r["positives"]["scroll_hand_lost"]["stop_loss_ms_p95"], "<=", 200),
    ("stop p95 after app pause (ms)", lambda r: r["pause_stop_ms_p95"], "<=", 50),
]


def check_targets(res: dict[str, Any]) -> list[dict[str, Any]]:
    out = []
    for desc, get, op, thr in TARGETS:
        v = get(res)
        ok = v is not None and (v >= thr if op == ">=" else v <= thr)
        out.append({"target": desc, "value": v, "op": op, "threshold": thr, "pass": bool(ok)})
    return out


# Same evaluation (reps 4, seed 7) run with the recognizer as it was BEFORE this change (strict open
# palm swipes, frame-count holds, no pinch/pause gestures). Recorded 2026-12-24 from that run.
BASELINE_SAME_EVAL = {
    "swipe_left": "7/36", "swipe_right": "14/36", "swipe_left_short": "0/36", "swipe_right_short": "0/36",
    "scroll_up": "36/36 (+19 flat/duplicate scroll sessions)", "scroll_down": "33/36 (+15 flat)", "scroll_hand_lost": "35/36 (+17 flat)",
    "pinch_pan": "n/a (not implemented)", "select": "n/a", "pause_toggle": "n/a",
    "idle": "0.0 / min", "conversational": "0.438 / min (swipe_right 2, scroll 1)", "typing": "0.0 / min", "confusers": "0.0 / min",
}


def _f(v):
    return "-" if v is None else v


def report_markdown(res: dict[str, Any], title: str = "Gesture vocabulary evaluation", baseline: dict | None = None) -> str:
    L = [f"# {title}", "", "> **SYNTHETIC - logic validation only, not real-world accuracy.** Streams come from",
         "> `skrib_worker.simulate` (`python -m skrib_ml.gesture_eval`). Real rates need recorded sessions",
         "> (docs/REAL_CAMERA_CHECKS.md).", "", "Conditions: " + ", ".join(res["conditions"]) + ".", "",
         "## Positives", "",
         "| family | expected | hits | missed | dup | recall | other gestures fired | latency p50 / p95 ms | visible stop after release p50 / p95 | end after release p50 / p95 | end after hand loss p50 / p95 |",
         "|---|---|---|---|---|---|---|---|---|---|---|"]
    for fam, a in res["positives"].items():
        conf = ", ".join(f"{k}:{v}" for k, v in sorted(a["confusions"].items())) or "-"
        L.append(f"| {fam} | {a['expected']} | {a['hits']} | {a['missed']} | {a['duplicates']} | {a['recall']} | {conf} | "
                 f"{_f(a['latency_ms_p50'])} / {_f(a['latency_ms_p95'])} | {_f(a['visible_stop_ms_p50'])} / {_f(a['visible_stop_ms_p95'])} | "
                 f"{_f(a['stop_release_ms_p50'])} / {_f(a['stop_release_ms_p95'])} | {_f(a['stop_loss_ms_p50'])} / {_f(a['stop_loss_ms_p95'])} |")
    L += ["", "## Negatives (false activations)", "", "| set | minutes | false activations | false / min | by gesture |", "|---|---|---|---|---|"]
    for fam, a in res["negatives"].items():
        by = ", ".join(f"{k}:{v}" for k, v in sorted(a["by_gesture"].items())) or "-"
        L.append(f"| {fam} | {a['minutes']} | {a['false_activations']} | {a['false_per_min']} | {by} |")
    L += ["", "## By condition", "", "| condition | recall (all positives) | duplicates | false / min (all negatives) |", "|---|---|---|---|"]
    for c, a in res["by_condition"].items():
        L.append(f"| {c} | {a['recall']} | {a['dups']} | {a['false_per_min']} |")
    L += ["", f"Stop latency when the app pauses gesture control during a scroll: p50 {res['pause_stop_ms_p50']} ms, "
          f"p95 {res['pause_stop_ms_p95']} ms (the policy emits `end` synchronously on `pause`).", "",
          "Latency definitions: discrete gestures - publish time minus the end of the motion (end of the stroke;",
          "start of the release for `select`; first fist frame for `pause_toggle`). Continuous gestures - `start`",
          "minus pose onset (scroll) or minus movement start (pinch_pan). Stop - `end` minus the first frame after",
          "the pose was released or the hand disappeared. Simulated time only: excludes camera exposure/transfer,",
          "MediaPipe detection, IPC and UI rendering (see gesture_latency.md).", ""]
    tg = res.get("targets") or check_targets(res)
    L += ["## Targets (proposed, synthetic gate)", "", "| target | value | threshold | result |", "|---|---|---|---|"]
    for t in tg:
        L.append(f"| {t['target']} | {_f(t['value'])} | {t['op']} {t['threshold']} | {'PASS' if t['pass'] else '**FAIL**'} |")
    L += ["", "## Baseline: same evaluation, recognizer before this change (reps 4)", "", "| family / set | before |", "|---|---|"]
    for k, v in (baseline or BASELINE_SAME_EVAL).items():
        L.append(f"| {k} | {v} |")
    L.append("")
    return "\n".join(L)


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--reps", type=int, default=6)
    ap.add_argument("--seed", type=int, default=7)
    ap.add_argument("--report", default=None)
    ap.add_argument("--config", default=None, help="worker config JSON (to evaluate alternative thresholds)")
    args = ap.parse_args(argv)
    from skrib_worker import config as cfgmod

    cfg = cfgmod.load(args.config)
    res = evaluate(args.reps, args.seed, cfg)
    res["targets"] = check_targets(res)
    print(json.dumps({"positives": {k: {kk: v[kk] for kk in ("expected", "hits", "duplicates", "confusions", "latency_ms_p50", "latency_ms_p95", "stop_release_ms_p95", "stop_loss_ms_p95")} for k, v in res["positives"].items()},
                      "negatives": {k: {kk: v[kk] for kk in ("minutes", "false_per_min", "by_gesture")} for k, v in res["negatives"].items()},
                      "by_condition": res["by_condition"], "pause_stop_ms_p95": res["pause_stop_ms_p95"],
                      "targets_failed": [t["target"] for t in res["targets"] if not t["pass"]]}, indent=1))
    if args.report:
        os.makedirs(os.path.dirname(args.report) or ".", exist_ok=True)
        with open(args.report + ".json", "w", encoding="utf-8") as fh:
            json.dump(res, fh, indent=2)
        with open(args.report + ".md", "w", encoding="utf-8") as fh:
            fh.write(report_markdown(res))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
