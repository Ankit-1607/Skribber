"""Skrib ML tooling: dataset recording, synthetic data, training, evaluation.

Training-time only. May use scikit-learn / PyTorch; the runtime worker (skrib_worker) must
never import this package.
"""

DATASET_SCHEMA_VERSION = 1
GESTURE_LABELS = ("swipe_left", "swipe_right", "scroll_up", "scroll_down", "idle")
CONTINUOUS_LABEL = "continuous"
