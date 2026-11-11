# Gesture latency: instrumentation, budget and model

> **SYNTHETIC + MODELLED. No real-camera measurement yet.** The recognizer numbers come from
> simulated landmark streams (`python -m skrib_ml.gesture_eval`). Camera and detection numbers are
> either the measured MediaPipe baseline (docs/BASELINE.md: empty frame, CPU) or a model. Real
> numbers need a camera session with the `lat` fields described below (docs/REAL_CAMERA_CHECKS.md G9).

## 1. What is instrumented (worker side)

Every `gesture` event now carries `t_frame` and `lat` (additive, protocol v1 unchanged, see docs/PROTOCOL.md):

| field | meaning | source |
|---|---|---|
| `t_frame` | capture time of the frame that produced the event (worker monotonic ms) | camera thread timestamp |
| `lat.queue_ms` | frame age when detection started (latest-frame queue) | `CameraInput.next` |
| `lat.detect_ms` | MediaPipe hand detection for that frame | `CameraInput.next` |
| `lat.recog_ms` | recognizer + policy step for that frame | worker loop |
| `lat.policy_ms` | how long the policy held the candidate (hold frames / `min_ms`) before publishing | `GesturePolicy` |
| `lat.motion_ms` | detected motion / pose onset → deciding frame (swipe stroke onset, pinch onset, release onset) | recognizer `meta` |
| `lat.total_ms` | worker publish time − `t_frame` (camera input only) | worker |

The Java side completes the chain: line arrival time − (worker `t` + clock offset) for IPC, then its
own dispatch and render time. Because `t_frame` and the envelope `t` share one clock, the app can
compute the worker-side delay as `t − t_frame` without clock synchronisation.

## 2. Measured / synthetic components

| component | p50 | p95 | status |
|---|---|---|---|
| MediaPipe detection, empty 640×480 frame, CPU | 74 ms | 82 ms | measured (BASELINE.md); with a hand present: not measured |
| recognizer + policy step (`recog_ms`), 1 622 frames | 0.17 ms | 0.35 ms | measured on this machine (synthetic frames) |
| swipe decision after the stroke ends, 30 fps | 31.5–33 ms | 40–43 ms | synthetic |
| swipe decision after the stroke ends, 15 fps | 65 ms | 72–97 ms | synthetic |
| select after release onset (15 / 30 fps) | 66.5 / 70 ms | 117 / 92 ms | synthetic |
| scroll `start` after two-finger pose onset (15 / 30 fps) | 134 / 115 ms | 188 / 134 ms | synthetic (includes the 100 ms `min_ms` hold) |
| pinch_pan `start` after movement start (15 / 30 fps) | 139 / 148 ms | 232 / 214 ms | synthetic (dead zone + start-speed check) |
| pause_toggle after first fist frame | 408–420 ms | 441–477 ms | synthetic (deliberate 400 ms fist hold, by design) |
| scroll visible stop (value 0) after release (15 / 30 fps) | 0 ms | 106 / 81 ms | synthetic |
| continuous `end` after hand loss | ~134 ms | 138 ms | synthetic (`tracking_loss_ms` 120 + one frame) |
| stop after app `pause` | 0 ms | 0 ms | synthetic (synchronous `end`) |

All-condition values (15/30/60 fps × near/mid/far) are in gesture_eval_synthetic.md.

## 3. Modelled end-to-end budget (swipe, camera at 30 fps)

Detection takes ~74 ms, which is longer than the 33 ms frame interval. The latest-frame queue drops
stale frames, so the worker effectively processes **~13.5 frames/s**, and the recognizer behaves like
the 15 fps condition.

