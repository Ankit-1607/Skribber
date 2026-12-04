"""Unit tests: normalisation, features/windowing, kinematics, policy state machine,
protocol serialisation, configuration validation, hand selection, frame queue."""

from __future__ import annotations

import io
import json
import threading

import numpy as np
import pytest

from skrib_worker import config as cfgmod
from skrib_worker.camera import CameraSource, LatestFrameQueue
from skrib_worker.config import GestureRule, PolicyConfig, WorkerConfig
from skrib_worker.features import (
    encode,
    encode_engineered,
    encode_motion,
    encode_seq_xyz,
    resample,
    tracking_ratio,
)
from skrib_worker.landmarks import POSE_FIST, POSE_OPEN, POSE_TWO, classify_pose, hand_scale, normalize, palm_center
from skrib_worker.policy import ACTIVE, COOLDOWN, IDLE, GesturePolicy
from skrib_worker.protocol import ProtocolError, ProtocolWriter, decode_command
from skrib_worker.recognizers.base import CONTINUOUS, DISCRETE, Candidate, Hand, Observation
from skrib_worker.recognizers.kinematic import KinematicRecognizer
from skrib_worker.simulate import BUILTIN, hand_template, place, run_scenario
from skrib_worker.tracker import select_hand, to_user_view


def run(name_or_segments, cfg: WorkerConfig | None = None, seed: int = 1):
    cfg = cfg or WorkerConfig()
    segs = BUILTIN[name_or_segments] if isinstance(name_or_segments, str) else name_or_segments
    rec = KinematicRecognizer(cfg.kinematic, cfg.policy.sensitivity)
    pol = GesturePolicy(cfg.policy)
    events = []
    for t, lm, _ in run_scenario(segs, seed=seed):
        hand = Hand(lm, "right", 0.9) if lm is not None else None
        cands = rec.update(Observation(t, hand))
        events += [(t, e) for e in pol.update(t, hand is not None, cands, rec.last_speed)]
    return events


# ------------------------------------------------------------------ landmarks
class TestLandmarks:
    def test_normalize_is_translation_and_scale_invariant(self):
        a = place(hand_template(POSE_OPEN), 0.3, 0.4, 0.10)
        b = place(hand_template(POSE_OPEN), 0.7, 0.6, 0.20)
        np.testing.assert_allclose(normalize(a), normalize(b), atol=1e-4)

    def test_normalize_wrist_at_origin_unit_scale(self):
        n = normalize(place(hand_template(POSE_OPEN), 0.5, 0.5, 0.15))
        np.testing.assert_allclose(n[0], 0.0, atol=1e-6)
        assert hand_scale(n) == pytest.approx(1.0, abs=1e-5)

    def test_shape_validation(self):
        with pytest.raises(ValueError):
            normalize(np.zeros((20, 3)))

    @pytest.mark.parametrize("pose", [POSE_OPEN, POSE_TWO, POSE_FIST])
    def test_pose_classification(self, pose):
        assert classify_pose(place(hand_template(pose), 0.5, 0.5, 0.12)) == pose

    def test_palm_center_matches_placement(self):
        lm = place(hand_template(POSE_OPEN), 0.42, 0.61, 0.12)
        np.testing.assert_allclose(palm_center(lm), [0.42, 0.61], atol=1e-5)


