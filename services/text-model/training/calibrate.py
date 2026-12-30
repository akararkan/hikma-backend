"""calibrate.py - fits ONE temperature T on the validation margins (z = logit1 - logit0, from evaluate2.py --sets val_all) and, only if the decision rule below says
so, bakes it into the saved model by dividing the final linear layer (classifier.out_proj weight and bias) by T, so the service needs no change (probability = sigmoid(z / T)).
DECISION RULE (fixed before looking at any result): apply T only if  (1) the NLL-optimal T is above 1.05,  (2) the validation false-positive rate at 0.92 goes down,
(3) the validation recall at 0.8 (all languages together) goes down by at most 0.005 (absolute). Recall at 0.5 can never change (the sign of z is kept).
Only the validation split is used: never the frozen test, hard-negative or greeting sets.
Usage: python calibrate.py --scores scores_v2_val.json --decision out.json [--model DIR --out DIR --apply]"""
from __future__ import annotations

import argparse
import json
import math
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))


def sigmoid(z: float) -> float:
    return 1.0 / (1.0 + math.exp(-max(-60.0, min(60.0, z))))


def nll(rows, T: float) -> float:
    s = 0.0
    for r in rows:
        p = min(1 - 1e-9, max(1e-9, sigmoid(r["z"] / T)))
        s -= math.log(p if r["label"] == 1 else 1 - p)
    return s / max(1, len(rows))


def fit_temperature(rows, lo: float = 0.5, hi: float = 4.0, step: float = 0.05) -> float:
    best, bt = 1e18, 1.0
    t = lo
    while t <= hi + 1e-9:
        v = nll(rows, t)
        if v < best:
            best, bt = v, t
        t += step
    return round(bt, 2)


def stats(rows, T: float) -> dict:
    neg = [r for r in rows if r["label"] == 0]
    pos = [r for r in rows if r["label"] == 1]
    return {"fpr92": sum(1 for r in neg if sigmoid(r["z"] / T) >= 0.92) / max(1, len(neg)),
            "recall80": sum(1 for r in pos if sigmoid(r["z"] / T) >= 0.8) / max(1, len(pos)),
            "recall50": sum(1 for r in pos if sigmoid(r["z"] / T) >= 0.5) / max(1, len(pos)),
            "fpr50": sum(1 for r in neg if sigmoid(r["z"] / T) >= 0.5) / max(1, len(neg)), "nll": nll(rows, T)}


def decide(rows) -> dict:
    T = fit_temperature(rows)
    before, after = stats(rows, 1.0), stats(rows, T)
    ok = T > 1.05 and after["fpr92"] < before["fpr92"] and before["recall80"] - after["recall80"] <= 0.005
    return {"T_nll": T, "apply": bool(ok), "before": before, "after": after}


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--scores", required=True)
    ap.add_argument("--decision", required=True)
    ap.add_argument("--model", default=None)
    ap.add_argument("--out", default=None)
    ap.add_argument("--apply", action="store_true", help="write the temperature-scaled model to --out when the rule says so")
    a = ap.parse_args()
    rows = json.load(open(a.scores))["val_all"]
    d = decide(rows)
    json.dump(d, open(a.decision, "w"), indent=1)
    print(json.dumps(d))
    if a.apply and d["apply"]:
        import torch
        from transformers import AutoModelForSequenceClassification, AutoTokenizer
        model = AutoModelForSequenceClassification.from_pretrained(a.model)
        with torch.no_grad():
            model.classifier.out_proj.weight /= d["T_nll"]
            model.classifier.out_proj.bias /= d["T_nll"]
        model.save_pretrained(a.out, safe_serialization=True)
        AutoTokenizer.from_pretrained(a.model).save_pretrained(a.out)
        print("temperature baked into the final layer")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
