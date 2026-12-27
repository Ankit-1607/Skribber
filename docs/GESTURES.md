# Hand gestures

Skrib's hand gestures are **optional**, run **locally** (camera frames and landmarks never leave
the gesture worker process), and work **only inside Skrib**. Every gesture action has a keyboard
or mouse equivalent. No gesture is bound to a destructive action.

Protocol details: docs/PROTOCOL.md. Worker configuration: docs/CONFIGURATION.md and
`gesture-worker/skrib_worker/config.py`. Evaluation: docs/reports/gesture_eval_synthetic.md and
docs/reports/gesture_latency.md.

## "Hand detected" vs "gesture recognized"

* **Hand detected** (`status hand_detected` / `hand_lost`, `preview.hand`): MediaPipe found a hand
  that matches the *controlling hand* setting. It means the camera sees a hand and nothing more. No
  action follows from detection alone.
* **Gesture recognized** (`gesture` event): the recognizer saw a specific pose and motion pattern,
  and the policy confirmed it (confidence, hold time, cooldown, return-stroke suppression). Only
  these events can trigger actions. A visible, moving hand with no event means *detected, not
  recognized*. That outcome is intended for conversation, typing and resting hands.

## Vocabulary (kinematic recognizer)

Distances are in **hand units** (1 = wrist → middle-finger knuckle), so behaviour does not depend on
how far the hand is from the camera. Times are in milliseconds, so behaviour does not depend on the
frame rate (verified at 15, 30 and 60 fps).

| gesture | how to do it | kind / phases | event fields | suggested action |
|---|---|---|---|---|
| `swipe_left` / `swipe_right` | With a relaxed, open hand, move left to right for Swipe Left or right to left for Swipe Right. No particular palm orientation is required. Use a quick, mostly horizontal stroke of ≥ 1.6 hand units (÷ sensitivity) within 600 ms. | discrete, `trigger` | — | next / previous (note, tab, page) |
| `scroll` | Keep your wrist still. Flick any finger(s) up and hold them there to keep scrolling down, or down and hold to keep scrolling up. Bringing them back stops scrolling (never reverses it). Repeat without moving your hand out of view. | continuous, `start`/`update`/`end` | `value` ∈ [-1, 1], + = up | scroll the focused view |
| `pinch_pan` | Pinch thumb and index, hold briefly still (~150 ms), then move. Release to stop. | continuous, `start`/`update`/`end` | `dx`, `dy` (cumulative hand units, +x right, +y down) | pan a canvas or graph |
| `select` | Pinch, hold still ≥ 350 ms, release without moving. | discrete, `trigger` | — | open or activate the focused / hovered item (non-destructive) |
| `pause_toggle` | Show a still open palm for ~1 s, then close it into a fist and hold the fist still ~0.4 s. | discrete, `trigger` | — | pause / resume gesture control (opt-in) |

`pause_toggle` is still delivered while the worker is paused, so the user can resume hands-free.

The desktop camera enables `kinematic.finger_motion`. Built-in simulations and standalone
worker configs that omit this option use the legacy two-finger scroll and motion-named swipes.
Finger scroll (`finger_motion`) is a small state machine in `KinematicRecognizer._finger_scroll`:

1. **Flick**: fingertip movement relative to the finger bases of ≥ 0.16 hand units at ≥ 2.3 hand
   units/s within 75–180 ms, mostly along the length of the palm, all flicked fingers the same
   way, while the palm itself stays put (whole-hand motion and pinches are rejected). Measuring
   along the palm instead of the webcam's vertical axis makes a tilted hand less likely to miss.
   The fingertips' actual vertical movement sets the scroll direction. A flick with no clear
   up/down movement is ignored instead of guessing. The hand must have been tracked for
   `finger_settle_ms` (150 ms) first.
2. **Hold**: the recognizer remembers the flicked fingers, the direction and their starting
   offsets, and sends a steady `scroll` value (`finger_hold_min_value`…1, from the flick speed)
   on every frame while they stay displaced. The policy forwards one `start`; the app keeps
   scrolling (its watchdog is kept alive by telemetry).
3. **Stop**: when the smoothed displacement falls back by `finger_return_margin` (0.12) or
   `finger_return_ratio` (25 %) of the furthest travel, whichever is larger; also on hand loss
   (> 100 ms), a pinch, a fist while `pause_toggle` is enabled, palm drift > 0.8 hand units,
   palm rotation > 25°, pause / resume and reconfiguration. The policy sends value 0 at once.
