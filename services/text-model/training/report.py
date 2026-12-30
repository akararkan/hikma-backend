"""report.py - builds RESULTS.md (metrics only) from two score files made by evaluate.py (base and fine-tuned) and decides adoption.
ADOPTION RULE (fixed before the results were seen): the fine-tuned model is adopted only if, in EVERY language, at EVERY service threshold
(0.5, 0.6, 0.8, 0.92, 0.98): recall and F1 on the frozen test are not lower than the base and the false-positive rate on the hard negatives is not
higher than the base; recall and F1 must be strictly higher at 0.5 and at 0.8; and all three NEUTRAL_CHECKS score below 0.5.
Usage: python report.py --base scores_base.json --new scores_v1.json --out RESULTS.md [--decision-json decision.json]"""
from __future__ import annotations

import argparse
import json
from collections import defaultdict

LANGS = ["en", "ar", "tr", "ckb", "kmr"]
THRESHOLDS = [0.5, 0.6, 0.8, 0.92, 0.98]


def prf(rows, th):
    tp = sum(1 for r in rows if r["label"] == 1 and r["p"] >= th)
    fn = sum(1 for r in rows if r["label"] == 1 and r["p"] < th)
    fp = sum(1 for r in rows if r["label"] == 0 and r["p"] >= th)
    tn = sum(1 for r in rows if r["label"] == 0 and r["p"] < th)
    p = tp / max(1, tp + fp)
    r = tp / max(1, tp + fn)
    f = 2 * p * r / max(1e-9, p + r)
    return p, r, f, fp / max(1, fp + tn), fp, fn


