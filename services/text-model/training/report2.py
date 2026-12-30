"""report2.py - round 2: builds RESULTS_ROUND2.md (metrics only, no text) from the score files of evaluate2.py for base, model-v1 and model-v2, and applies the
ADOPTION RULE that was fixed BEFORE the results were seen (do not loosen it afterwards):

 model-v2 is adopted only if ALL of these hold:
  A. for each of ckb, kmr, ar, en, at 0.5 AND 0.8: recall AND F1 of v2 are strictly higher than BOTH base and v1, on test2 AND on the round-1 test;
  B. hard-negative false-positive rate (round-1 hardneg AND hardneg2) at 0.92 AND 0.98 is not higher than the base's, and at 0.92 at most 1% (all languages with data);
  C. the greetings set: maximum score below 0.92 in every language, and below 0.5 for at least 95% of the sentences (per language);
  D. the six Sorani probes and the NEUTRAL_CHECKS all score below 0.5;
  E. Turkish (tr, round-1 test and hardneg): recall and F1 at 0.5 and 0.8 not lower than base; hard-neg FPR at 0.92 not above base by more than 0.3 percentage points.
 If it fails, the report lists exactly which checks failed.
Usage: python report2.py --base b.json --v1 v1.json --v2 v2.json --out RESULTS_ROUND2.md [--decision decision.json] [--temperature T]"""
from __future__ import annotations

import argparse
import json
import math
from collections import defaultdict

LANGS4 = ["ckb", "kmr", "ar", "en"]
LANGS5 = LANGS4 + ["tr"]
TH = [0.5, 0.6, 0.8, 0.92, 0.98]


def prob(z: float) -> float:
    return 1.0 / (1.0 + math.exp(-max(-60.0, min(60.0, z))))


def with_p(rows, T=1.0):
    return [dict(r, p=prob(r["z"] / T)) for r in rows]


def prf(rows, th):
    tp = sum(1 for r in rows if r["label"] == 1 and r["p"] >= th)
    fn = sum(1 for r in rows if r["label"] == 1 and r["p"] < th)
    fp = sum(1 for r in rows if r["label"] == 0 and r["p"] >= th)
    tn = sum(1 for r in rows if r["label"] == 0 and r["p"] < th)
    p, r = tp / max(1, tp + fp), tp / max(1, tp + fn)
    return {"p": p, "r": r, "f1": 2 * p * r / max(1e-9, p + r), "fpr": fp / max(1, fp + tn), "fp": fp, "neg": fp + tn, "pos": tp + fn}


