"""Download the MediaPipe hand-landmarker model (Apache-2.0, published by Google) and
verify its SHA-256. Run once in development; packaging bundles the verified file.

    python scripts/fetch_models.py
"""

from __future__ import annotations

import hashlib
import os
import sys
import urllib.request

URL = "https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/1/hand_landmarker.task"
SHA256 = "fbc2a30080c3c557093b5ddfc334698132eb341044ccee322ccf8bcf3607cde1"
DEST = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "models", "hand_landmarker.task")


def sha256(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def main() -> int:
    if os.path.isfile(DEST) and sha256(DEST) == SHA256:
        print(f"ok: {DEST} (verified)")
        return 0
    os.makedirs(os.path.dirname(DEST), exist_ok=True)
    tmp = DEST + ".part"
    print(f"downloading {URL}")
    urllib.request.urlretrieve(URL, tmp)
    digest = sha256(tmp)
    if digest != SHA256:
        os.remove(tmp)
        print(f"ERROR: checksum mismatch ({digest}); refusing to install", file=sys.stderr)
        return 1
    os.replace(tmp, DEST)
    print(f"ok: {DEST} (verified)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