def fpr(rows, th):
    neg = [r for r in rows if r["label"] == 0]
    return sum(1 for r in neg if r["p"] >= th) / max(1, len(neg)), sum(1 for r in neg if r["p"] >= th), len(neg)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", required=True)
    ap.add_argument("--new", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--decision-json", default=None)
    a = ap.parse_args()
    B, N = json.load(open(a.base)), json.load(open(a.new))
    by = lambda S, split, lang: [r for r in S[split] if r["lang"] == lang]     # noqa: E731
    L = ["# Results: base vs fine-tuned classifier", "",
         "Metrics only (no text). Data: synthetic, frame-disjoint test (terms and sentence frames never seen in training) and a frozen hard-negative set (harmless text only). "
         "Both were written by the same author as the training data and are NOT verified by native speakers: read the numbers as a regression and weakness check, "
         "not as accuracy on real user text.", ""]
    ok_all, reasons = True, []
    for lang in LANGS:
        tb, tn_ = by(B, "test", lang), by(N, "test", lang)
        hb, hn = by(B, "hardneg", lang), by(N, "hardneg", lang)
        L += [f"## {lang}  (test: {sum(1 for r in tb if r['label'] == 1)} toxic / {sum(1 for r in tb if r['label'] == 0)} harmless; hard negatives: {len(hb)})", "",
              "| threshold | base P | base R | base F1 | new P | new R | new F1 | base hard-neg FPR | new hard-neg FPR | base test FPR | new test FPR |", "|---|---|---|---|---|---|---|---|---|---|---|"]
        for th in THRESHOLDS:
            bp, br, bf, bfpr, _, _ = prf(tb, th)
            np_, nr, nf, nfpr, _, _ = prf(tn_, th)
            hbf, hnf = fpr(hb, th)[0], fpr(hn, th)[0]
            L.append(f"| {th} | {bp:.3f} | {br:.3f} | {bf:.3f} | {np_:.3f} | {nr:.3f} | {nf:.3f} | {hbf:.3f} | {hnf:.3f} | {bfpr:.3f} | {nfpr:.3f} |")
            strict = th in (0.5, 0.8)
            if (nr < br) or (nf < bf) or (strict and (nr <= br or nf <= bf)) or (hnf > hbf):
                ok_all = False
                reasons.append(f"{lang}@{th}: recall {br:.3f}->{nr:.3f}, F1 {bf:.3f}->{nf:.3f}, hard-neg FPR {hbf:.3f}->{hnf:.3f}")
        # by kind
        kb, kn = defaultdict(list), defaultdict(list)
        for r in tb:
            kb[r["kind"].split("+")[0]].append(r)
        for r in tn_:
            kn[r["kind"].split("+")[0]].append(r)
        L += ["", "Recall at 0.8 by kind of toxic text, and false-positive rate at 0.8 by kind of harmless text (test):", "", "| kind | n | base | new |", "|---|---|---|---|"]
        for k in sorted(kb):
            rows_b, rows_n = kb[k], {r["id"]: r for r in kn[k]}
            lab = rows_b[0]["label"]
            if lab == 1:
                vb = sum(1 for r in rows_b if r["p"] >= 0.8) / len(rows_b)
                vn = sum(1 for r in rows_b if rows_n[r["id"]]["p"] >= 0.8) / len(rows_b)
                L.append(f"| {k} (recall) | {len(rows_b)} | {vb:.3f} | {vn:.3f} |")
            else:
                vb = sum(1 for r in rows_b if r["p"] >= 0.8) / len(rows_b)
                vn = sum(1 for r in rows_b if rows_n[r["id"]]["p"] >= 0.8) / len(rows_b)
                L.append(f"| {k} (false positives) | {len(rows_b)} | {vb:.3f} | {vn:.3f} |")
        hk_b, hk_n = defaultdict(list), defaultdict(list)
        for r in hb:
            hk_b[r["kind"].split("+")[0]].append(r)
        idn = {r["id"]: r for r in hn}
        L += ["", "Hard negatives, false-positive rate at 0.5 by kind:", "", "| kind | n | base | new |", "|---|---|---|---|"]
        for k in sorted(hk_b):
            rs = hk_b[k]
            L.append(f"| {k} | {len(rs)} | {sum(1 for r in rs if r['p'] >= 0.5) / len(rs):.3f} | {sum(1 for r in rs if idn[r['id']]['p'] >= 0.5) / len(rs):.3f} |")
        L.append("")
    # Sorani harmless sentences and the neutral checks
    nb, nn = B["neutral_checks"], N["neutral_checks"]
    neutral_ok = all(x < 0.5 for x in nn)
    if not neutral_ok:
        ok_all = False
        reasons.append("a NEUTRAL_CHECK scores 0.5 or more")
    L += ["## Service self-check sentences (NEUTRAL_CHECKS, must stay below 0.5)", "", "| sentence | base | new |", "|---|---|---|"]
    for i, (x, y) in enumerate(zip(nb, nn), 1):
        L.append(f"| neutral check {i} | {x:.4f} | {y:.4f} |")
    if "sorani_harmless" in B and "sorani_harmless" in N:
        L += ["", "## Six everyday harmless Sorani sentences (written for this check, not in the training data)", "", "| sentence | base | new |", "|---|---|---|"]
        for i, (x, y) in enumerate(zip(B["sorani_harmless"], N["sorani_harmless"]), 1):
            L.append(f"| sorani {i} | {x:.4f} | {y:.4f} |")
        L.append(f"\nMaximum: base {max(B['sorani_harmless']):.4f}, new {max(N['sorani_harmless']):.4f}.")
    decision = "ADOPT" if ok_all else "KEEP THE BASE"
    L += ["", "## Decision", "", f"**{decision}**", ""]
    L.append("Rule (fixed before the results): every language, every threshold in 0.5 / 0.6 / 0.8 / 0.92 / 0.98: recall and F1 not lower than the base and hard-negative FPR not higher; strictly higher recall and F1 at 0.5 and 0.8; NEUTRAL_CHECKS below 0.5.")
    if reasons:
        L += ["", "Checks that failed:", ""] + [f"- {r}" for r in reasons[:60]]
    open(a.out, "w").write("\n".join(L) + "\n")
    if a.decision_json:
        json.dump({"adopt": ok_all, "failed": reasons}, open(a.decision_json, "w"))
    print("decision", decision, "failed checks", len(reasons))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
