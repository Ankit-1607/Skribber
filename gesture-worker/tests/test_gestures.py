"""Tests for the extended gesture vocabulary: relaxed swipes, pinch_pan, select, pause_toggle,
time-based holds, frame-rate invariance, latency fields and the ambiguity matrix (SYNTHETIC)."""

from __future__ import annotations

import json
import os
import subprocess
import sys

import numpy as np
import pytest

from skrib_ml import gesture_eval as ge
from skrib_worker.config import ConfigError, WorkerConfig, from_dict
from skrib_worker.landmarks import POSE_FIST, POSE_OPEN, POSE_PINCH, POSE_POINT, POSE_RELAXED, POSE_TWO, hand_state
from skrib_worker.policy import GesturePolicy
from skrib_worker.recognizers import create
from skrib_worker.recognizers.base import CONTINUOUS, Candidate, Hand, Observation
from skrib_worker.recognizers.kinematic import KinematicRecognizer
from skrib_worker.simulate import BUILTIN, hand_template, run_scenario

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def run(segs, cfg: WorkerConfig | None = None, fps: float = 30.0, seed: int = 1, pause_at: int | None = None):
    cfg = cfg or WorkerConfig()
    segs = BUILTIN[segs] if isinstance(segs, str) else segs
    rec = create(cfg)
    pol = GesturePolicy(cfg.policy)
    events = []
    for t, lm, _ in run_scenario(segs, fps=fps, seed=seed):
        if pause_at is not None and t >= pause_at and not pol.paused:
            pol.pause()
        hand = Hand(lm, "right", 0.9) if lm is not None else None
        events += [(t, e) for e in pol.update(t, hand is not None, rec.update(Observation(t, hand)), rec.last_speed)]
    return events


def names(events, phase=None):
    return [e.gesture for _, e in events if phase is None or e.phase == phase]


def S(**kw):
    d = {"scale": 0.12, "noise": 0.002, "dropout": 0.0}
    d.update(kw)
    return d


def swipe(direction=1, pose="relaxed", units=2.2, ms=260, fps=None, scale=0.12):
    x0 = 0.5 - direction * units * scale / 2
    extra = {"fps": fps} if fps else {}
    return [S(type="hold", ms=500, pose=pose, at=[x0, 0.5], scale=scale, **extra),
            S(type="move", ms=ms, pose=pose, to=[x0 + direction * units * scale, 0.5], scale=scale, **extra),
            S(type="hold", ms=600, pose=pose, scale=scale, **extra)]


def pinch_hold(ms, pose="pinch", move_to=None):
    segs = [S(type="hold", ms=400, pose="relaxed", at=[0.5, 0.5]), S(type="hold", ms=ms, pose=pose)]
    if move_to:
        segs.append(S(type="move", ms=400, pose="pinch", to=move_to))
        segs.append(S(type="hold", ms=300, pose="pinch"))
    segs.append(S(type="hold", ms=600, pose="relaxed"))
    return segs


# ------------------------------------------------------------------ poses
@pytest.mark.parametrize("pose,expected", [
    ("open_palm", POSE_OPEN), ("relaxed", POSE_RELAXED), ("relaxed3", POSE_RELAXED), ("pinch", POSE_PINCH),
    ("pinch_closed", POSE_PINCH), ("fist", POSE_FIST), ("fist_thumb", POSE_FIST), ("two_finger", POSE_TWO), ("point", POSE_POINT),
])
def test_hand_state_poses(pose, expected):
    assert hand_state(hand_template(pose)) == expected


def test_pinch_hysteresis_keeps_pinch_while_slightly_open():
    lm = hand_template("pinch")
    # open the thumb a little: beyond pinch_on but within pinch_off
    tip = lm[4, :2].copy()
    d = lm[8, :2] - tip
    lm2 = lm.copy()
    from skrib_worker.landmarks import hand_scale, pinch_distance
    target = 0.45 * hand_scale(lm)
    cur = pinch_distance(lm) * hand_scale(lm)
    if cur > 0:
        lm2[4, :2] = lm[8, :2] - d / max(1e-6, float((d ** 2).sum() ** 0.5)) * target
    assert hand_state(lm2, was_pinching=False) != POSE_PINCH
    assert hand_state(lm2, was_pinching=True) == POSE_PINCH


