# Freeze the gesture worker into a self-contained folder (own Python runtime + models).
# Output: gesture-worker\dist\skrib-worker\skrib-worker.exe
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$wd = Join-Path $root 'gesture-worker'
$py = Join-Path $wd '.venv\Scripts\python.exe'
if (-not (Test-Path $py)) { throw "Python venv missing: create it with 'uv venv --python 3.12 gesture-worker\.venv' and install requirements-dev.txt" }
Push-Location $wd
try {
  & $py scripts\fetch_models.py
  if ($LASTEXITCODE -ne 0) { throw 'hand model download/verification failed' }
  & $py -m PyInstaller --noconfirm --clean --onedir --console --name skrib-worker `
      --collect-data mediapipe --collect-binaries mediapipe `
      --add-data "models\hand_landmarker.task;models" --add-data "models\legacy_static.npz;models" `
      --exclude-module torch --exclude-module sklearn --exclude-module scipy --exclude-module skrib_ml `
      --exclude-module pytest --exclude-module tkinter `
      scripts\worker_entry.py
  if ($LASTEXITCODE -ne 0) { throw 'PyInstaller failed' }
  $exe = Join-Path $wd 'dist\skrib-worker\skrib-worker.exe'
  $report = & $exe --self-test
  Write-Host "self-test: $report"
  if ($LASTEXITCODE -ne 0) { throw 'frozen worker self-test failed' }
} finally { Pop-Location }
