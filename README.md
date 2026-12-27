# Skrib

Skrib is a Windows desktop app for linked notes. It keeps notes as ordinary `.html` and `.txt`
files in folders you choose. Optional webcam gestures run on your computer; the app also works
without a camera.

## Install

Download the portable ZIP or installer from [GitHub Releases](https://github.com/Ankit-1607/Skribber/releases).
Extract the ZIP and run `Skrib.exe`, or run the installer. Packaged builds include Java and the
gesture worker, so you do not need to install either.

## Run from source

Install JDK 21, then run:

```powershell
.\mvnw.cmd javafx:run
```

For webcam gestures in a development run, set up Python 3.12 and the worker as described in the
[Windows build guide](docs/BUILDING.md).

## Help and build

- In-app Help: press **F1**. The offline Help source is in [docs/help/](docs/help/).
- [Troubleshooting](docs/TROUBLESHOOTING.md) covers common app, camera and worker issues.
- [Windows build, installer and checksum instructions](docs/BUILDING.md).
- [Testing instructions and recorded results](docs/TESTING.md).
- [Release notes](RELEASE_NOTES.md).
