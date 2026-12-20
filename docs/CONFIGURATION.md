# Configuration reference

## 1. File locations

| What | Where |
|---|---|
| App home | `%APPDATA%\Skrib\` (falls back to `~/.skrib` if `APPDATA` is not set). Override: `-Dskrib.home=DIR` or `SKRIB_HOME=DIR`. |
| Settings | `<home>\settings.json` |
| Logs | `<home>\logs\skrib-N.log` (rotating, 5 × 1 MB). Worker logs go to the same folder. Deleted after `logRetentionDays`. |
| Note backups | `<home>\backups\` (outside the vault, so they never clutter or sync with your notes) |
| Worker config (generated) | `<home>\worker\worker-config.json`, rewritten from settings at each worker start |
| Recovery drafts | `<home>\drafts\` — unsaved editor content (one JSON file per note) until saved or discarded |
| Notes | Your vault folders. Plain `.html` / `.txt` files; Skrib never rewrites notes to add metadata. |
| Per-vault data | `<vault>\attachments\` (images, created on first insert). `<vault>\.skrib\` is reserved and currently not written; the link index lives in memory. |

## 2. `settings.json`

Edit it through *Settings* in the app (`Ctrl+,`). Hand edits are fine while Skrib is closed.
Missing keys take their defaults, and invalid values are replaced by defaults (with a log warning).
A file that cannot be parsed is kept as `settings.json.corrupt-<timestamp>`.

| Key | Default | Meaning |
|---|---|---|
| `schemaVersion` | 2 | Managed by Skrib. A schema-1 file is migrated in place (previous file backed up); `vaultPath` becomes the first vault. |
| `vaults` | [] | Known vaults: `{path, name, expanded[], selected, graphPositions}`. Graph positions are keyed by note path within the vault. Missing folders stay listed, never dropped. |
| `openVaults` | [] | Vault paths open in the sidebar (in order) |
| `activeVault` | — | Vault that receives new notes, imports and "This vault" searches |
| `vaultPath` | — | Kept in sync with `activeVault` for 1.x/2.0 compatibility |
| `openTabs`, `activeTab` | [], 0 | Session: `{vault, note}` (note relative to its vault) per tab; restored at start |
| `theme` | `system` | `light`, `dark`, `system` (follows the Windows app theme, live) |
| `searchScope` | `vault` | `vault` or `all` (all open vaults) |
| `sidebarDivider` | 0.24 | Sidebar width (fraction of the window) |
| `autosave` | false | Save automatically after typing stops |
| `autosaveDelayMs` | 1500 | Idle delay before autosave |
| `backupsPerNote` | 20 | Backups kept per note (oldest are pruned) |
| `backupMinIntervalSec` | 120 | Minimum spacing between automatic backups of one note |
| `sortMode` | `NAME` | `NAME`, `NAME_DESC`, `MODIFIED` |
| `recentNotes`, `pinnedNotes` | [] | Managed by the app |
| `zoom` | 1.0 | Editor zoom |
| `reducedMotion` | false | Disables smooth scrolling and animations |
| `showNotesList` | true | Notes list visibility |
| `shortcuts` | see below | Action id → key combination (JavaFX syntax; `Shortcut` = Ctrl on Windows) |
| `onboardingDone` | false | Set when gesture onboarding is completed. Until then, enabling gestures opens onboarding. |
| `activeProfile` | `Work` | Active gesture profile |
| `profiles` | Work, Study, Presentation | Gesture profiles (see below) |
| `scrollMaxSpeedPx` | 900 | Maximum gesture scroll speed (pixels/second) |
| `preferredHand` | `any` | Controlling hand: `any`, `left`, `right`. With `left`/`right` **only** that physical hand controls Skrib; the other hand is ignored even if it is the only one visible. |
| `cameraIndex` | 0 | Camera device index |
| `mirrorCamera` | true | Preview/overlay only: show a selfie (mirror) view. Gesture directions and physical hand labels are unchanged by this toggle. |
| `cameraSourceMirrored` | false | Set only if the camera driver already mirrors its image (left/right hand labels appear swapped in setup). |
| `recognizer` | `kinematic` | `kinematic` (default), `pose_controls` (hold and move), `temporal`, `legacy_static` |
| `recognizerModel` | "" | Path to a `.npz` model bundle (`temporal` and `legacy_static` only) |
| `debugOverlay` | false | Worker opens a local debug window with the landmark overlay (development) |
| `pythonPath` | "" | Development only: explicit Python interpreter for the worker |
| `workerMaxRestarts` | 3 | Automatic worker restarts before giving up |
| `logRetentionDays` | 14 | Log retention |

### Gesture profiles

Each profile has a `sensitivity` and `bindings` from gesture to `{enabled, action, cooldownMs}`.

| Profile | Swipe left | Swipe right | Continuous scroll | Notes |
|---|---|---|---|---|
| Work | Next note | Previous note | Scroll | Default |
| Study | off | off | Scroll | Sensitivity 0.8 |
| Presentation | Next note | Previous note | off | Swipe cooldown 1200 ms |

All profiles also bind **pinch and drag** → pan (graph only), **pinch tap** → open the highlighted
item (lists/backlinks or graph), or accept the active link suggestion in the editor, and
**palm, then fist** → pause/resume, which
is **disabled** by default (opt-in). Profiles saved by older versions get these bindings added
with the same defaults; existing choices are kept. "Next/previous note" acts on the *active
context*: in a focused list it moves the highlight, in the editor it switches notes.

Actions: `NEXT_NOTE`, `PREV_NOTE`, `ZOOM_IN`, `ZOOM_OUT`, `SCROLL_UP_STEP`, `SCROLL_DOWN_STEP`,
`TOGGLE_NOTES_LIST`, `SAVE_NOTE`, `NEXT_TAB`, `GRAPH_FIT`, `GRAPH_TOGGLE_MODE`, `GRAPH_CENTER`,
`SCROLL`, `SCROLL_INVERTED`, `PAN`, `SELECT`, `PAUSE_TOGGLE`, `NONE`. Graph and editor-tab
mappings are opt-in. In the live Work profile, moving left to right maps to `swipe_left`
(Next note), and moving right to left maps to `swipe_right` (Previous note).

### Default shortcuts

| Action | Keys | Action | Keys |
|---|---|---|---|
| Save | Ctrl+S | Zoom focused area in / out / reset | Ctrl++ or Ctrl+= / Ctrl+- / Ctrl+0 |
| New note | Ctrl+N | Show/hide notes list | **Ctrl+Shift+L** (was Ctrl+B in 1.x) |
| Close note | Ctrl+W | Gestures on/off | Ctrl+Shift+G |
| Search | Ctrl+F | Pause gestures | F8 |
| Next / previous note | Ctrl+PgDn / Ctrl+PgUp | Settings | Ctrl+, |
| Diagnostics | Ctrl+Shift+D | Help | F1 |
| Command palette | Ctrl+Shift+P | Quick switcher (open note by name) | Ctrl+P |
| Find & replace in note | Ctrl+H | Next / previous tab | Ctrl+Tab / Ctrl+Shift+Tab |
| Open vault | Ctrl+Shift+O | Graph view | Ctrl+G |
| Backlinks panel | Ctrl+Shift+B | | |

Ctrl+mouse wheel also zooms the focused area. Editor zoom (`zoom`) and main-window zoom
(`appZoom`, 75%–150%) are saved independently and can be changed explicitly from the View menu.

Shortcuts added by an upgrade are assigned only if the key combination is free; a combination you
already use for something else is left alone and the new action stays unassigned.

Duplicate combinations are rejected in Settings.

## 3. System properties and environment variables

Packaged `Skrib.exe` launchers do not pass `-D` options. Use the environment variables instead.

| System property | Env var | Purpose |
|---|---|---|
| `skrib.home` | `SKRIB_HOME` | App home folder (testing, portable use) |
| `skrib.simulate` | `SKRIB_SIMULATE` | Run the worker with a synthetic gesture stream instead of the camera. Scenarios: `demo`, `idle`, `swipe_left`, `swipe_right`, `scroll_up`, `scroll_down`, `swipe_with_return`, `scroll_hand_lost`. |
| `skrib.autostartGestures` | `SKRIB_AUTOSTART_GESTURES=true` | Turn gestures on at startup (demos, smoke tests) |
| `skrib.worker.exe` | `SKRIB_WORKER_EXE` | Use this worker executable |
| — | `SKRIB_PYTHON` | Development: Python interpreter for `python -m skrib_worker` |
| `skrib.workerDir` | — | Development / tests: path to the `gesture-worker` folder |
| `skrib.dev` | — | Development mode (set by `mvnw javafx:run`) |
| `skrib.gestures.allowUnfocused` | — | Tests only: let gestures act while the Skrib window is not focused (normally they are blocked) |
| `skrib.uiShots` | — | Tests: folder for UI screenshots (default `target/ui-shots`) |

Worker resolution order: explicit exe → packaged (`<image>\skrib-worker\skrib-worker.exe`) →
development (`gesture-worker` found by walking up from the working directory; interpreter from
`pythonPath`, then `SKRIB_PYTHON`, then `gesture-worker\.venv`, then `py -3.12` / `python`).

## 4. Worker configuration

Recognizer and policy keys for relaxed swipes, pinch-and-drag, pinch tap and palm-then-fist
(`kinematic.relaxed_swipe`, `kinematic.pinch_*`, `kinematic.pan_*`, `kinematic.select_*`,
`kinematic.pause_*`, `policy.pan_min_delta`, `policy.release_grace_ms`, per-rule `min_ms`) are
described with their defaults and ranges in [GESTURES.md](GESTURES.md).

The app generates the worker config from settings. Run the worker standalone with
`python -m skrib_worker --config FILE`. Print the full defaults with
`python -m skrib_worker --print-default-config`. Unknown keys or out-of-range values make the worker
exit with code 2 and a clear message.

| Section / key | Default | Meaning |
|---|---|---|
| `camera.index`, `width`, `height`, `fps` | 0, 640, 480, 30 | Capture request |
| `camera.backend` | `auto` | `auto` (DirectShow on Windows), `dshow`, `msmf`, `any` |
| `camera.mirror` | true | Preview/debug overlay mirror only |
| `camera.source_mirrored` | false | Camera/driver delivers mirrored frames (corrects physical labels) |
| `camera.reconnect_initial_ms` / `reconnect_max_ms` | 500 / 5000 | Reconnect backoff |
| `camera.max_consecutive_failures` | 15 | Failed reads before the camera is "lost" |
| `tracker.model_path` | "" | Hand landmarker model. Empty = bundled `models/hand_landmarker.task`. |
| `tracker.max_hands` | 2 | Hands detected (one is selected) |
| `tracker.min_detection/presence/tracking_confidence` | 0.6 / 0.5 / 0.5 | MediaPipe thresholds |
| `tracker.min_hand_score` | 0.6 | Hands below this score are ignored |
| `tracker.preferred_hand` | `any` | Hand selection preference |
| `kinematic.swipe_min_distance` | 1.6 | Stroke length in hand sizes |
| `kinematic.swipe_max_duration_ms` | 600 | Longer strokes are not swipes |
| `kinematic.swipe_min_speed` / `swipe_onset_speed` | 4.5 / 2.5 | Peak speed / onset speed (hand sizes per second) |
| `kinematic.swipe_end_ratio` | 0.3 | Stroke ends when speed drops below this fraction of peak |
| `kinematic.swipe_dominance` | 2.0 | Horizontal ÷ vertical displacement |
| `kinematic.swipe_open_palm_ratio` | 0.7 | Fraction of stroke frames with an open palm |
| `kinematic.swipe_pre_ms`, `swipe_onset_ratio` | 150, 0.4 | Hand must be near rest before the stroke starts |
| `kinematic.max_plausible_speed` | 45 | Faster jumps are treated as tracking glitches |
| `kinematic.max_gap_ms` | 120 | Tolerated tracking gap inside a stroke |
| `kinematic.history_ms` | 900 | Trajectory history |
| `kinematic.scroll_dead_zone` / `scroll_full_scale` / `scroll_smoothing` | 0.25 / 1.25 / 0.35 | Two-finger scroll joystick |
| `kinematic.finger_extension_ratio` | 1.15 | Finger counted as extended |
| `policy.sensitivity` | 1.0 | Scales confidence thresholds (from the profile) |
| `policy.neutral_ms`, `neutral_speed` | 150, 1.2 | Re-arm only after the hand settles |
| `policy.return_suppress_ms` | 900 | Ignore the opposite swipe after a trigger |
| `policy.tracking_loss_ms` | 120 | Hand lost this long → continuous gestures end |
| `policy.scroll_update_hz`, `scroll_min_delta` | 20, 0.03 | Scroll update rate limiting |
| `policy.rules.<gesture>` | see `--print-default-config` | `enabled`, `min_confidence`, `min_margin`, `min_frames`, `cooldown_ms`, `repeat_ms` |
| `recognizer.kind`, `model_path`, `temporal_stride` | `kinematic`, "", 2 | Recognizer selection |
| `telemetry.interval_ms`, `preview_hz` | 1000, 10 | Telemetry and preview rates |
| `debug_overlay` | false | Local OpenCV debug window |
| `heartbeat_timeout_ms` | 0 | Worker-side watchdog (0 = off; the worker relies on stdin EOF) |
