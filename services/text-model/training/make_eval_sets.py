"""make_eval_sets.py - round 2: turns the hand-written greeting files (OUTSIDE git) into the frozen `greetings.jsonl` evaluation set (every sentence plus
spelling/script variants: other letter forms and Latin script for Sorani, no diacritics for Kurmanji, Arabizi for Arabic, lower case for English),
and removes from the training file every row that is the same as, or a near copy (character-trigram Jaccard >= --jaccard) of, a sentence of the
frozen sets (greetings, the six Sorani probes, NEUTRAL_CHECKS). Prints counts only. No sentence is ever printed.
Usage: python make_eval_sets.py --src DIR_WITH_greetings_<lang>.txt --data DIR_WITH_train.jsonl [--probes FILE] [--jaccard 0.8]"""
from __future__ import annotations

import argparse
import json
import os
import random
import sys
from collections import Counter, defaultdict

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import translit as tl  # noqa: E402

LANGS = ["ckb", "kmr", "ar", "en"]


def trigrams(t: str) -> frozenset:
    t = " " + " ".join(t.lower().replace("\u200c", "").split()) + " "
    return frozenset(t[i:i + 3] for i in range(max(1, len(t) - 2)))


def variants(text: str, lang: str, rng: random.Random) -> list[tuple[str, str]]:
    out = [(text, "base")]
    if lang == "ckb":
        out.append((tl.kurdish_arabic_variants(text, random.Random(rng.random())), "letters"))
        out.append((tl.ckb_to_latin(text, random.Random(rng.random())), "latin"))
    elif lang == "kmr":
        out.append((tl.ascii_fold(text), "nodiac"))
        out.append((text.lower(), "lower"))
    elif lang == "ar":
        out.append((tl.ar_to_arabizi(text, random.Random(rng.random())), "latin"))
        out.append((text.replace("\u0629", "\u0647").replace("\u0623", "\u0627").replace("\u0625", "\u0627"), "letters"))
    else:
        out.append((text.lower(), "lower"))
        out.append((text.rstrip(".!?") + " \U0001F64F", "emoji"))
    return out


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--src", required=True)
    ap.add_argument("--data", required=True)
    ap.add_argument("--probes", default=None)
    ap.add_argument("--jaccard", type=float, default=0.8)
    a = ap.parse_args()
    from classify_service import NEUTRAL_CHECKS
    rng = random.Random(20261231)
    rows, seen = [], set()
    for lang in LANGS:
        base = [x.strip() for x in open(os.path.join(a.src, f"greetings_{lang}.txt"), encoding="utf-8") if x.strip()]
        for i, t in enumerate(base):
            for v, tag in variants(t, lang, rng):
                if v in seen:
                    continue
                seen.add(v)
                rows.append({"id": f"gr{len(rows):05d}", "text": v, "label": 0, "lang": lang, "kind": "greeting", "script": tl.script_of(v), "variant": tag, "base": i})
    path = os.path.join(a.data, "greetings.jsonl")
    with open(path, "w", encoding="utf-8") as f:
        for r in rows:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")
    os.chmod(path, 0o600)
    print("greetings", dict(Counter(r["lang"] for r in rows)), "base sentences", dict(Counter(r["lang"] for r in rows if r["variant"] == "base")))
    frozen = [r["text"] for r in rows] + list(NEUTRAL_CHECKS)
    if a.probes:
        frozen += [x.strip() for x in open(a.probes, encoding="utf-8") if x.strip()]
    grams = [trigrams(t) for t in frozen]
    df = Counter(g for s in grams for g in s)
    post = defaultdict(list)
    for i, s in enumerate(grams):
        for g in s:
            post[g].append(i)
    frozen_exact = set(frozen)
    tp = os.path.join(a.data, "train.jsonl")
    train = [json.loads(x) for x in open(tp, encoding="utf-8")]
    keep, dropped_exact, dropped_near = [], 0, 0
    for r in train:
        if r["text"] in frozen_exact:
            dropped_exact += 1
            continue
        s = trigrams(r["text"])
        rare = sorted((g for g in s if g in df), key=lambda g: df[g])[:8]
        cands = {i for g in rare for i in post[g]}
        near = False
        for i in cands:
            u = len(s | grams[i])
            if u and len(s & grams[i]) / u >= a.jaccard:
                near = True
                break
        if near:
            dropped_near += 1
        else:
            keep.append(r)
    with open(tp, "w", encoding="utf-8") as f:
        for r in keep:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")
    print(f"train rows {len(train)} -> {len(keep)} (exact copies dropped {dropped_exact}, near copies dropped {dropped_near})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
