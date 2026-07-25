"""Versioned newline-delimited JSON protocol between the Skrib app and this worker.

Every worker -> app message carries:  {"proto": "skrib-ipc", "v": 1, "type": ..., "seq": n, "t": ms}
``seq`` is strictly increasing per worker process so the app can drop duplicates and
out-of-order messages; ``t`` is milliseconds on the worker's monotonic clock.

stdout is reserved for these messages. Never ``print`` anything else from the worker.
See docs/PROTOCOL.md for the full contract.
"""

from __future__ import annotations

import json
import threading
import time
from typing import Any, TextIO

from . import PROTOCOL_NAME, PROTOCOL_VERSION

MAX_LINE_BYTES = 64 * 1024

# worker -> app
EVENT_TYPES = frozenset({"hello", "status", "gesture", "telemetry", "preview", "error", "pong", "bye"})
# app -> worker
COMMAND_TYPES = frozenset({"ping", "configure", "pause", "resume", "preview", "shutdown"})
GESTURE_PHASES = frozenset({"trigger", "start", "update", "end"})
STATUS_STATES = frozenset(
    {
        "starting",
        "ready",
        "paused",
        "camera_unavailable",
        "camera_lost",
        "hand_detected",
        "hand_lost",
        "model_error",
        "stopping",
    }
)


class ProtocolError(ValueError):
    pass


def monotonic_ms() -> int:
    return time.monotonic_ns() // 1_000_000


class ProtocolWriter:
    """Thread-safe writer that serialises events as single JSON lines."""

    def __init__(self, stream: TextIO, clock=monotonic_ms):
        self._stream = stream
        self._lock = threading.Lock()
        self._seq = 0
        self._clock = clock
        self._closed = False

    @property
    def seq(self) -> int:
        return self._seq

    def send(self, msg_type: str, **payload: Any) -> bool:
        if msg_type not in EVENT_TYPES:
            raise ProtocolError(f"unknown event type: {msg_type}")
        with self._lock:
            if self._closed:
                return False
            self._seq += 1
            msg = {"proto": PROTOCOL_NAME, "v": PROTOCOL_VERSION, "type": msg_type, "seq": self._seq, "t": self._clock()}
            msg.update(payload)
            line = encode(msg)
            try:
                self._stream.write(line + "\n")
                self._stream.flush()
            except (BrokenPipeError, OSError, ValueError):
                # app went away; stop writing - the main loop notices via stdin EOF
                self._closed = True
                return False
            return True

    def close(self) -> None:
        with self._lock:
            self._closed = True


def encode(msg: dict[str, Any]) -> str:
    line = json.dumps(msg, separators=(",", ":"), ensure_ascii=True, allow_nan=False)
    if len(line) > MAX_LINE_BYTES:
        raise ProtocolError("message too large")
    return line


def decode_command(line: str) -> dict[str, Any]:
    """Parse and validate one app -> worker command line."""
    if len(line) > MAX_LINE_BYTES:
        raise ProtocolError("command too large")
    line = line.strip()
    if not line:
        raise ProtocolError("empty command")
    try:
        msg = json.loads(line)
    except json.JSONDecodeError as exc:
        raise ProtocolError(f"malformed JSON: {exc.msg}") from exc
    if not isinstance(msg, dict):
        raise ProtocolError("command must be a JSON object")
    if msg.get("proto") not in (None, PROTOCOL_NAME):
        raise ProtocolError("wrong protocol name")
    version = msg.get("v", PROTOCOL_VERSION)
    if version != PROTOCOL_VERSION:
        raise ProtocolError(f"unsupported protocol version {version}")
    ctype = msg.get("type")
    if ctype not in COMMAND_TYPES:
        raise ProtocolError(f"unknown command type: {ctype!r}")
    if ctype == "configure" and not isinstance(msg.get("config"), dict):
        raise ProtocolError("configure requires an object 'config'")
    if ctype == "preview" and not isinstance(msg.get("enabled"), bool):
        raise ProtocolError("preview requires boolean 'enabled'")
    return msg
