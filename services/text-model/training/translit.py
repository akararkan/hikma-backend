"""translit.py - spelling and script variants used to write more varied training text (both classes get the same treatment, so a script is never a label signal):
  * ckb_to_latin   Sorani (Arabic script) -> several informal Latin spellings
  * ar_to_arabizi  Arabic -> chat-style Latin with digits (3 7 5 2 9 ...)
  * kurdish_arabic_variants   Arabic-script Sorani typed with other letter forms and ZWNJ
  * ascii_fold     Latin Kurmanji/Turkish typed without diacritics
  * script_of      'arab' | 'latn' | 'mixed' | 'other'
Heuristic by design: real people spell these in many ways, so every call picks a random "style" per text. Contains no word list and no insult text."""
from __future__ import annotations

import random
import re
import unicodedata

AR_RANGE = re.compile("[\u0600-\u06FF\u0750-\u077F]")
LAT_RANGE = re.compile("[A-Za-z\u00C0-\u024F]")
ZWNJ = "\u200C"

_CKB = {
    "\u0627": ["a"], "\u0628": ["b"], "\u067E": ["p"], "\u062A": ["t"], "\u062C": ["j", "c", "j"], "\u0686": ["ch", "c", "\u00E7"], "\u062D": ["h"],
    "\u062E": ["x", "kh", "x"], "\u062F": ["d"], "\u0631": ["r"], "\u0695": ["r", "rr"], "\u0632": ["z"], "\u0698": ["j", "zh"], "\u0633": ["s"],
    "\u0634": ["sh", "\u015F", "sh"], "\u0639": ["", "'", "3", "a"], "\u063A": ["gh", "x", "g"], "\u0641": ["f"], "\u06A4": ["v", "f"], "\u0642": ["q"],
    "\u06A9": ["k"], "\u06AF": ["g"], "\u0644": ["l"], "\u06B5": ["l", "ll"], "\u0645": ["m"], "\u0646": ["n"], "\u0647": ["h"], "\u06D5": ["e", "a", "e"],
    "\u06CE": ["e", "\u00EA", "ei"], "\u06C6": ["o", "o", "\u00F6"], "\u062B": ["s", "th"], "\u0630": ["z", "th"], "\u0635": ["s"], "\u0636": ["z", "d"],
    "\u0637": ["t"], "\u0638": ["z"], "\u0626": [""], "\u0621": [""], "\u0623": ["a"], "\u0625": ["i", "a"], "\u0622": ["a"], "\u0629": ["a", "e"],
    "\u0643": ["k"], "\u064A": ["i", "y"], "\u0649": ["a"],
    "\u061F": ["?"], "\u060C": [","], "\u061B": [";"],
}
_VOWEL_LAT = set("aeiouy")


def ckb_to_latin(text: str, rng: random.Random) -> str:
    """Per-text style: one choice per letter is fixed for the whole text (a person is mostly consistent)."""
    style = {k: rng.choice(v) for k, v in _CKB.items()}
    out = []
    chars = list(text.replace(ZWNJ, ""))
    for i, c in enumerate(chars):
        prev = chars[i - 1] if i else " "
        nxt = chars[i + 1] if i + 1 < len(chars) else " "
        if c == "\u0648":                              # waw: w near a vowel, u after a consonant, "oo"/u for the long vowel
            if nxt == "\u0648":
                out.append(rng.choice(["u", "oo", "\u00FB"]))
                chars[i + 1] = "\u0000"
            elif prev in "\u0627\u06D5\u06CC\u06CE\u06C6 \u0000" or nxt in "\u0627\u06D5\u06CC\u06CE":
                out.append("w")
            else:
                out.append("u")
        elif c == "\u06CC":                            # yeh: y at the start or before a vowel, i otherwise
            out.append("y" if (prev == " " or nxt in "\u0627\u06D5\u0648") and style["\u064A"] != "a" else ("i" if style["\u064A"] in ("a", "i") else style["\u064A"]))
        elif c == "\u0000":
            continue
        elif c in style:
            out.append(style[c])
        else:
            out.append(c)
    s = "".join(out)
    if rng.random() < 0.15:
        s = s.upper()
    return s


