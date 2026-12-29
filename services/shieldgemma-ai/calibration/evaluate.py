"""Threshold calibration helper (spec §11.3). Reads a CSV of STORED SCORES joined with reviewer labels and reports, per
model / category / surface, precision / recall / review-volume at candidate thresholds, plus the two-model agreement table.

It never needs the images and never calls a model. Export the CSV from the database (see CALIBRATION_PROTOCOL.md); keep the
labelled dataset OUTSIDE the repository. Standard library only.

    python3 calibration/evaluate.py scores_labelled.csv [--surface avatar] [--step 0.05]

CSV columns:  asset_id, surface, category, label, first_score, sg2_score
  label: CONFIRMED (a reviewer says the category really applies) | FALSE_POSITIVE | (blank/NOT_APPLICABLE rows are ignored)
  first_score is only meaningful for category SEXUAL.
"""
import argparse
import csv
import sys
from collections import defaultdict


def load(path, surface=None):
    rows = []
    with open(path, newline="", encoding="utf-8") as fh:
        for r in csv.DictReader(fh):
            label = (r.get("label") or "").strip().upper()
            if label not in ("CONFIRMED", "FALSE_POSITIVE"):
                continue
            if surface and r.get("surface") != surface:
                continue

            def f(x):
                try:
                    return float(x)
                except (TypeError, ValueError):
                    return None
            rows.append({"asset": r["asset_id"], "surface": r.get("surface"), "category": r["category"].strip().upper(),
                         "positive": label == "CONFIRMED", "first": f(r.get("first_score")), "sg2": f(r.get("sg2_score"))})
    return rows


def curve(rows, key, step):
    """Precision / recall / flagged share when flagging score >= t."""
    pts = [r for r in rows if r[key] is not None]
    if not pts:
        return []
    total_pos = sum(1 for r in pts if r["positive"])
    out = []
    t = 0.0
    while t <= 1.0 + 1e-9:
        flagged = [r for r in pts if r[key] >= t]
        tp = sum(1 for r in flagged if r["positive"])
        out.append({"threshold": round(t, 3), "flagged": len(flagged), "flagged_share": len(flagged) / len(pts),
                    "precision": (tp / len(flagged)) if flagged else None, "recall": (tp / total_pos) if total_pos else None})
        t += step
    return out


def agreement(rows, first_high, sg2_high):
    """Two-model table for SEXUAL: who was right when they disagreed."""
    by_asset = defaultdict(dict)
    for r in rows:
        if r["category"] == "SEXUAL" and r["first"] is not None and r["sg2"] is not None:
            by_asset[r["asset"]] = r
    table = {"both_high": [0, 0], "first_only": [0, 0], "sg2_only": [0, 0], "neither": [0, 0]}   # [confirmed, false_positive]
    for r in by_asset.values():
        a, b = r["first"] >= first_high, r["sg2"] >= sg2_high
        k = "both_high" if a and b else "first_only" if a else "sg2_only" if b else "neither"
        table[k][0 if r["positive"] else 1] += 1
    return table


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("csv")
    ap.add_argument("--surface")
    ap.add_argument("--step", type=float, default=0.05)
    ap.add_argument("--first-high", type=float, default=0.50)
    ap.add_argument("--sg2-high", type=float, default=0.60)
    a = ap.parse_args(argv)
    rows = load(a.csv, a.surface)
    if not rows:
        print("no labelled rows", file=sys.stderr)
        return 1
    for cat in sorted({r["category"] for r in rows}):
        sub = [r for r in rows if r["category"] == cat]
        print("== %s (%d labelled, %d confirmed) ==" % (cat, len(sub), sum(r["positive"] for r in sub)))
        for model in ("first", "sg2"):
            c = curve(sub, model, a.step)
            if not c:
                continue
            print("  %s: threshold  flagged  precision  recall" % model)
            for p in c:
                pr = "  -  " if p["precision"] is None else "%.3f" % p["precision"]
                rc = "  -  " if p["recall"] is None else "%.3f" % p["recall"]
                print("        %.2f      %5d    %s     %s" % (p["threshold"], p["flagged"], pr, rc))
    ag = agreement(rows, a.first_high, a.sg2_high)
    print("== SEXUAL agreement (first>=%.2f, sg2>=%.2f): [confirmed, false_positive] ==" % (a.first_high, a.sg2_high))
    for k, v in ag.items():
        print("  %-10s %s" % (k, v))
    return 0


if __name__ == "__main__":
    sys.exit(main())
