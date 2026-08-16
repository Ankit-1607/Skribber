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
