"""Camera capture on a dedicated thread with a bounded latest-frame queue.

Thread ownership: CameraSource owns the cv2.VideoCapture exclusively. The processing loop
only ever sees the most recent frame; if inference is slower than capture, stale frames are
dropped (and counted) instead of accumulating latency.
"""

from __future__ import annotations

import logging
import sys
import threading
import time
from dataclasses import dataclass
from typing import Callable, Optional

import numpy as np

from .config import CameraConfig

log = logging.getLogger("skrib.camera")


@dataclass
class Frame:
    image: np.ndarray  # BGR
    t_ms: int  # monotonic capture time
    index: int


class LatestFrameQueue:
    """Single-slot queue: put() replaces any unread item. Thread-safe."""

    def __init__(self):
        self._cond = threading.Condition()
        self._item = None
        self.dropped = 0
        self.put_count = 0

    def put(self, item) -> bool:
        with self._cond:
            dropped = self._item is not None
            if dropped:
                self.dropped += 1
            self._item = item
            self.put_count += 1
            self._cond.notify()
            return dropped

    def get(self, timeout: float | None = None):
        with self._cond:
            if self._item is None:
                self._cond.wait(timeout)
            item, self._item = self._item, None
            return item


def _backend_flag(name: str) -> int:
    import cv2

    if name == "dshow":
        return cv2.CAP_DSHOW
    if name == "msmf":
        return cv2.CAP_MSMF
    if name == "auto" and sys.platform == "win32":
        return cv2.CAP_DSHOW  # opens much faster than MSMF on most Windows webcams
    return cv2.CAP_ANY


class CameraSource(threading.Thread):
    """Captures frames into a LatestFrameQueue; reconnects with exponential backoff."""

    def __init__(self, cfg: CameraConfig, queue: LatestFrameQueue, on_status: Callable[[str, str], None]):
        super().__init__(name="skrib-camera", daemon=True)
        self.cfg = cfg
        self.queue = queue
        self.on_status = on_status
        self._stop_event = threading.Event()
        self._cap = None
        self.frames = 0
        self.failures = 0
        self.opened = threading.Event()
        self.actual: Optional[tuple[int, int, float]] = None

    def stop(self) -> None:
        self._stop_event.set()

    def _open(self) -> bool:
        import cv2

        cap = cv2.VideoCapture(self.cfg.index, _backend_flag(self.cfg.backend))
        if not cap.isOpened():
            cap.release()
            return False
        cap.set(cv2.CAP_PROP_FRAME_WIDTH, self.cfg.width)
        cap.set(cv2.CAP_PROP_FRAME_HEIGHT, self.cfg.height)
        cap.set(cv2.CAP_PROP_FPS, self.cfg.fps)
        cap.set(cv2.CAP_PROP_BUFFERSIZE, 1)
        self.actual = (int(cap.get(cv2.CAP_PROP_FRAME_WIDTH)), int(cap.get(cv2.CAP_PROP_FRAME_HEIGHT)), float(cap.get(cv2.CAP_PROP_FPS)))
        self._cap = cap
        return True

    def _release(self) -> None:
        if self._cap is not None:
            try:
                self._cap.release()
            except Exception:  # pragma: no cover - driver specific
                pass
            self._cap = None

    def run(self) -> None:
        backoff = self.cfg.reconnect_initial_ms / 1000.0
        first = True
        while not self._stop_event.is_set():
            if self._cap is None:
                if self._open():
                    log.info("camera %d opened: %s", self.cfg.index, self.actual)
                    self.opened.set()
                    self.on_status("ready" if first else "ready", "camera opened")
                    first = False
                    backoff = self.cfg.reconnect_initial_ms / 1000.0
                    self.failures = 0
                else:
                    self.on_status("camera_unavailable" if first else "camera_lost", f"cannot open camera {self.cfg.index}")
                    self._stop_event.wait(backoff)
                    backoff = min(backoff * 2, self.cfg.reconnect_max_ms / 1000.0)
                    continue
            ok, image = self._cap.read()
            t_ms = time.monotonic_ns() // 1_000_000
            if not ok or image is None:
                self.failures += 1
                if self.failures >= self.cfg.max_consecutive_failures:
                    log.warning("camera read failed %d times; reconnecting", self.failures)
                    self._release()
                    self.on_status("camera_lost", "camera stopped delivering frames")
                else:
                    self._stop_event.wait(0.01)
                continue
            self.failures = 0
            self.frames += 1
            self.queue.put(Frame(image, t_ms, self.frames))
        self._release()
