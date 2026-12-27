# Testing

For packaging commands and checksum verification, see [BUILDING.md](BUILDING.md). The
[real-camera checklist](REAL_CAMERA_CHECKS.md) covers manual checks that synthetic tests cannot
replace.

## Latest test report

On 2026-12-27, the user reported that all tests passed. Gesture controls were checked with a laptop's
built-in camera and reported working.

## Commands

```powershell
# Java: unit + integration tests (default build; UI and benchmark tests excluded)
.\mvnw.cmd -B verify

# Java: also the desktop UI acceptance tests (TestFX; real windows, isolated temp vaults and homes)
.\mvnw.cmd -B test -Pui-tests
.\mvnw.cmd -B test -Pui-tests,headless          # same, offscreen (Monocle), for CI agents without a desktop
.\mvnw.cmd -B test -Pui-tests "-Dtest=LinksUiTest"   # one class

# Graph/link benchmark (1k / 10k synthetic notes; slow)
.\mvnw.cmd -B test "-Dtest=GraphBenchmark" "-Dui.excluded=none"

# Python (worker + ML tooling)
cd gesture-worker
.venv\Scripts\python -m pytest

# Worker smoke checks
.venv\Scripts\python -m skrib_worker --self-test             # model loads, MediaPipe runs on a blank frame
.venv\Scripts\python -m skrib_worker --simulate demo --fast  # prints the protocol stream for a synthetic session

# Gesture evaluation (synthetic sessions at 15/30/60 fps, near/mid/far hands; checks targets)
.venv\Scripts\python -m skrib_ml.gesture_eval
```