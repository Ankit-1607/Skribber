"""Compact PyTorch sequence models whose layouts match skrib_worker.models_np (_tcn / _gru).

Imported lazily: torch is a training-only dependency.
"""

from __future__ import annotations

import numpy as np
import torch
from torch import nn


class TCN(nn.Module):
    """Dilated 1D conv stack ('same' padding, residual after block 0) + [mean, last] pooling."""

    def __init__(self, cin: int, hidden: int, n_classes: int, dilations=(1, 2, 4), kernel: int = 3):
        super().__init__()
        if kernel % 2 != 1:
            raise ValueError("kernel must be odd to match numpy 'same' padding")
        self.convs = nn.ModuleList(
            nn.Conv1d(cin if i == 0 else hidden, hidden, kernel, dilation=d, padding=d * (kernel - 1) // 2) for i, d in enumerate(dilations)
        )
        self.fc = nn.Linear(2 * hidden, n_classes)

    def forward(self, x: torch.Tensor) -> torch.Tensor:  # x [B, T, C]
        h = x.transpose(1, 2)
        for i, conv in enumerate(self.convs):
            y = torch.relu(conv(h))
            h = y + h if (i > 0 and y.shape == h.shape) else y
        pooled = torch.cat([h.mean(dim=2), h[:, :, -1]], dim=1)
        return self.fc(pooled)


class GRUClassifier(nn.Module):
    def __init__(self, cin: int, hidden: int, n_classes: int):
        super().__init__()
        self.gru = nn.GRU(cin, hidden, batch_first=True)
        self.fc = nn.Linear(hidden, n_classes)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        _, h = self.gru(x)
        return self.fc(h[-1])


def fit(model: nn.Module, Xtr: np.ndarray, ytr: np.ndarray, Xva: np.ndarray, yva: np.ndarray, n_classes: int,
        epochs: int = 30, lr: float = 3e-3, batch: int = 128, seed: int = 0, score_fn=None) -> nn.Module:
    """Train with class-weighted cross entropy; keep the state with the best validation score."""
    torch.manual_seed(seed)
    g = torch.Generator().manual_seed(seed)
    counts = np.bincount(ytr, minlength=n_classes).astype(np.float64)
    w = torch.tensor(counts.sum() / np.maximum(counts, 1) / n_classes, dtype=torch.float32)
    loss_fn = nn.CrossEntropyLoss(weight=w)
    opt = torch.optim.Adam(model.parameters(), lr=lr, weight_decay=1e-4)
    Xt, yt = torch.tensor(Xtr), torch.tensor(ytr)
    Xv = torch.tensor(Xva)
    best, best_state = -1.0, None
    for _ in range(epochs):
        model.train()
        perm = torch.randperm(len(Xt), generator=g)
        for i in range(0, len(Xt), batch):
            idx = perm[i : i + batch]
            opt.zero_grad()
            loss = loss_fn(model(Xt[idx]), yt[idx])
            loss.backward()
            opt.step()
        model.eval()
        with torch.no_grad():
            pred = model(Xv).argmax(1).numpy()
        s = score_fn(yva, pred) if score_fn else float((pred == yva).mean())
        if s > best:
            best, best_state = s, {k: v.clone() for k, v in model.state_dict().items()}
    if best_state is not None:
        model.load_state_dict(best_state)
    model.eval()
    return model


def predict_proba(model: nn.Module, X: np.ndarray) -> np.ndarray:
    with torch.no_grad():
        return torch.softmax(model(torch.tensor(X)), dim=1).numpy()
