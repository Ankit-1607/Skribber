"""Integration tests: run the real worker process in simulation mode (no webcam)."""

from __future__ import annotations

import json
import os
import subprocess
import sys
import time

import pytest

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def start(*args, env=None):
    return subprocess.Popen(
        [sys.executable, "-m", "skrib_worker", *args],
        cwd=ROOT,
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        env=env,
    )


def read_all(proc, send=None, timeout=30, close_after_hello=False):
    """Read protocol messages until 'bye' (or EOF). Commands in ``send`` are written only
    after the hello handshake, keeping stdin open so a slow interpreter start-up cannot race
    with stdin EOF (which the worker treats as 'app gone')."""
    msgs = []
    deadline = time.monotonic() + timeout
    for line in proc.stdout:
        msg = json.loads(line)
        msgs.append(msg)
        if msg["type"] == "hello":
            if send:
                proc.stdin.write(send)
                proc.stdin.flush()
            if close_after_hello:
                proc.stdin.close()
        if msg["type"] == "bye" or time.monotonic() > deadline:
            break
    try:
        proc.stdin.close()
    except OSError:
        pass
    err = proc.stderr.read()
    proc.wait(timeout=10)
    return msgs, err


def test_stdout_is_protocol_only_and_handshake_first():
    p = start("--simulate", "demo", "--fast")
    msgs, err = read_all(p)
    assert msgs[0]["type"] == "hello"
    assert msgs[0]["protocol_version"] == 1
    assert all(m["proto"] == "skrib-ipc" for m in msgs)
    seqs = [m["seq"] for m in msgs]
    assert seqs == sorted(seqs) and len(set(seqs)) == len(seqs)
    assert msgs[-1]["type"] == "bye"
    assert p.returncode == 0


def test_demo_scenario_events():
    p = start("--simulate", "demo", "--fast")
    msgs, _ = read_all(p)
    g = [(m["gesture"], m["phase"]) for m in msgs if m["type"] == "gesture" and m["phase"] != "update"]
    assert g == [("swipe_left", "trigger"), ("swipe_right", "trigger"), ("scroll", "start"), ("scroll", "end"), ("scroll", "start"), ("scroll", "end")]


def test_ping_pause_resume_shutdown_and_bad_command():
    p = start("--simulate", "idle", "--loop")
    cmds = [
        '{"type":"ping","id":1}',
        "garbage",
        '{"type":"pause"}',
        '{"type":"resume"}',
        '{"type":"configure","config":{"policy":{"sensitivity":1.4}}}',
        '{"type":"configure","config":{"policy":{"sensitivity":99}}}',
        '{"type":"shutdown"}',
    ]
    msgs, _ = read_all(p, send="\n".join(cmds) + "\n")
    types = [m["type"] for m in msgs]
    assert "pong" in types and types[-1] == "bye"
    errors = [m["code"] for m in msgs if m["type"] == "error"]
    assert errors == ["bad_command", "bad_config"]
    states = [m["state"] for m in msgs if m["type"] == "status"]
    assert "paused" in states
    assert p.returncode == 0


def test_stdin_eof_exits_promptly():
    p = start("--simulate", "idle", "--loop")
    msgs, _ = read_all(p, close_after_hello=True)
    assert msgs[-1]["type"] == "bye" and p.returncode == 0


def test_bad_config_is_fatal_error(tmp_path):
    cfg = tmp_path / "bad.json"
    cfg.write_text(json.dumps({"camera": {"fps": 1000}}))
    p = start("--config", str(cfg), "--simulate", "idle")
    msgs, _ = read_all(p)
    assert msgs[0]["type"] == "error" and msgs[0]["fatal"] is True and msgs[0]["code"] == "bad_config"
    assert p.returncode == 2


def test_missing_model_reports_model_error(tmp_path):
    cfg = tmp_path / "c.json"
    cfg.write_text(json.dumps({"recognizer": {"kind": "temporal", "model_path": str(tmp_path / "none.npz")}}))
    p = start("--config", str(cfg), "--simulate", "idle")
    msgs, _ = read_all(p)
    assert any(m["type"] == "error" and m["code"] == "model_error" for m in msgs)
    assert p.returncode == 3


def test_simulated_crash_exit_code():
    p = start("--simulate", "idle", "--loop", "--crash-after-ms", "300")
    p.wait(timeout=15)
    assert p.returncode == 3
    p.stdin.close()
    p.stdout.close()
    p.stderr.close()


def test_self_test_reports_ok():
    out = subprocess.run([sys.executable, "-m", "skrib_worker", "--self-test"], cwd=ROOT, capture_output=True, text=True, timeout=60)
    report = json.loads(out.stdout)
    if not report["ok"]:
        pytest.skip(f"runtime incomplete: {report}")
    assert out.returncode == 0


def test_preview_shows_recognizer_diagnostics_and_policy_state(tmp_path):
    """The practice preview must be able to tell a missed stroke from an event the policy held back."""
    cfg = tmp_path / "cfg.json"
    cfg.write_text(json.dumps({"kinematic": {"finger_motion": True}}), encoding="utf-8")
    p = start("--config", str(cfg), "--simulate", "idle", "--loop")
    hello, preview = None, None
    deadline = time.monotonic() + 30
    for line in p.stdout:
        msg = json.loads(line)
        if msg["type"] == "hello":
            hello = msg
            p.stdin.write('{"type":"preview","enabled":true}\n')
            p.stdin.flush()
        elif msg["type"] == "preview" and msg.get("hand"):
            preview = msg
            p.stdin.write('{"type":"shutdown"}\n')
            p.stdin.flush()
        if msg["type"] == "bye" or time.monotonic() > deadline:
            break
    p.stdin.close()
    p.wait(timeout=10)
    assert hello["recognizer"]["finger_motion"] is True
    assert preview is not None
    diag = preview["recognizer"]
    assert diag["scroll"] in ("settling", "ready", "hold")
    assert "swipe_rejection" in diag and "stroke" in diag
    assert set(preview["policy"]) >= {"discrete", "continuous", "armed", "paused"}
    assert "landmarks" not in json.dumps(preview)
