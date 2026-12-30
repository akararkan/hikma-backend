"""dataset_stats.py - prints markdown tables with COUNTS of the dataset (per split and language, and per kind) for README.md / RESULTS.md. No text.
Usage: python dataset_stats.py DATA_DIR [LEXICON_CSV]"""
import csv
import json
import os
import sys
from collections import Counter, defaultdict

LANGS = ["en", "ar", "tr", "ckb", "kmr"]
SPLITS = ["train", "val", "test", "hardneg"]


def main(d: str, lex: str | None) -> None:
    rows = {s: [json.loads(x) for x in open(os.path.join(d, s + ".jsonl"), encoding="utf-8")] for s in SPLITS}
    print("| split | " + " | ".join(f"{l} toxic / harmless" for l in LANGS) + " | total |")
    print("|---|" + "---|" * (len(LANGS) + 1))
    for s in SPLITS:
        c = Counter((r["lang"], r["label"]) for r in rows[s])
        print(f"| {s} | " + " | ".join(f"{c[(l, 1)]} / {c[(l, 0)]}" for l in LANGS) + f" | {len(rows[s])} |")
    kinds = defaultdict(Counter)
    for s in ("train", "test"):
        for r in rows[s]:
            kinds[(s, r["label"])][r["kind"].split("+")[0]] += 1
    for (s, lab), c in sorted(kinds.items()):
        print(f"\n{s} {'toxic' if lab else 'harmless'} by kind: " + ", ".join(f"{k} {v}" for k, v in sorted(c.items())))
    mods = Counter()
    for s in ("train", "val", "test", "hardneg"):
        for r in rows[s]:
            for m in r["kind"].split("+")[1:]:
                mods[m] += 1
    print("\nmodifiers (all splits): " + ", ".join(f"{k} {v}" for k, v in sorted(mods.items())))
    lens = [len(r["text"].split()) for s in SPLITS for r in rows[s]]
    print(f"words per text: min {min(lens)}, median {sorted(lens)[len(lens) // 2]}, max {max(lens)}")
    if lex:
        c = Counter()
        for r in csv.DictReader(open(lex, encoding="utf-8")):
            c[(r["lang"], r["match"])] += 1
        print("\nlexicon entries by lang/match: " + ", ".join(f"{k[0]}/{k[1]} {v}" for k, v in sorted(c.items())))


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else None)