4. **No reversal**: the return motion itself never counts as an opposite flick. After a normal
   return stops scrolling, hold your fingers still briefly (about 150 ms) and then flick in the
   other direction. You can settle partway back; you do not need to leave the camera view.

The practice dialog shows the recognizer's state (`preview.recognizer`: last swipe rejection
reason, scroll hold state and last stop reason) and the policy state (`preview.policy`). The
synthetic benchmark below reports the legacy mode, not live camera accuracy for the new controls.

### Protections

* **Swipe**:
  * the live camera recognizer also checks finger extension in 3D so a relaxed hand can count
    when fingers extend out of the palm plane; a swipe still needs a mostly horizontal hand stroke;
  * origin taken at rest 100 ms before onset (eased starts count);
  * dominant horizontal direction (≥ 1.6× vertical in the default live camera mode;
    ≥ 2× in legacy kinematic mode); finger motion from a swipe does not start a scroll;
  * minimum speed and maximum duration;
  * a clear reversal after a full stroke ends the stroke at its furthest point, even when the camera did not sample a stop;
  * live-camera swipes also use the furthest point when the hand slows and eases back before the stroke ends;
  * rest before the stroke (a pre-window speed check rejects the turnaround of an oscillation, which is how talking hands move);
  * plausibility limit (≤ 45 hand units/s);
  * a **discontinuity guard**: one frame step carrying > 80 % of the displacement is a tracking jump, not a swipe;
  * hand-entry rejection (the hand must already be tracked at rest before the stroke; a hand entering the frame has no rest history);
  * return-stroke suppression (900 ms);
  * per-gesture cooldown;
  * frame-aware gap tolerance (one dropped frame at 15 fps does not reset tracking).
* **Continuous**:
  * a time-based hold (`min_ms`) before `start`;
  * on release or hand loss an immediate stop (`scroll` value 0), with `end` after a short grace, so one dropped frame does not end and restart the gesture;
  * in finger-motion mode, bringing the fingers back stops scrolling and is blocked from starting an opposite scroll (see above); pause, hand loss and whole-hand movement end a hold, and it never resumes by itself;
  * in legacy two-finger mode, brief ambiguous finger poses pause scrolling without moving its neutral anchor;
  * a new continuous gesture ends the previous one first.
* **Pinch**:
  * hysteresis (on < 0.35, off > 0.55 hand units);
  * the index must reach out of the palm (a fist with the thumb on the index is not a pinch);
  * arming requires a still hold;
  * the pan needs a dead zone (0.25) and a start speed (1.5 units/s);
  * a pinch held longer than 1.5 s without moving is a *grip* (pen, cup) and never starts a pan;
  * `select` never follows a pan or a brief tap.
* **Pause**: a two-step sequence (palm still ≥ 900 ms, then a fist within 450 ms, held still ≥ 400 ms). Neither step happens by accident in conversation.

### Rejected or deferred candidates

| candidate | decision | reason |
|---|---|---|
| `pinch_zoom` (one hand) | **rejected** | Not separable from pan and select. The thumb–index distance *is* the pinch state, so opening the fingers during a pan reads as zoom-out, and the release that ends every `select` is a large distance increase. Zoom from apparent hand size (moving towards or away from the camera) is noisy at webcam resolution and couples with pan, because hand scale changes with any lateral movement off-axis. Two-handed zoom would need two-hand tracking and doubles detection cost. Zoom stays on keyboard/mouse (and model-based `zoom_in`/`zoom_out` names remain reserved). |
| dwell-to-click (hover N ms) | not used | Unintended activations whenever the user looks at something. A deliberate pinch-release (`select`) gives the same function with explicit intent. |
| fist swipe / point swipe | negatives by design | Fist and pointing moves happen while reaching for things. They are kept as confusers. |
| short swipes (< 1.6 hand units, ~12 cm) | not accepted at default sensitivity | Synthetic eval: 1.3–1.7 unit relaxed strokes reach only ~21 % recall at the default distance. Lowering `swipe_min_distance` to 1.3 raises that to 86 % but multiplies conversational false swipes ~6× (0.146 → 0.875 /min). Users with small movements should raise *sensitivity*, which divides the distance threshold. |

## Recommended mappings per context (Java side)