| stage | p50 | p95 | basis |
|---|---|---|---|
| camera exposure + transfer | 33 ms | 50 ms | modelled: about one frame (not measured) |
| queue age (frame waits for the detector) | 17 ms | 31 ms | modelled: uniform over one frame interval |
| hand detection | 74 ms | 82 ms | measured, empty frame |
| recognition decision after the stroke ends | 65 ms | 97 ms | synthetic, 15 fps condition |
| recognizer + policy compute | <1 ms | <1 ms | measured |
| IPC (stdout line → Java reader) | ~1 ms | ~2 ms | modelled |
| Java dispatch → next frame | 8 ms | 15 ms | **measured** (section 5), production FX path, injected events |
| **worker-side total (end of stroke → event written)** | **~190 ms** | **~260 ms** | sum; p95 values added, so this is pessimistic |

Main levers, in order: (1) detection cost. A smaller input resolution or a faster model would also
raise the effective frame rate, and that alone roughly halves the decision delay (15 → 30 fps:
65 → 32 ms p50). (2) Swipe end detection (`swipe_end_ratio`): a lower ratio fires earlier but reacts
to the eased end of a stroke. (3) Camera latency, which is driver dependent and visible in the
`queue_ms`/`t_frame` data.

Thresholds were **not** changed to chase latency. The swipe distance, duration and speed
thresholds are the same as before this change. The latency work is time-based features (the
same behaviour from 15 to 60 fps) and the immediate value-0 stop.

## 4. Before / after (same synthetic streaming eval, `skrib_ml.evaluate --synthetic-sessions 12`)

| metric | before | after |
|---|---|---|
| swipe latency p50 / p95 after stroke end | 34 / 57.5 ms | 34 / 43 ms |
| synthetic_mixed hits | 69 / 71 | 71 / 71 |
| synthetic_mixed false activations / min | 0.249 | 0.0 |
| synthetic_idle false activations / min | 0.0 | 0.0 |
| scroll stop on hand loss | `end` after `tracking_loss_ms` | value-0 update on the first missing frame, `end` after `tracking_loss_ms` |

## 5. App side (measured, 2026-12-24)

Measured by `GestureUiTest` (measurement pass) on this machine: Windows 11, 12 logical cores,
JDK 21.0.7, JavaFX 21.0.13, during a normal TestFX run. Real protocol lines were injected where the
worker's stdout reader delivers them, so parsing, the dispatcher, context routing, the registry
action and FX rendering are the production code. The camera and worker are **not** part of these
numbers; see sections 3–4 for them.

| metric | n | p50 | p95 | max | meaning |
|---|---|---|---|---|---|
| `app.queue_ms` | 40 | 0.3 ms | 0.6 ms | 0.9 ms | line arrival → UI task starts |
| `app.event_to_action_ms` | 40 | 2.0 ms | 2.8 ms | 3.3 ms | line arrival → action finished (swipe in the notes list) |
| `app.event_to_frame_ms` | 41 | 8.2 ms | 14.9 ms | 15.5 ms | line arrival → next rendered frame (pulse) after the action |
| `app.scroll_start_to_frame_ms` | 10 | 24.9 ms | 34.0 ms | 34.0 ms | scroll `start` arrival → first frame that moves the editor (includes the acceleration ramp's first whole pixel) |
| `app.scroll_stop_to_frame_ms` | 10 | 6.5 ms | 13.7 ms | 13.7 ms | value-0 `update` arrival → first frame without movement |

"Next frame" is the start of the next JavaFX pulse after the action ran; the pixels reach the
screen with that pulse's render plus display refresh (up to one more frame at 60 Hz). The same
metrics are collected live in the app and shown in *Hands Free › Diagnostics* (event → action,
event → next frame, scroll start/stop → frame, and the worker's frame → event delay from
`t − t_frame`).

**Combined estimate for a swipe** (camera at 30 fps): ~190 ms p50 worker side (modelled, section 3)
+ ~8 ms app side (measured) + ≤ 17 ms display ≈ **0.2 s** from the end of the hand movement to
the visible change. Not yet verified with a real camera (REAL_CAMERA_CHECKS.md G-series).