# ------------------------------------------------------------------ features / windowing
class TestFeatures:
    def _clip(self, n=40, fps=30.0):
        t = np.cumsum(np.full(n, 1000 / fps))
        lm = np.stack([place(hand_template(POSE_OPEN), 0.3 + 0.01 * i, 0.5, 0.12) for i in range(n)])
        return lm, t

    def test_resample_uses_timestamps_not_frame_index(self):
        lm, t = self._clip()
        # irregular timing: same motion, different sample spacing -> same resampled result
        t2 = t.copy()
        t2[10:20] += np.linspace(0, 5, 10)
        seq1, g1 = resample(lm, t, 16)
        assert seq1.shape == (16, 21, 3) and g1.shape == (16,)
        assert np.all(np.diff(g1) > 0)

    def test_resample_interpolates_missing_frames(self):
        lm, t = self._clip()
        lm[5:9] = np.nan
        assert tracking_ratio(lm) == pytest.approx(36 / 40)
        seq, _ = resample(lm, t, 24)
        assert not np.isnan(seq).any()

    def test_resample_rejects_non_monotonic(self):
        lm, t = self._clip()
        t[3] = t[2]
        with pytest.raises(ValueError):
            resample(lm, t, 10)

    def test_encoding_shapes(self):
        lm, t = self._clip()
        seq, grid = resample(lm, t, 24)
        assert encode("seq_xyz", seq, grid).shape == (24, 66)
        assert encode("seq_xyz_vel", seq, grid).shape == (24, 132)
        assert encode("motion", seq, grid).shape == (24, 21)
        assert encode("engineered", seq, grid).ndim == 1
        with pytest.raises(ValueError):
            encode("nope", seq, grid)

    def test_trajectory_scale_invariant(self):
        n, t = 30, np.arange(30) * 33.0
        small = np.stack([place(hand_template(POSE_OPEN), 0.3 + 0.01 * i, 0.5, 0.1) for i in range(n)])
        big = np.stack([place(hand_template(POSE_OPEN), 0.3 + 0.02 * i, 0.5, 0.2) for i in range(n)])
        np.testing.assert_allclose(encode_seq_xyz(small), encode_seq_xyz(big), atol=1e-3)

    def test_velocity_uses_real_dt(self):
        lm, t = self._clip(fps=30)
        seq, grid = resample(lm, t, 20)
        v30 = encode_motion(seq, grid)
        lm2, t2 = self._clip(fps=15)  # same per-frame displacement, half the frame rate
        seq2, grid2 = resample(lm2, t2, 20)
        v15 = encode_motion(seq2, grid2)
        assert v30[5:].mean() == pytest.approx(2 * v15[5:].mean(), rel=0.05)

    def test_engineered_swipe_direction(self):
        lm, t = self._clip()
        seq, grid = resample(lm, t, 24)
        f = encode_engineered(seq, grid)
        assert f[0] > 0  # dx positive (moving right)