# ------------------------------------------------------------------ swipes
@pytest.mark.parametrize("pose", ["open_palm", "relaxed", "relaxed3"])
@pytest.mark.parametrize("direction", [1, -1])
def test_relaxed_swipe_positive(pose, direction):
    ev = run([{"type": "absent", "ms": 300}] + swipe(direction, pose))
    expected = "swipe_right" if direction > 0 else "swipe_left"
    assert names(ev, "trigger") == [expected]


@pytest.mark.parametrize("fps", [15.0, 30.0, 60.0])
@pytest.mark.parametrize("scale", [0.07, 0.12, 0.18])
def test_swipe_fps_and_distance_invariance(fps, scale):
    ev = run([{"type": "absent", "ms": 300}] + swipe(1, "relaxed", scale=scale), fps=fps)
    assert names(ev, "trigger") == ["swipe_right"]


def test_relaxed_swipe_disabled_by_config():
    cfg = from_dict({"kinematic": {"relaxed_swipe": False}})
    assert names(run(swipe(1, "relaxed3"), cfg), "trigger") == []


def test_fist_and_point_moves_do_not_swipe():
    for pose in ("fist", "point"):
        assert names(run(swipe(1, pose)), "trigger") == []


def test_tracking_jump_is_rejected():
    # hand teleports 2.5 hand units within one frame (re-detection on another object)
    segs = [S(type="hold", ms=600, pose="open_palm", at=[0.35, 0.5]),
            S(type="move", ms=1, pose="open_palm", to=[0.65, 0.5]),
            S(type="hold", ms=600, pose="open_palm")]
    assert names(run(segs), "trigger") == []


def test_return_stroke_does_not_fire_opposite_swipe():
    # natural return right after the stroke (within return_suppress_ms)
    segs = swipe(1, "open_palm")[:2] + [S(type="hold", ms=120, pose="open_palm"),
                                        S(type="move", ms=400, pose="relaxed", to=[0.37, 0.5]), S(type="hold", ms=600, pose="relaxed")]
    assert names(run(segs), "trigger") == ["swipe_right"]


@pytest.mark.parametrize("direction", [-1, 1])
@pytest.mark.parametrize("fps", [15.0, 30.0])
def test_swipe_counts_when_hand_immediately_returns(direction, fps):
    start = 0.5 - direction * 2.2 * 0.12 / 2
    segs = swipe(direction, "open_palm")[:2] + [
        S(type="move", ms=80, pose="open_palm", to=[start, 0.5]),
        S(type="hold", ms=600, pose="open_palm"),
    ]
    assert names(run(segs, fps=fps), "trigger") == ["swipe_right" if direction > 0 else "swipe_left"]


@pytest.mark.parametrize("direction", [-1, 1])
def test_scroll_does_not_reverse_when_pose_flickers_and_hand_recenters(direction):
    active_y = 0.5 - direction * 0.14
    segs = [
        S(type="hold", ms=350, pose="two_finger", at=[0.5, 0.5]),
        S(type="move", ms=300, pose="two_finger", to=[0.5, active_y]),
        S(type="hold", ms=300, pose="two_finger"),
        S(type="hold", ms=30, pose="point"),
        S(type="move", ms=300, pose="two_finger", to=[0.5, 0.5]),
    ]
    values = [e.value * direction for _, e in run(segs) if e.gesture == "scroll" and e.phase == "update"]
    assert any(value > 0.2 for value in values)
    assert all(value >= 0 for value in values)


def run_camera_mode(frames, handedness, rotation):
    cfg = from_dict({"kinematic": {"finger_motion": True},
                     "policy": {"rules": {"scroll": {"min_frames": 1, "min_ms": 0}}}})
    rec = KinematicRecognizer(cfg.kinematic)
    policy = GesturePolicy(cfg.policy)
    events = []
    for t, lm in frames:
        hand = None
        if lm is not None:
            wrist = lm[0].copy()
            local = lm - wrist
            if handedness == "left":
                local[:, 0] *= -1
            hand = Hand(local @ rotation.T + wrist, handedness, 0.9)
        events += [(t, e) for e in policy.update(t, hand is not None, rec.update(Observation(t, hand)), rec.last_speed)]
    return events


