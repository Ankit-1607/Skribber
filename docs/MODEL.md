# Skrib gesture models: data, training, evaluation

This document covers the **training-time** tooling in `gesture-worker/skrib_ml/`. The runtime
worker (`skrib_worker`) never imports `skrib_ml`, scikit-learn or PyTorch. Models run in pure numpy
from versioned `.npz` bundles.

> **Status:** Skrib ships with the training-free **kinematic** recognizer as the default. No
> real-world temporal model is shipped, because no real gesture recordings exist yet. Every temporal
> number below comes from **synthetic** data and only shows that the pipeline works end to end.
> **None of it is a real-world accuracy claim.**

## 1. Environment

```bash
cd gesture-worker
uv venv --python 3.12 .venv
uv pip install --python .venv/Scripts/python.exe -r requirements.txt          # runtime
uv pip install --python .venv/Scripts/python.exe -r requirements-train.txt \
    --extra-index-url https://download.pytorch.org/whl/cpu                    # training (adds sklearn, torch CPU)
```

## 2. Recording real data (local only)

```bash
python -m skrib_ml.record --root datasets/real --participant p01 [--session s01] [--clip-seconds 2]
```

- Only landmarks `[N,21,3]` (NaN where no hand was tracked), monotonic timestamps, handedness and
  scores are stored. Camera images are never stored, and nothing is uploaded.
- Keys: `1`–`5` select a label (swipe_left, swipe_right, scroll_up, scroll_down, idle). `SPACE`
  records one clip. `c` starts or stops a **continuous** session. During a continuous session,
  press `1`–`4` at the *end* of each gesture you perform; these marks are written to
  `events.jsonl` and used for streaming evaluation. `n` cycles the on-screen guidance.
- **Record negatives, not just clean demonstrations.** You need idle hands, typing, reaching for
  things, hands entering and leaving the frame, partially tracked hands at the frame edge, and
  confusing movements: slow horizontal moves, fist swipes, half-open-palm swipes, vertical swipes.
- Use one session per sitting and a different `--participant` per person. Aim for at least 3
  sessions (ideally at least 3 participants) so the data can be split by group.

On-disk format (`skrib_ml/clips.py`, `DATASET_SCHEMA_VERSION = 1`):

```
datasets/real/manifest.jsonl              one JSON line per clip: label, session_id, participant_id,
                                          clip_id, path, frames, duration_s, fps_measured, handedness,
                                          tracking_ratio, camera_index, resolution, mirror,
                                          schema_version, created_utc, synthetic, notes
datasets/real/<session>/<clip>.npz        landmarks, t_ms, handedness, score  (allow_pickle=False)
datasets/real/<session>/events.jsonl      continuous sessions: {clip_id, t_ms, label}
```

Dataset report: `python -m skrib_ml.dataset --root datasets/real --report docs/reports/dataset_real`

## 3. Split policy (leakage control)

Train, validation and test are split by **group**: the recording session by default, or
`--group-by participant`. All windows from a clip, and all clips from a session, land in the same
split. Adjacent frames are never split randomly. `group_split` asserts the groups are disjoint,
and `train.run` re-checks for group and clip overlap at the window level. The model is chosen on
**validation** macro-F1. Test metrics are reported for every candidate but never used to choose.

Windows: swipe clips use a window that ends `0.25 × window_ms` after the peak palm speed; the
training set adds ±30/60/90 ms jitter. Other clips (idle, negatives, scroll holds) use sliding
windows with a 300 ms stride. The default model classes are `swipe_left, swipe_right, idle`.
Scroll clips map to `idle`, because scrolling is a continuous control handled kinematically at
runtime. A classifier is a poor fit for a bounded-speed control signal.

## 4. Training and comparison

```bash
python -m skrib_ml.train --root datasets/real --out models/temporal.npz \
    --report docs/reports/train_real [--window-ms 600 --steps 24] [--sweep 400,600,800] [--group-by participant]
```

All candidates use the identical split:

| candidate | input | notes |
|---|---|---|
| logreg_engineered | 19 engineered palm-kinematics + pose features | softmax regression |
| rf_engineered | same | random forest (60 trees, depth ≤ 12) |
| mlp_seq_xyz | `[T,66]` normalised landmarks + palm trajectory, flattened | 64-unit MLP |
| mlp_seq_xyz_vel | `[T,132]` (+ velocities from real dt) | 64-unit MLP |
| mlp_motion | `T×21` motion matrix (per-landmark speed) | 64-unit MLP |
| tcn_seq_xyz_vel | `[T,132]` | 3 dilated conv blocks (1, 2, 4), 32 channels, [mean, last] pooling |
| tcn_motion | `T×21` | same TCN |
| gru_seq_xyz_vel | `[T,132]` | 1-layer GRU, 32 hidden units |

