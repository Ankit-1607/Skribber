"""Skrib gesture worker: local, offline hand-gesture perception for the Skrib desktop app.

Process model: one worker process per app session. stdout carries ONLY newline-delimited
JSON protocol messages (see docs/PROTOCOL.md); all diagnostics go to stderr / log files.
"""

__version__ = "2.0.0"
PROTOCOL_NAME = "skrib-ipc"
PROTOCOL_VERSION = 1