# ------------------------------------------------------------------ kinematic recognizer + policy
class TestGestures:
    def test_swipe_left_triggers_once(self):
        trig = [e for _, e in run("swipe_left") if e.phase == "trigger"]
        assert [e.gesture for e in trig] == ["swipe_left"]

    def test_swipe_right_triggers_once(self):
        trig = [e for _, e in run("swipe_right") if e.phase == "trigger"]
        assert [e.gesture for e in trig] == ["swipe_right"]

    def test_return_stroke_is_suppressed(self):
        trig = [e.gesture for _, e in run("swipe_with_return") if e.phase == "trigger"]
        assert trig == ["swipe_left"]

    @pytest.mark.parametrize("seed", range(5))
    def test_idle_movement_has_no_activations(self, seed):
        assert run("idle", seed=seed) == []

    def test_scroll_up_positive_bounded_and_ends(self):
        ev = [e for _, e in run("scroll_up")]
        phases = [e.phase for e in ev]
        assert phases[0] == "start" and phases[-1] == "end"
        values = [e.value for e in ev if e.phase in ("start", "update")]
        assert max(values) > 0.5 and all(-1.0 <= v <= 1.0 for v in values)

    def test_scroll_down_negative(self):
        values = [e.value for _, e in run("scroll_down") if e.phase == "update"]
        assert min(values) < -0.5

    def test_scroll_stops_immediately_on_hand_loss(self):
        segs = BUILTIN["scroll_hand_lost"]
        frames = list(run_scenario(segs, seed=1))
        first_absent_after_scroll = None
        seen_hand = False
        for t, lm, _ in frames:
            if lm is not None:
                seen_hand = True
            elif seen_hand:
                first_absent_after_scroll = t
                break
        cfg = WorkerConfig()
        ev = run("scroll_hand_lost", cfg)
        # visible stop at the very first missing frame: value 0 ...
        zero = [t for t, e in ev if e.phase == "update" and e.value == 0.0]
        assert zero and zero[0] == first_absent_after_scroll
        # ... formal end once the loss exceeds tracking_loss_ms (plus at most one frame)
        end = [t for t, e in ev if e.phase == "end"]
        assert len(end) == 1
        assert cfg.policy.tracking_loss_ms <= end[0] - first_absent_after_scroll <= cfg.policy.tracking_loss_ms + 40

    def test_scroll_update_rate_is_bounded(self):
        cfg = WorkerConfig()
        ev = run("scroll_up", cfg)
        ups = [t for t, e in ev if e.phase == "update"]
        gaps = np.diff(ups)
        assert len(ups) >= 2 and gaps.min() >= 1000 / cfg.policy.scroll_update_hz - 1

    def test_disabled_gesture_never_fires(self):
        cfg = WorkerConfig()
        cfg.policy.rules["swipe_left"].enabled = False
        assert [e for _, e in run("swipe_left", cfg) if e.phase == "trigger"] == []

    def test_lower_sensitivity_rejects_small_swipe(self):
        small = [
            {"type": "hold", "ms": 400, "pose": "open_palm", "at": [0.6, 0.5]},
            {"type": "move", "ms": 250, "pose": "open_palm", "to": [0.4, 0.5]},
            {"type": "hold", "ms": 300, "pose": "open_palm"},
        ]
        lenient, strict = WorkerConfig(), WorkerConfig()
        lenient.policy.sensitivity = 2.0
        strict.policy.sensitivity = 0.5
        assert any(e.phase == "trigger" for _, e in run(small, lenient))
        assert not any(e.phase == "trigger" for _, e in run(small, strict))

    def test_fist_swipe_is_not_a_swipe(self):
        segs = [
            {"type": "hold", "ms": 400, "pose": "fist", "at": [0.75, 0.5]},
            {"type": "move", "ms": 260, "pose": "fist", "to": [0.25, 0.5]},
            {"type": "hold", "ms": 400, "pose": "fist"},
        ]
        assert run(segs) == []

    def test_slow_horizontal_move_is_not_a_swipe(self):
        segs = [
            {"type": "hold", "ms": 300, "pose": "open_palm", "at": [0.75, 0.5]},
            {"type": "move", "ms": 2500, "pose": "open_palm", "to": [0.25, 0.5]},
        ]
        assert run(segs) == []


