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
| `gesture` | `gesture`, `phase`, `value`, `confidence`; additive: `dx`, `dy` (pinch_pan), `t_frame`, `lat` | `phase` ∈ `trigger` (discrete, fires once), `start` / `update` / `end` (continuous). For `scroll`, `value` ∈ [-1, 1] (sign = direction). See *Gesture events* below. |
| `telemetry` | `fps`, `hand`, `policy`, `process_ms_p50/p95`, `e2e_ms_p50/p95`, `events`, `uptime_ms`, plus input stats (`camera_frames`, `dropped_frames`, `detect_ms_p50/p95`, `camera_resolution`) | About 1 Hz. No images, no landmarks. |
| `preview` | `hand`, `candidates[{name, confidence, value}]`, `policy{discrete, continuous, armed, paused}`, optional `recognizer{pose, stroke, swipe_rejection, swipe_result_age_ms, scroll, scroll_stop}` (kinematic; `scroll`/`scroll_stop` only with finger_motion), and if a hand is present: `handedness`, `score`, `pose`, `x`, `y` | Only while preview is enabled (diagnostics / calibration), ≤ 10 Hz. Derived values only, never frames. |
| `error` | `code`, `message`, `fatal` | Codes: `bad_command`, `bad_config`, `restart_required`, `model_error`. `fatal: true` is followed by exit. |
| `pong` | `id` | Reply to `ping`. |
| `bye` | `reason` | Last message before a clean exit. |

Gesture names: `swipe_left`, `swipe_right`, `scroll`, `pinch_pan`, `select`, `pause_toggle`
(kinematic), plus `next_note`, `prev_note`, `zoom_in`, `zoom_out`, `scroll_up`, `scroll_down`
(model-based recognizers). The app maps names to actions through the active profile
(`GestureProfile`). Unknown names are ignored. Vocabulary, poses and evaluation: docs/GESTURES.md.

### Gesture events

| gesture | kind | phases | `value` | extra fields |
|---|---|---|---|---|
| `swipe_left`, `swipe_right` | discrete | `trigger` | 0 | — |
| `select` | discrete | `trigger` | 0 | — |
| `pause_toggle` | discrete | `trigger` | 0 | — |
| `scroll` | continuous | `start`, `update`…, `end` | [-1, 1], + = up | — |
| `pinch_pan` | continuous | `start`, `update`…, `end` | 0 | `dx`, `dy` |

* **`dx`, `dy`** (`pinch_pan` `start`/`update`, number): cumulative pan offset since the pan
  started, in *hand units* (1 = wrist→middle-knuckle length, so it is independent of camera
  distance), smoothed. `+dx` = towards the user's right, `+dy` = down. Apply the change since the
  previous event. An `update` is sent when either value changes by ≥ `policy.pan_min_delta`.
* **Release / hand loss** (continuous gestures): when the pose is released or the hand disappears,
  `scroll` sends an immediate `update` with `value` 0, meaning *stop scrolling now* (`pinch_pan`
  always has `value` 0; its motion stops because `dx`/`dy` stop changing). The `end` follows after `policy.release_grace_ms` (pose released) or
  `policy.tracking_loss_ms` (hand lost). If the pose returns within the grace period, the gesture
  continues without a new `start`. The app must stop motion on the value-0 update, not only on `end`.
* **Switching**: a different continuous gesture starting while one is active ends the active one first.
* **`pause_toggle` while paused**: after `pause`, the worker emits no gestures **except**
  `pause_toggle`, so the user can resume hands-free. The app decides what it does (normally send
  `resume`, or `pause` when not paused). `pause`/`reset` themselves emit `end` events without `lat`.
* **`t_frame`** (int, worker monotonic ms, same clock as the envelope `t`): capture time of the
  camera frame that produced the event. `t − t_frame` is the worker-side delay; the app can measure
  its own dispatch/render delay against the arrival time of the line.
* **`lat`** (object, diagnostics; all ms): `queue_ms` (frame age when detection started),
  `detect_ms` (MediaPipe hand detection), `recog_ms` (recognizer + policy step), `policy_ms` (time
  the policy held the candidate before publishing: hold/hysteresis), optional `motion_ms` (from the
  detected motion/pose onset to the deciding frame), optional `total_ms` (worker publish time −
  `t_frame`; only when the frame clock is real time, i.e. camera input). Simulated input reports 0
  for `queue_ms`/`detect_ms`. Receivers must treat every `lat` field as optional.

## Commands (app → worker)

`proto` and `v` are optional on commands. If present, they must match.

| type | Fields | Effect |
|---|---|---|
| `ping` | `id` (any) | Worker replies `pong` with the same `id`. |
| `configure` | `config` (object, partial worker config) | Hot-applies policy and recognizer thresholds. Sections that need a new camera, tracker or model (`camera`, `tracker`, `recognizer`) return `error restart_required`. The app never sends those: it restarts the worker for such changes. Invalid values return `error bad_config`, and the old config stays active. |
| `pause` / `resume` | | Stop / restart emitting gestures. Pausing ends an active continuous gesture (`end` event), and resuming starts from a clean policy state. While paused only `pause_toggle` is still emitted. |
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
 │                    ◄── gesture scroll start / update… / update(value 0) / end
 │                    ◄── gesture pinch_pan start {dx,dy} / update… / end
 │ shutdown     ──►
 │                    ◄── status stopping, bye      (exit 0)
```

## Versioning rules

Additive payload fields do not change `v`, and receivers must ignore unknown fields. Removing or
renaming a field, or changing semantics, requires `v = 2` and an app that accepts it.