def run_tilted(segs, handedness, fps, rotation):
    frames = ((t, lm) for t, lm, _ in run_scenario(segs, fps=fps, seed=3))
    return run_camera_mode(frames, handedness, rotation)


def finger_frames(gestures, total_ms, fps, fingers=(7, 8), gone=()):
    """Open palm held still; each (t0, direction, flick_ms, hold_ms, return_ms) moves the fingertips
    (landmarks ``fingers``) by 0.068 frame units (~0.57 hand units) and back. ``gone``: (t0, t1)
    ranges without a hand."""
    frames = []
    for t, lm, _ in run_scenario([S(type="hold", ms=total_ms, pose="open_palm")], fps=fps, seed=3):
        if any(a <= t < b for a, b in gone):
            frames.append((t, None))
            continue
        for g in gestures:
            t0, direction, flick, hold, back = g[:5]
            moved = g[5] if len(g) > 5 else fingers
            if t0 <= t < t0 + flick + hold + back + 1:
                travel = np.interp(t - t0, [0, flick, flick + hold, flick + hold + back], [0, .068, .068, 0])
                lm[list(moved), 1] += direction * travel
        frames.append((t, lm))
    return frames


def scrolling(events):
    """(t, value) intervals of active scrolling as the app sees them: start/update with a value
    scrolls, value 0 or end stops."""
    spans, cur = [], None
    for t, e in events:
        if e.gesture != "scroll":
            continue
        if e.phase in ("start", "update") and e.value:
            if cur is None:
                cur = [t, None, e.value]
            elif np.sign(e.value) != np.sign(cur[2]):
                spans.append(tuple(cur[:1] + [t] + cur[2:]))
                cur = [t, None, e.value]
        elif cur is not None:
            cur[1] = t
            spans.append(tuple(cur))
            cur = None
    if cur is not None:
        spans.append(tuple(cur))
    return spans


@pytest.mark.parametrize("direction", [-1, 1])
@pytest.mark.parametrize("fps", [15, 30])
def test_pose_controls_scroll_with_hand_displacement_and_stop_at_center(direction, fps):
    cfg = from_dict({"recognizer": {"kind": "pose_controls"}})
    center = [0.5, 0.5]
    moved = [0.5, 0.5 - direction * 0.12]
    segs = [S(type="hold", ms=400, pose="two_finger", at=center),
            S(type="move", ms=550, pose="two_finger", to=moved),
            S(type="hold", ms=700, pose="two_finger"),
            S(type="move", ms=400, pose="two_finger", to=center),
            S(type="hold", ms=350, pose="two_finger")]
    events = run(segs, cfg, fps)
    spans = scrolling(events)
    assert len(spans) == 1, spans
    start, stop, value = spans[0]
    assert 400 < start < 1050 and stop is not None and 1650 <= stop <= 2050, spans
    assert np.sign(value) == direction
    assert not names(events, "trigger")


@pytest.mark.parametrize("direction", [-1, 1])
def test_pose_controls_point_and_slide_once_without_fast_swipe(direction):
    cfg = from_dict({"recognizer": {"kind": "pose_controls"}})
    center = [0.5, 0.5]
    segs = [S(type="hold", ms=400, pose="point", at=center),
            S(type="move", ms=900, pose="point", to=[0.5 + direction * 0.16, 0.5]),
            S(type="hold", ms=900, pose="point"),
            S(type="move", ms=900, pose="point", to=[0.5 - direction * 0.16, 0.5]),
            S(type="hold", ms=400, pose="open_palm")]
    events = run(segs, cfg)
    assert names(events, "trigger") == ["swipe_left" if direction > 0 else "swipe_right"]
    assert not scrolling(events)


def test_pose_controls_neither_flick_nor_open_palm_swipe_navigates():
    cfg = from_dict({"recognizer": {"kind": "pose_controls"}})
    assert not names(run(swipe(), cfg), "trigger")
    rec = create(cfg)
    assert all(not rec.update(Observation(t, Hand(lm, "right", 0.9)))
               for t, lm in finger_frames([(300, -1, 120, 600, 250)], 1800, 30))