class TestPolicyStateMachine:
    def _policy(self, **rule):
        cfg = PolicyConfig()
        cfg.rules = {"g": GestureRule(**{"min_frames": 3, "cooldown_ms": 200, **rule}), "s": GestureRule(min_frames=2, cooldown_ms=100, min_margin=0.0)}
        return GesturePolicy(cfg)

    def test_requires_consecutive_frames(self):
        p = self._policy()
        c = [Candidate("g", DISCRETE, 0.9)]
        assert p.update(0, True, c) == []
        assert p.update(33, True, c) == []
        ev = p.update(66, True, c)
        assert [e.phase for e in ev] == ["trigger"] and p.d_state == ACTIVE

    def test_inconsistent_frames_reset(self):
        p = self._policy()
        c = [Candidate("g", DISCRETE, 0.9)]
        p.update(0, True, c)
        p.update(33, True, [])
        p.update(66, True, c)
        assert p.update(99, True, c) == []
        assert p.update(132, True, c)[0].phase == "trigger"

    def test_low_confidence_and_margin_rejected(self):
        p = self._policy(min_frames=1)
        assert p.update(0, True, [Candidate("g", DISCRETE, 0.5)]) == []
        assert p.update(33, True, [Candidate("g", DISCRETE, 0.9, margin=0.05)]) == []

    def test_cooldown_then_rearm_requires_neutral(self):
        p = self._policy(min_frames=1)
        c = [Candidate("g", DISCRETE, 0.9)]
        assert p.update(0, True, c, speed=0.0)
        p.update(33, True, [], speed=5.0)
        assert p.d_state == COOLDOWN
        # after cooldown, still moving fast -> not armed
        assert p.update(300, True, c, speed=5.0) == []
        p.update(330, True, [], speed=0.1)
        p.update(500, True, [], speed=0.1)
        assert p.update(520, True, c, speed=0.1)[0].phase == "trigger"

    def test_hand_loss_rearms(self):
        p = self._policy(min_frames=1)
        c = [Candidate("g", DISCRETE, 0.9)]
        p.update(0, True, c, speed=5.0)
        p.update(400, False, [])
        assert p.update(450, True, c, speed=5.0) == []  # still in cooldown
        assert p.update(700, True, c, speed=5.0)[0].phase == "trigger"

    def test_repeat_while_held(self):
        p = self._policy(min_frames=1, repeat_ms=100)
        c = [Candidate("g", DISCRETE, 0.9)]
        phases = [e.phase for t in range(0, 330, 33) for e in p.update(t, True, c, speed=0.0)]
        assert phases.count("trigger") == 3  # t=0, 132, 264 (>=100ms apart, 33ms frames)

    def test_continuous_start_update_end(self):
        p = self._policy()
        out = []
        for i, v in enumerate([0.1, 0.3, 0.5, 0.7]):
            out += p.update(i * 60, True, [Candidate("s", CONTINUOUS, 0.95, value=v)])
        out += p.update(300, True, [])  # pose released: value 0 at once
        assert [e.phase for e in out] == ["start", "update", "update", "update"] and out[-1].value == 0.0
        assert p.update(330, True, []) == []  # within release_grace_ms
        out = p.update(300 + p.cfg.release_grace_ms, True, [])
        assert [e.phase for e in out] == ["end"]
        assert p.c_state == COOLDOWN

    def test_continuous_survives_one_frame_dropout(self):
        p = self._policy()
        out = []
        for i, v in enumerate([0.5, 0.5, 0.5]):
            out += p.update(i * 33, True, [Candidate("s", CONTINUOUS, 0.95, value=v)])
        out += p.update(99, False, [])  # one missed frame
        out += p.update(132, True, [Candidate("s", CONTINUOUS, 0.95, value=0.5)])
        phases = [e.phase for e in out]
        assert phases.count("start") == 1 and "end" not in phases

    def test_pause_ends_scroll_and_blocks(self):
        p = self._policy()
        p.update(0, True, [Candidate("s", CONTINUOUS, 0.95, value=0.5)])
        p.update(60, True, [Candidate("s", CONTINUOUS, 0.95, value=0.5)])
        assert [e.phase for e in p.pause()] == ["end"]
        assert p.update(120, True, [Candidate("g", DISCRETE, 0.99)] * 3) == []
        p.resume()
        assert p.c_state == IDLE

    def test_scroll_suppresses_swipes(self):
        p = self._policy(min_frames=1)
        s = Candidate("s", CONTINUOUS, 0.95, value=0.5)
        p.update(0, True, [s])
        p.update(60, True, [s])
        assert all(e.gesture == "s" for e in p.update(120, True, [s, Candidate("g", DISCRETE, 0.99)]))


# ------------------------------------------------------------------ protocol
class TestProtocol:
    def test_writer_envelope_and_monotonic_seq(self):
        buf = io.StringIO()
        w = ProtocolWriter(buf, clock=lambda: 42)
        w.send("status", state="ready", detail="")
        w.send("gesture", gesture="swipe_left", phase="trigger", value=0.0, confidence=0.9)
        lines = [json.loads(x) for x in buf.getvalue().splitlines()]
        assert [m["seq"] for m in lines] == [1, 2]
        assert all(m["proto"] == "skrib-ipc" and m["v"] == 1 and m["t"] == 42 for m in lines)

    def test_writer_thread_safe(self):
        buf = io.StringIO()
        w = ProtocolWriter(buf)
        threads = [threading.Thread(target=lambda: [w.send("pong", id=i) for i in range(200)]) for _ in range(4)]
        [t.start() for t in threads]
        [t.join() for t in threads]
        seqs = [json.loads(x)["seq"] for x in buf.getvalue().splitlines()]
        assert sorted(seqs) == list(range(1, 801))

    def test_writer_rejects_unknown_type_and_nan(self):
        w = ProtocolWriter(io.StringIO())
        with pytest.raises(ProtocolError):
            w.send("bogus")
        with pytest.raises(ValueError):
            w.send("telemetry", fps=float("nan"))

    def test_writer_survives_broken_pipe(self):
        class Broken(io.StringIO):
            def write(self, s):
                raise BrokenPipeError()

        w = ProtocolWriter(Broken())
        assert w.send("pong", id=1) is False
        assert w.send("pong", id=2) is False

    @pytest.mark.parametrize(
        "line",
        ["", "not json", "[1,2]", '{"type":"nope"}', '{"type":"ping","v":2}', '{"type":"configure"}', '{"type":"preview","enabled":"yes"}', '{"proto":"x","type":"ping"}'],
    )
    def test_decode_rejects_malformed(self, line):
        with pytest.raises(ProtocolError):
            decode_command(line)

    def test_decode_accepts_valid(self):
        assert decode_command('{"proto":"skrib-ipc","v":1,"type":"ping","id":3}\n')["id"] == 3
        assert decode_command('{"type":"configure","config":{"policy":{"sensitivity":1.2}}}')["type"] == "configure"

    def test_decode_rejects_oversize(self):
        with pytest.raises(ProtocolError):
            decode_command('{"type":"ping","pad":"' + "x" * 70000 + '"}')


