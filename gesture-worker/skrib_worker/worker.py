"""Worker orchestration: input -> recognizer -> policy -> protocol events.

Threads
  * main thread      : processing loop (owns tracker, recognizer, policy, writer usage)
  * skrib-camera     : CameraSource (owns cv2.VideoCapture), feeds LatestFrameQueue
  * skrib-stdin      : reads app commands into a queue; EOF => shutdown (prevents orphans
                       when the app dies without a graceful stop)
"""

from __future__ import annotations

import logging
import os
import queue
import sys
import threading
import time
from collections import deque
from typing import Optional

import numpy as np

from . import PROTOCOL_NAME, PROTOCOL_VERSION, __version__
from . import config as config_mod
from .camera import CameraSource, LatestFrameQueue
from .config import WorkerConfig
from .landmarks import classify_pose, palm_center
from .policy import GesturePolicy
from .protocol import ProtocolError, ProtocolWriter, decode_command, monotonic_ms
from .recognizers import Observation, Recognizer, create
from .recognizers.base import Hand

log = logging.getLogger("skrib.worker")
END = object()


class RollingStat:
    def __init__(self, n: int = 120):
        self.values: deque[float] = deque(maxlen=n)

    def add(self, v: float) -> None:
        self.values.append(v)

    def pct(self, q: float) -> Optional[float]:
        if not self.values:
            return None
        return round(float(np.percentile(np.fromiter(self.values, float), q)), 2)


# ------------------------------------------------------------------ input providers
class CameraInput:
    """Real camera + MediaPipe tracker."""

    kind = "camera"

    def __init__(self, cfg: WorkerConfig, on_status):
        from .tracker import HandTracker

        self.cfg = cfg
        self.queue = LatestFrameQueue()
        self.tracker = HandTracker(cfg.tracker, cfg.camera.source_mirrored)
        self.camera = CameraSource(cfg.camera, self.queue, on_status)
        self.detect_ms = RollingStat()
        self.last_frame = None

    def start(self) -> None:
        self.camera.start()

    def next(self, timeout: float):
        frame = self.queue.get(timeout)
        if frame is None:
            return None
        queue_ms = max(0, monotonic_ms() - frame.t_ms)  # frame age when the loop picked it up
        t0 = time.perf_counter()
        hands = self.tracker.detect(frame.image, frame.t_ms)
        detect_ms = (time.perf_counter() - t0) * 1000
        self.detect_ms.add(detect_ms)
        self.last_frame = frame
        return frame.t_ms, hands, {"queue_ms": queue_ms, "detect_ms": round(detect_ms, 1)}

    def stats(self) -> dict:
        return {
            "camera_frames": self.camera.frames,
            "dropped_frames": self.queue.dropped,
            "detect_ms_p50": self.detect_ms.pct(50),
            "detect_ms_p95": self.detect_ms.pct(95),
            "camera_resolution": list(self.camera.actual[:2]) if self.camera.actual else None,
        }

    def stop(self) -> None:
        self.camera.stop()
        self.camera.join(timeout=2.0)
        self.tracker.close()


class SimulatedInput:
    """Synthetic landmark stream (no camera); optionally paced in real time."""

    kind = "simulated"

    def __init__(self, segments: list[dict], realtime: bool, loop: bool, seed: int, on_status):
        from .simulate import run_scenario

        self._run = lambda start: run_scenario(segments, seed=seed, start_ms=start)
        self.realtime = realtime
        self.loop = loop
        self.on_status = on_status
        self._it = None
        self._t0_wall = 0.0
        self._t0_sim = 0
        self.frames = 0

    def start(self) -> None:
        start = monotonic_ms()
        self._it = self._run(start)
        self._t0_wall = time.monotonic()
        self._t0_sim = start
        self.on_status("ready", "simulated input")

    def next(self, timeout: float):
        try:
            t, lm, _ = next(self._it)
        except StopIteration:
            if not self.loop:
                return END
            self.start()
            return None
        if self.realtime:
            delay = (t - self._t0_sim) / 1000.0 - (time.monotonic() - self._t0_wall)
            if delay > 0:
                time.sleep(min(delay, timeout))
        self.frames += 1
        hands = [] if lm is None else [Hand(lm, "right", 0.95)]
        return t, hands, {"queue_ms": 0, "detect_ms": 0.0}

    def stats(self) -> dict:
        return {"camera_frames": self.frames, "dropped_frames": 0}

    def stop(self) -> None:
        pass


