"""Entry point for the frozen (PyInstaller) worker executable."""

import sys

from skrib_worker.__main__ import main

if __name__ == "__main__":
    sys.exit(main())