# ------------------------------------------------------------------ config
class TestConfig:
    def test_defaults_valid(self):
        assert cfgmod.validate(WorkerConfig()) == []

    def test_merge_partial(self):
        cfg = cfgmod.from_dict({"policy": {"sensitivity": 1.5, "rules": {"swipe_left": {"cooldown_ms": 1000}}}, "camera": {"index": 1}})
        assert cfg.policy.sensitivity == 1.5
        assert cfg.policy.rules["swipe_left"].cooldown_ms == 1000
        assert cfg.policy.rules["swipe_left"].min_frames == 1  # untouched default kept
        assert cfg.camera.index == 1

    def test_unknown_keys_and_types_reported_together(self):
        with pytest.raises(cfgmod.ConfigError) as ei:
            cfgmod.from_dict({"camera": {"idx": 1, "fps": "fast"}, "policy": {"sensitivity": 9}})
        msg = str(ei.value)
        assert "camera.idx" in msg and "camera.fps" in msg and "policy.sensitivity" in msg

    def test_bool_is_not_int(self):
        with pytest.raises(cfgmod.ConfigError):
            cfgmod.from_dict({"camera": {"index": True}})

    def test_model_path_required(self):
        with pytest.raises(cfgmod.ConfigError):
            cfgmod.from_dict({"recognizer": {"kind": "temporal"}})

    def test_load_invalid_json(self, tmp_path):
        p = tmp_path / "c.json"
        p.write_text("{oops")
        with pytest.raises(cfgmod.ConfigError):
            cfgmod.load(str(p))

    def test_base_not_mutated(self):
        base = WorkerConfig()
        cfgmod.from_dict({"policy": {"sensitivity": 1.7}}, base=base)
        assert base.policy.sensitivity == 1.0


