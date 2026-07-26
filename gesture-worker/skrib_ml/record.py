"""Camera sequence recorder (local only - nothing is uploaded).

Usage::

    python -m skrib_ml.record --root datasets/real --participant p01 [--session s01]
        [--clip-seconds 2.0] [--camera 0] [--no-mirror]

Keys in the preview window:
    1..5   select label: 1 swipe_left  2 swipe_right  3 scroll_up  4 scroll_down  5 idle
    SPACE  record one clip of --clip-seconds for the selected label (1 s countdown)
    c      start/stop a CONTINUOUS session; while running, press 1..4 at the END of each
           gesture you perform to mark it (written to events.jsonl for streaming eval)
    n      cycle the on-screen guidance for negative / hard examples
    q/ESC  quit

Only landmarks, timestamps, handedness and scores are stored - never camera images.
Record idle and confusing movements too (see GUIDANCE); a model trained only on clean
demonstrations will fire on everyday motion.
"""

from __future__ import annotations

import argparse
import time
from datetime import datetime

from .clips import ClipBuffer, ClipWriter

LABEL_KEYS = {ord("1"): "swipe_left", ord("2"): "swipe_right", ord("3"): "scroll_up", ord("4"): "scroll_down", ord("5"): "idle"}
GUIDANCE = [
    "idle: rest your hand in view, type, reach for a mug, scratch your face",
    "ordinary movement: wave slowly, adjust glasses, move hand across without open palm",
    "hand entry/exit: bring hand into and out of frame from each side",
    "partial tracking: hand at frame edge, partly occluded, turned sideways",
    "confusers: slow horizontal moves, fist swipes, half-open palm swipes, vertical swipes",
]


def _now_ms() -> int:
    return time.monotonic_ns() // 1_000_000


def main(argv: list[str] | None = None) -> int:  # pragma: no cover - requires a camera
    import cv2

    from skrib_worker.config import TrackerConfig
    from skrib_worker.tracker import HandTracker, select_hand

    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--root", default="datasets/real")
    ap.add_argument("--participant", required=True)
    ap.add_argument("--session", default=None)
    ap.add_argument("--clip-seconds", type=float, default=2.0)
    ap.add_argument("--camera", type=int, default=0)
    ap.add_argument("--width", type=int, default=640)
    ap.add_argument("--height", type=int, default=480)
    ap.add_argument("--no-mirror", action="store_true")
    ap.add_argument("--notes", default="")
    args = ap.parse_args(argv)

    mirror = not args.no_mirror
    session = args.session or datetime.now().strftime("s%Y%m%d-%H%M%S")
    cap = cv2.VideoCapture(args.camera)
    if not cap.isOpened():
        print(f"cannot open camera {args.camera}")
        return 1
    cap.set(cv2.CAP_PROP_FRAME_WIDTH, args.width)
    cap.set(cv2.CAP_PROP_FRAME_HEIGHT, args.height)
    res = [int(cap.get(cv2.CAP_PROP_FRAME_WIDTH)), int(cap.get(cv2.CAP_PROP_FRAME_HEIGHT))]
    tracker = HandTracker(TrackerConfig(), mirror)
    writer = ClipWriter(args.root, session, args.participant, capture={"camera_index": args.camera, "resolution": res, "mirror": mirror})

    label = "swipe_left"
    guide = 0
    recording: ClipBuffer | None = None
    rec_label = label
    rec_until = 0
    countdown_until = 0
    continuous: ClipBuffer | None = None
    cont_id = ""
    cont_events: list[dict] = []
    saved = 0
    try:
        while True:
            ok, frame = cap.read()
            t = _now_ms()
            if not ok:
                continue
            hands = tracker.detect(frame, t)
            hand = select_hand(hands, "any", None, 0.5)
            lm = None if hand is None else hand.landmarks
            for buf in (recording, continuous):
                if buf is not None:
                    buf.add(t, lm, hand.handedness if hand else "none", hand.score if hand else 0.0)
            if countdown_until and t >= countdown_until:
                countdown_until = 0
                recording, rec_label, rec_until = ClipBuffer(), label, t + int(args.clip_seconds * 1000)
            if recording is not None and t >= rec_until:
                writer.write(rec_label, recording, notes=args.notes)
                saved += 1
                recording = None

            view = cv2.flip(frame, 1) if mirror else frame
            h, w = view.shape[:2]
            if lm is not None:
                for x, y, _ in lm:
                    cv2.circle(view, (int(x * w), int(y * h)), 3, (0, 200, 0), -1)
            status = f"label={label}  saved={saved}  session={session}"
            if countdown_until:
                status = "GET READY..."
            elif recording is not None:
                status = f"RECORDING {rec_label}"
            elif continuous is not None:
                status = f"CONTINUOUS ({len(cont_events)} marks) - press 1..4 after each gesture"
            cv2.putText(view, status, (10, 25), cv2.FONT_HERSHEY_SIMPLEX, 0.6, (0, 255, 255), 2)
            cv2.putText(view, GUIDANCE[guide], (10, h - 15), cv2.FONT_HERSHEY_SIMPLEX, 0.45, (255, 255, 255), 1)
            cv2.imshow("Skrib recorder (local only)", view)
            key = cv2.waitKey(1) & 0xFF
            if key in (ord("q"), 27):
                break
            if key in LABEL_KEYS:
                if continuous is not None and LABEL_KEYS[key] != "idle":
                    cont_events.append({"clip_id": cont_id, "t_ms": t, "label": LABEL_KEYS[key]})
                else:
                    label = LABEL_KEYS[key]
            elif key == ord(" ") and recording is None and continuous is None:
                countdown_until = t + 1000
            elif key == ord("n"):
                guide = (guide + 1) % len(GUIDANCE)
            elif key == ord("c") and recording is None:
                if continuous is None:
                    continuous, cont_id, cont_events = ClipBuffer(), f"continuous-{int(time.time())}", []
                else:
                    writer.write("continuous", continuous, notes=args.notes, clip_id=cont_id)
                    writer.write_events(cont_events)
                    saved += 1
                    continuous = None
    finally:
        if continuous is not None and len(continuous) > 1:
            writer.write("continuous", continuous, notes=args.notes, clip_id=cont_id)
            writer.write_events(cont_events)
        cap.release()
        tracker.close()
        cv2.destroyAllWindows()
    print(f"saved {saved} clips to {args.root}/{session}")
    return 0


if __name__ == "__main__":  # pragma: no cover
    raise SystemExit(main())
