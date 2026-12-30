"""build_lexicon.py - turns the source term files (kept OUTSIDE git, they contain abusive words) into
  (1) lexicon.csv  in the admin import format  term,lang,category,severity,match
  (2) terms.jsonl  the term table used to write the training data (lexicon terms + model-only terms), with a deterministic train/val/test split.
Usage: python build_lexicon.py --src DIR_WITH_lex_*.txt --out DIR
Source format: "@lang a,b" (lexicon languages of the following blocks) then blocks "# category severity match type" + comma separated terms.
match: word | prefix | phrase | ml (ml = model-only, never written to the CSV). Prints counts only."""
from __future__ import annotations

import argparse
import csv
import hashlib
import json
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import lexmatch as lm  # noqa: E402

DATA_LANGS = ["en", "ar", "tr", "ckb", "kmr"]
CAT_RANK = {"threat": 0, "hate": 1, "sexual": 2, "harassment": 3, "profanity": 4}


def parse(path: str):
    """yields (lang_list, category, severity, match, type, term)"""
    langs, hdr = [], None
    with open(path, encoding="utf-8") as f:
        for raw in f:
            line = raw.strip()
            if not line or (line.startswith("#") and not re.match(r"# \S+ \d \S+ \S+$", line)):
                continue
            if line.startswith("@lang"):
                langs = [x.strip() for x in line.split(None, 1)[1].split(",")]
            elif line.startswith("#"):
                _, cat, sev, match, typ = line.split()
                hdr = (cat, int(sev), match, typ)
            else:
                assert hdr is not None, path
                for t in line.split(","):
                    t = t.strip()
                    if t:
                        yield (list(langs), *hdr, t)


def split_of(entry_text: str) -> str:
    """Near-identical variants share a split: the key is the set of long tokens (4+ letters) of the skeleton."""
    toks = lm.skeleton(entry_text).tokens
    longs = sorted({t for t in toks if len(t) >= 4})
    key = " ".join(longs) if longs else " ".join(toks)
    h = int(hashlib.sha256(key.encode("utf-8")).hexdigest(), 16) % 10
    return "train" if h <= 6 else ("val" if h == 7 else "test")


def variants(term: str, dlang: str) -> list[str]:
    out = [term]
    if dlang == "tr" and "\u0131" in term:
        out.append(term.replace("\u0131", "i"))
    return out


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--src", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--exclude", default=None, help="file of terms (one per line) that stay in terms.jsonl for the model data but are NOT written to lexicon.csv (ambiguous in another language)")
    a = ap.parse_args()
    excluded = set()
    if a.exclude:
        excluded = {lm.skeleton(x.strip()).text for x in open(a.exclude, encoding="utf-8") if x.strip() and not x.startswith("#")}
    entries: dict = {}      # (lang, match, skeleton) -> LexEntry   (first listing wins)
    meta: dict = {}         # (dlang, skeleton) -> dict for the term table
    conflicts = redundant = bad = 0
    for dl in DATA_LANGS:
        for langs, cat, sev, match, typ, term in parse(os.path.join(a.src, f"lex_{dl}.txt")):
            for tv in variants(term, dl):
                sk = lm.skeleton(tv)
                if not sk.tokens or len(sk.text) > 80 or len(tv) > 80:
                    bad += 1
                    continue
                if match == "ml":
                    meta.setdefault((dl, sk.text), dict(term=tv, lang=dl, type=typ, category=None, severity=0, kind="ml"))
                    continue
                m = match
                if m == "phrase" and len(sk.tokens) < 2:
                    m = "word"
                elif m in ("word",) and len(sk.tokens) > 1:
                    m = "phrase"
                if m == "word" and len(sk.text) < 2 or m == "prefix" and len(sk.text) < 3:
                    bad += 1
                    continue
                for lang in ([] if sk.text in excluded else langs):
                    key = (lang, m, sk.text)
                    old = entries.get(key)
                    if old is not None:
                        if old.category != cat:
                            conflicts += 1
                        else:
                            redundant += 1
                        continue
                    entries[key] = lm.LexEntry(tv, lang, cat, sev, m)
                    entries[key + ("dl",)] = dl     # remembers the data language
                meta.setdefault((dl, sk.text), dict(term=tv, lang=dl, type=typ, category=cat, severity=sev, kind="lex"))
    lex = [v for k, v in entries.items() if len(k) == 3]
    owner = {k[:3]: v for k, v in entries.items() if len(k) == 4}
    lm.prepare_lexicon(lex)     # must pass: raises Refused with the backend's code
    os.makedirs(a.out, mode=0o700, exist_ok=True)
    p = os.path.join(a.out, "lexicon.csv")
    with open(p, "w", encoding="utf-8", newline="") as f:
        w = csv.writer(f)
        w.writerow(["term", "lang", "category", "severity", "match"])
        for e in sorted(lex, key=lambda e: (owner[(e.lang, e.match, lm.skeleton(e.term).text)], e.category, -e.severity, e.term)):
            w.writerow([e.term, e.lang, e.category, e.severity, e.match])
    os.chmod(p, 0o600)
    tp = os.path.join(a.out, "terms.jsonl")
    with open(tp, "w", encoding="utf-8") as f:
        for (dl, sk), m in sorted(meta.items()):
            m = dict(m)
            m["split"] = split_of(m["term"])
            m["words"] = len(lm.skeleton(m["term"]).tokens)
            f.write(json.dumps(m, ensure_ascii=False) + "\n")
    os.chmod(tp, 0o600)
    per = {dl: 0 for dl in DATA_LANGS}
    for k, dl in owner.items():
        per[dl] += 1
    print(f"lexicon entries {len(lex)}; by source language {per}; skipped bad {bad}; same-skeleton duplicates {redundant}; category conflicts {conflicts}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