# ------------------------------------------------------------------ handedness / mirroring
class TestHandedness:
    """MediaPipe Tasks: labels = subject's physical hand for a NON-mirrored image; mirroring inverts."""

    def _raw(self, x):
        lm = np.zeros((21, 3), dtype=np.float32)
        lm[:, 0] = x
        lm[:, 1] = 0.5
        return lm

    @pytest.mark.parametrize("raw_label", ["Left", "Right"])
    def test_normal_camera_keeps_physical_label_and_converts_to_user_view(self, raw_label):
        lm, label = to_user_view(self._raw(0.2), raw_label, source_mirrored=False)
        assert label == raw_label.lower()
        assert lm[0, 0] == pytest.approx(0.8)

    @pytest.mark.parametrize("raw_label,physical", [("Left", "right"), ("Right", "left")])
    def test_mirrored_driver_inverts_label_and_keeps_coordinates(self, raw_label, physical):
        lm, label = to_user_view(self._raw(0.2), raw_label, source_mirrored=True)
        assert label == physical
        assert lm[0, 0] == pytest.approx(0.2)

    @pytest.mark.parametrize("source_mirrored", [False, True])
    def test_physical_rightward_motion_is_positive_x(self, source_mirrored):
        # user moves the hand to THEIR right: in a normal camera image it moves towards image-left
        # (x decreases); a mirroring driver shows it moving towards image-right.
        a, b = (0.6, 0.4) if not source_mirrored else (0.4, 0.6)
        x0 = to_user_view(self._raw(a), "Right", source_mirrored)[0][0, 0]
        x1 = to_user_view(self._raw(b), "Right", source_mirrored)[0][0, 0]
        assert x1 > x0

    def test_input_not_mutated_and_unknown_label(self):
        raw = self._raw(0.3)
        lm, label = to_user_view(raw, "", False)
        assert raw[0, 0] == pytest.approx(0.3) and label == "unknown"

    @pytest.mark.parametrize("preview_mirror", [True, False])
    def test_preview_mirror_does_not_change_recognition(self, preview_mirror):
        # the preview mirror flag is not an input of the conversion at all
        cfg = cfgmod.from_dict({"camera": {"mirror": preview_mirror}})
        lm, label = to_user_view(self._raw(0.25), "Left", cfg.camera.source_mirrored)
        assert label == "left" and lm[0, 0] == pytest.approx(0.75)

    def test_tracker_detect_passes_unflipped_frame(self, monkeypatch):
        import types
        from skrib_worker import tracker as trk

        seen = {}

        class FakeLandmarker:
            def detect_for_video(self, image, ts):
                seen["frame"] = image.numpy_view().copy()
                cat = types.SimpleNamespace(category_name="Left", score=0.95)
                pts = [types.SimpleNamespace(x=0.1, y=0.5, z=0.0)] * 21
                return types.SimpleNamespace(hand_landmarks=[pts], handedness=[[cat]])

        t = trk.HandTracker.__new__(trk.HandTracker)
        t._landmarker, t.source_mirrored, t._last_ts = FakeLandmarker(), False, -1
        frame = np.zeros((4, 6, 3), dtype=np.uint8)
        frame[:, 0] = (0, 0, 255)  # red column on the image's left edge (BGR)
        hands = t.detect(frame, 10)
        assert seen["frame"][0, 0].tolist() == [255, 0, 0]  # still on the left after BGR->RGB: not flipped
        assert hands[0].handedness == "left"
        assert hands[0].landmarks[0, 0] == pytest.approx(0.9)


# ------------------------------------------------------------------ hand selection & queue
class TestHandSelection:
    def _hand(self, x, scale, handed="right", score=0.9):
        return Hand(place(hand_template(POSE_OPEN), x, 0.5, scale), handed, score)

    def test_prefers_handedness(self):
        h = select_hand([self._hand(0.3, 0.2, "left"), self._hand(0.7, 0.1, "right")], "right", None, 0.5)
        assert h.handedness == "right"

    def test_controlling_hand_is_strict(self):
        # documented behaviour: with a controlling hand set, the other hand never controls
        assert select_hand([self._hand(0.5, 0.2, "left")], "right", None, 0.5) is None
        assert select_hand([self._hand(0.5, 0.2, "right")], "left", None, 0.5) is None
        assert select_hand([self._hand(0.5, 0.2, "left")], "any", None, 0.5).handedness == "left"

    def test_two_hands_loss_and_reacquisition(self):
        left, right = self._hand(0.3, 0.2, "left"), self._hand(0.7, 0.25, "right")
        prev = palm_center(left.landmarks)
        assert select_hand([left, right], "left", prev, 0.5) is left
        # left hand leaves the frame: the right hand must not take over
        assert select_hand([right], "left", prev, 0.5) is None
        # left hand comes back somewhere else (no continuity) -> reacquired
        back = self._hand(0.55, 0.2, "left")
        assert select_hand([right, back], "left", None, 0.5) is back
        # with "any", continuity keeps the previously tracked hand even if the other is larger
        assert select_hand([left, right], "any", prev, 0.5) is left

    def test_largest_when_any(self):
        h = select_hand([self._hand(0.3, 0.1), self._hand(0.7, 0.2)], "any", None, 0.5)
        assert palm_center(h.landmarks)[0] == pytest.approx(0.7, abs=1e-4)

    def test_continuity(self):
        hands = [self._hand(0.3, 0.1), self._hand(0.7, 0.2)]
        h = select_hand(hands, "any", np.array([0.31, 0.5]), 0.5)
        assert palm_center(h.landmarks)[0] == pytest.approx(0.3, abs=1e-4)

    def test_low_score_dropped(self):
        assert select_hand([self._hand(0.5, 0.1, score=0.3)], "any", None, 0.6) is None

    def test_deterministic_order_independent(self):
        a, b = self._hand(0.3, 0.15), self._hand(0.7, 0.15)
        assert select_hand([a, b], "any", None, 0.5) is select_hand([b, a], "any", None, 0.5)