Seeds are fixed. Each TCN and GRU export is checked against PyTorch: the maximum absolute
probability difference on 256 test windows must be under 1e-4, or training fails. The selected
candidate is exported with full metadata.

## 5. Bundle format and compatibility checks

A bundle is a single `.npz` file, loaded with `allow_pickle=False`, containing weight arrays and a
`metadata` JSON string:

`format`, `format_version`, `model_type` (linear | mlp | random_forest | tcn | gru), `encoding`,
`feature_schema_version`, `classes` (in output order), `input_shape`, `window_steps`, `window_ms`,
`model_version`, `created_utc`, `synthetic`, `training` (config and label map), `split_groups`,
`metrics`, `comparison`, `trainer` (library versions).

`skrib_worker.models_np.load_bundle` rejects a bundle when:
- the format or version is wrong,
- the model type or encoding is unknown,
- `feature_schema_version` differs from the runtime's `FEATURE_SCHEMA_VERSION`,
- the classes are empty, duplicated or not strings,
- the input shape is invalid,
- sequence windows are missing,
- a probe inference does not return one finite probability per class.

## 6. Streaming evaluation

```bash
python -m skrib_ml.evaluate --bundle models/temporal.npz --dataset datasets/real \
    --report docs/reports/streaming_eval_real
```

This runs each recognizer through the real `GesturePolicy` state machine. It reports false
activations per minute, missed gestures, repeated triggers, and latency from the end-mark to the
event. A swipe counts as a hit within −400…+800 ms of its mark; a scroll within −1200…+1000 ms.

## 7. Legacy static model

```bash
python -m skrib_ml.legacy      # -> gesture-worker/models/legacy_static.npz
```

The original `src/application/Find_Gesture/model.p` cannot be unpickled by scikit-learn 1.10
(`Tree.__cinit__` TypeError). This command retrains it from the original `data.pickle` and leaves
both original files untouched. The result is used by `recognizer.kind = "legacy_static"`.

## 8. Measured results (2026-12-23, Python 3.12.16, numpy 2.5.5, scikit-learn 1.10.0, torch 2.16.0+cpu, Windows 11 CPU)

### 8.1 Synthetic dataset: SYNTHETIC, pipeline validation only, not real-world accuracy

`python -m skrib_ml.synthetic --root datasets/synthetic --sessions 8 --clips-per-class 30`
generated 1680 clips over 8 sessions. Sessions vary hand scale (0.08–0.16), noise, dropout
(0–6 %), stroke speed and FPS (24/30/60). Negatives are idle wander, slow horizontal moves, fist
swipes, vertical swipes and hand entry. Full report:
[reports/dataset_synthetic.md](reports/dataset_synthetic.md).

The split by session was train s00/s01/s05/s07, val s03/s06, test s02/s04. Windows per split,
as [swipe_left, swipe_right, idle], were train [840, 840, 2825], val [60, 60, 1407] and
test [60, 60, 1400]. Window: 600 ms resampled to 24 steps. Full report:
[reports/train_synthetic.md](reports/train_synthetic.md).

| candidate | val macro-F1 | test macro-F1 | size KB | numpy p50 / p95 ms |
|---|---|---|---|---|
| logreg_engineered | 0.9644 | 0.9943 | 4.9 | 0.094 / 0.135 |
| **rf_engineered (selected)** | 1.0000 | 0.9971 | 128.4 | 0.385 / 0.744 |
| mlp_seq_xyz | 0.9323 | 0.9392 | 402.7 | 0.053 / 0.067 |
| mlp_seq_xyz_vel | 0.9464 | 0.9643 | 799.2 | 0.090 / 0.291 |
| mlp_motion | 0.5804 | 0.5617 | 132.3 | 0.051 / 0.296 |
| tcn_seq_xyz_vel | 0.9414 | 0.9616 | 82.6 | 0.355 / 0.576 |
| tcn_motion | 0.5862 | 0.5603 | 40.1 | 0.434 / 0.937 |
| gru_seq_xyz_vel | 0.9753 | 0.9748 | 69.1 | 1.840 / 4.066 |

Window sweep, val/test macro-F1 for logreg_engineered and tcn_seq_xyz_vel:

