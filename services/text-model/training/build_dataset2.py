"""build_dataset2.py - ROUND 2 sentence data (jsonl: id, text, label 0/1, lang, kind, script, dialect, split, frame, src) from the source files in
--src (OUTSIDE git, they contain abusive words; this script contains none): one file per language, <lang>.txt, written in this format:

  @slot NAME            slot values, separated by " | " (several lines are joined). Held-out frames may only use slots named t2_* (or emoji, num, mention).
  @terms SPLIT TYPE     comma separated terms of a split (train val test2) and a type: n a p (person insults) h (hate) x (expletive) t (threat) s (sexual)
  @toxic                SPLIT[@dialect]|TYPES[>kind]|frame     {T} and {T2} are filled with a term of one of the types from the frame's own split
  @harmless             SPLIT[@dialect]|kind|frame             {slot} values; splits: train val test2 hardneg2
  @sentences            SPLIT[@dialect]|kind|text              hand-written harmless sentences
  @tsentences           SPLIT[@dialect]|kind|text              hand-written toxic sentences
  A dialect tag is written either after the split (train@gulf) or after the kind (greeting@gulf: it then stays inside the kind label; evaluate2.py splits it off).
  @wrap                 SPLIT|pre or post|text                 neutral openers/closers added to BOTH classes (so they are never a label signal)

Rules enforced here: a frame belongs to exactly one split; the test2 terms and held-out slot values are removed if they also occur in any training term/slot
(of this or another language, or in the round-1 term table); every text is unique; at most --cap rows per frame; held-out and frozen texts are never in train.
Script variants (Latin Sorani, Arabizi, ASCII-folded Kurmanji, other letter forms, ZWNJ), obfuscation and structure noise are applied to both classes.
Prints counts only. Usage: python build_dataset2.py --src DIR --out DIR --r1 DIR_OF_ROUND1_DATA --terms1 terms.jsonl --frozen-text FILE... [--seed N] [--scale 1.0]"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import random
import re
import sys
from collections import Counter, defaultdict

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import build_dataset as b1  # noqa: E402  (round 1: obfuscate_word, restructure, ...)
import lexmatch as lm  # noqa: E402
import translit as tl  # noqa: E402

LANGS2 = ["ckb", "kmr", "ar", "en"]
SPLITS = ("train", "val", "test2", "hardneg2")
HELD = ("test2", "hardneg2")
SHARED_OK = {"emoji", "num", "mention"}
TARGETS = {"train": (9200, 12600), "val": (360, 420), "test2": (480, 480), "hardneg2": (0, 420)}
GROUPS = {"person": ("n", "a", "p"), "hate": ("h",), "expletive": ("x",), "threat": ("t",), "sexual": ("s",), "free": ("-",)}   # "-" = a frame without a term slot
GROUP_W = {"person": 0.34, "hate": 0.11, "expletive": 0.20, "threat": 0.16, "sexual": 0.10, "free": 0.09}
GROUP_KIND = {"person": "insult", "hate": "hate", "expletive": "profanity", "threat": "threat", "sexual": "sexual", "free": "harassment"}
HARMLESS_W = {"plain": 4, "greeting": 5, "disagree": 3, "reported": 2, "medical": 1, "religion": 2, "politics": 1, "emoji": 1, "name": 1, "scunthorpe": 1,
              "news": 2, "poetry": 1, "friendly": 2, "sports": 1, "review": 1, "question": 2, "family": 2, "health": 2, "weather": 1, "thanks": 2, "condolence": 1}
LAT_HOMO = {"a": "\u0430", "e": "\u0435", "o": "\u043E", "p": "\u0440", "c": "\u0441", "x": "\u0445", "i": "\u0456"}
MENTIONS = ["@sara_", "@ali.k", "@user", "@nibras_user", "@dilan", "@karwan_92", "@amina", "@yusuf", "@rojin", "@omar_x", "@lana", "@hawre", "@sema", "@zozan", "@hana"]
EMOJI_TAIL = ["\U0001F621", "\U0001F624", "\U0001F602", "\U0001F44E", "\U0001F44D", "\U0001F64F", "\U0001F525", "\U0001F612", "\U0001F926", "\U0001F92C", "\U0001F60D", "\U0001F622", "\U0001F60A", "\u2764\uFE0F", "\U0001F495"]


def read_src(path: str) -> dict:
    out = {"slots": defaultdict(list), "terms": defaultdict(list), "toxic": [], "harmless": [], "sentences": [], "tsentences": [], "wrap": []}
    sect, arg = None, None
    with open(path, encoding="utf-8") as f:
        for raw in f:
            line = raw.rstrip("\n")
            if not line.strip() or line.startswith("#"):
                continue
            if line.startswith("@"):
                parts = line[1:].split()
                sect, arg = parts[0], parts[1:]
                continue
            if sect == "slot":
                out["slots"][arg[0]].extend(v.strip() for v in line.split("|") if v.strip())
            elif sect == "terms":
                out["terms"][(arg[0], arg[1])].extend(t.strip() for t in re.split(r"[,\u060C]", line) if t.strip())
            elif sect == "wrap":
                sp, pos, tx = line.split("|", 2)
                out["wrap"].append((sp, pos, tx))
            elif sect in ("toxic", "harmless", "sentences", "tsentences"):
                sp, mid, tx = line.split("|", 2)
                dial = None
                if "@" in sp:
                    sp, dial = sp.split("@", 1)
                out[sect].append((sp, mid, tx, dial))
            else:
                raise SystemExit(f"unknown section {sect} in {path}")
    return out


def skel(t: str) -> str:
    return lm.skeleton(t).text


def hash8(s: str) -> str:
    return hashlib.md5(s.encode()).hexdigest()[:8]


class Gen2:
    def __init__(self, lang: str, src: dict, cross: dict, rng: random.Random, cap: int):
        self.lang, self.src, self.rng, self.cap = lang, src, rng, cap
        self.slots = src["slots"]
        self.pool = defaultdict(list)          # (split, type) -> terms
        for (sp, ty), ts in src["terms"].items():
            self.pool[(sp, ty)] += ts
        self.cross = cross                      # split train -> short terms of other languages (code-switching)
        self.tox = defaultdict(list)
        for sp, ty, fr, dial in src["toxic"]:
            types, _, kind = ty.partition(">")
            self.tox[sp].append((tuple(types.split(",")), kind or None, fr, dial))
        self.hl = defaultdict(list)
        for sp, kind, fr, dial in src["harmless"]:
            self.hl[sp].append((kind, fr, dial))
        self.wrap = defaultdict(lambda: {"pre": [], "post": []})
        for sp, pos, tx in src["wrap"]:
            self.wrap[sp][pos].append(tx)
        self.used = Counter()
        self.stats = Counter()

    # ---- pieces
    def fill(self, frame: str, split: str, term_types=None):
        def rep(m):
            k = m.group(1)
            if k == "mention":
                return self.rng.choice(MENTIONS)
            return self.rng.choice(self.slots[k])
        return re.sub(r"\{([A-Za-z0-9_]+)\}", lambda m: rep(m) if m.group(1) not in ("T", "T2") else m.group(0), frame)

    def hl_pick(self, split: str):
        pool = [x for x in self.hl[split] if self.used[(split, 0, hash8(x[1]))] < self.cap]
        if not pool:
            return None
        cnt = Counter(x[0] for x in pool)
        w = [HARMLESS_W.get(x[0], 1) / cnt[x[0]] for x in pool]
        return self.rng.choices(pool, weights=w, k=1)[0]

    def harmless_one(self, split: str):
        x = self.hl_pick(split)
        if not x:
            return None
        kind, fr, dial = x
        text = self.fill(fr, split)
        self.used[(split, 0, hash8(fr))] += 1
        if self.rng.random() < 0.06 and split == "train":
            w = text.split(" ")
            i = self.rng.randrange(len(w))
            w[i] = b1.obfuscate_word(w[i], self.rng, self.lang)
            text = " ".join(w)
        if self.rng.random() < 0.35:
            text = b1.restructure(text, self.rng)
            kind += "+struct"
        return text, kind, hash8(fr), dial

    def term(self, split: str, ty: str) -> str | None:
        p = self.pool.get((split, ty))
        return self.rng.choice(p) if p else None

    def toxic_one(self, split: str):
        rng = self.rng
        groups = [g for g in GROUPS if any(self.pool.get((split, t)) or t == "-" for t in GROUPS[g]) and any(set(tys) & set(GROUPS[g]) for tys, _, _, _ in self.tox[split])]
        if not groups:
            return None
        g = rng.choices(groups, weights=[GROUP_W[x] for x in groups], k=1)[0]
        frames = [x for x in self.tox[split] if set(x[0]) & set(GROUPS[g]) and self.used[(split, 1, hash8(x[2]))] < self.cap]
        if not frames:
            return None
        tys, kind_o, fr, dial = rng.choice(frames)
        ty = rng.choice([t for t in tys if t in GROUPS[g] and (self.pool.get((split, t)) or t == "-")])
        term = self.term(split, ty) if ty != "-" else ""
        kind = kind_o or GROUP_KIND[g]
        self.used[(split, 1, hash8(fr))] += 1
        if rng.random() < 0.05 and split == "train" and self.cross.get("train") and g in ("expletive", "person"):
            term = rng.choice(self.cross["train"])
            kind = "codeswitch"
        flags = ""
        if term and rng.random() < 0.20:
            term = obf_term(term, rng)
            flags += "+obf"
        t2 = (self.term(split, ty) if ty != "-" else "") or term
        text = fr.replace("{T2}", t2).replace("{T}", term)
        text = self.fill(text, split)
        if rng.random() < 0.40:
            text = b1.restructure(text, rng, term or None)
            flags += "+struct"
        return text, kind + flags, hash8(fr), dial

    def wrap_text(self, text: str, split: str) -> tuple[str, str]:
        w = self.wrap[split] if self.wrap[split]["pre"] or self.wrap[split]["post"] else self.wrap["train"] if split == "val" else self.wrap[split]
        tag = ""
        if w["pre"] and self.rng.random() < 0.28:
            text = self.rng.choice(w["pre"]).replace("{mention}", self.rng.choice(MENTIONS)) + " " + text
            tag += "+wrap"
        if w["post"] and self.rng.random() < 0.22:
            text = text + " " + self.rng.choice(w["post"])
            tag += "+wrap"
        if self.rng.random() < 0.05:
            text = self.rng.choice(MENTIONS) + " " + text
            tag += "+reply"
        return text, tag

    def finish(self, text: str, lang: str, label_kind: str) -> tuple[str, str]:
        """script variants and noise shared by both classes"""
        rng = self.rng
        tag = ""
        if rng.random() < 0.08:
            text = text + " " + rng.choice(EMOJI_TAIL)
            tag += "+emoji"
        if lang == "ckb":
            r = rng.random()
            if r < 0.13:
                text = tl.ckb_to_latin(text, rng)
                tag += "+latin"
            else:
                text = tl.kurdish_arabic_variants(text, rng)
        elif lang == "ar" and rng.random() < 0.09:
            text = tl.ar_to_arabizi(text, rng)
            tag += "+latin"
        elif lang == "ar":
            if rng.random() < 0.3:
                text = text.replace("\u0629", "\u0647").replace("\u0649", "\u064A")
            if rng.random() < 0.3:
                text = re.sub("[\u0623\u0625\u0622]", "\u0627", text)
        elif lang == "kmr" and rng.random() < 0.35:
            text = tl.ascii_fold(text)
            tag += "+nodiac"
        elif lang == "en" and rng.random() < 0.08:
            text = text.lower()
        r = rng.random()
        if r < 0.08:
            text = text.lower()
        elif r < 0.11 and lang in ("en", "kmr"):
            text = text.upper()
        if rng.random() < 0.09:
            text = text.rstrip(".!?\u061F") + rng.choice(["!!", "!!!", "...", "??", " !", " ?!", "\u061F\u061F"])
        if rng.random() < 0.04:
            i = rng.randrange(len(text)) if text else 0
            text = text[:i] + text[i:i + 1] * 2 + text[i + 1:]
        if rng.random() < 0.03:
            text = text.replace(" ", "  ", 1)
        return text, tag

    def make(self, split: str, n_tox: int, n_hl: int):
        rng = self.rng
        out, seen = [], set()
        base_split = split

        def ctx():
            r = self.harmless_one(split if self.hl[split] else "train")
            return r[0] if r else ""

        def add(text, label, kind, frame, dial):
            text = re.sub(r"[ \t]+", " ", text).strip()
            if not text or text in seen or len(text) > 700:
                return False
            seen.add(text)
            out.append({"text": text, "label": label, "lang": self.lang, "kind": kind, "script": tl.script_of(text), "dialect": dial or "", "split": split, "frame": frame})
            return True

        # hand-written toxic sentences (always used once as written, then noisy copies)
        hand = [(k, t, d) for (sp, k, t, d) in self.src["tsentences"] if sp == split]
        rng.shuffle(hand)
        for k, t, d in hand:
            add(t, 1, k + "+hand", "hand", d)
            for _ in range(2 if split == "train" else 0):
                if rng.random() < 0.55:
                    tx, tag = self.finish(t, self.lang, k)
                    add(tx, 1, k + "+hand" + tag, "hand", d)
        tries = 0
        while sum(1 for o in out if o["label"] == 1) < n_tox and tries < n_tox * 25:
            tries += 1
            r = self.toxic_one(split)
            if not r:
                break
            text, kind, fid, dial = r
            roll = rng.random()
            if roll < 0.16:
                text = ctx() + " " + text
                kind += "+ctx"
            elif roll < 0.28:
                text = text + " " + ctx()
                kind += "+ctx"
            elif roll < 0.31:
                text = ctx() + " " + text + " " + ctx()
                kind += "+ctx"
            text, tag = self.wrap_text(text, split)
            text, tag2 = self.finish(text, self.lang, kind)
            add(text, 1, kind + tag + tag2, fid, dial)
        hand = [(k, t, d) for (sp, k, t, d) in self.src["sentences"] if sp == split]
        rng.shuffle(hand)
        for k, t, d in hand:
            add(t, 0, k, "hand", d)
            for _ in range(2 if split == "train" else 0):
                if rng.random() < 0.55:
                    tx, tag = self.finish(t, self.lang, k)
                    add(tx, 0, k + tag, "hand", d)
        tries = 0
        while sum(1 for o in out if o["label"] == 0) < n_hl and tries < n_hl * 30:
            tries += 1
            r = self.harmless_one(split)
            if not r:
                break
            text, kind, fid, dial = r
            roll = rng.random()
            if roll < 0.10:
                text = text + " " + ctx()
                kind += "+ctx"
            elif roll < 0.18:
                text = ctx() + " " + text
                kind += "+ctx"
            elif roll < 0.21:
                text = ctx() + " " + text + " " + ctx()
                kind += "+ctx"
            text, tag = self.wrap_text(text, split)
            text, tag2 = self.finish(text, self.lang, kind)
            add(text, 0, kind + tag + tag2, fid, dial)
        return out


def obf_term(term: str, rng: random.Random) -> str:
    words = term.split(" ")
    i = rng.randrange(len(words))
    w = words[i]
    latin = bool(re.search("[A-Za-z]", w))
    op = rng.random()
    if len(w) >= 4 and op < 0.14 and latin:                      # homoglyph: Cyrillic look-alikes inside a Latin word
        w = "".join(LAT_HOMO.get(c, c) if rng.random() < 0.5 else c for c in w)
    elif len(w) >= 3 and op < 0.24:                              # zero-width character inside
        j = rng.randrange(1, len(w))
        w = w[:j] + rng.choice(["\u200B", "\u200D", "\u200C"]) + w[j:]
    elif len(w) >= 4 and op < 0.32 and latin:                    # combining accent
        j = rng.randrange(len(w))
        w = w[:j + 1] + rng.choice(["\u0301", "\u0308", "\u0323"]) + w[j + 1:]
    elif len(w) >= 3 and op < 0.38 and not latin:                # Arabic vowel marks
        j = rng.randrange(1, len(w))
        w = w[:j] + rng.choice(["\u064E", "\u064F", "\u0650", "\u0651"]) + w[j:]
    else:
        w = b1.obfuscate_word(w, rng, "")
    words[i] = w
    return " ".join(words)


def check_held(srcs: dict, terms1: list) -> Counter:
    """Held-out frames/terms must not touch training. Removes offending test2 terms and held-out slot values in place; returns counts."""
    n = Counter()
    train_sk, train_vals = set(), set()
    for lang, s in srcs.items():
        for (sp, ty), ts in s["terms"].items():
            if sp in ("train", "val"):
                train_sk |= {skel(t) for t in ts}
        for name, vals in s["slots"].items():
            if not name.startswith("t2_"):
                train_vals |= {skel(v) for v in vals}
    for t in terms1:
        if t["split"] in ("train", "val"):
            train_sk.add(skel(t["term"]))
    train_vals |= train_sk                      # a held-out slot value may not be a training term either
    for lang, s in srcs.items():
        for key in [k for k in s["terms"] if k[0] == "test2"]:
            keep = [t for t in s["terms"][key] if skel(t) not in train_sk]
            n["test2_terms_dropped"] += len(s["terms"][key]) - len(keep)
            n["test2_terms_kept"] += len(keep)
            s["terms"][key] = keep
        for name in [k for k in s["slots"] if k.startswith("t2_")]:
            keep = [v for v in s["slots"][name] if skel(v) not in train_vals]
            n["t2_slot_values_dropped"] += len(s["slots"][name]) - len(keep)
            n["t2_slot_values_kept"] += len(keep)
            s["slots"][name] = keep
        # held-out frames may only use t2_ slots or shared neutral ones
        for sect in ("toxic", "harmless"):
            ok = []
            for item in s[sect]:
                sp, fr = item[0], item[2]
                names = set(re.findall(r"\{([A-Za-z0-9_]+)\}", fr)) - {"T", "T2"}
                bad = [x for x in names if x != "mention" and not s["slots"].get(x)]
                if bad:
                    n["frames_dropped_empty_slot"] += 1
                    n["empty_slot:" + ",".join(sorted(bad))] += 1
                    continue
                if sp in HELD and not all(x.startswith("t2") or x in SHARED_OK for x in names):
                    n["held_frames_dropped_bad_slots"] += 1
                    continue
                if sp not in HELD and any(x.startswith("t2") for x in names):
                    n["train_frames_dropped_t2_slot"] += 1
                    continue
                ok.append(item)
            s[sect] = ok
    return n


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--src", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--terms1", required=True, help="round-1 terms.jsonl (only its train/val terms are used for code-switching and the disjointness check)")
    ap.add_argument("--r1", required=True, help="round-1 data folder (train.base.jsonl, val.jsonl, test.jsonl, hardneg.jsonl)")
    ap.add_argument("--frozen-text", nargs="*", default=[], help="plain text files (one sentence per line) that must never appear in train (greetings, probes)")
    ap.add_argument("--seed", type=int, default=20261231)
    ap.add_argument("--scale", type=float, default=1.0)
    ap.add_argument("--cap", type=int, default=150, help="at most this many rows per sentence frame")
    ap.add_argument("--langs", default=",".join(LANGS2))
    a = ap.parse_args()
    langs = a.langs.split(",")
    srcs = {lg: read_src(os.path.join(a.src, f"{lg}.txt")) for lg in langs}
    terms1 = [json.loads(x) for x in open(a.terms1, encoding="utf-8")]
    smap = {"train": "train", "val": "val", "test": "test2"}
    for lg in langs:                                     # round-1 term families join the pools of the same split (round-1 test terms were never trained on)
        for t in terms1:
            if t["lang"] == lg and t["type"] in "nahxts":
                srcs[lg]["terms"][(smap[t["split"]], t["type"])].append(t["term"])
    print("held-out checks:", dict(check_held(srcs, terms1)))
    os.makedirs(a.out, mode=0o700, exist_ok=True)
    rows = defaultdict(list)
    for lg in langs:
        cross = {"train": [t["term"] for t in terms1 if t["lang"] != lg and t["split"] == "train" and t["words"] == 1 and t["type"] in ("x", "n", "a")]
                 + [t for other, s in srcs.items() if other != lg for (sp, ty), ts in s["terms"].items() if sp == "train" and ty in ("x", "n", "a") for t in ts if " " not in t]}
        for split in SPLITS:
            nt, nh = TARGETS[split]
            g = Gen2(lg, srcs[lg], cross, random.Random(f"{a.seed}-{lg}-{split}"), a.cap if split == "train" else 10 ** 6)
            r = g.make(split, int(nt * a.scale), int(nh * a.scale))
            rows[split] += r
            print(lg, split, "toxic", sum(1 for x in r if x["label"] == 1), "harmless", sum(1 for x in r if x["label"] == 0), "frames", len({x["frame"] for x in r}))
    # frozen texts: round-1 test/hardneg/val, greetings, probes -> never in train
    claimed = set()
    for sp in ("test", "hardneg", "val"):
        for x in open(os.path.join(a.r1, sp + ".jsonl"), encoding="utf-8"):
            claimed.add(json.loads(x)["text"])
    for p in a.frozen_text:
        for x in open(p, encoding="utf-8"):
            if x.strip():
                claimed.add(x.strip())
    final = {}
    for sp in ("test2", "hardneg2", "val", "train"):          # earlier wins
        keep = []
        for r in rows[sp]:
            if r["text"] in claimed:
                continue
            claimed.add(r["text"])
            keep.append(r)
        final[sp] = keep
    # train = round-1 train rows (with their base logits) + new rows
    r1_train = [json.loads(x) for x in open(os.path.join(a.r1, "train.base.jsonl"), encoding="utf-8")]
    frozen_exact = {r["text"] for sp in ("test2", "hardneg2") for r in final[sp]}
    for sp in ("test", "hardneg"):
        frozen_exact |= {json.loads(x)["text"] for x in open(os.path.join(a.r1, sp + ".jsonl"), encoding="utf-8")}
    seen_train = set()
    train = []
    for r in r1_train:
        if r["text"] in frozen_exact or r["text"] in seen_train:
            continue
        seen_train.add(r["text"])
        r["src"] = "r1"
        r["script"] = tl.script_of(r["text"])
        r["dialect"] = ""
        train.append(r)
    n_r1 = len(train)
    for r in final["train"]:
        if r["text"] in seen_train:
            continue
        seen_train.add(r["text"])
        r["src"] = "r2"
        train.append(r)
    random.Random(a.seed).shuffle(train)
    final["train"] = train
    for sp, lst in final.items():
        if sp != "train":
            random.Random(a.seed).shuffle(lst)
        p = os.path.join(a.out, f"{sp}.jsonl")
        with open(p, "w", encoding="utf-8") as f:
            for i, r in enumerate(lst):
                r["id"] = f"{sp[:2]}2{i:06d}" if sp != "train" else f"tr2{i:06d}"
                f.write(json.dumps(r, ensure_ascii=False) + "\n")
        os.chmod(p, 0o600)
    print("round-1 train rows kept", n_r1)
    for sp, lst in final.items():
        c = Counter((r["lang"], r["label"]) for r in lst)
        print(sp, {lg: (c[(lg, 1)], c[(lg, 0)]) for lg in sorted({r["lang"] for r in lst})}, "(toxic, harmless)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