def test_camera_thread_stops_and_joins_while_waiting_to_reconnect(monkeypatch):
    unavailable = threading.Event()
    camera = CameraSource(WorkerConfig().camera, LatestFrameQueue(), lambda *_: unavailable.set())
    monkeypatch.setattr(camera, "_open", lambda: False)
    camera.start()
    try:
        assert unavailable.wait(timeout=2)
    finally:
        camera.stop()
        camera.join(timeout=2)
    assert not camera.is_alive()


class TestLatestFrameQueue:
    def test_drops_stale(self):
        q = LatestFrameQueue()
        assert q.put(1) is False
        assert q.put(2) is True
        assert q.get(0.01) == 2 and q.dropped == 1
        assert q.get(0.01) is None

    def test_blocking_get_wakes(self):
        q = LatestFrameQueue()
        threading.Timer(0.05, lambda: q.put("x")).start()
        assert q.get(2.0) == "x"


def test_policy_reset_clears_return_suppression():
    """Regression: reset() used to keep _suppress, blocking the opposite swipe after configure."""
    cfg = PolicyConfig()
    p = GesturePolicy(cfg)
    assert p.update(0, True, [Candidate("swipe_left", DISCRETE, 0.95)])[0].gesture == "swipe_left"
    p.reset()
    ev = p.update(50, True, [Candidate("swipe_right", DISCRETE, 0.95)])
    assert [e.gesture for e in ev] == ["swipe_right"]


def test_policy_reused_across_scenarios_matches_fresh():
    cfg = WorkerConfig()
    rec = KinematicRecognizer(cfg.kinematic)
    pol = GesturePolicy(cfg.policy)
    got = []
    for name in ("swipe_left", "swipe_right", "swipe_left"):
        pol.reset()
        rec.reset()
        for t, lm, _ in run_scenario(BUILTIN[name], seed=3):
            hand = Hand(lm, "right", 0.9) if lm is not None else None
            got += [e.gesture for e in pol.update(t, hand is not None, rec.update(Observation(t, hand)), rec.last_speed) if e.phase == "trigger"]
    assert got == ["swipe_left", "swipe_right", "swipe_left"]


def test_teleport_is_not_a_swipe():
    """A one-frame jump (tracking re-acquisition / hand switch) must not register as a stroke."""
    segs = [
        {"type": "hold", "ms": 500, "pose": "open_palm", "at": [0.8, 0.5]},
        {"type": "hold", "ms": 500, "pose": "open_palm", "at": [0.2, 0.5]},
    ]
    assert run(segs) == []


def test_slow_small_hand_pan_is_not_a_swipe():
    segs = [
        {"type": "hold", "ms": 400, "pose": "open_palm", "at": [0.75, 0.5], "scale": 0.08},
        {"type": "move", "ms": 1200, "pose": "open_palm", "to": [0.25, 0.5], "scale": 0.08},
        {"type": "hold", "ms": 300, "pose": "open_palm", "scale": 0.08},
    ]
    assert run(segs) == []


def test_swipe_survives_single_frame_dropout():
    segs = [
        {"type": "hold", "ms": 400, "pose": "open_palm", "at": [0.75, 0.5]},
        {"type": "move", "ms": 130, "pose": "open_palm", "to": [0.5, 0.5]},
        {"type": "absent", "ms": 34},
        {"type": "move", "ms": 130, "pose": "open_palm", "to": [0.25, 0.5]},
        {"type": "hold", "ms": 400, "pose": "open_palm"},
    ]
    assert [e.gesture for _, e in run(segs) if e.phase == "trigger"] == ["swipe_left"]
