# Temporal model comparison

> **SYNTHETIC – pipeline validation only, not real-world accuracy.** These numbers come from the
> synthetic generator in `skrib_ml/synthetic.py` and only show that the training, export and
> inference pipeline works end to end.

- classes: ['swipe_left', 'swipe_right', 'idle'] (label map: {'scroll_up': 'idle', 'scroll_down': 'idle'})
- window: 600 ms resampled to 24 steps
- split by session: train=['syn-s00', 'syn-s01', 'syn-s05', 'syn-s07'] val=['syn-s03', 'syn-s06'] test=['syn-s02', 'syn-s04']
- windows per split [swipe_left, swipe_right, idle]: {'train': [840, 840, 2825], 'val': [60, 60, 1407], 'test': [60, 60, 1400]}
- versions: {'python': '3.12.16', 'numpy': '2.5.5', 'scikit-learn': '1.10.0', 'torch': '2.16.0+cpu'}

| candidate | encoding | val macro-F1 | test macro-F1 | test acc | size KB | numpy p50 ms | p95 ms | fit s |
|---|---|---|---|---|---|---|---|---|
| logreg_engineered | engineered | 0.9644 | 0.9943 | 0.9987 | 4.9 | 0.0939 | 0.1353 | 4.97 |
| rf_engineered | engineered | 1.0 | 0.9971 | 0.9993 | 128.4 | 0.3854 | 0.7436 | 0.81 |
| mlp_seq_xyz | seq_xyz | 0.9323 | 0.9392 | 0.9849 | 402.7 | 0.0527 | 0.0668 | 13.64 |
| mlp_seq_xyz_vel | seq_xyz_vel | 0.9464 | 0.9643 | 0.9914 | 799.2 | 0.0903 | 0.291 | 15.68 |
| mlp_motion | motion | 0.5804 | 0.5617 | 0.9112 | 132.3 | 0.0513 | 0.2958 | 32.0 |
| tcn_seq_xyz_vel | seq_xyz_vel | 0.9414 | 0.9616 | 0.9908 | 82.6 | 0.3549 | 0.5763 | 61.61 |
| tcn_motion | motion | 0.5862 | 0.5603 | 0.8974 | 40.1 | 0.4337 | 0.9373 | 29.75 |
| gru_seq_xyz_vel | seq_xyz_vel | 0.9753 | 0.9748 | 0.9941 | 69.1 | 1.8402 | 4.0657 | 55.1 |

**Selected:** `rf_engineered` (best validation macro-F1, latency tie-break), exported to `runs/temporal_synthetic.npz` as `rf_engineered-2026-12-23-d690c4`

## Selected model – test per-class metrics

| class | precision | recall | F1 | support |
|---|---|---|---|---|
| swipe_left | 1.0 | 1.0 | 1.0 | 60 |
| swipe_right | 1.0 | 0.9833 | 0.9916 | 60 |
| idle | 0.9993 | 1.0 | 0.9996 | 1400 |

Confusion matrix (rows = true, cols = predicted, order swipe_left, swipe_right, idle):

```
    60      0      0
     0     59      1
     0      0   1400
```

Numpy vs PyTorch probability parity (max abs diff on 256 test windows): tcn_seq_xyz_vel=1.02e-11, tcn_motion=2.53e-07, gru_seq_xyz_vel=1.19e-07

## Window-length sweep

| window ms | candidate | val macro-F1 | test macro-F1 | p50 ms |
|---|---|---|---|---|
| 400.0 | logreg_engineered | 0.9568 | 0.9806 | 0.0214 |
| 400.0 | tcn_seq_xyz_vel | 0.9519 | 0.9588 | 1.5833 |
| 600.0 | logreg_engineered | 0.9644 | 0.9943 | 0.0259 |
| 600.0 | tcn_seq_xyz_vel | 0.9414 | 0.9616 | 0.2773 |
| 800.0 | logreg_engineered | 0.959 | 0.9857 | 0.0241 |
| 800.0 | tcn_seq_xyz_vel | 0.9446 | 0.951 | 0.3904 |