def test_pose_controls_stop_on_tracking_loss_without_resuming_at_displaced_position():
    cfg = from_dict({"recognizer": {"kind": "pose_controls"}})
    moved = [0.5, 0.62]
    segs = [S(type="hold", ms=400, pose="two_finger", at=[0.5, 0.5]),
            S(type="move", ms=450, pose="two_finger", to=moved),
            S(type="hold", ms=400, pose="two_finger"),
            S(type="absent", ms=300),
            S(type="hold", ms=700, pose="two_finger", at=moved)]
    spans = scrolling(run(segs, cfg))
    assert len(spans) == 1 and spans[0][1] is not None and 1220 <= spans[0][1] <= 1310, spans


@pytest.mark.parametrize("handedness", ["left", "right"])
@pytest.mark.parametrize("fps", [15, 30, 60])
@pytest.mark.parametrize("direction", [-1, 1])
def test_finger_flick_and_hold_scrolls_until_return_and_repeats(handedness, fps, direction):
    # flick, hold ~0.9 s, come back; twice (index finger, then three fingers) without losing the hand
    first = (300, direction, 120, 900, 300)
    second = (2100, direction, 120, 900, 300, (11, 12, 15, 16, 19, 20))
    events = run_camera_mode(finger_frames([first, second], 3800, fps), handedness, np.eye(3))
    spans = scrolling(events)
    assert len(spans) == 2, spans
    for (t_start, t_stop, value), (t0, _, flick, hold, back, *_) in zip(spans, [first, second]):
        # flick up (fingertips move up the image, direction -1) scrolls down (negative value)
        assert np.sign(value) == direction and abs(value) >= 0.45
        assert t0 < t_start <= t0 + flick + 150  # starts during / right after the flick
        assert t_stop is not None
        assert t_stop >= t0 + flick + hold  # kept scrolling through the whole hold
        assert t_stop <= t0 + flick + hold + back  # stopped while coming back, not after
    assert names(events, "trigger") == []


@pytest.mark.parametrize("fps", [15, 30, 60])
@pytest.mark.parametrize("direction", [-1, 1])
def test_fast_return_stops_without_reversing(fps, direction):
    events = run_camera_mode(finger_frames([(300, direction, 120, 600, 90)], 1800, fps), "right", np.eye(3))
    spans = scrolling(events)
    assert len(spans) == 1 and np.sign(spans[0][2]) == direction, spans
    assert spans[0][1] is not None and spans[0][1] <= 300 + 120 + 600 + 90 + 70


@pytest.mark.parametrize("direction", [-1, 1])
def test_partial_return_then_new_opposite_flick_without_leaving_view(direction):
    frames = finger_frames([], 2400, 30, fingers=(19, 20))
    for t, lm in frames:
        travel = np.interp(t, [300, 420, 900, 1080, 1500, 1620, 2050, 2250],
                           [0, .085, .085, .040, .040, -.045, -.045, .040])
        lm[[19, 20], 1] += direction * travel
    spans = scrolling(run_camera_mode(frames, "right", np.eye(3)))
    assert len(spans) == 2, spans
    first, second = spans
    assert first[1] is not None and 900 <= first[1] <= 1200
    assert 1500 <= second[0] <= 1710
    assert [np.sign(span[2]) for span in spans] == [direction, -direction]


def test_next_note_uses_furthest_point_when_swipe_eases_back():
    segs = swipe(1, "relaxed", units=1.7, ms=300)
    segs[2:2] = [S(type="move", ms=110, pose="relaxed", to=[segs[1]["to"][0] - .040, 0.5])]
    events = run_tilted(segs, "right", 15, np.eye(3))
    assert names(events, "trigger") == ["swipe_left"]


@pytest.mark.parametrize("direction", [-1, 1])
def test_hold_stops_on_hand_loss_and_returning_hand_does_not_scroll(direction):
    # hand leaves during the hold and comes back with the fingers still displaced
    frames = finger_frames([(300, direction, 120, 1600, 300)], 2600, 30, gone=[(800, 1100)])
    events = run_camera_mode(frames, "right", np.eye(3))
    spans = scrolling(events)
    assert len(spans) == 1 and spans[0][1] is not None and 800 <= spans[0][1] <= 800 + 40, spans
    assert any(e.gesture == "scroll" and e.phase == "end" for _, e in events)


