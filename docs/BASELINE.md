# Baseline audit (pre-upgrade) and comparison

Measured on the development workstation (Windows 11 Enterprise x64) at commit `80a0863`, which is
the original code plus the owner's uncommitted work-in-progress, preserved as-is. Timings use
coarse polling (±0.5 s) unless noted.

## 1. Findings in the original code

| Area | Finding |
|---|---|
| Build | No build tool. VS Code settings pointed at a JavaFX SDK path that does not exist on this machine. The code used `_` unnamed lambda parameters (a preview feature in JDK 21), so it did not compile without `--enable-preview`. |
| Gesture launch | Python started via a hard-coded `C:\Program Files\Python312\python.exe`. Not portable, and not found on this machine. |
| Gesture engine | Used `mediapipe.solutions`, which no longer exists in current MediaPipe releases. Per-frame static classifier (`model.p`, scikit-learn pickle) could not be unpickled with current scikit-learn. **The gesture feature could not run at all.** |
| IPC | Plain text lines read from the Python process's stdout. No versioning, handshake, heartbeat or restart. `destroy()` ran only when gestures were turned off, so a crashed or force-killed app could leave Python running. |
| Gesture logic | Single-frame classification with a simple counter. No stroke model, no cooldown or neutral re-arm, no return-stroke handling, no stop-on-hand-loss for scrolling. |
| Persistence | Direct `Files.write` (not atomic), no backups, settings in `java.util.prefs`, saves on the UI thread. |
| Threading | File I/O on the JavaFX thread. |
| Tests / CI / packaging | None. |

## 2. Measurements

| Metric | Original | Upgraded (2.0.0) | Notes |
|---|---|---|---|
| Time to visible main window | 8.9–13.9 s (3 runs, `--enable-preview`, poll for window) | 4.3 s jar (logged), 5.2–7.6 s packaged app image (logged, 3 runs, includes jpackage launcher) | Different methods (external poll vs. in-app log), so this is indicative, not a precise comparison |
| Working set, idle with a note open | 267–281 MB | ~280–310 MB (gestures running, simulated) | The worker process is separate: ~44 MB packaged worker in simulate mode |
| Gesture feature | Not runnable (see above) | Runs, both dev and packaged | |
| MediaPipe hand detection, VIDEO mode, blank 640×480 | — | Init 759 ms. Per frame median 74 ms, p95 82 ms (CPU, empty frame) | Worst case without a hand. Real per-frame cost with a hand present is not yet measured with a camera. |
| Worker handshake (cold start → `hello`) | — | ~1.1–1.3 s (dev venv and frozen exe) | From app logs |
| Graceful worker stop | — | ~50 ms | From app logs |
| Synthetic streaming evaluation (kinematic) | — | Idle: 0.0 false/min. Mixed: 69/71 hits, 0.249 false/min, 0 repeats, swipe latency +34 ms p50 / +57.5 ms p95 after stroke end | **Synthetic sessions only**, simulated time. Excludes camera, detection and IPC latency. |
| Camera FPS / end-to-end latency with a real hand | not measured | not measured | No camera session was run (see TESTING.md). The worker reports `fps` and `e2e_ms_p50/p95` in telemetry and in the Diagnostics window, so it can be measured on first real use. |

## 3. Kinematic tuning history (synthetic)

| Step | Idle false/min | Mixed hits |
|---|---|---|
| Initial speed/distance thresholds | 5.21 | — |
| + onset-from-rest check | 3.65 | — |
| + minimum peak speed, teleport guard | 0.26 | misses grew |
| + stroke segmentation | 0.0 | 8 misses (tracking dropouts) |
| + short-gap tolerance (120 ms) — **current** | 0.0 | 69/71, 0.249 false/min |

Full reports: [reports/streaming_eval_synthetic.md](reports/streaming_eval_synthetic.md).
