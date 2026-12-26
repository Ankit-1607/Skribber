# Gesture vocabulary evaluation

> **SYNTHETIC - logic validation only, not real-world accuracy.** Streams come from
> `skrib_worker.simulate` (`python -m skrib_ml.gesture_eval`). Real rates need recorded sessions
> (docs/REAL_CAMERA_CHECKS.md).

Conditions: 15fps/near (hand scale 0.18), 15fps/mid (hand scale 0.12), 15fps/far (hand scale 0.07), 30fps/near (hand scale 0.18), 30fps/mid (hand scale 0.12), 30fps/far (hand scale 0.07), 60fps/near (hand scale 0.18), 60fps/mid (hand scale 0.12), 60fps/far (hand scale 0.07).

## Positives

| family | expected | hits | missed | dup | recall | other gestures fired | latency p50 / p95 ms | visible stop after release p50 / p95 | end after release p50 / p95 | end after hand loss p50 / p95 |
|---|---|---|---|---|---|---|---|---|---|---|
| swipe_left | 54 | 51 | 3 | 0 | 0.9444 | - | 22.0 / 83.5 | - / - | - / - | - / - |
| swipe_right | 54 | 53 | 1 | 0 | 0.9815 | - | 32.0 / 69.4 | - / - | - / - | - / - |
| swipe_left_short | 54 | 11 | 43 | 0 | 0.2037 | - | 39.0 / 81.0 | - / - | - / - | - / - |
| swipe_right_short | 54 | 12 | 42 | 0 | 0.2222 | - | 51.0 / 74.3 | - / - | - / - | - / - |
| scroll_up | 54 | 54 | 0 | 0 | 1.0 | - | 112.0 / 154.8 | 0.0 / 75.1 | 69.5 / 107.4 | - / - |
| scroll_down | 54 | 52 | 2 | 0 | 0.963 | scroll_flat:2 | 115.5 / 216.9 | 0.0 / 81.5 | 68.0 / 109.0 | - / - |
| scroll_hand_lost | 54 | 54 | 0 | 0 | 1.0 | - | 120.5 / 179.9 | 0.0 / 136.0 | - / - | 134.0 / 138.0 |
| pinch_pan | 54 | 52 | 2 | 0 | 0.963 | select:1 | 141.5 / 219.9 | 68.0 / 118.6 | 68.0 / 118.6 | - / - |
| select | 54 | 54 | 0 | 0 | 1.0 | - | 67.0 / 87.2 | - / - | - / - | - / - |
| pause_toggle | 54 | 49 | 5 | 0 | 0.9074 | - | 412.0 / 458.6 | - / - | - / - | - / - |

## Negatives (false activations)

| set | minutes | false activations | false / min | by gesture |
|---|---|---|---|---|
| idle | 3.72 | 0 | 0.0 | - |
| conversational | 6.85 | 1 | 0.146 | swipe_left:1 |
| typing | 6.04 | 0 | 0.0 | - |
| confusers | 5.41 | 0 | 0.0 | - |

## By condition

| condition | recall (all positives) | duplicates | false / min (all negatives) |
|---|---|---|---|
| 15fps/near | 0.7333 | 0 | 0.0 |
| 15fps/mid | 0.8333 | 0 | 0.0 |
| 15fps/far | 0.8167 | 0 | 0.0 |
| 30fps/near | 0.8333 | 0 | 0.0 |
| 30fps/mid | 0.8333 | 0 | 0.0 |
| 30fps/far | 0.85 | 0 | 0.0 |
| 60fps/near | 0.8333 | 0 | 0.0 |
| 60fps/mid | 0.8333 | 0 | 0.405 |
| 60fps/far | 0.8 | 0 | 0.0 |

Stop latency when the app pauses gesture control during a scroll: p50 0.0 ms, p95 0.0 ms (the policy emits `end` synchronously on `pause`).

Latency definitions: discrete gestures - publish time minus the end of the motion (end of the stroke;
start of the release for `select`; first fist frame for `pause_toggle`). Continuous gestures - `start`
minus pose onset (scroll) or minus movement start (pinch_pan). Stop - `end` minus the first frame after
the pose was released or the hand disappeared. Simulated time only: excludes camera exposure/transfer,
MediaPipe detection, IPC and UI rendering (see gesture_latency.md).

## Targets (proposed, synthetic gate)

| target | value | threshold | result |
|---|---|---|---|
| swipe_left recall | 0.9444 | >= 0.9 | PASS |
| swipe_right recall | 0.9815 | >= 0.9 | PASS |
| scroll_up / scroll_down recall (min) | 0.963 | >= 0.95 | PASS |
| pinch_pan recall | 0.963 | >= 0.9 | PASS |
| select recall | 1.0 | >= 0.95 | PASS |
| pause_toggle recall | 0.9074 | >= 0.85 | PASS |
| duplicates (all positives) | 0 | <= 0 | PASS |
| discrete false / min, idle | 0.0 | <= 0.25 | PASS |
| discrete false / min, conversational | 0.146 | <= 0.25 | PASS |
| discrete false / min, typing | 0.0 | <= 0.25 | PASS |
| any false / min, confusers | 0.0 | <= 0.25 | PASS |
| continuous false starts / min, idle | 0.0 | <= 0.5 | PASS |
| continuous false starts / min, conversational + typing | 0.0 | <= 0.5 | PASS |
| swipe latency p95 after stroke end (ms) | 83.5 | <= 100 | PASS |
| select latency p95 after release onset (ms) | 87.2 | <= 150 | PASS |
| scroll start p95 after pose onset (ms) | 216.9 | <= 250 | PASS |
| pinch_pan start p95 after movement start (ms) | 219.9 | <= 250 | PASS |
| visible stop p95 after pose release (ms) | 118.6 | <= 120 | PASS |
| end p95 after hand loss (ms) | 138.0 | <= 200 | PASS |
| stop p95 after app pause (ms) | 0.0 | <= 50 | PASS |

## Baseline: same evaluation, recognizer before this change (reps 4)

| family / set | before |
|---|---|
| swipe_left | 7/36 |
| swipe_right | 14/36 |
| swipe_left_short | 0/36 |
| swipe_right_short | 0/36 |
| scroll_up | 36/36 (+19 flat/duplicate scroll sessions) |
| scroll_down | 33/36 (+15 flat) |
| scroll_hand_lost | 35/36 (+17 flat) |
| pinch_pan | n/a (not implemented) |
| select | n/a |
| pause_toggle | n/a |
| idle | 0.0 / min |
| conversational | 0.438 / min (swipe_right 2, scroll 1) |
| typing | 0.0 / min |
| confusers | 0.0 / min |
