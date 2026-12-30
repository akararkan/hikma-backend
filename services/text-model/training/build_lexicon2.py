"""build_lexicon2.py - round 2 lexicon: keeps every entry of the round-1 lexicon_final.csv and adds, for en/ar/ckb/kmr, the terms of the round-2 source files
(OUTSIDE git; read with build_dataset2.read_src), more spellings and inflections (Arabic article/prefix forms, Sorani/Kurmanji suffix forms, English plural forms), Latin-script
Sorani and Arabizi spellings, and diacritic-free Kurmanji. Only forms that the backend does NOT already fold to the same skeleton are added (the backend folds letter
repeats, spaced letters, look-alike digits, accents, Arabic/Persian/Kurdish letter forms and case), and a skeleton is never added twice.
Safety: single-token Latin terms need >= 4 letters, Arabic-script terms >= 3; `word` is used for a single token and `phrase` for several (no `prefix`).
The output is checked offline by lexcheck.py against the harmless text (this script does NOT touch any backend). Prints COUNTS only.
Usage: python build_lexicon2.py --src DIR --r1 lexicon_final.csv --out lexicon2.csv [--exclude FILE]"""
from __future__ import annotations

import argparse
import csv
import os
import random
import re
import sys
from collections import Counter

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import build_dataset2 as bd2  # noqa: E402
import lexmatch as lm  # noqa: E402
import translit as tl  # noqa: E402

CAT = {"n": ("harassment", 1), "a": ("harassment", 1), "p": ("harassment", 2), "h": ("hate", 3), "x": ("profanity", 2), "t": ("threat", 3), "s": ("sexual", 2)}
AR_PRE = ["\u0627\u0644", "\u0648", "\u0628\u0627\u0644"]
CKB_SUF = ["\u06D5\u06A9\u06D5", "\u06D5\u06A9\u0627\u0646", "\u0627\u0646", "\u06CE\u06A9"]
KMR_SUF = ["\u00EA", "\u00EAn", "an", "ek"]
EN_SUF = ["s", "es"]
LAT_LANGS = ["en", "kmr"]      # the backend's language guess calls Latin-script text en (or kmr when it has ê î û or kmr function words)


def ok_term(term: str, lang_script: str) -> bool:
    sk = lm.skeleton(term)
    if not sk.tokens or len(sk.text) > 60:
        return False
    if len(sk.tokens) == 1:
        return len(sk.text) >= (3 if lang_script == "arab" else 4)
    return True


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--src", required=True)
    ap.add_argument("--r1", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--exclude", default=None)
    ap.add_argument("--wordlist", default=None, help="a plain list of ordinary English words (one per line): Latin-script spellings of Sorani, Kurmanji and Arabic terms that are also ordinary English words are NOT added")
    a = ap.parse_args()
    english = set()
    if a.wordlist:
        english = {lm.skeleton(w.strip()).text for w in open(a.wordlist, encoding="utf-8", errors="ignore") if w.strip() and w.strip().islower()}
    excl = set()
    if a.exclude:
        excl = {lm.skeleton(x.strip()).text for x in open(a.exclude, encoding="utf-8") if x.strip() and not x.startswith("#")}
    entries, seen = [], set()
    counts = Counter()

    def add(term, lang, cat, sev, kind):
        sk = lm.skeleton(term)
        if not sk.tokens or sk.text in excl:
            return
        match = "word" if len(sk.tokens) == 1 else "phrase"
        if kind in ("latin", "nodiac") and match == "word" and sk.text in english:
            counts[(lang, "skipped_english_word")] += 1
            return
        key = (match, lang, sk.text)
        if key in seen:
            return
        seen.add(key)
        entries.append(lm.LexEntry(term, lang, cat, sev, match))
        counts[(lang, kind)] += 1

    with open(a.r1, encoding="utf-8", newline="") as f:
        for r in csv.DictReader(f):
            e = lm.LexEntry(r["term"], r["lang"], r["category"], int(r["severity"]), r["match"])
            sk = lm.skeleton(e.term)
            seen.add((e.match, e.lang, sk.text))
            entries.append(e)
            counts[(e.lang, "round1")] += 1
    rng = random.Random(7)
    for lg in ("ckb", "kmr", "ar", "en"):
        src = bd2.read_src(os.path.join(a.src, f"{lg}.txt"))
        for (split, ty), terms in src["terms"].items():
            cat, sev = CAT[ty]
            for t in dict.fromkeys(terms):
                script = tl.script_of(t)
                if not ok_term(t, script):
                    continue
                if lm.skeleton(t).text in excl:                           # model-only term: none of its forms goes to the lexicon
                    counts[(lg, "skipped_model_only")] += 1
                    continue
                if ty == "a" and len(lm.skeleton(t).tokens) == 1:      # single adjectives are too often ordinary words: model data only
                    counts[(lg, "skipped_adjective")] += 1
                    continue
                add(t, lg, cat, sev, "new")
                single = len(lm.skeleton(t).tokens) == 1
                if lg == "ar" and single and ty in ("n", "a"):
                    for pre in AR_PRE:
                        add(pre + t, "ar", cat, sev, "inflection")
                if lg == "ckb" and single and ty in ("n", "a"):
                    for suf in CKB_SUF:
                        add(t + suf, "ckb", cat, sev, "inflection")
                if lg == "kmr" and single and ty in ("n", "a"):
                    for suf in KMR_SUF:
                        add(t + suf, "kmr", cat, sev, "inflection")
                if lg == "en" and single and ty in ("n",):
                    for suf in EN_SUF:
                        add(t + suf, "en", cat, sev, "inflection")
                # Latin-script spellings
                if lg == "ckb" and script == "arab":
                    forms = {tl.ckb_to_latin(t, random.Random(i)).lower() for i in range(6)}
                    for f in list(forms)[:3]:
                        if ok_term(f, "latn"):
                            for L in LAT_LANGS:
                                add(f, L, cat, sev, "latin")
                if lg == "ar" and script == "arab":
                    forms = {tl.ar_to_arabizi(t, random.Random(i)).lower() for i in range(8)}
                    for f in list(forms)[:2]:
                        if ok_term(f, "latn"):
                            add(f, "en", cat, sev, "latin")
                if lg == "kmr":
                    f = tl.ascii_fold(t)
                    if f != t and ok_term(f, "latn"):
                        for L in ("kmr", "en"):
                            add(f, L, cat, sev, "nodiac")
    lm.prepare_lexicon(entries)               # must pass the backend's own validity rules
    with open(a.out, "w", encoding="utf-8", newline="") as f:
        w = csv.writer(f)
        w.writerow(["term", "lang", "category", "severity", "match"])
        for e in entries:
            w.writerow([e.term, e.lang, e.category, e.severity, e.match])
    os.chmod(a.out, 0o600)
    print("entries", len(entries))
    for (lang, kind), n in sorted(counts.items()):
        print(f"  {lang:6s} {kind:11s} {n}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
