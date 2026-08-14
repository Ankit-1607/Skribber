# Troubleshooting

Start with **Hands Free › Diagnostics** (`Ctrl+Shift+D`). It shows worker state, camera, FPS,
latency, the policy state and the last events. The logs are in `%APPDATA%\Skrib\logs\`
(`skrib-0.log` is the newest). App and worker lines share a session id. Logs contain no note text
and no camera images.

Skrib keeps working without gestures. Every gesture action has a keyboard shortcut (`F1`).

## Gestures

| Symptom | Cause / fix |
|---|---|
| "Gesture engine not installed: gesture worker not found" | Packaged build: the `skrib-worker` folder next to `Skrib.exe` is missing. Re-extract the zip completely. Development: create `gesture-worker\.venv` (README › Quick start), or set `SKRIB_PYTHON` / *Settings › Camera & engine › Python (development only)*. |
| "camera_unavailable" / no camera | Another app (Teams, Zoom, browser) is using the camera, the camera is disabled in Windows *Settings › Privacy › Camera* (allow desktop apps), or `cameraIndex` is wrong. Try index 1 in Settings. The worker keeps retrying with backoff. |
| "camera_lost" during use | USB disconnect or driver reset. The worker reconnects automatically. If it persists, turn gestures off and on (`Ctrl+Shift+G`). |
| Model error (exit code 3) | `hand_landmarker.task` or the selected recognizer model is missing or incompatible. Development: run `python scripts\fetch_models.py`. For `temporal`, check `recognizerModel` points at a valid bundle, or switch back to `kinematic`. |
| Bad config (exit code 2) | A hand-edited `worker-config.json` or settings value is out of range. The message names the key. Fix it, or delete `%APPDATA%\Skrib\worker\worker-config.json` (it is regenerated). |
| Worker keeps restarting, then "failed" | Check the log for the `[worker]` lines before the exit. After `workerMaxRestarts` attempts, Skrib stops trying. Fix the cause, then turn gestures on again. |
| Gestures do nothing | Gestures are paused (`F8`; *Hands Free › Pause gesture control* is checked), a dialog is open (actions are blocked while a modal dialog is shown), onboarding was not finished, or the gesture is disabled in the active profile (e.g. *Study* has swipes off). |
| Swipes are missed | Use an open palm and a quick, clearly horizontal stroke of about two hand widths, starting from a still hand. Keep the whole stroke inside the camera view. Raise sensitivity in calibration. Good, even lighting helps tracking. |
| Accidental triggers | Lower sensitivity, use the *Study* profile (no swipes), pause with `F8` while talking with your hands, or raise swipe cooldowns. Please report the situation. Real-world tuning data is still being collected. |
| Scrolling doesn't stop | It stops when the two-finger pose relaxes or the hand leaves the view (≤ 120 ms after tracking is lost). If it does not, open Diagnostics and check that the policy returns to `idle`, and report it with the log. |
| High CPU | Hand tracking costs roughly 70–80 ms of CPU per frame in the worst case. Close Diagnostics (the preview adds work), turn gestures off when not needed, or lower the camera resolution in the worker config. |

## Notes and data

| Symptom | Cause / fix |
|---|---|
| A note was overwritten by mistake | *File › Restore current Skrib from backup…* lists earlier versions of the current note. Restoring first backs up the current version, so it can be undone. |
| "Could not save" | The vault folder is read-only, on a disconnected drive, or the file is locked by another program (sync clients). The note stays open and unchanged in the editor. Fix the cause and save again (or copy the text somewhere safe first). |
| Settings reset to defaults | The settings file was unreadable. It was kept as `settings.json.corrupt-<timestamp>` in `%APPDATA%\Skrib\`, so nothing was deleted. |
| Notes folder not found after upgrade | 2.0 imports the 1.x folder setting once. Otherwise choose the folder again (*Vault › Open Vault…*). Notes themselves are never moved or changed by the upgrade. |
| Ctrl+B no longer toggles the notes list | Changed to `Ctrl+Shift+L`. All shortcuts can be changed in *Settings › Keyboard*. |

## Development and packaging

| Symptom | Cause / fix |
|---|---|
| VS Code shows JavaFX import errors | The old `.vscode` settings reference a JavaFX SDK folder that does not exist. Open the folder as a **Maven** project (`pom.xml`). Maven provides JavaFX. |
| `mvnw` fails to download | A proxy is blocking it. Configure `%USERPROFILE%\.m2\settings.xml` proxies, or set `MVNW_REPOURL`. |
| `package.ps1 -Installer` fails | The MSI needs WiX Toolset 3.x (`candle.exe` / `light.exe` on PATH). The app image and zip do not need it. |
| `build-worker.ps1` fails on mediapipe data | Use the pinned versions from `requirements.txt` with CPython 3.12. Delete `gesture-worker\build` and `dist`, then retry. |
| Packaged app ignores `-D` options | jpackage launchers don't forward them. Use the env vars (`SKRIB_HOME`, `SKRIB_SIMULATE`, ...; see CONFIGURATION.md). |
