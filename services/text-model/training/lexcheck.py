"""lexcheck.py - tests a lexicon CSV offline against a "must stay allowed" list of harmless sentences, with the SAME matching rules as the backend
(lexmatch.py is a port of TextMod/TextPrep), and optionally tightens or removes the entries that hit harmless text.
Nothing is imported into any backend. Prints COUNTS only (never a term). Entries that were changed or removed are written to --removed (private file).
Usage: python lexcheck.py --lexicon lexicon.csv --harmless a.jsonl b.jsonl ... --out final.csv [--removed removed.csv] [--allowed-out must_stay_allowed.txt]
Modes: A = languages from the backend's own language guess (what production does); B = A plus the language tag of the sentence; C = strict (every entry applies to every text), reported only."""
from __future__ import annotations

import argparse
import csv
import json
import os
import sys
from collections import Counter

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import lexmatch as lm  # noqa: E402

TAG_LANGS = {"en": ["en"], "ar": ["ar"], "tr": ["other", "en", "kmr"], "ckb": ["ckb"], "kmr": ["kmr"]}


def load_lexicon(path: str) -> list:
    with open(path, encoding="utf-8", newline="") as f:
        return [lm.LexEntry(r["term"], r["lang"], r["category"], int(r["severity"]), r["match"]) for r in csv.DictReader(f)]


def load_allowed(paths: list[str]) -> list[tuple[str, str]]:
    seen, out = set(), []
    for p in paths:
        with open(p, encoding="utf-8") as f:
            for line in f:
                r = json.loads(line)
                if r.get("label", 0) != 0:
                    continue
                variants = [r["text"]]
                if r["lang"] == "tr":
                    variants.append(r["text"].upper())       # all-capital Turkish folds differently (the backend lower-cases with the root locale)
                for t in variants:
                    if t not in seen:
                        seen.add(t)
                        out.append((t, r["lang"]))
    return out


def run_mode(lex_entries: list, texts: list, mode: str) -> dict:
    prepared = lm.prepare_lexicon(lex_entries)
    hits = {}     # entry key -> number of texts
    hit_texts = set()
    for i, (t, tag, toks, detected) in enumerate(texts):
        if mode == "A":
            langs = detected
        elif mode == "B":
            langs = list(dict.fromkeys(detected + TAG_LANGS[tag]))
        else:
            langs = ["unknown"]
        for term, cat, sev in lm.match_lexicon(toks, prepared, langs):
            hits[(term, cat, sev)] = hits.get((term, cat, sev), 0) + 1
            hit_texts.add(i)
    return {"hits": hits, "texts": hit_texts}


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--lexicon", required=True)
    ap.add_argument("--harmless", nargs="+", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--removed", default=None)
    ap.add_argument("--allowed-out", default=None)
    ap.add_argument("--allowed-limit", type=int, default=0, help="also write the first N lines (files in the order given) to <allowed-out>.limit.txt: the admin test endpoint takes at most 5000 lines")
    a = ap.parse_args()
    entries = load_lexicon(a.lexicon)
    allowed = load_allowed(a.harmless)
    texts = [(t, tag, lm.skeleton(t).tokens, lm.detect_language(t)) for t, tag in allowed]
    if a.allowed_out:
        with open(a.allowed_out, "w", encoding="utf-8") as f:
            for t, _ in allowed:
                f.write(t.replace("\n", " ") + "\n")
        os.chmod(a.allowed_out, 0o600)
        if a.allowed_limit:
            lim = a.allowed_out + ".limit.txt"
            with open(lim, "w", encoding="utf-8") as f:
                for t, _ in allowed[:a.allowed_limit]:
                    f.write(t.replace("\n", " ") + "\n")
            os.chmod(lim, 0o600)
    print(f"entries {len(entries)}; harmless sentences {len(allowed)}")
    changed, removed = [], []
    for rnd in range(6):
        collide = set()
        for mode in ("A", "B"):
            res = run_mode(entries, texts, mode)
            collide |= {(term, cat) for (term, cat, sev) in res["hits"]}
            print(f"round {rnd} mode {mode}: sentences matched {len(res['texts'])}, distinct entries hit {len(res['hits'])}")
        if not collide:
            break
        prepared_keys = {}
        nxt = []
        for e in entries:
            key = (lm.skeleton(e.term).text, e.category)
            if key in collide:
                if e.match == "prefix":
                    nxt.append(lm.LexEntry(e.term, e.lang, e.category, e.severity, "word"))
                    changed.append(e)
                else:
                    removed.append(e)
            else:
                nxt.append(e)
        entries = nxt
    resC = run_mode(entries, texts, "C")
    perC = Counter(texts[i][1] for i in resC["texts"])
    print(f"final entries {len(entries)} (tightened prefix->word {len(changed)}, removed {len(removed)}); strict mode C: sentences matched {len(resC['texts'])} of {len(texts)}, by language tag {dict(perC)}")
    lm.prepare_lexicon(entries)       # must still pass the backend's own validity rules
    with open(a.out, "w", encoding="utf-8", newline="") as f:
        w = csv.writer(f)
        w.writerow(["term", "lang", "category", "severity", "match"])
        for e in entries:
            w.writerow([e.term, e.lang, e.category, e.severity, e.match])
    os.chmod(a.out, 0o600)
    if a.removed:
        with open(a.removed, "w", encoding="utf-8", newline="") as f:
            w = csv.writer(f)
            w.writerow(["term", "lang", "category", "severity", "match", "action"])
            for e in changed:
                w.writerow([e.term, e.lang, e.category, e.severity, e.match, "prefix_to_word"])
            for e in removed:
                w.writerow([e.term, e.lang, e.category, e.severity, e.match, "removed"])
        os.chmod(a.removed, 0o600)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