def test_scroll_stops_on_pause_and_does_not_resume_by_itself():
    cfg = from_dict({"kinematic": {"finger_motion": True}, "policy": {"rules": {"scroll": {"min_frames": 1, "min_ms": 0}}}})
    rec = KinematicRecognizer(cfg.kinematic)
    policy = GesturePolicy(cfg.policy)
    events, paused, resumed = [], False, False
    for t, lm in finger_frames([(300, -1, 120, 1500, 300)], 2400, 30):
        if t >= 700 and not paused:  # the user presses F8 / the app sends "pause", then "resume" a bit later
            paused = True
            rec.stop_scroll("paused")
            events += [(t, e) for e in policy.pause()]
        if t >= 1000 and not resumed:
            resumed = True
            rec.stop_scroll("resumed")
            policy.resume()
        events += [(t, e) for e in policy.update(t, True, rec.update(Observation(t, Hand(lm, "right", 0.9))), rec.last_speed)]
    spans = scrolling(events)
    assert len(spans) == 1 and spans[0][1] is not None and spans[0][1] < 740, spans


def test_long_hold_keeps_scrolling():
    events = run_camera_mode(finger_frames([(300, 1, 120, 4000, 300)], 5200, 30), "right", np.eye(3))
    spans = scrolling(events)
    assert len(spans) == 1 and spans[0][1] >= 300 + 120 + 4000, spans


@pytest.mark.parametrize("direction", [-1, 1])
def test_swipe_works_after_scroll_release(direction):
    frames = finger_frames([(300, direction, 120, 500, 300)], 1700, 30)
    tail = [(t + 1700, lm) for t, lm, _ in run_scenario(swipe(-1), fps=30, seed=4)]
    events = run_camera_mode(frames + tail, "right", np.eye(3))
    assert len(scrolling(events)) == 1
    assert names(events, "trigger") == ["swipe_right"]  # right-to-left hand movement -> swipe_right


@pytest.mark.parametrize("handedness", ["left", "right"])
@pytest.mark.parametrize("fps", [15, 30, 60])
@pytest.mark.parametrize("motion", [-1, 1])
def test_relaxed_camera_swipe_does_not_depend_on_palm_facing(handedness, fps, motion):
    ang = motion * np.deg2rad(65)
    c, s = np.cos(ang), np.sin(ang)
    rotation = np.array([[c, 0, s], [0, 1, 0], [-s, 0, c]])
    segs = swipe(motion, "relaxed", units=2.6)
    for facing in (rotation, rotation.T, np.eye(3)):
        events = run_tilted(segs, handedness, fps, facing)
        assert names(events) == ["swipe_left" if motion > 0 else "swipe_right"]


@pytest.mark.parametrize("direction", [-1, 1])
@pytest.mark.parametrize("axis", ["pitch", "roll"])
def test_tilted_finger_flick_holds_and_stops_without_reversing(axis, direction):
    a = np.deg2rad(70)
    c, s = np.cos(a), np.sin(a)
    rotation = (np.array([[1, 0, 0], [0, c, -s], [0, s, c]]) if axis == "pitch"
                else np.array([[c, -s, 0], [s, c, 0], [0, 0, 1]]))
    frames = finger_frames([(300, direction, 120, 600, 250)], 1800, 30)
    spans = scrolling(run_camera_mode(frames, "right", rotation))
    assert len(spans) == 1, spans
    start, stop, value = spans[0]
    assert start <= 570 and 1020 <= stop <= 1270
    assert np.sign(value) == direction


@pytest.mark.parametrize("direction", [-1, 1])
def test_sideways_palm_scroll_follows_fingertip_vertical_direction(direction):
    a = np.deg2rad(80)
    c, s = np.cos(a), np.sin(a)
    roll = np.array([[c, -s, 0], [s, c, 0], [0, 0, 1]])
    frames = finger_frames([(300, -direction, 120, 600, 250)], 1800, 30, fingers=(19, 20))
    for t, lm in frames:
        # The flick follows the palm but arcs to the opposite side of screen vertical.
        travel = np.interp(t, [300, 420, 1020, 1270], [0, .05, .05, 0])
        lm[[19, 20]] += direction * travel * roll[1]
    spans = scrolling(run_camera_mode(frames, "right", roll))
    assert len(spans) == 1, spans
    start, stop, value = spans[0]
    assert 300 < start <= 570 and stop is not None and 1020 <= stop <= 1270, spans
    assert np.sign(value) == direction