| window | logreg_engineered | tcn_seq_xyz_vel |
|---|---|---|
| 400 ms | 0.9568 / 0.9806 | 0.9519 / 0.9588 |
| 600 ms | 0.9644 / 0.9943 | 0.9414 / 0.9616 |
| 800 ms | 0.9590 / 0.9857 | 0.9446 / 0.9510 |

What the synthetic numbers do and do not tell you:
- **The motion-matrix encoding cannot tell left from right.** It stores per-landmark speed
  magnitudes only, with no direction, so swipe_left and swipe_right collapse into one class. The
  ~0.56 macro-F1 reflects that structural limit, not a tuning problem. Use it only alongside a
  signed trajectory.
- The synthetic generator's swipes are a clean template, so engineered palm-kinematics features
  find them easily. Expect the deep models (TCN/GRU on `seq_xyz_vel`) to matter more on real,
  varied hand shapes. The ranking here must be re-measured on real data.
- Every candidate is under 2 ms per inference except GRU (p95 4 ms). MediaPipe detection
  (~74 ms p50 on an empty frame, see docs/BASELINE.md) dominates the latency budget, so
  ONNX Runtime or quantisation are not justified by these measurements.

Streaming evaluation (`python -m skrib_ml.evaluate --bundle runs/temporal_synthetic.npz`). This
uses simulated time only; camera, MediaPipe and IPC latency are not included. Full report:
[reports/streaming_eval_synthetic.md](reports/streaming_eval_synthetic.md).

| recognizer | session set | expected | hits | missed | repeated | false | false/min | swipe latency p50 / p95 ms |
|---|---|---|---|---|---|---|---|---|
| kinematic (tuned) | built-in scenarios (24 sessions) | 30 | 30 | 0 | 0 | 0 | 0.00 | – |
| kinematic (tuned) | synthetic mixed (12.1 min) | 71 | 69 | 2 | 0 | 3 | 0.25 | +34 / +57.5 |
| kinematic (tuned) | synthetic idle + confusers (3.8 min) | 0 | – | – | – | 0 | **0.00** | – |
| temporal (synthetic bundle) | built-in | 30 | 30 | 0 | 0 | 0 | 0.00 | – |
| temporal (synthetic bundle) | synthetic mixed | 71 | 70 | 1 | 0 | 7 | 0.58 | −101 / +90.5 |
| temporal (synthetic bundle) | synthetic idle + confusers | 0 | – | – | – | 4 | 1.05 | – |

Swipe latency is measured from the end of the stroke. The tuned kinematic recognizer fires once
the stroke has ended, about 34 ms later.

**Finding and fix:** before tuning, the kinematic recognizer produced 5.21 false activations/min on
the idle set. All of them came from *slow open-palm horizontal moves* (1.1–1.8 s pans; 16 of 48
such clips triggered). Fist swipes, vertical swipes, wander and hand entry triggered 0 of 48 each.
The tuned recognizer segments explicit strokes. A stroke has to start from rest, reach
`swipe_min_speed = 4.5` hand sizes/s, end within `swipe_max_duration_ms = 600`, and stay dominantly
horizontal with an open palm. A teleport guard rejects tracking jumps, and gaps of up to 120 ms
are tolerated. This brought idle false activations to 0.00/min with 2 misses out of 71 in the mixed
set. The tuning history is in [BASELINE.md](BASELINE.md). These thresholds must be re-validated on
real recordings.

### 8.2 Legacy static RandomForest (real data, optimistic split)

`python -m skrib_ml.legacy`: 1007 samples; classes next note, prev note, scroll down, scroll up,
zoom in, zoom out. Held-out accuracy is 0.9950 and macro-F1 0.9945 on a **random frame split**.
That split is **optimistic**: the original data has no session ids, so neighbouring frames of the
same recording fall on both sides. The numpy export matches scikit-learn to a maximum absolute
probability difference of 2.86e-08. Bundle size: 113.5 KB.

## 9. Known limitations

- No real gesture sequences exist yet, so no temporal model is shipped and every temporal metric
  above is synthetic.
- The recorder (`skrib_ml/record.py`) has not been run against a camera in this environment.
  Its storage core (`ClipWriter`, manifest, events) is unit-tested.
- Streaming latency is measured in simulated time and excludes capture, MediaPipe and IPC.
  Measure end to end with the worker's telemetry (`e2e_ms_p50` / `e2e_ms_p95`).
- Continuous-session marks depend on the user pressing a key at the end of each gesture, which
  adds human timing error of roughly ±150 ms to the latency figures.