| context | swipe_left / right | scroll | pinch_pan | select | pause_toggle |
|---|---|---|---|---|---|
| note editor / reader | next / previous note | scroll the note | — (ignore) | accept the highlighted wiki-link suggestion, otherwise no action | toggle pause |
| note list / search results | next / previous highlighted item | scroll the list | — | open the highlighted note (or toggle highlighted folder) | toggle pause |
| graph / canvas | next / previous selection | zoom stays on keyboard/mouse | pan the view by Δdx, Δdy × gain | open the node under the pointer or the selected node as fallback | toggle pause |
| modal dialogs / settings | — | — | — | — | — |

`select` must only activate a contextual item, never delete, move or close. The graph hit-tests
the current transform even when panning moved a node under a stationary pointer.
`pause_toggle` should be off by default (opt-in in settings), because the palm-then-fist sequence is
easy to do but not obvious.

`pose_controls` is an opt-in alternative: a held two-finger pose scrolls with whole-hand
vertical displacement; a held point pose arms one navigation slide, and lowering the finger
re-arms it. It retains pinch and the optional palm-then-fist sequence. See the
[in-app gesture help](help/gestures.md) and camera checks G16/G17.

## Synthetic results (summary)

**SYNTHETIC: logic validation, not real-world accuracy.** These numbers come from
`python -m skrib_ml.gesture_eval --reps 6`: 9 conditions (15/30/60 fps × near/mid/far hands),
jittered frame timing and random dropouts. Full tables, the per-condition breakdown and the
baseline are in reports/gesture_eval_synthetic.md.

| gesture | recall | duplicates | latency p50 / p95 |
|---|---|---|---|
| swipe_left / swipe_right | 0.94 / 0.98 | 0 | 22–32 / 69–84 ms after stroke end |
| scroll up / down | 1.00 / 0.96 | 0 | 112–116 / 155–217 ms to `start`; visible stop p95 75–82 ms |
| pinch_pan | 0.96 | 0 | 142 / 220 ms to `start` after movement; stop p95 119 ms |
| select | 1.00 | 0 | 67 / 87 ms after release |
| pause_toggle | 0.91 | 0 | 412 / 459 ms after first fist frame (deliberate hold) |

| negative set | false activations / min |
|---|---|
| idle (wandering hands, incl. pen-grip pinches) | 0.0 |
| conversational gesticulation | 0.146 (one swipe in 6.9 min) |
| typing | 0.0 |
| confusers (slow, fist, point, vertical, entry/exit, taps, palm without grab) | 0.0 |

Before this change, the same eval (reps 4) gave swipe_left 7/36, swipe_right 14/36 (strict open palm
only), many duplicate scroll sessions from one-frame dropouts, and conversational 0.438 /min. On the
older streaming eval, mixed sessions improved from 69/71 hits and 0.249 false/min to 71/71 and 0.0,
and swipe latency p95 from 57.5 to 43 ms.

All 20 proposed synthetic targets pass (see the *Targets* section in the report).

Known limitations:

* A real-camera gesture check was reported on 2026-12-27 using a laptop's built-in camera; the user
  reported all gestures working. Individual check IDs and counts were not supplied.
* Per-condition recall in the report (0.73–0.85) includes the short-swipe families, which are
  intentionally rejected.
* One pinch_pan in 54 was followed by a `select`.
* A user who pinches and waits more than 1.5 s before moving must re-pinch to pan.
* Synthetic hands are rigid templates. Real hands vary more in pose, and MediaPipe adds its own jitter.

## Configuration keys added (kinematic / policy)

All keys are range-checked by `config.validate`. Invalid values return `bad_config`.

**kinematic**

* relaxed / poses: `relaxed_swipe`, `relaxed_extension_ratio`
* speed estimation: `speed_span_ms`
* pinch detection: `pinch_on_ratio`, `pinch_off_ratio`, `pinch_min_reach`, `pinch_release_ms`, `pinch_point_smoothing`
* pinch_pan: `pan_arm_ms`, `pan_arm_drift`, `pan_arm_speed`, `pan_max_start_ms`, `pan_dead_zone`, `pan_start_speed`, `pan_smoothing`
* select: `select_hold_ms`, `select_max_drift`
* pause_toggle: `pause_palm_hold_ms`, `pause_grab_window_ms`, `pause_fist_ms`, `pause_max_speed`
* swipe protections: `swipe_pre_max_ratio`, `swipe_max_step_ratio`, `swipe_origin_ms`

**policy**

* `pan_min_delta`, `release_grace_ms`
* per-rule `min_ms` (time-based hold)
* new rules: `pinch_pan`, `select`, `pause_toggle`; `scroll` now uses `min_ms` 100