def test_flick_with_no_vertical_direction_does_not_scroll():
    roll = np.array([[0, -1, 0], [1, 0, 0], [0, 0, 1]])
    frames = finger_frames([(300, -1, 120, 600, 250)], 1800, 30)
    assert not scrolling(run_camera_mode(frames, "right", roll))


@pytest.mark.parametrize("motion", [-1, 1])
def test_mostly_sideways_camera_swipe_counts_without_starting_scroll(motion):
    segs = swipe(motion, "open_palm", units=2.6)
    segs[1]["to"][1] += 0.18
    events = run_tilted(segs, "right", 30, np.eye(3))
    assert names(events, "trigger") == ["swipe_left" if motion > 0 else "swipe_right"]
    assert not scrolling(events)


def test_mostly_vertical_hand_stroke_is_neither_swipe_nor_scroll():
    segs = swipe(1, "open_palm", units=1.5)
    segs[1]["to"][1] += 0.30
    assert not run_tilted(segs, "right", 30, np.eye(3))


def test_fingers_moving_at_end_of_swipe_do_not_start_scroll():
    frames = []
    for t, lm, _ in run_scenario(swipe(1, "open_palm", units=2.6), fps=30, seed=3):
        lm[[19, 20], 1] -= np.interp(t, [730, 810, 900, 1300], [0, .068, .068, 0])
        frames.append((t, lm))
    events = run_camera_mode(frames, "right", np.eye(3))
    assert names(events, "trigger") == ["swipe_left"]
    assert not scrolling(events)


@pytest.mark.parametrize("motion", [-1, 1])
def test_swipe_counts_when_open_fingers_are_foreshortened(motion):
    a = np.deg2rad(95)
    c, s = np.cos(a), np.sin(a)
    pitch = np.array([[1, 0, 0], [0, c, -s], [0, s, c]])
    frames = []
    for t, lm, _ in run_scenario(swipe(motion, "relaxed", units=2.6), fps=30, seed=3):
        for base in (5, 9, 13, 17):
            tips = slice(base + 1, base + 4)
            lm[tips] = (lm[tips] - lm[base]) @ pitch.T + lm[base]
        frames.append((t, lm))
    events = run_camera_mode(frames, "right", np.eye(3))
    assert names(events, "trigger") == ["swipe_left" if motion > 0 else "swipe_right"]
    assert not scrolling(events)


@pytest.mark.parametrize("pose", ["fist", "point", "pinch"])
def test_tilted_non_swipe_poses_still_do_not_swipe(pose):
    a = np.deg2rad(70)
    c, s = np.cos(a), np.sin(a)
    pitch = np.array([[1, 0, 0], [0, c, -s], [0, s, c]])
    events = run_tilted(swipe(1, pose, units=2.6), "right", 30, pitch)
    assert not any(name.startswith("swipe_") for name in names(events, "trigger"))


def test_whole_hand_motion_does_not_scroll_or_block_next_swipe():
    segs = [S(type="hold", ms=350, pose="open_palm", at=[0.6, 0.6]),
            S(type="move", ms=380, pose="open_palm", to=[0.6, 0.4]),
            S(type="hold", ms=350, pose="open_palm")]
    events = run_tilted(segs + swipe(-1), "right", 30, np.eye(3))
    assert names(events) == ["swipe_right"]


@pytest.mark.parametrize("gesture,phase", [("select", "trigger"), ("pinch_pan", "start"), ("pause_toggle", "trigger")])
def test_camera_mode_keeps_existing_gestures(gesture, phase):
    assert names(run_tilted(BUILTIN[gesture], "right", 30, np.eye(3)), phase) == [gesture]


def test_conversational_movement_has_few_false_swipes():
    segs = [S(type="talk", ms=60_000, pose="relaxed", at=[0.5, 0.5])]
    trig = [n for n in names(run(segs), "trigger") if n.startswith("swipe")]
    assert len(trig) <= 2  # <= 2 per minute (target 0.5/min on the multi-condition eval)


def test_typing_has_no_activations():
    segs = [S(type="typing", ms=30_000, pose="relaxed", at=[0.5, 0.7])]
    assert names(run(segs)) == []


