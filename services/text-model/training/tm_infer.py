"""tm_infer.py - small helpers shared by the training and evaluation scripts: load a classifier (hub id + pinned revision, or a local directory) and
score texts in length-sorted batches. Never prints text. No network (the callers set HF_HUB_OFFLINE=1)."""
from __future__ import annotations

import os

BASE_ID = "textdetox/xlmr-large-toxicity-classifier-v2"
BASE_REV = "38ab1b77bd3ff7779777cfa5cda203d9912b14b9"


def pick_device():
    import torch
    if torch.backends.mps.is_available():
        return torch.device("mps")
    return torch.device("cpu")


def load(model_id: str = BASE_ID, revision: str | None = BASE_REV):
    from transformers import AutoModelForSequenceClassification, AutoTokenizer
    kw = {} if os.path.isdir(model_id) else {"revision": revision}
    tok = AutoTokenizer.from_pretrained(model_id, **kw)
    model = AutoModelForSequenceClassification.from_pretrained(model_id, **kw)
    return tok, model


def score(model, tok, texts: list[str], device=None, batch_size: int = 64, max_length: int = 128, return_logits: bool = False):
    """Returns probability of label 1 per text (or the 2-logit rows when return_logits)."""
    import torch
    device = device or pick_device()
    model = model.to(device).eval()
    order = sorted(range(len(texts)), key=lambda i: len(texts[i]))
    out = [None] * len(texts)
    with torch.inference_mode():
        for s in range(0, len(order), batch_size):
            idx = order[s:s + batch_size]
            enc = tok([texts[i] for i in idx], return_tensors="pt", padding=True, truncation=True, max_length=max_length).to(device)
            logits = model(**enc).logits.float().cpu()
            probs = torch.softmax(logits, dim=-1)[:, 1]
            for j, i in enumerate(idx):
                out[i] = logits[j].tolist() if return_logits else float(probs[j])
    return out