_AR = {
    "\u0627": ["a"], "\u0623": ["a", "2a"], "\u0625": ["e", "2e", "i"], "\u0622": ["a", "2a"], "\u0628": ["b"], "\u062A": ["t"], "\u062B": ["th", "s", "t"],
    "\u062C": ["j", "g"], "\u062D": ["7"], "\u062E": ["5", "kh", "7'"], "\u062F": ["d"], "\u0630": ["th", "z", "d"], "\u0631": ["r"], "\u0632": ["z"],
    "\u0633": ["s"], "\u0634": ["sh", "ch", "$"], "\u0635": ["9", "s"], "\u0636": ["9'", "d", "9"], "\u0637": ["6", "t"], "\u0638": ["6'", "z", "th"],
    "\u0639": ["3"], "\u063A": ["3'", "gh", "8"], "\u0641": ["f"], "\u0642": ["8", "q", "g", "2"], "\u0643": ["k"], "\u0644": ["l"], "\u0645": ["m"],
    "\u0646": ["n"], "\u0647": ["h"], "\u0629": ["a", "h", "e"], "\u0648": ["o", "w", "u"], "\u064A": ["i", "y", "e"], "\u0649": ["a", "y"], "\u0621": ["2"],
    "\u0626": ["2", "e"], "\u0624": ["2", "o"], "\u06A9": ["k"], "\u06AF": ["g"], "\u067E": ["p", "b"], "\u0686": ["ch", "j"], "\u06CC": ["i", "y"],
    "\u061F": ["?"], "\u060C": [","],
}
_AR_CONS = set("bcdfghjklmnpqrstvwxz0123456789'")


def ar_to_arabizi(text: str, rng: random.Random) -> str:
    style = {k: rng.choice(v) for k, v in _AR.items()}
    vowel_p = rng.choice([0.35, 0.6, 0.85])
    art = rng.choice(["el", "al", "il", "l"])
    text = re.sub("(?<![\u0600-\u06FF])\u0627\u0644(?=[\u0600-\u06FF])", art + "-" if rng.random() < 0.3 else art, text)
    out = []
    for c in text:
        if c in style:
            out.append(style[c])
        elif unicodedata.category(c) == "Mn":
            continue
        else:
            out.append(c)
    # insert short vowels between consecutive consonant letters (Arabic leaves them unwritten)
    res = []
    for i, tok in enumerate(out):
        res.append(tok)
        nxt = out[i + 1] if i + 1 < len(out) else " "
        if tok and tok[-1] in _AR_CONS and nxt and nxt[0] in _AR_CONS and rng.random() < vowel_p:
            res.append(rng.choice(["a", "a", "e", "i", "o"]))
    s = "".join(res)
    if rng.random() < 0.2:
        s = s.upper()
    return s


def kurdish_arabic_variants(text: str, rng: random.Random) -> str:
    """Other ways of typing Sorani in Arabic script: ASCII-keyboard letters for the Kurdish ones, Arabic yeh/kaf, ZWNJ before suffixes."""
    if rng.random() < 0.45:
        for a, b in (("\u06D5", "\u0647"), ("\u06CE", "\u06CC"), ("\u06C6", "\u0648"), ("\u0695", "\u0631"), ("\u06B5", "\u0644")):
            if rng.random() < 0.8:
                text = text.replace(a, b)
    if rng.random() < 0.25:
        text = text.replace("\u06CC", "\u064A").replace("\u06A9", "\u0643")
    if rng.random() < 0.12:
        text = text.replace("\u06D5", "\u06D5" + ZWNJ, 1) if "\u06D5" in text else text
    if rng.random() < 0.10:
        text = re.sub("(\u06D5)([\u06A9\u0646])", lambda m: m.group(1) + ZWNJ + m.group(2), text, count=2)
    if rng.random() < 0.06:
        text = text.replace("\u0647\u06D5", "\u0647\u0647")
    return text


_ASCII = str.maketrans({"\u00E7": "c", "\u015F": "s", "\u011F": "g", "\u00F6": "o", "\u00FC": "u", "\u0131": "i", "\u00EA": "e", "\u00EE": "i", "\u00FB": "u",
                        "\u00C7": "C", "\u015E": "S", "\u011E": "G", "\u00D6": "O", "\u00DC": "U", "\u0130": "I", "\u00CA": "E", "\u00CE": "I", "\u00DB": "U"})


def ascii_fold(text: str) -> str:
    return text.translate(_ASCII)


def script_of(text: str) -> str:
    a = len(AR_RANGE.findall(text))
    l = len(LAT_RANGE.findall(text))
    if a + l == 0:
        return "other"
    if a >= 0.8 * (a + l):
        return "arab"
    if l >= 0.8 * (a + l):
        return "latn"
    return "mixed"