# ------------------------------------------------------------------ pinch_pan / select
def test_pinch_pan_emits_dx_dy():
    ev = run(pinch_hold(250, move_to=[0.5 + 1.2 * 0.12, 0.5 + 0.6 * 0.12]))
    pans = [e for _, e in ev if e.gesture == "pinch_pan"]
    assert pans[0].phase == "start" and pans[-1].phase == "end"
    updates = [e.to_payload() for e in pans if e.phase == "update" and e.extra]
    assert updates, "expected pan updates with dx/dy"
    last = updates[-1]
    assert last["dx"] > 0.6 and last["dy"] > 0.2  # +x user's right, +y down, hand units
    assert "select" not in names(ev)  # a pan never ends in a select


def test_still_pinch_selects_but_does_not_pan():
    ev = run(pinch_hold(600))
    assert names(ev, "trigger") == ["select"]
    assert "pinch_pan" not in names(ev)


def test_brief_pinch_tap_does_not_select():
    ev = run(pinch_hold(150))
    assert names(ev) == []


def test_fist_with_thumb_on_index_is_not_pinch():
    ev = run(pinch_hold(800, pose="fist_thumb"))
    assert "select" not in names(ev) and "pinch_pan" not in names(ev)


# ------------------------------------------------------------------ pause_toggle
def grab(palm_ms=1200, gap_ms=70, fist_ms=600):
    return [S(type="hold", ms=palm_ms, pose="open_palm", at=[0.5, 0.5]), S(type="hold", ms=gap_ms, pose="relaxed"),
            S(type="hold", ms=fist_ms, pose="fist"), S(type="hold", ms=500, pose="relaxed")]


def test_pause_toggle_grab():
    assert names(run(grab()), "trigger") == ["pause_toggle"]


@pytest.mark.parametrize("kw", [{"palm_ms": 400}, {"fist_ms": 200}, {"gap_ms": 800}])
def test_pause_toggle_requires_deliberate_pose(kw):
    assert "pause_toggle" not in names(run(grab(**kw)))


def test_pause_toggle_passes_through_while_paused():
    ev = run([S(type="hold", ms=500, pose="relaxed", at=[0.5, 0.5])] + swipe(1, "open_palm") + grab(), pause_at=100)
    assert names(ev, "trigger") == ["pause_toggle"]  # swipe suppressed, pause_toggle delivered


# ------------------------------------------------------------------ policy: time-based holds
def test_min_ms_hold_is_time_based():
    cfg = WorkerConfig()
    rule = cfg.policy.rules["scroll"]
    assert rule.min_ms >= 100
    for step in (16, 33, 66):
        pol = GesturePolicy(cfg.policy)
        out, t = [], 0
        while not out and t < 1000:
            out = [e for e in pol.update(t, True, [Candidate("scroll", CONTINUOUS, 0.9, value=0.5)], 0.0) if e.phase == "start"]
            t += step
        assert out and t - step >= rule.min_ms  # never before min_ms regardless of frame rate


def test_pinch_pan_switch_ends_scroll():
    pol = GesturePolicy(WorkerConfig().policy)
    ev = []
    for t in range(0, 400, 33):
        ev += pol.update(t, True, [Candidate("scroll", CONTINUOUS, 0.9, value=0.5)], 0.0)
    for t in range(400, 800, 33):
        ev += pol.update(t, True, [Candidate("pinch_pan", CONTINUOUS, 0.9, value=1.0, extra={"dx": 0.5, "dy": 0.0})], 0.0)
    seq = [(e.gesture, e.phase) for e in ev if e.phase in ("start", "end")]
    assert seq.index(("scroll", "end")) < seq.index(("pinch_pan", "start"))


# ------------------------------------------------------------------ ambiguity matrix (SYNTHETIC)
def test_ambiguity_matrix_no_confusions():
    """Each positive family at 30 fps / mid distance: >= 5 of 6 hits, no other gesture fires
    (pinch_pan before select / select after pan are tolerated side effects per ALLOWED_SIDE)."""
    cfg = WorkerConfig()
    for fam in ("swipe_left", "swipe_right", "scroll_up", "scroll_down", "pinch_pan", "select", "pause_toggle"):
        st = ge.build_stream(fam, False, 30.0, 0.12, seed=11, reps=6)
        sc = ge.score_stream(st, ge.run_stream(st, cfg))
        assert sc["hits"] >= 5, (fam, sc["hits"])
        assert sc["dups"] == 0, fam
        others = [u for u in sc["unmatched"] if u not in ge.ALLOWED_SIDE.get(fam, set()) and u != "scroll_flat"]
        assert others == [], (fam, others)


