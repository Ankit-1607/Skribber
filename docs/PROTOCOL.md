# App ↔ worker protocol: `skrib-ipc` v1

The Skrib app starts the gesture worker as a child process. Messages are **newline-delimited
JSON** (UTF-8 / ASCII-escaped, one object per line, at most 64 KiB per line).

| Channel | Direction | Content |
|---|---|---|
| stdin | app → worker | Commands |
| stdout | worker → app | Events **only**. The worker redirects stray `print`s to stderr. |
| stderr | worker → app | Human-readable diagnostics, forwarded into the app log as `[worker] …` |

Implementations: `gesture-worker/skrib_worker/protocol.py` (worker) and
`src/skrib/ipc/Protocol.java` (app). Both sides have tests for malformed, unknown,
wrong-version and out-of-order messages.

## Envelope (worker → app)

```json
{"proto": "skrib-ipc", "v": 1, "type": "gesture", "seq": 42, "t": 1234567, ...payload}
```

- `seq` increases strictly per worker process. The app drops messages whose `seq` is not greater
  than the last one accepted (duplicates, reordering).
- `t` is milliseconds on the worker's monotonic clock. Use it only for durations.
- Unknown `type`, a wrong `proto`, or `v ≠ 1` is rejected and logged. A wrong version in `hello`
  is fatal for that worker (`FAILED: incompatible worker protocol`).

## Events (worker → app)

| type | Payload | Notes |
|---|---|---|
| `hello` | `protocol`, `protocol_version`, `worker_version`, `pid`, `input` (`camera`\|`simulated`), `recognizer` (object), `session` | **Must be the first line.** The handshake completes when it arrives. |
| `status` | `state`, `detail` | `state` ∈ `starting`, `ready`, `paused`, `camera_unavailable`, `camera_lost`, `hand_detected`, `hand_lost`, `model_error`, `stopping` |
| `gesture` | `gesture`, `phase`, `value`, `confidence` | `phase` ∈ `trigger` (discrete, fires once), `start` / `update` / `end` (continuous). For `scroll`, `value` ∈ [-1, 1] (sign = direction). |
| `telemetry` | `fps`, `hand`, `policy`, `process_ms_p50/p95`, `e2e_ms_p50/p95`, `events`, `uptime_ms`, plus input stats (`camera_frames`, `dropped_frames`, `detect_ms_p50/p95`, `camera_resolution`) | About 1 Hz. No images, no landmarks. |
| `preview` | `hand`, `candidates[{name, confidence, value}]`, and if a hand is present: `handedness`, `score`, `pose`, `x`, `y` | Only while preview is enabled (diagnostics / calibration), ≤ 10 Hz. Derived values only, never frames. |
| `error` | `code`, `message`, `fatal` | Codes: `bad_command`, `bad_config`, `restart_required`, `model_error`. `fatal: true` is followed by exit. |
| `pong` | `id` | Reply to `ping`. |
| `bye` | `reason` | Last message before a clean exit. |

Gesture names: `swipe_left`, `swipe_right`, `scroll` (kinematic), plus `next_note`, `prev_note`,
`zoom_in`, `zoom_out`, `scroll_up`, `scroll_down` (model-based recognizers). The app maps names to
actions through the active profile (`GestureProfile`). Unknown names are ignored.

## Commands (app → worker)

`proto` and `v` are optional on commands. If present, they must match.

| type | Fields | Effect |
|---|---|---|
| `ping` | `id` (any) | Worker replies `pong` with the same `id`. |
| `configure` | `config` (object, partial worker config) | Hot-applies policy and recognizer thresholds. Sections that need a new camera, tracker or model (`camera`, `tracker`, `recognizer`) return `error restart_required`. The app never sends those: it restarts the worker for such changes. Invalid values return `error bad_config`, and the old config stays active. |
| `pause` / `resume` | | Stop / restart emitting gestures. Pausing ends an active scroll (`end` event), and resuming starts from a clean policy state. |
| `preview` | `enabled` (bool) | Toggle `preview` events. |
| `shutdown` | | Clean exit: `status stopping`, `bye`, exit code 0. |

**stdin EOF** has the same effect as `shutdown`. That is how the worker notices the app died.

## Exit codes

| Code | Meaning | App reaction |
|---|---|---|
| 0 | Clean shutdown | — |
| 2 | Invalid configuration file / arguments | FAILED, no restart |
| 3 | Model error (missing or incompatible model) | FAILED, no restart, message shown |
| other | Crash | Restart with backoff (up to `workerMaxRestarts`) |

## Sequence

```
app                                   worker
 │ spawn (--config f --session id --log-dir d [--simulate s --loop])
 │                    ◄── hello
 │                    ◄── status starting / ready
 │ ping {id:1}  ──►
 │                    ◄── pong {id:1}
 │                    ◄── gesture swipe_left trigger
 │                    ◄── gesture scroll start / update… / end
 │ shutdown     ──►
 │                    ◄── status stopping, bye      (exit 0)
```

## Versioning rules

Additive payload fields do not change `v`, and receivers must ignore unknown fields. Removing or
renaming a field, or changing semantics, requires `v = 2` and an app that accepts it.
