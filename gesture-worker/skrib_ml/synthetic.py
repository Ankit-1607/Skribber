"""SYNTHETIC dataset generator - pipeline validation ONLY.

Produces the same on-disk format as the real recorder (manifest field ``synthetic: true``)
from skrib_worker.simulate, with per-session variation in speed, hand scale, noise, dropout
and position, and with negatives: idle wander, slow horizontal moves, fist / half-open
swipes, vertical swipes, hand entry/exit and two-finger scrolls.

Numbers obtained on this data say nothing about real-world accuracy.

    python -m skrib_ml.synthetic --root datasets/synthetic --sessions 8 --clips-per-class 30
"""

from __future__ import annotations

import argparse
import os
import shutil

import numpy as np

from skrib_worker.landmarks import POSE_FIST, POSE_OPEN, POSE_OTHER, POSE_POINT, POSE_TWO
from skrib_worker.simulate import run_scenario

from .clips import ClipBuffer, ClipWriter


def _session_style(rng: np.random.Generator) -> dict:
    return {
        "scale": float(rng.uniform(0.08, 0.16)),
        "noise": float(rng.uniform(0.002, 0.006)),
        "dropout": float(rng.uniform(0.0, 0.06)),
        "speed": float(rng.uniform(0.75, 1.35)),  # >1 = faster strokes
        "fps": float(rng.choice([24.0, 30.0, 30.0, 60.0])),
    }


def _seg(style: dict, **kw) -> dict:
    d = {"scale": style["scale"], "noise": style["noise"], "dropout": style["dropout"]}
    d.update(kw)
    return d


def swipe_segments(rng, style, direction: int, pose: str = POSE_OPEN, move_ms: float | None = None, dy: float = 0.0) -> list[dict]:
    y = float(rng.uniform(0.3, 0.7))
    span = float(rng.uniform(0.3, 0.5)) * (1 if direction > 0 else -1)
    x0 = float(np.clip(0.5 - span / 2 + rng.normal(0, 0.05), 0.15, 0.85))
    x1 = float(np.clip(x0 + span, 0.05, 0.95))
    ms = move_ms if move_ms is not None else float(rng.uniform(180, 380)) / style["speed"]
    return [
        _seg(style, type="hold", ms=float(rng.uniform(500, 900)), pose=pose, at=[x0, y]),
        _seg(style, type="move", ms=ms, pose=pose, to=[x1, float(np.clip(y + dy, 0.05, 0.95))], mark=None),
        _seg(style, type="hold", ms=float(rng.uniform(300, 700)), pose=pose),
    ]


def clip_segments(kind: str, rng, style) -> tuple[str, list[dict]]:
    """Return (label, segments) for a clip kind. Negatives are labelled 'idle'."""
    if kind == "swipe_left":
        return "swipe_left", swipe_segments(rng, style, -1)
    if kind == "swipe_right":
        return "swipe_right", swipe_segments(rng, style, 1)
    if kind in ("scroll_up", "scroll_down"):
        d = 1 if kind == "scroll_up" else -1
        y0 = float(rng.uniform(0.4, 0.6))
        return kind, [
            _seg(style, type="hold", ms=float(rng.uniform(300, 600)), pose=POSE_TWO, at=[float(rng.uniform(0.3, 0.7)), y0]),
            _seg(style, type="move", ms=float(rng.uniform(250, 500)), pose=POSE_TWO, to=[0.5, y0 - d * float(rng.uniform(0.12, 0.25))]),
            _seg(style, type="hold", ms=float(rng.uniform(800, 1400)), pose=POSE_TWO),
        ]
    if kind == "idle_wander":
        pose = str(rng.choice([POSE_OTHER, POSE_OPEN, POSE_FIST]))
        return "idle", [_seg(style, type="wander", ms=float(rng.uniform(1500, 2500)), pose=pose, amp=float(rng.uniform(0.02, 0.07)), at=[float(rng.uniform(0.3, 0.7)), float(rng.uniform(0.3, 0.7))])]
    if kind == "slow_horizontal":  # confuser: open palm moving slowly sideways
        d = int(rng.choice([-1, 1]))
        return "idle", swipe_segments(rng, style, d, move_ms=float(rng.uniform(1100, 1800)))
    if kind == "fist_swipe":  # confuser: fast stroke with a fist or pointing hand
        # NOTE: until 2.0 this confuser also used POSE_OTHER (index+middle+ring extended). Since
        # relaxed swipes accept a 3-finger relaxed hand by design, that pose is a POSITIVE now.
        d = int(rng.choice([-1, 1]))
        return "idle", swipe_segments(rng, style, d, pose=str(rng.choice([POSE_FIST, POSE_POINT])))
    if kind == "vertical_swipe":  # confuser: fast vertical open-palm stroke
        x = float(rng.uniform(0.3, 0.7))
        y0, y1 = (0.25, 0.75) if rng.random() < 0.5 else (0.75, 0.25)
        return "idle", [
            _seg(style, type="hold", ms=600, pose=POSE_OPEN, at=[x, y0]),
            _seg(style, type="move", ms=float(rng.uniform(200, 350)), pose=POSE_OPEN, to=[x + float(rng.normal(0, 0.03)), y1]),
            _seg(style, type="hold", ms=500, pose=POSE_OPEN),
        ]
    if kind == "hand_entry":  # hand enters from a side and stops / leaves
        side = 0.97 if rng.random() < 0.5 else 0.03
        return "idle", [
            {"type": "absent", "ms": float(rng.uniform(300, 600))},
            _seg(style, type="move", ms=float(rng.uniform(500, 900)), pose=POSE_OTHER, at=[side, 0.6], to=[0.5, 0.55]),
            _seg(style, type="hold", ms=600, pose=POSE_OTHER),
            {"type": "absent", "ms": 300},
        ]
    raise ValueError(kind)