def test_negative_sets_are_quiet():
    cfg = WorkerConfig()
    for fam in ("typing", "confusers"):
        st = ge.build_stream(fam, True, 30.0, 0.12, seed=5, reps=1)
        assert ge.score_stream(st, ge.run_stream(st, cfg))["unmatched"] == [], fam


# ------------------------------------------------------------------ config validation
@pytest.mark.parametrize("patch", [
    {"kinematic": {"pinch_on_ratio": 0.8, "pinch_off_ratio": 0.5}},
    {"kinematic": {"pan_dead_zone": -1}},
    {"kinematic": {"select_hold_ms": 0}},
    {"kinematic": {"pause_palm_hold_ms": 99999}},
    {"kinematic": {"swipe_max_step_ratio": 2}},
    {"kinematic": {"speed_span_ms": 1000}},
    {"policy": {"release_grace_ms": -5}},
    {"policy": {"pan_min_delta": -1}},
    {"policy": {"rules": {"scroll": {"min_ms": -1}}}},
])
def test_new_config_keys_validated(patch):
    with pytest.raises(ConfigError):
        from_dict(patch)


def test_new_config_keys_round_trip():
    cfg = from_dict({"kinematic": {"pan_dead_zone": 0.3, "relaxed_swipe": False}, "policy": {"release_grace_ms": 80}})
    d = cfg.to_dict()
    assert d["kinematic"]["pan_dead_zone"] == 0.3 and d["kinematic"]["relaxed_swipe"] is False
    assert d["policy"]["release_grace_ms"] == 80


# ------------------------------------------------------------------ worker process: lat / t_frame
def test_worker_events_carry_t_frame_and_lat():
    p = subprocess.run([sys.executable, "-m", "skrib_worker", "--simulate", "vocabulary", "--fast"], cwd=ROOT,
                       input="", capture_output=True, text=True, encoding="utf-8", timeout=60)
    msgs = [json.loads(line) for line in p.stdout.splitlines() if line.strip()]
    gestures = [m for m in msgs if m["type"] == "gesture"]
    if not gestures:  # stdin EOF may stop the worker before the scenario runs; keep stdin open instead
        proc = subprocess.Popen([sys.executable, "-m", "skrib_worker", "--simulate", "vocabulary", "--fast"], cwd=ROOT,
                                stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, encoding="utf-8")
        msgs = []
        for line in proc.stdout:
            msgs.append(json.loads(line))
            if msgs[-1]["type"] == "bye":
                break
        proc.stdin.close()
        proc.wait(timeout=10)
        gestures = [m for m in msgs if m["type"] == "gesture"]
    seen = {(m["gesture"], m["phase"]) for m in gestures}
    for key in [("swipe_left", "trigger"), ("swipe_right", "trigger"), ("scroll", "start"), ("pinch_pan", "start"),
                ("select", "trigger"), ("pause_toggle", "trigger")]:
        assert key in seen, key
    for m in gestures:
        assert isinstance(m["t_frame"], int)
        lat = m["lat"]
        for k in ("queue_ms", "detect_ms", "recog_ms", "policy_ms"):
            assert k in lat and lat[k] >= 0
    pans = [m for m in gestures if m["gesture"] == "pinch_pan" and m["phase"] == "update" and "dx" in m]
    assert pans and all("dy" in m for m in pans)


def test_long_still_pinch_is_a_grip_not_a_pan():
    cfg = WorkerConfig()
    ev = run(pinch_hold(cfg.kinematic.pan_max_start_ms + 500, move_to=[0.5 + 1.5 * 0.12, 0.5]))
    assert "pinch_pan" not in names(ev)
    assert from_dict({"kinematic": {"pan_max_start_ms": 0}}).kinematic.pan_max_start_ms == 0  # 0 disables the limit
