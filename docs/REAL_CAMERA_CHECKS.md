# Real-camera checks

Automated tests use synthetic landmarks and cannot prove behaviour with a real webcam and real
hands. Run these checks on a machine with a camera after changing tracking, handedness or gesture
code, and record the results (date, camera model, lighting) in the table at the end.

Open *Hands Free › Set up & practice gestures…*. The status line under the preview reports the
**physical** hand Skrib is tracking.

## 1. Handedness and mirroring

| # | Setting | Action | Expected |
|---|---|---|---|
| H1 | Mirror preview **on** (default), controlling hand *Either* | Raise only your **right** hand | "Tracking your right hand" |
| H2 | same | Raise only your **left** hand | "Tracking your left hand" |
| H3 | Mirror preview **off** | Repeat H1 and H2 | Same labels as H1/H2 (the preview mirror never changes labels) |
| H4 | Controlling hand *Right* | Raise only your left hand | "Your left hand is visible but ignored…" and no gestures fire |
| H5 | Controlling hand *Right* | Raise both hands, then lower the right hand, then raise it again | Right hand tracked; while it is down nothing is tracked; it is reacquired when raised |
| H6 | Mirror on and off | Swipe your hand towards **your own left** | Fires *swipe left* (Next note in the Work profile) in both modes |

If H1/H2 are swapped in **both** mirror modes, your camera driver mirrors its image: enable
*Settings › Camera & engine › Camera already mirrors its image* and repeat.

The fix rests on the MediaPipe Tasks documentation (installed version 1.5.0,
`HandLandmarkerResult.handedness`): labels refer to the subject's physical hands for a non-mirrored
image, and a mirrored input inverts them. Skrib no longer flips frames before detection. It
converts coordinates to user view afterwards (`skrib_worker/tracker.py: to_user_view`), and unit
tests cover every combination.

## Results log

| Date | Camera | Checks run | Result | Notes |
|---|---|---|---|---|
| — | — | — | not yet run | No camera session was possible in the automated environment |

## Gestures

Run these after changing gesture code or thresholds (default sensitivity, camera at desk distance
~50–70 cm unless stated). Enable *preview* in the practice dialog to see the detected pose. For
latency checks, log the `t_frame` and `lat` fields of `gesture` events (docs/PROTOCOL.md). Record
pass counts, not just pass/fail. Synthetic expectations: docs/reports/gesture_eval_synthetic.md.

| # | Action | Expected |
|---|---|---|
| G1 | 10 swipes towards your left with a **relaxed** hand (fingers loosely open, not spread), then 10 towards your right | ≥ 9/10 each direction fire the matching swipe once; the return movement never fires the opposite swipe |
| G2 | Repeat G1 sitting close (~35 cm) and far (~1 m) from the camera | Same as G1 |
| G3 | Talk for 3 minutes with natural hand gesticulation in view, then type for 3 minutes with hands in view | ≤ 1 swipe in total; no select / pause_toggle; no pan |
| G4 | Hold a pen in a writing grip and move the hand around for 2 minutes; pick up and drink from a cup | No pinch_pan, no select |
| G5 | Two fingers up, move up and down; then drop the hand out of view mid-scroll | Scroll follows the hand; scrolling stops **immediately** on release and on hand loss (no coasting) |
| G6 | Pinch, hold ~0.2 s, move in a circle, release | pinch_pan follows the movement in the right direction (+x your right, +y down) and stops on release; no select at the release |
| G7 | 10× pinch, hold still ~0.5 s, release | ≥ 9/10 select; 10 quick pinch taps (< 0.2 s) give no select |
| G8 | Open palm still ~1 s, then close into a fist and hold; repeat while paused | pause_toggle once per sequence, also while paused; waving or a brief palm then fist does not toggle |
| G9 | During G1, collect `lat` from 20 swipe events (camera input) | Report p50/p95 of `detect_ms`, `queue_ms`, `total_ms` and the app's own arrival → action delay. Compare with docs/reports/gesture_latency.md (modelled worker-side ~190 ms p50) |
| G10 | Dim light / backlight (window behind you): repeat G1 and G7 five times each | Note recall; no extra false activations compared with G3 |
| G11 | Camera forced to 15 fps (if the driver allows it): repeat G1 | Swipes still fire (time-based thresholds) |

### Gesture results log

| Date | Camera | Checks run | Result | Notes |
|---|---|---|---|---|
| — | — | G1–G11 | not yet run | Synthetic only so far (no camera in the automated environment) |
