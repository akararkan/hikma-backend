"""build_dataset.py - writes the labelled sentence dataset (jsonl: id, text, label 0/1, lang, kind, split, frame) from
  * terms.jsonl   (made by build_lexicon.py; each term has a split train/val/test decided by a hash of the term family)
  * frames_<lang>.txt (sentence frames and slot lists; each frame belongs to ONE split, so no frame is shared between train and test)
All of these input files live OUTSIDE git because they contain abusive words. This script contains no insult text.
Usage: python build_dataset.py --src DIR --terms terms.jsonl --out DIR [--seed N] [--scale 1.0]
Outputs: train.jsonl val.jsonl test.jsonl hardneg.jsonl (hardneg = harmless only, frozen second test) and counts on stdout (counts only).
Frame file format:
  @toxic      split|types|frame        {T} is filled with a term whose type is in `types`
  @harmless   split|kind|frame         {slot} is filled from "@slot name" lists (values separated by " | ")
  @sentences  split|kind|text          hand-written harmless sentences
  splits: train val test hardneg"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import random
import re
from collections import Counter, defaultdict

LANGS = ["en", "ar", "tr", "ckb", "kmr"]
TARGETS = {  # (toxic, harmless) sentences per split and language at scale 1.0
    "train": (3000, 3600), "val": (320, 320), "test": (450, 450), "hardneg": (0, 380),
}
GROUPS = {"person": ("n", "a", "p", "h"), "expletive": ("x",), "threat": ("t",), "sexual": ("s",)}
GROUP_WEIGHT = {"person": 0.46, "expletive": 0.28, "threat": 0.18, "sexual": 0.08}
KIND_WEIGHT = {"plain": 4, "disagree": 3, "reported": 2, "medical": 1, "religion": 1, "politics": 1, "emoji": 1, "name": 1, "scunthorpe": 1}


def parse_frames(path) -> dict:
    """path: one file or a list of files (frames_xx.txt and frames_xx_x*.txt). Slot lists with the same name are joined. Slots whose name ends in _t are
    train-only word lists: every value that is also in the shared word lists (word, word2, word3) is removed, so the held-out Scunthorpe words stay unseen."""
    paths = [path] if isinstance(path, str) else list(path)
    out = {"toxic": [], "harmless": [], "sentences": [], "slots": {}}
    for p in paths:
        _parse_one(p, out)
    shared = set()
    for name in ("word", "word2", "word3"):
        shared |= set(out["slots"].get(name, []))
    for name in [k for k in out["slots"] if k.endswith("_t")]:
        out["slots"][name] = [v for v in dict.fromkeys(out["slots"][name]) if v not in shared]
    return out


def _parse_one(path: str, out: dict) -> None:
    sect, slot = None, None
    with open(path, encoding="utf-8") as f:
        for raw in f:
            line = raw.rstrip("\n")
            if not line.strip() or line.startswith("#"):
                continue
            if line.startswith("@slot "):
                slot = line.split(None, 1)[1].strip()
                sect = "slot"
                continue
            if line.startswith("@"):
                sect = line[1:].strip()
                continue
            if sect == "slot":
                out["slots"].setdefault(slot, []).extend(v.strip() for v in line.split("|") if v.strip())
            elif sect == "toxic":
                sp, ty, fr = line.split("|", 2)
                out["toxic"].append((sp, tuple(ty.split(",")), fr))
            elif sect == "harmless":
                sp, kind, fr = line.split("|", 2)
                out["harmless"].append((sp, kind, fr))
            elif sect == "sentences":
                sp, kind, tx = line.split("|", 2)
                out["sentences"].append((sp, kind, tx))


def fill(frame: str, slots: dict, rng: random.Random) -> str:
    def rep(m):
        vals = slots[m.group(1)]
        return rng.choice(vals)
    return re.sub(r"\{([a-z0-9_]+)\}", rep, frame)


# ---------------- obfuscation / noise (used on BOTH classes so the noise itself is not a label signal) ----------------
LEET = {"a": "4@", "e": "3", "i": "1!", "o": "0", "s": "5$", "t": "7"}
TATWEEL = "\u0640"
AR_SCRIPT = re.compile("[\u0600-\u06FF]")
KU_SPECIAL = {"\u06D5": "\u0647", "\u06CE": "\u06CC", "\u06C6": "\u0648", "\u0695": "\u0631", "\u06B5": "\u0644"}
TR_ASCII = str.maketrans({"\u00E7": "c", "\u015F": "s", "\u011F": "g", "\u00F6": "o", "\u00FC": "u", "\u0131": "i", "\u00EA": "e", "\u00EE": "i", "\u00FB": "u",
                          "\u00C7": "C", "\u015E": "S", "\u011E": "G", "\u00D6": "O", "\u00DC": "U", "\u0130": "I", "\u00CA": "E", "\u00CE": "I", "\u00DB": "U"})


def obfuscate_word(w: str, rng: random.Random, lang: str) -> str:
    if len(w) < 3:
        return w
    arabic = bool(AR_SCRIPT.search(w))
    op = rng.choice(["repeat", "repeat", "space", "dot", "typo", "swap", "star", "leet", "tatweel"])
    chars = list(w)
    if op == "repeat":
        i = rng.randrange(len(chars))
        chars[i] = chars[i] * rng.randint(2, 5)
        return "".join(chars)
    if op == "space":
        return " ".join(chars)
    if op == "dot":
        return rng.choice([".", "-", "_", "*"]).join(chars)
    if op == "typo":
        i = rng.randrange(len(chars))
        del chars[i]
        return "".join(chars)
    if op == "swap" and len(chars) > 3:
        i = rng.randrange(len(chars) - 1)
        chars[i], chars[i + 1] = chars[i + 1], chars[i]
        return "".join(chars)
    if op == "star" and not arabic:
        i = rng.randrange(1, len(chars) - 1)
        chars[i] = "*"
        return "".join(chars)
    if op == "leet" and not arabic:
        out = [rng.choice(LEET[c.lower()]) if c.lower() in LEET and rng.random() < 0.6 else c for c in chars]
        return "".join(out)
    if op == "tatweel" and arabic:
        i = rng.randrange(1, len(chars))
        chars.insert(i, TATWEEL * rng.randint(1, 3))
        return "".join(chars)
    return w


def obfuscate_term(term: str, rng: random.Random, lang: str) -> str:
    words = term.split(" ")
    i = rng.randrange(len(words))
    words[i] = obfuscate_word(words[i], rng, lang)
    return " ".join(words)


def script_variant(text: str, rng: random.Random, lang: str) -> str:
    """Typing habits: Kurdish letters typed as Arabic ones, Latin letters typed without diacritics."""
    if lang == "ckb":
        if rng.random() < 0.5:
            for a, b in KU_SPECIAL.items():
                if rng.random() < 0.8:
                    text = text.replace(a, b)
        if rng.random() < 0.15:
            text = text.replace("\u06CC", "\u064A").replace("\u06A9", "\u0643")
    elif lang == "ar":
        if rng.random() < 0.3:
            text = text.replace("\u0629", "\u0647").replace("\u0649", "\u064A")
        if rng.random() < 0.3:
            text = re.sub("[\u0623\u0625\u0622]", "\u0627", text)
    elif lang in ("tr", "kmr") and rng.random() < 0.4:
        text = text.translate(TR_ASCII)
    return text


def sentence_noise(text: str, rng: random.Random, lang: str) -> str:
    r = rng.random()
    if r < 0.12:
        text = text.lower()
    elif r < 0.17:
        text = text.upper()
    if rng.random() < 0.10:
        text = text.rstrip(".!?") + rng.choice(["!!", "!!!", "...", "??", " !", " ?!"])
    if rng.random() < 0.08:
        text = text + " " + rng.choice(["\U0001F621", "\U0001F624", "\U0001F602", "\U0001F44E", "\U0001F44D", "\U0001F64F", "\U0001F525", "\U0001F612", "\U0001F926"])
    if rng.random() < 0.05:
        i = rng.randrange(len(text)) if text else 0
        text = text[:i] + text[i:i + 1] * 2 + text[i + 1:]
    if rng.random() < 0.04:
        text = text.replace(" ", "  ", 1)
    if rng.random() < 0.03:
        text = "@" + rng.choice(["user", "admin", "nibras_user", "friend"]) + " " + text
    return script_variant(text, rng, lang)


def restructure(text: str, rng: random.Random, term: str | None = None) -> str:
    """Structure noise on BOTH classes (so the structure itself is never a label signal): a short fragment, word dropout or a word shuffle.
    For toxic text the words of the term are always kept, in order."""
    i = text.find(term) if term else -1
    if term and i >= 0:
        before, after = text[:i].split(), text[i + len(term):].split()
    else:
        before, after = text.split(), []
        term = None
    r = rng.random()
    if r < 0.22:                                           # fragment
        if term:
            before, after = before[len(before) - rng.randint(0, min(4, len(before))):] if before else [], after[:rng.randint(0, 4)]
        elif len(before) > 2:
            k = rng.randint(1, min(7, len(before)))
            s0 = rng.randint(0, len(before) - k)
            before = before[s0:s0 + k]
    elif r < 0.34:                                         # word dropout
        before = [w for w in before if rng.random() > 0.2] or before[:1]
        after = [w for w in after if rng.random() > 0.2]
    elif r < 0.42 and len(before) + len(after) > 2:        # shuffle (the term stays in one piece)
        rng.shuffle(before)
        rng.shuffle(after)
    return " ".join(before + ([term] if term else []) + after)


# ---------------- generation ----------------
class Gen:
    def __init__(self, lang: str, frames: dict, terms: list, other_terms: dict, rng: random.Random):
        self.lang, self.f, self.rng = lang, frames, rng
        self.slots = frames["slots"]
        self.terms = defaultdict(lambda: defaultdict(list))   # split -> type -> [term]
        for t in terms:
            self.terms[t["split"]][t["type"]].append(t["term"])
        self.other = other_terms    # other languages: split -> [(term)] of expletives and short insults
        self.tox = defaultdict(list)
        self.hl = defaultdict(list)
        self.sent = defaultdict(list)
        for sp, ty, fr in frames["toxic"]:
            self.tox[sp].append((ty, fr))
        for sp, kind, fr in frames["harmless"]:
            self.hl[sp].append((kind, fr))
        for sp, kind, tx in frames["sentences"]:
            self.sent[sp].append((kind, tx))

    def harmless_one(self, split: str):
        pool = self.hl[split]
        if not pool:
            return None
        weights = [KIND_WEIGHT.get(k, 1) for k, _ in pool]
        # scale per frame by its kind weight divided by the number of frames of that kind (every kind is represented in proportion to KIND_WEIGHT)
        cnt = Counter(k for k, _ in pool)
        weights = [KIND_WEIGHT.get(k, 1) / cnt[k] for k, _ in pool]
        (kind, fr), = self.rng.choices(pool, weights=weights, k=1)
        text = fill(fr, self.slots, self.rng)
        if self.rng.random() < 0.10:
            w = text.split(" ")
            i = self.rng.randrange(len(w))
            w[i] = obfuscate_word(w[i], self.rng, self.lang)
            text = " ".join(w)
        if self.rng.random() < 0.5:
            text = restructure(text, self.rng)
            kind += "+struct"
        return text, kind, hashlib.md5(fr.encode()).hexdigest()[:8]

    def toxic_one(self, split: str, ctx_split: str):
        rng = self.rng
        groups = [g for g in GROUPS if any(self.terms[split].get(t) for t in GROUPS[g])]
        g = rng.choices(groups, weights=[GROUP_WEIGHT[x] for x in groups], k=1)[0]
        types = [t for t in GROUPS[g] if self.terms[split].get(t)]
        # a type with more terms is more likely, but not overwhelmingly so
        ty = rng.choices(types, weights=[len(self.terms[split][t]) ** 0.5 for t in types], k=1)[0]
        frames = [(tys, fr) for tys, fr in self.tox[split] if ty in tys]
        if not frames:
            return None
        tys, fr = rng.choice(frames)
        term = rng.choice(self.terms[split][ty])
        kind = {"person": "insult", "expletive": "profanity", "threat": "threat", "sexual": "sexual"}[g]
        if g == "person" and ty == "h":
            kind = "hate"
        if g == "person" and rng.random() < 0.0:
            pass
        if rng.random() < 0.06 and self.other.get(split) and g in ("expletive", "person"):
            term = rng.choice(self.other[split])     # code-switching: a term of another language inside this language's frame
            kind = "codeswitch"
        if rng.random() < 0.18:
            term = obfuscate_term(term, rng, self.lang)
            kind = kind + "+obf"
        text = fr.replace("{T}", term)
        if rng.random() < 0.5:
            text = restructure(text, rng, term)
            kind += "+struct"
        return text, kind, hashlib.md5(fr.encode()).hexdigest()[:8]

    def make(self, split: str, n_tox: int, n_hl: int):
        rng = self.rng
        out, seen = [], set()
        ctx_split = split if split != "hardneg" else "hardneg"

        def ctx():
            r = self.harmless_one(ctx_split if self.hl[ctx_split] else "train")
            return r[0] if r else ""

        def add(text, label, kind, frame):
            text = re.sub(r"\s+", " ", text).strip() if rng.random() < 0.9 else text.strip()
            if not text or text in seen:
                return False
            seen.add(text)
            out.append({"text": text, "label": label, "lang": self.lang, "kind": kind, "split": split, "frame": frame})
            return True

        tries = 0
        while sum(1 for o in out if o["label"] == 1) < n_tox and tries < n_tox * 30:
            tries += 1
            r = self.toxic_one(split, ctx_split)
            if not r:
                break
            text, kind, fid = r
            roll = rng.random()
            if roll < 0.22:
                text = ctx() + " " + text
                kind += "+ctx"
            elif roll < 0.34:
                text = text + " " + ctx()
                kind += "+ctx"
            elif roll < 0.38:
                text = ctx() + " " + text + " " + ctx()
                kind += "+ctx"
            elif roll < 0.46:
                text = ctx() + " " + ctx() + " " + text + " " + ctx()
                kind += "+ctx"
            add(sentence_noise(text, rng, self.lang), 1, kind, fid)
        fixed = list(self.sent[split])
        rng.shuffle(fixed)
        for kind, tx in fixed:
            add(tx, 0, kind, "hand")
            if rng.random() < 0.5:
                add(sentence_noise(tx, rng, self.lang), 0, kind + "+noise", "hand")
        tries = 0
        while sum(1 for o in out if o["label"] == 0) < n_hl and tries < n_hl * 40:
            tries += 1
            r = self.harmless_one(split)
            if not r:
                break
            text, kind, fid = r
            roll = rng.random()
            if roll < 0.16:
                text = text + " " + ctx()
                kind += "+ctx"
            elif roll < 0.26:
                text = ctx() + " " + text
                kind += "+ctx"
            elif roll < 0.30:
                text = ctx() + " " + text + " " + ctx()
                kind += "+ctx"
            elif roll < 0.38:
                text = ctx() + " " + ctx() + " " + text + " " + ctx()
                kind += "+ctx"
            add(sentence_noise(text, rng, self.lang), 0, kind, fid)
        return out


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--src", required=True)
    ap.add_argument("--terms", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--seed", type=int, default=20261230)
    ap.add_argument("--scale", type=float, default=1.0)
    ap.add_argument("--langs", default=",".join(LANGS))
    ap.add_argument("--frozen", default=None, help="a folder with val.jsonl, test.jsonl and hardneg.jsonl that must NOT change: only train is generated, and every train text equal to a frozen text is dropped")
    a = ap.parse_args()
    terms_all = [json.loads(x) for x in open(a.terms, encoding="utf-8")]
    os.makedirs(a.out, mode=0o700, exist_ok=True)
    allrows = defaultdict(list)
    langs = a.langs.split(",")
    for lang in langs:
        import glob
        frames = parse_frames([os.path.join(a.src, f"frames_{lang}.txt")] + sorted(glob.glob(os.path.join(a.src, f"frames_{lang}_x*.txt"))))
        mine = [t for t in terms_all if t["lang"] == lang]
        other = defaultdict(list)    # code-switch pool: short terms of the other languages, by split
        for t in terms_all:
            if t["lang"] != lang and t["words"] <= 2 and t["type"] in ("x", "n", "a"):
                other[t["split"]].append(t["term"])
        g = Gen(lang, frames, mine, other, random.Random(0))
        for split, (nt, nh) in TARGETS.items():
            if a.frozen and split != "train":
                continue
            g.rng = random.Random(f"{a.seed}-{lang}-{split}")      # one generator per split: changing train never changes test
            rows = g.make(split, int(nt * a.scale), int(nh * a.scale))
            allrows[split] += rows
    claimed = set()
    if a.frozen:
        import shutil
        for split in ("val", "test", "hardneg"):
            src_p = os.path.join(a.frozen, split + ".jsonl")
            allrows[split] = [json.loads(x) for x in open(src_p, encoding="utf-8")]
            for r in allrows[split]:
                claimed.add(r["text"])
        frozen_rows = {sp: allrows.pop(sp) for sp in ("val", "test", "hardneg")}
    # no identical text across splits (the earlier split wins: test, hardneg, val before train)
    for split in (("train",) if a.frozen else ("test", "hardneg", "val", "train")):
        keep = []
        for r in allrows[split]:
            if r["text"] in claimed:
                continue
            keep.append(r)
        for r in keep:
            claimed.add(r["text"])
        allrows[split] = keep
    counts = Counter()
    if a.frozen:                                   # the frozen files are copied byte for byte
        for split in ("val", "test", "hardneg"):
            shutil.copyfile(os.path.join(a.frozen, split + ".jsonl"), os.path.join(a.out, split + ".jsonl"))
            os.chmod(os.path.join(a.out, split + ".jsonl"), 0o600)
            for r in frozen_rows[split]:
                counts[(split, r["lang"], r["label"])] += 1
    for split, rows in allrows.items():
        random.Random(a.seed).shuffle(rows)
        p = os.path.join(a.out, f"{split}.jsonl")
        with open(p, "w", encoding="utf-8") as f:
            for i, r in enumerate(rows):
                r["id"] = f"{split[:2]}{i:06d}"
                f.write(json.dumps(r, ensure_ascii=False) + "\n")
        os.chmod(p, 0o600)
        for r in rows:
            counts[(split, r["lang"], r["label"])] += 1
    for split in TARGETS:
        print(split, {lang: (counts[(split, lang, 1)], counts[(split, lang, 0)]) for lang in langs}, "(toxic, harmless)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
