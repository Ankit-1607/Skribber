# Build and install Skrib on Windows

## Install a release

Download a portable ZIP or installer from [GitHub Releases](https://github.com/Ankit-1607/Skribber/releases).
Extract the ZIP and run `Skrib.exe`, or launch the installer. Packaged builds include their Java
runtime and gesture worker.

Release ZIPs have a `.sha256` sidecar. From PowerShell, compare it with the locally calculated
hash:

```powershell
Get-FileHash .\Skrib-<version>-windows-x64.zip -Algorithm SHA256
Get-Content .\Skrib-<version>-windows-x64.zip.sha256
```

The hash values for the 2.1.0 release are recorded in [TESTING.md](TESTING.md).

## Build and run from source

Requirements: Windows 10/11 x64 and JDK 21. Python 3.12 is needed to run or package the gesture
worker. The Maven wrapper downloads Maven and OpenJFX as needed.

To run Skrib without configuring the gesture worker:

```powershell
.\mvnw.cmd javafx:run
```

To prepare the worker environment for development or packaging:

```powershell
cd gesture-worker
py -3.12 -m venv .venv
.\.venv\Scripts\python -m pip install -r requirements-dev.txt
.\.venv\Scripts\python scripts\fetch_models.py
.\.venv\Scripts\python -m skrib_worker --self-test
cd ..
```

`fetch_models.py` downloads the hand-landmarker model and verifies its SHA-256 checksum.

## Package

Run these commands from the repository root. Packaging builds and tests the Java app, freezes the
worker, creates a self-contained app image, and writes a portable ZIP with a SHA-256 sidecar:

```powershell
powershell -ExecutionPolicy Bypass -File packaging\package.ps1
```

To reuse an existing frozen worker:

```powershell
powershell -ExecutionPolicy Bypass -File packaging\package.ps1 -SkipWorker
```

To also build the Windows EXE installer, install WiX Toolset 3.x and ensure `candle.exe` and
`light.exe` are on `PATH`, then run:

```powershell
powershell -ExecutionPolicy Bypass -File packaging\package.ps1 -Installer
```

The app image is written to `dist\Skrib\Skrib.exe`; the ZIP is written to
`dist\Skrib-<version>-windows-x64.zip`. Installer builds are created in `dist`. For test commands
and recorded release validation results, see [TESTING.md](TESTING.md).
