"""CLI entry point: ``python -m skrib_worker [--config FILE] [--simulate SCENARIO]``."""

from __future__ import annotations

import argparse
import io
import json
import logging
import logging.handlers
import os
import queue
import sys

from . import PROTOCOL_VERSION, __version__
from . import config as config_mod
from .protocol import ProtocolWriter


class _RedactFilter(logging.Filter):
    """Defence in depth: never let landmark arrays or note text slip into logs."""

    def filter(self, record: logging.LogRecord) -> bool:
        msg = record.getMessage()
        if "landmark" in msg.lower() and "[" in msg and len(msg) > 200:
            record.msg, record.args = "[redacted landmark data]", ()
        return True


def setup_logging(level: str, log_dir: str | None, session: str) -> None:
    fmt = logging.Formatter(f"%(asctime)s %(levelname)s [%(name)s] [session={session or '-'}] %(message)s")
    root = logging.getLogger()
    root.setLevel(getattr(logging, level.upper(), logging.INFO))
    err = logging.StreamHandler(sys.stderr)
    err.setFormatter(fmt)
    err.addFilter(_RedactFilter())
    root.addHandler(err)
    if log_dir:
        os.makedirs(log_dir, exist_ok=True)
        fh = logging.handlers.RotatingFileHandler(os.path.join(log_dir, "worker.log"), maxBytes=1_000_000, backupCount=3, encoding="utf-8")
        fh.setFormatter(fmt)
        fh.addFilter(_RedactFilter())
        root.addHandler(fh)


def self_test() -> dict:
    """Report whether the runtime can start (imports, hand model). No camera access."""
    report: dict = {"worker_version": __version__, "protocol_version": PROTOCOL_VERSION, "python": sys.version.split()[0]}
    for mod in ("numpy", "cv2", "mediapipe"):
        try:
            m = __import__(mod)
            report[mod] = getattr(m, "__version__", "ok")
        except Exception as exc:  # pragma: no cover - environment specific
            report[mod] = f"ERROR: {exc}"
    from .tracker import default_model_path

    path = default_model_path()
    report["hand_model"] = path if os.path.isfile(path) else f"MISSING: {path}"
    report["ok"] = all(not str(v).startswith(("ERROR", "MISSING")) for v in report.values())
    return report


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(prog="skrib_worker", description="Skrib local gesture worker")
    ap.add_argument("--config", help="worker config JSON")
    ap.add_argument("--simulate", metavar="SCENARIO", help="use a synthetic hand stream (built-in name or JSON file)")
    ap.add_argument("--fast", action="store_true", help="simulation: do not pace frames in real time")
    ap.add_argument("--loop", action="store_true", help="simulation: repeat the scenario")
    ap.add_argument("--seed", type=int, default=0)
    ap.add_argument("--session", default="", help="correlation id for logs")
    ap.add_argument("--log-dir", default=None)
    ap.add_argument("--log-level", default="INFO")
    ap.add_argument("--self-test", action="store_true")
    ap.add_argument("--version", action="store_true")
    ap.add_argument("--print-default-config", action="store_true")
    ap.add_argument("--crash-after-ms", type=int, default=0, help=argparse.SUPPRESS)  # test hook
    ap.add_argument("--hang-after-ms", type=int, default=0, help=argparse.SUPPRESS)  # test hook
    args = ap.parse_args(argv)

    # stdout is protocol-only: grab the real stream, then point sys.stdout at stderr so that
    # any stray print() from a dependency cannot corrupt the protocol channel
    proto_out = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", newline="\n", line_buffering=False)
    sys.stdout = sys.stderr

    if args.version:
        proto_out.write(json.dumps({"worker_version": __version__, "protocol_version": PROTOCOL_VERSION}) + "\n")
        proto_out.flush()
        return 0
    if args.print_default_config:
        proto_out.write(json.dumps(config_mod.WorkerConfig().to_dict(), indent=2) + "\n")
        proto_out.flush()
        return 0
    if args.self_test:
        report = self_test()
        proto_out.write(json.dumps(report) + "\n")
        proto_out.flush()
        return 0 if report["ok"] else 1

    setup_logging(args.log_level, args.log_dir, args.session)
    log = logging.getLogger("skrib.main")
    writer = ProtocolWriter(proto_out)
    try:
        cfg = config_mod.load(args.config)
    except (config_mod.ConfigError, OSError) as exc:
        writer.send("error", code="bad_config", message=str(exc), fatal=True)
        return 2

    from .worker import CameraInput, SimulatedInput, Worker, stdin_reader

    commands: "queue.Queue[str | None]" = queue.Queue()
    stdin_reader(sys.stdin, commands)
    worker = Worker(cfg, writer, commands, args.session, args.crash_after_ms, args.hang_after_ms)
    try:
        if args.simulate:
            from .simulate import load_scenario

            provider = SimulatedInput(load_scenario(args.simulate), realtime=not args.fast, loop=args.loop, seed=args.seed, on_status=worker.status)
        else:
            provider = CameraInput(cfg, worker.status)
    except FileNotFoundError as exc:
        writer.send("error", code="model_error", message=str(exc), fatal=True)
        worker.status("model_error", str(exc))
        return 3
    except Exception as exc:
        log.exception("input initialisation failed")
        writer.send("error", code="input_error", message=f"{type(exc).__name__}: {exc}", fatal=True)
        return 4
    log.info("worker %s started (input=%s, recognizer=%s, finger_motion=%s)", __version__, provider.kind, cfg.recognizer.kind,
             cfg.kinematic.finger_motion if cfg.recognizer.kind == "kinematic" else "n/a")
    code = worker.run(provider)
    writer.close()
    return code


if __name__ == "__main__":
    sys.exit(main())