# ------------------------------------------------------------------ worker
class Worker:
    def __init__(self, cfg: WorkerConfig, writer: ProtocolWriter, commands: "queue.Queue[str | None]", session: str = "",
                 crash_after_ms: int = 0, hang_after_ms: int = 0):
        self.cfg = cfg
        self.writer = writer
        self.commands = commands
        self.session = session
        self.policy = GesturePolicy(cfg.policy)
        self.recognizer: Optional[Recognizer] = None
        self.input = None
        self.running = True
        self.preview = False
        self.hand_present = False
        self._prev_center = None
        self._detected: list = []
        self._last_cmd_t = monotonic_ms()
        self._last_telemetry = 0
        self._last_preview = 0
        self._frames_window: deque[int] = deque()
        self.process_ms = RollingStat()
        self.e2e_ms = RollingStat()
        self.events_sent = 0
        self._start_t = monotonic_ms()
        self.crash_after_ms = crash_after_ms
        self.hang_after_ms = hang_after_ms
        self._last_status: Optional[str] = None
        self._status_lock = threading.Lock()

    # ---------------------------------------------------------------- status
    def status(self, state: str, detail: str = "") -> None:
        with self._status_lock:
            if state == self._last_status and state not in ("camera_lost",):
                return
            self._last_status = state
        self.writer.send("status", state=state, detail=detail)

    # ---------------------------------------------------------------- commands
    def _handle_commands(self) -> None:
        while True:
            try:
                line = self.commands.get_nowait()
            except queue.Empty:
                return
            if line is None:  # stdin EOF: the app is gone
                log.info("stdin closed; shutting down")
                self.running = False
                return
            self._last_cmd_t = monotonic_ms()
            try:
                cmd = decode_command(line)
            except ProtocolError as exc:
                self.writer.send("error", code="bad_command", message=str(exc), fatal=False)
                continue
            ctype = cmd["type"]
            if ctype == "ping":
                self.writer.send("pong", id=cmd.get("id"))
            elif ctype == "shutdown":
                self.running = False
            elif ctype == "pause":
                self._stop_recognizer_scroll("paused")
                for ev in self.policy.pause():
                    self._send_event(ev)
                self.status("paused", "gesture control paused")
            elif ctype == "resume":
                self._stop_recognizer_scroll("resumed")  # a hold from before the pause never resumes by itself
                self.policy.resume()
                self.status("ready", "gesture control resumed")
            elif ctype == "preview":
                self.preview = bool(cmd["enabled"])
            elif ctype == "configure":
                self._configure(cmd["config"])

    def _sync_recognizer(self) -> None:
        """Tell the recognizer which policy rules are on (a fist is reserved only while pause_toggle is)."""
        if self.recognizer is not None and hasattr(self.recognizer, "reserve_fist"):
            rule = self.cfg.policy.rules.get("pause_toggle")
            self.recognizer.reserve_fist = rule is not None and rule.enabled

    def _stop_recognizer_scroll(self, reason: str) -> None:
        stop = getattr(self.recognizer, "stop_scroll", None)
        if stop is not None:
            stop(reason)

    def _configure(self, partial: dict) -> None:
        restart_keys = {"camera", "tracker", "recognizer"} & set(partial)
        if restart_keys:
            self.writer.send("error", code="restart_required", message=f"changing {sorted(restart_keys)} requires a worker restart", fatal=False)
            partial = {k: v for k, v in partial.items() if k not in restart_keys}
        try:
            new_cfg = config_mod.from_dict(partial, base=self.cfg)
        except config_mod.ConfigError as exc:
            self.writer.send("error", code="bad_config", message=str(exc), fatal=False)
            return
        self.cfg = new_cfg
        self._stop_recognizer_scroll("reconfigured")  # the policy reset below ends scrolling; don't restart it
        for ev in self.policy.reset():
            self._send_event(ev)
        self.policy.cfg = new_cfg.policy
        if self.recognizer is not None:
            if hasattr(self.recognizer, "cfg"):
                self.recognizer.cfg = new_cfg.kinematic
            self._sync_recognizer()
            self.recognizer.set_sensitivity(new_cfg.policy.sensitivity)
        log.info("configuration updated")

    # ---------------------------------------------------------------- events
    def _send_event(self, ev, t_frame: Optional[int] = None, frame_info: Optional[dict] = None, recog_ms: float = 0.0) -> None:
        """Publish a gesture event. With a source frame, adds the additive latency fields
        ``t_frame`` (worker monotonic ms of the frame that produced the event) and ``lat``."""
        self.events_sent += 1
        payload = ev.to_payload()
        if t_frame is not None:
            info = frame_info or {}
            payload["t_frame"] = int(t_frame)
            lat = {"queue_ms": int(info.get("queue_ms", 0)), "detect_ms": round(float(info.get("detect_ms", 0.0)), 1),
                   "recog_ms": round(recog_ms, 2), "policy_ms": int(ev.policy_ms)}
            meta = ev.meta or {}
            if "motion_start" in meta:
                lat["motion_ms"] = int(t_frame - meta["motion_start"])  # motion onset -> decision frame
            total = monotonic_ms() - int(t_frame)
            if 0 <= total < 60_000:  # meaningful only when frame clock == wall clock (camera / realtime simulation)
                lat["total_ms"] = int(total)
            payload["lat"] = lat
        self.writer.send("gesture", **payload)

    def _select(self, hands: list[Hand]) -> Optional[Hand]:
        from .tracker import select_hand

        self._detected = [(x.handedness, round(float(x.score), 3)) for x in hands]
        h = select_hand(hands, self.cfg.tracker.preferred_hand, self._prev_center, self.cfg.tracker.min_hand_score)
        self._prev_center = None if h is None else palm_center(h.landmarks)
        return h

    def _telemetry(self, now: int) -> None:
        if now - self._last_telemetry < self.cfg.telemetry.interval_ms:
            return
        self._last_telemetry = now
        while self._frames_window and now - self._frames_window[0] > 1000:
            self._frames_window.popleft()
        stats = self.input.stats() if self.input else {}
        self.writer.send(
            "telemetry",
            fps=len(self._frames_window),
            hand=self.hand_present,
            policy=self.policy.state(),
            process_ms_p50=self.process_ms.pct(50),
            process_ms_p95=self.process_ms.pct(95),
            e2e_ms_p50=self.e2e_ms.pct(50),
            e2e_ms_p95=self.e2e_ms.pct(95),
            events=self.events_sent,
            uptime_ms=now - self._start_t,
            **stats,
        )

    def _preview(self, now: int, hand: Optional[Hand], cands) -> None:
        if not self.preview or now - self._last_preview < 1000.0 / self.cfg.telemetry.preview_hz:
            return
        self._last_preview = now
        payload = {"hand": hand is not None,
                   "detected": [{"handedness": d[0], "score": d[1]} for d in getattr(self, "_detected", [])],
                   "controlling_hand": self.cfg.tracker.preferred_hand,
                   "candidates": [{"name": c.name, "confidence": round(c.confidence, 3), "value": round(c.value, 3)} for c in cands]}
        if hand is not None:
            cx, cy = palm_center(hand.landmarks)
            # the pose the recognizer actually used (finger_motion measures it in the palm plane)
            pose = getattr(self.recognizer, "last_pose", None) or classify_pose(hand.landmarks)
            payload.update(handedness=hand.handedness, score=round(hand.score, 3), pose=pose, x=round(float(cx), 3), y=round(float(cy), 3))
        diag = getattr(self.recognizer, "diagnostics", None)
        if diag is not None:
            payload["recognizer"] = diag()
        payload["policy"] = self.policy.state()
        self.writer.send("preview", **payload)

    # ---------------------------------------------------------------- main loop
    def run(self, input_provider) -> int:
        self.input = input_provider
        try:
            self.recognizer = create(self.cfg)
            self._sync_recognizer()
        except Exception as exc:  # model missing / incompatible
            log.error("recognizer init failed: %s", exc)
            self.writer.send("error", code="model_error", message=str(exc), fatal=True)
            self.status("model_error", str(exc))
            return 3
        self.writer.send("hello", protocol=PROTOCOL_NAME, protocol_version=PROTOCOL_VERSION, worker_version=__version__,
                         pid=os.getpid(), input=input_provider.kind, recognizer=self.recognizer.info(), session=self.session)
        self.status("starting", "initialising input")
        input_provider.start()
        overlay = self.cfg.debug_overlay and input_provider.kind == "camera"
        try:
            while self.running:
                self._handle_commands()
                if not self.running:
                    break
                now = monotonic_ms()
                if self.crash_after_ms and now - self._start_t > self.crash_after_ms:
                    log.error("simulated crash")
                    os._exit(3)
                if self.hang_after_ms and now - self._start_t > self.hang_after_ms:
                    time.sleep(0.05)  # simulated hang: alive but silent
                    continue
                if self.cfg.heartbeat_timeout_ms and now - self._last_cmd_t > self.cfg.heartbeat_timeout_ms:
                    log.warning("no heartbeat from app for %d ms; exiting", now - self._last_cmd_t)
                    break
                item = input_provider.next(0.2)
                if item is END:
                    break
                if item is None:
                    self._telemetry(now)
                    continue
                t_ms, hands = item[0], item[1]
                frame_info = item[2] if len(item) > 2 else {}
                t0 = time.perf_counter()
                hand = self._select(hands)
                obs = Observation(t_ms, hand)
                cands = self.recognizer.update(obs)
                speed = getattr(self.recognizer, "last_speed", 0.0)
                events = self.policy.update(t_ms, hand is not None, cands, speed)
                recog_ms = (time.perf_counter() - t0) * 1000
                for ev in events:
                    self._send_event(ev, t_ms, frame_info, recog_ms)
                present = hand is not None
                if present != self.hand_present:
                    self.hand_present = present
                    if not self.policy.paused:
                        self.status("hand_detected" if present else "hand_lost")
                done = monotonic_ms()
                self.process_ms.add((time.perf_counter() - t0) * 1000)
                if input_provider.kind == "camera":
                    self.e2e_ms.add(done - t_ms)
                self._frames_window.append(done)
                self._preview(done, hand, cands)
                self._telemetry(done)
                if overlay:
                    self._draw_overlay(input_provider, hand, events)
        finally:
            for ev in self.policy.reset():
                self._send_event(ev)
            self.status("stopping")
            input_provider.stop()
            self.writer.send("bye", reason="shutdown")
        return 0

    def _draw_overlay(self, provider, hand, events) -> None:  # pragma: no cover - needs a display
        import cv2

        frame = provider.last_frame
        if frame is None:
            return
        # landmarks are in user view; show the frame in user view too unless the preview is unmirrored
        user_view = frame.image if self.cfg.camera.source_mirrored else cv2.flip(frame.image, 1)
        img = user_view.copy() if self.cfg.camera.mirror else cv2.flip(user_view, 1)
        h, w = img.shape[:2]
        if hand is not None:
            for x, y, _ in hand.landmarks:
                px = x if self.cfg.camera.mirror else 1.0 - x
                cv2.circle(img, (int(px * w), int(y * h)), 3, (0, 200, 0), -1)
            cv2.putText(img, f"physical {hand.handedness} hand", (10, 50), cv2.FONT_HERSHEY_SIMPLEX, 0.6, (0, 255, 0), 2)
        cv2.putText(img, f"{self.policy.state()['discrete']} / {self.policy.state()['continuous']}", (10, 25), cv2.FONT_HERSHEY_SIMPLEX, 0.7, (0, 255, 255), 2)
        cv2.imshow("Skrib gesture debug (local only)", img)
        cv2.waitKey(1)


def stdin_reader(stream, out: "queue.Queue[str | None]") -> threading.Thread:
    def run():
        try:
            for line in stream:
                out.put(line)
        except (OSError, ValueError):
            pass
        out.put(None)

    t = threading.Thread(target=run, name="skrib-stdin", daemon=True)
    t.start()
    return t