CLIP_KINDS = ("swipe_left", "swipe_right", "scroll_up", "scroll_down", "idle_wander", "slow_horizontal", "fist_swipe", "vertical_swipe", "hand_entry")


def render(segments: list[dict], fps: float, seed: int) -> ClipBuffer:
    buf = ClipBuffer()
    for t, lm, _ in run_scenario(segments, fps=fps, seed=seed, start_ms=10_000):
        buf.add(t, lm, "right" if lm is not None else "none", 0.95 if lm is not None else 0.0)
    return buf


def generate(root: str, sessions: int = 8, clips_per_class: int = 30, seed: int = 0, participants: int | None = None, clean: bool = True) -> int:
    if clean and os.path.isdir(root):
        shutil.rmtree(root)
    os.makedirs(root, exist_ok=True)
    participants = participants or sessions
    total = 0
    for s in range(sessions):
        rng = np.random.default_rng(seed * 1000 + s)
        style = _session_style(rng)
        writer = ClipWriter(root, f"syn-s{s:02d}", f"syn-p{s % participants:02d}",
                            capture={"camera_index": -1, "resolution": [640, 480], "mirror": True, "style": style}, synthetic=True)
        for kind in CLIP_KINDS:
            n = clips_per_class if not kind.startswith(("slow", "fist", "vertical", "hand")) else max(1, clips_per_class // 2)
            for i in range(n):
                label, segs = clip_segments(kind, rng, style)
                buf = render(segs, style["fps"], seed=int(rng.integers(0, 2**31)))
                writer.write(label, buf, notes=f"synthetic:{kind}", clip_id=f"{kind}-{i:03d}", extra={"kind": kind})
                total += 1
    return total


def continuous_session(rng: np.random.Generator, style: dict, n_gestures: int = 12) -> list[dict]:
    """Long mixed scenario with 'mark' keys on the segments that complete a gesture."""
    segs: list[dict] = []
    for _ in range(n_gestures):
        segs.append(_seg(style, type="wander", ms=float(rng.uniform(1500, 4000)), pose=str(rng.choice([POSE_OTHER, POSE_FIST, POSE_OPEN])), amp=0.04, at=[0.5, 0.55]))
        kind = str(rng.choice(["swipe_left", "swipe_right", "scroll_up", "scroll_down", "slow_horizontal", "fist_swipe", "vertical_swipe", "hand_entry"]))
        label, gsegs = clip_segments(kind, rng, style)
        for i, g in enumerate(gsegs):
            g = dict(g)
            g.pop("mark", None)
            if label != "idle" and i == 1:  # segment 1 is the stroke / scroll move
                g["mark"] = label
            segs.append(g)
        segs.append({"type": "absent", "ms": float(rng.uniform(200, 800))})
    return segs


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--root", default="datasets/synthetic")
    ap.add_argument("--sessions", type=int, default=8)
    ap.add_argument("--clips-per-class", type=int, default=30)
    ap.add_argument("--seed", type=int, default=0)
    args = ap.parse_args(argv)
    n = generate(args.root, args.sessions, args.clips_per_class, args.seed)
    print(f"SYNTHETIC dataset: wrote {n} clips to {args.root}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