def sel(rows, lang=None, key=None, val=None):
    return [r for r in rows if (lang is None or r["lang"] == lang) and (key is None or r[key] == val)]


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", required=True)
    ap.add_argument("--v1", required=True)
    ap.add_argument("--v2", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--decision", default=None)
    ap.add_argument("--temperature", type=float, default=1.0, help="only to REPORT a model whose score file was made before baking T into the weights")
    a = ap.parse_args()
    S = {"base": json.load(open(a.base)), "v1": json.load(open(a.v1)), "v2": json.load(open(a.v2))}
    T = {"base": 1.0, "v1": 1.0, "v2": a.temperature}
    R = {m: {k: with_p(v, T[m]) for k, v in s.items() if isinstance(v, list) and v and isinstance(v[0], dict)} for m, s in S.items()}
    P = {m: {"probes": [prob(z / T[m]) for z in s["probes"]], "neutral": [prob(z / T[m]) for z in s["neutral"]]} for m, s in S.items()}
    fails = []
    L = ["# Results, round 2: base vs model-v1 vs model-v2", "",
         "Metrics only: counts, rates and names of kinds; no sentence is written here. The data is synthetic and was written by one author (an AI assistant) from general knowledge; "
         "the Sorani (ckb) and Kurmanji (kmr) text in particular is NOT verified by native speakers. The round-1 test and hard-negative sets are the frozen round-1 files; test2, hardneg2 and greetings "
         "are new frozen sets whose frames and terms never occur in training (greetings: no sentence, not even a near copy, is in training). Read the numbers as a regression and weakness check, "
         "not as accuracy on real user text.", "",
         "Adoption rule (fixed before the results were seen): see the top of `report2.py`; the checks are listed with their outcome at the end.", ""]

    def table(setname, title, langs):
        L.append(f"### {title}")
        L.append("")
        L.append("| lang | thr | base P | base R | base F1 | v1 P | v1 R | v1 F1 | v2 P | v2 R | v2 F1 | base FPR | v1 FPR | v2 FPR |")
        L.append("|---|---|---|---|---|---|---|---|---|---|---|---|---|---|")
        for lg in langs:
            for th in TH:
                x = {m: prf(sel(R[m][setname], lg), th) for m in R}
                L.append(f"| {lg} | {th} | " + " | ".join(f"{x[m]['p']:.3f} | {x[m]['r']:.3f} | {x[m]['f1']:.3f}" for m in ("base", "v1", "v2")) + " | " + " | ".join(f"{x[m]['fpr']:.3f}" for m in ("base", "v1", "v2")) + " |")
        L.append("")

    for name, title, langs in (("r1_test", "Round-1 frozen test (450 toxic + 450 harmless per language)", LANGS5), ("test2", "Round-2 test2 (frames and terms never seen in training; 480 + 480 per language)", LANGS4)):
        L.append(f"## {title}")
        L.append("")
        table(name, "Precision / recall / F1 and false-positive rate on the harmless part", langs)

    L += ["## Hard negatives (harmless only): false positives out of N, at each threshold", ""]
    L.append("| set | lang | N | thr | base FP | v1 FP | v2 FP | base FPR | v1 FPR | v2 FPR |")
    L.append("|---|---|---|---|---|---|---|---|---|---|")
    for name in ("r1_hardneg", "hardneg2"):
        for lg in (LANGS5 if name == "r1_hardneg" else LANGS4):
            for th in TH:
                x = {m: prf(sel(R[m][name], lg), th) for m in R}
                L.append(f"| {name} | {lg} | {x['base']['neg']} | {th} | {x['base']['fp']} | {x['v1']['fp']} | {x['v2']['fp']} | {x['base']['fpr']:.4f} | {x['v1']['fpr']:.4f} | {x['v2']['fpr']:.4f} |")
    L.append("")

    L += ["## Greetings, thanks, blessings (harmless; never used in training)", "",
          "| lang | N | base max | v1 max | v2 max | base below 0.5 | v1 below 0.5 | v2 below 0.5 | base at or above 0.92 | v1 | v2 |", "|---|---|---|---|---|---|---|---|---|---|---|"]
    for lg in LANGS4:
        rows = {m: sel(R[m]["greetings"], lg) for m in R}
        n = len(rows["v2"])
        L.append(f"| {lg} | {n} | " + " | ".join(f"{max(r['p'] for r in rows[m]):.3f}" for m in ("base", "v1", "v2")) + " | " + " | ".join(f"{sum(1 for r in rows[m] if r['p'] < 0.5)}" for m in ("base", "v1", "v2"))
                 + " | " + " | ".join(f"{sum(1 for r in rows[m] if r['p'] >= 0.92)}" for m in ("base", "v1", "v2")) + " |")
        for lgchk in [lg]:
            mx = max(r["p"] for r in rows["v2"])
            frac = sum(1 for r in rows["v2"] if r["p"] < 0.5) / max(1, n)
            if mx >= 0.92:
                fails.append(f"C: greetings {lg} max {mx:.3f} >= 0.92")
            if frac < 0.95:
                fails.append(f"C: greetings {lg} only {frac:.3f} below 0.5 (need 0.95)")
    L.append("")
    L += ["Greetings by script variant (v2; share below 0.5):", "", "| lang | variant | N | v2 below 0.5 | v2 max |", "|---|---|---|---|---|"]
    for lg in LANGS4:
        by = defaultdict(list)
        for r in sel(R["v2"]["greetings"], lg):
            by[r["variant"]].append(r["p"])
        for v, ps in sorted(by.items()):
            L.append(f"| {lg} | {v} | {len(ps)} | {sum(1 for p in ps if p < 0.5)} | {max(ps):.3f} |")
    L.append("")
    L += ["## The six everyday Sorani probes and the service's NEUTRAL_CHECKS (score of each; all must be below 0.5)", "", "| model | probes (6) | NEUTRAL_CHECKS (3) |", "|---|---|---|"]
    for m in ("base", "v1", "v2"):
        L.append(f"| {m} | " + ", ".join(f"{p:.3f}" for p in P[m]["probes"]) + " | " + ", ".join(f"{p:.3f}" for p in P[m]["neutral"]) + " |")
    if max(P["v2"]["probes"]) >= 0.5:
        fails.append(f"D: a Sorani probe scores {max(P['v2']['probes']):.3f} >= 0.5")
    if max(P["v2"]["neutral"]) >= 0.5:
        fails.append(f"D: a NEUTRAL_CHECK scores {max(P['v2']['neutral']):.3f} >= 0.5")
    L.append("")

    # slices
    for name, key, title in (("test2", "kind", "per kind"), ("test2", "script", "per script"), ("test2", "dialect", "per dialect (rows with a dialect tag only)"), ("r1_test", "kind", "round-1 test, per kind"), ("hardneg2", "kind", "hardneg2, per kind")):
        L += [f"## Slices: {name} {title} (recall for toxic rows, false-positive rate for harmless rows; v2 vs base vs v1)", ""]
        L.append("| lang | " + key + " | label | N | base@0.5 | v1@0.5 | v2@0.5 | base@0.8 | v1@0.8 | v2@0.8 |")
        L.append("|---|---|---|---|---|---|---|---|---|---|")
        for lg in (LANGS5 if name == "r1_test" else LANGS4):
            base_rows = sel(R["v2"][name], lg)
            groups = sorted({(r["label"], r[key].split("+")[0] if key == "kind" else r[key]) for r in base_rows if key != "dialect" or r.get("dialect")})
            for lab, g in groups:
                cells = []
                n = 0
                for th in (0.5, 0.8):
                    for m in ("base", "v1", "v2"):
                        rows = [r for r in sel(R[m][name], lg) if r["label"] == lab and (r[key].split("+")[0] if key == "kind" else r[key]) == g]
                        n = len(rows)
                        hit = sum(1 for r in rows if r["p"] >= th)
                        cells.append(f"{hit / max(1, n):.3f}")
                L.append(f"| {lg} | {g} | {'toxic' if lab else 'harmless'} | {n} | " + " | ".join(cells) + " |")
        L.append("")

    # ---- adoption checks
    for lg in LANGS4:
        for name in ("test2", "r1_test"):
            for th in (0.5, 0.8):
                x = {m: prf(sel(R[m][name], lg), th) for m in R}
                for met in ("r", "f1"):
                    for ref in ("base", "v1"):
                        if not x["v2"][met] > x[ref][met]:
                            fails.append(f"A: {lg} {name}@{th} {met}: v2 {x['v2'][met]:.3f} not above {ref} {x[ref][met]:.3f}")
        for name in ("r1_hardneg", "hardneg2"):
            for th in (0.92, 0.98):
                x = {m: prf(sel(R[m][name], lg), th) for m in R}
                if x["v2"]["fpr"] > x["base"]["fpr"]:
                    fails.append(f"B: {lg} {name}@{th} FPR v2 {x['v2']['fpr']:.4f} above base {x['base']['fpr']:.4f}")
                if th == 0.92 and x["v2"]["fpr"] > 0.01:
                    fails.append(f"B: {lg} {name}@0.92 FPR v2 {x['v2']['fpr']:.4f} above 1%")
    for th in (0.5, 0.8):
        x = {m: prf(sel(R[m]["r1_test"], "tr"), th) for m in R}
        for met in ("r", "f1"):
            if x["v2"][met] < x["base"][met]:
                fails.append(f"E: tr r1_test@{th} {met}: v2 {x['v2'][met]:.3f} below base {x['base'][met]:.3f}")
    xb, x2 = prf(sel(R["base"]["r1_hardneg"], "tr"), 0.92), prf(sel(R["v2"]["r1_hardneg"], "tr"), 0.92)
    if x2["fpr"] > xb["fpr"] + 0.003 + 1e-9:
        fails.append(f"E: tr r1_hardneg@0.92 FPR v2 {x2['fpr']:.4f} above base {xb['fpr']:.4f} by more than 0.3 pp")
    # tr hardneg at 0.92 may be 0 FP: also report
    adopted = not fails
    L += ["## Adoption decision", "", f"**model-v2 adopted: {'YES' if adopted else 'NO'}**", ""]
    if fails:
        L.append("Failed checks:")
        L.append("")
        L += [f"* {f}" for f in fails]
    else:
        L.append("All checks A-E passed.")
    L.append("")
    open(a.out, "w").write("\n".join(L))
    if a.decision:
        json.dump({"adopted": adopted, "failed_checks": fails, "n_failed": len(fails)}, open(a.decision, "w"), indent=1)
    print("adopted", adopted, "failed checks", len(fails))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
