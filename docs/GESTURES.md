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
| `swipe_left` / `swipe_right` | Open or relaxed hand (≥ 3 loosely extended fingers including the index; fully open not required). A quick horizontal stroke of ≥ 1.6 hand units (÷ sensitivity) within 600 ms. Direction is the user's own left/right. | discrete, `trigger` | — | previous / next (note, tab, page) |
| `scroll` | Two fingers up (index + middle, others curled), then move the hand up or down from where the pose started. | continuous, `start`/`update`/`end` | `value` ∈ [-1, 1], + = up | scroll the focused view |
| `pinch_pan` | Pinch thumb and index, hold briefly still (~150 ms), then move. Release to stop. | continuous, `start`/`update`/`end` | `dx`, `dy` (cumulative hand units, +x right, +y down) | pan a canvas or graph |
| `select` | Pinch, hold still ≥ 350 ms, release without moving. | discrete, `trigger` | — | open or activate the focused / hovered item (non-destructive) |
| `pause_toggle` | Show a still open palm for ~1 s, then close it into a fist and hold the fist still ~0.4 s. | discrete, `trigger` | — | pause / resume gesture control (opt-in) |

`pause_toggle` is still delivered while the worker is paused, so the user can resume hands-free.

### Protections

* **Swipe**:
  * origin taken at rest 100 ms before onset (eased starts count);
  * dominant horizontal direction (≥ 2× vertical);
  * minimum speed and maximum duration;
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
| note editor / reader | previous / next note (or tab) | scroll the note | — (ignore) | — (ignore) | toggle pause |
| note list / search results | previous / next page or section | scroll the list | — | open the highlighted note | toggle pause |
| graph / canvas | previous / next note | zoom stays on keyboard/mouse; scroll = scroll | pan the view by Δdx, Δdy × gain | open the focused node | toggle pause |
| dialogs / settings | — | scroll | — | — | toggle pause |

`select` must only activate the currently focused or highlighted item, never delete, move or close.
`pause_toggle` should be off by default (opt-in in settings), because the palm-then-fist sequence is
easy to do but not obvious.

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

* No real-camera validation yet (see REAL_CAMERA_CHECKS.md, section *Gestures*).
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
