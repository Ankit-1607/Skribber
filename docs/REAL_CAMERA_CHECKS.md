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
| H6 | Mirror on and off | Move your relaxed hand **left to right** | Fires *swipe left* (Next note in the Work profile) in both modes |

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
| 2026-12-27 | Laptop built-in camera | H1–H6 | Passed (user-reported) | Individual check results were not supplied. |

## Gestures

Run these after changing gesture code or thresholds (default sensitivity, camera at desk distance
~50–70 cm unless stated). Enable *preview* in the practice dialog to see the detected pose. For
latency checks, log the `t_frame` and `lat` fields of `gesture` events (docs/PROTOCOL.md). Record
pass counts, not just pass/fail. Synthetic expectations: docs/reports/gesture_eval_synthetic.md.

| # | Action | Expected |
|---|---|---|
| G1 | With a relaxed hand, do 10 strokes from left to right and 10 from right to left, letting the palm face naturally. Repeat with the other hand. | ≥ 9/10 per gesture and hand; Swipe Left and Swipe Right respectively, once each |
| G2 | Repeat G1 sitting close (~35 cm) and far (~1 m) from the camera | Same as G1 |
| G3 | Talk for 3 minutes with natural hand gesticulation in view, then type for 3 minutes with hands in view | ≤ 1 swipe in total; no select / pause_toggle; no pan |
| G4 | Hold a pen in a writing grip and move the hand around for 2 minutes; pick up and drink from a cup | No pinch_pan, no select |
| G5 | In a long note in the editor (not the practice dialog), keep the wrist still. Flick one finger or several fingers up and hold them there for ~3 s, then bring them back. Repeat 10 times without removing the hand from view, then with downward flicks, then with each hand. Try both a slow and a quick return. | The note keeps scrolling down for the whole hold (up for downward flicks) and stops within ~0.3 s of starting to bring the fingers back. It never scrolls the other way on the return. Every repetition works without moving the hand out of view. Record how many of the 10 start, keep going through the hold, and stop on return. |
| G5b | During a G5 hold: (a) press F8; (b) move the hand out of view; (c) move or turn the whole hand. Then bring the fingers back. | Scrolling stops at once each time; it doesn't restart when F8 resumes or the hand comes back; bringing the fingers back doesn't scroll the other way. |
| G5c | Open *Gestures › Practice* while doing G1 and G5, and read the lines under the strength bars | Each missed swipe shows a reason ("not counted, …"); during a hold it shows "scrolling while your fingers stay there". Note the reasons for misses in the log |
| G6 | Pinch, hold ~0.2 s, move in a circle, release | pinch_pan follows the movement in the right direction (+x your right, +y down) and stops on release; no select at the release |
| G7 | 10× pinch, hold still ~0.5 s, release | ≥ 9/10 select; 10 quick pinch taps (< 0.2 s) give no select |
| G8 | Open palm still ~1 s, then close into a fist and hold; repeat while paused | pause_toggle once per sequence, also while paused; waving or a brief palm then fist does not toggle |
| G9 | During G1, collect `lat` from 20 swipe events (camera input) | Report p50/p95 of `detect_ms`, `queue_ms`, `total_ms` and the app's own arrival → action delay. Compare with docs/reports/gesture_latency.md (modelled worker-side ~190 ms p50) |
| G10 | Dim light / backlight (window behind you): repeat G1 and G7 five times each | Note recall; no extra false activations compared with G3 |
| G11 | Camera forced to 15 fps (if the driver allows it): repeat G1 | Swipes still fire (time-based thresholds) |
| G12 | Repeat G1, bringing your hand back to the starting position immediately after each swipe | ≥ 9/10 per direction, with no opposite or duplicate action |
| G13 | Raise and lower the whole hand without bending the fingers. Then flick your fingers, drop the hand out of view mid-scroll, and finish with a swipe. | Whole-hand movement doesn't scroll; scroll stops on hand loss; the next swipe still switches notes. |
| G14 | With the Work profile, flick-and-hold to scroll, bring the fingers back, wait ~0.5 s, then move your hand left to right in the editor | The scroll stops, then the swipe switches to the next note (Swipe Left) |
| G15 | Repeat G1 and G5 with the hand upright, rolled sideways, and tilted toward the camera. Keep the whole hand in view and hold each angle steady during the gesture. | Record starts, misses, direction, and stops separately for each angle and gesture. Scroll should hold and stop without reversing; swipes should still require a sideways stroke. |
| G16 | Select `pose_controls` under *Settings › Camera & engine*. In a long note, hold index and middle fingers still for a moment, then move the hand up or down. Return to center, lower your fingers, and try losing tracking mid-scroll. | Scroll follows the direction of hand movement and stops at center, release or tracking loss. Record results for each direction and angle. |
| G17 | With `pose_controls` and the Work profile active, hold just the index finger still briefly, then slide left or right slowly. Keep pointing as you return, then release and repeat. | Exactly one navigation per slide, none on the return and no scrolling. Open-palm swipes and ordinary finger flicks do not trigger navigation. |
| G18 | With `kinematic`, flick and hold to scroll. Bring your fingers partway back until scrolling stops. Hold them still briefly, then flick in the opposite direction without taking your hand out of view. Repeat starting in both directions. | The return only stops scrolling. The new flick starts scrolling the other way. |
| G19 | With `kinematic` and Work active, focus a note that isn't last in the vault. Make a quick rightward swipe, ease back slightly at the end, and repeat from rest after the cooldown. | One Next note action per swipe, none on the return. |
| G20 | With the Work profile, pinch and release after a still hold with (a) an editor link suggestion highlighted, (b) a graph node panned under the stationary mouse pointer after releasing the pan pinch, and (c) a note highlighted in the Notes list. Use a separate pinch for each action. | (a) Complete the link without navigating, (b) open the node now beneath the pointer, (c) open the highlighted note. Repeat (a) with no suggestions: no action. |

### Gesture results log

| Date | Camera | Checks run | Result | Notes |
|---|---|---|---|---|
| 2026-12-27 | Laptop built-in camera | G1–G20 | Passed (user-reported) | User reports all gestures working; per-check counts were not supplied. Synthetic landmarks test recognition logic and injected events test UI routing; those remain separate from real-camera checks. |
