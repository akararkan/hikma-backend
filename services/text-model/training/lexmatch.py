"""lexmatch.py - a Python port of the word-list rules of the backend (TextMod.normalizeForMatch, prepareLexicon, matchLexicon, detectLanguage and
TextPrep.preClean), so a lexicon can be tested offline against a "must stay allowed" list WITHOUT importing anything into the live backend.
Source of truth: src/main/java/ak/dev/nibras/app/moderation/text/rules/TextMod.java and service/TextPrep.java. If those change, change this file.
Contains no word list and no insult text."""
from __future__ import annotations

import re
import unicodedata
from dataclasses import dataclass

LANGS = ["ckb", "kmr", "ar", "en", "other", "unknown"]
LEX_CATEGORIES = ["threat", "hate", "harassment", "sexual", "profanity", "self_harm", "minor_sexual"]
LEX_MATCHES = ["word", "prefix", "phrase"]

# TextPrep.HIDDEN: format characters (Cf), variation selectors, fillers, combining grapheme joiner, tag characters
_HIDDEN_EXTRA = re.compile("[\uFE00-\uFE0F\u180B-\u180F\u3164\u115F\u1160\uFFA0\u17B4\u17B5\u034F\U000E0000-\U000E007F\U000E0100-\U000E01EF]")
_MARKS = re.compile("[\u0300-\u036F\u0640\u064B-\u065F\u0670\u06D6-\u06ED]")
_AT = re.compile("([a-z0-9])@(?=[a-z0-9])")
_DOLLAR = re.compile(r"([a-z0-9])\$(?=[a-z0-9])")
_FOLD = {0x064A: "\u06CC", 0x0649: "\u06CC", 0x06D0: "\u06CC", 0x06CE: "\u06CC", 0x0643: "\u06A9", 0x0629: "\u0647", 0x06D5: "\u0647", 0x06BE: "\u0647",
         0x06C6: "\u0648", 0x06C7: "\u0648", 0x0695: "\u0631", 0x06B5: "\u0644", 0x0671: "\u0627"}
_LEET = {"0": "o", "1": "i", "3": "e", "4": "a", "5": "s", "7": "t"}


def is_letter(ch: str) -> bool:
    return unicodedata.category(ch)[0] == "L"


def is_number(ch: str) -> bool:
    return unicodedata.category(ch) in ("Nd", "Nl", "No")


def pre_clean(s: str) -> str:
    s = "".join(c for c in s if unicodedata.category(c) != "Cf")
    return _HIDDEN_EXTRA.sub("", s)


def _fold_chars(s: str) -> str:
    out = []
    for c in s:
        o = ord(c)
        if 0x0660 <= o <= 0x0669:
            out.append(chr(48 + o - 0x0660))
        elif 0x06F0 <= o <= 0x06F9:
            out.append(chr(48 + o - 0x06F0))
        else:
            out.append(_FOLD.get(o, c))
    return "".join(out)


def _single_letter_or_leet(t: str) -> bool:
    return len(t) == 1 and (is_letter(t) or t in _LEET)


def _collapse_runs(t: str) -> str:
    out, prev = [], None
    for ch in t:
        if ch != prev or is_number(ch):
            out.append(ch)
        prev = ch
    return "".join(out)


def _latin_leet(t: str) -> str:
    if not re.search("[a-z]", t):
        return t
    return "".join(_LEET.get(c, c) for c in t)


def _clean_token(t: str) -> str:
    return _collapse_runs(_latin_leet(t))


def _split_letters_numbers(s: str) -> list[str]:
    parts, cur = [], []
    for ch in s:
        if is_letter(ch) or is_number(ch):
            cur.append(ch)
        elif cur:
            parts.append("".join(cur))
            cur = []
    if cur:
        parts.append("".join(cur))
    return parts


@dataclass(frozen=True)
class Skeleton:
    text: str
    tokens: list


def normalize_for_match(text: str) -> Skeleton:
    s = _MARKS.sub("", unicodedata.normalize("NFKD", text)).lower()
    s = _fold_chars(s)
    s = _AT.sub(r"\1a", s)
    s = _DOLLAR.sub(r"\1s", s)
    raw = [_clean_token(p) for p in _split_letters_numbers(s)]
    tokens, i = [], 0
    while i < len(raw):
        j = i
        while j < len(raw) and _single_letter_or_leet(raw[j]):
            j += 1
        if j - i >= 3:
            tokens.append(_clean_token("".join(raw[i:j])))
            i = j
        else:
            tokens.append(raw[i])
            i += 1
    return Skeleton(" ".join(tokens), tokens)


def skeleton(s: str) -> Skeleton:
    return normalize_for_match(pre_clean(s))


@dataclass(frozen=True)
class LexEntry:
    term: str
    lang: str
    category: str
    severity: int
    match: str


@dataclass
class PreparedLexicon:
    words: dict
    prefixes: dict
    phrases: list   # (LexEntry, key)
    size: int


class Refused(Exception):
    def __init__(self, code: str):
        super().__init__(code)
        self.code = code


def _valid(e: LexEntry) -> bool:
    return (e.lang in LANGS or e.lang == "any") and e.category in LEX_CATEGORIES and e.severity in (1, 2, 3) and e.match in LEX_MATCHES


def prepare_lexicon(entries: list[LexEntry]) -> PreparedLexicon:
    """Raises Refused(code) like the backend (same codes). Same term+match+lang with another category is 'conflict'; the higher severity wins."""
    if len(entries) > 20000:
        raise Refused("size")
    words: dict = {}
    prefixes: dict = {}
    phrases: list = []
    seen: dict = {}
    for e in entries:
        if not _valid(e):
            raise Refused("entry")
        sk = skeleton(e.term)
        text = sk.text
        if (len(sk.tokens) < 2) if e.match == "phrase" else (len(sk.tokens) != 1):
            raise Refused("tokens")
        if e.match == "prefix" and len(text) < 3:
            raise Refused("short_prefix")
        if e.match == "word" and len(text) < 2:
            raise Refused("short_word")
        key = f"{e.match}|{e.lang}|{text}"
        norm = LexEntry(text, e.lang, e.category, e.severity, e.match)
        old = seen.get(key)
        if old is not None:
            if old.category != e.category:
                raise Refused("conflict")
            if old.severity >= e.severity:
                continue
            if e.match == "phrase":
                for k, (pe, pk) in enumerate(phrases):
                    if pk == text and pe.lang == e.lang:
                        phrases[k] = (norm, text)
                        break
            else:
                lst = (words if e.match == "word" else prefixes).get(text)
                if lst:
                    for k, x in enumerate(lst):
                        if x.lang == e.lang:
                            lst[k] = norm
                            break
            seen[key] = norm
            continue
        seen[key] = norm
        if e.match == "phrase":
            phrases.append((norm, text))
        else:
            (words if e.match == "word" else prefixes).setdefault(text, []).append(norm)
    return PreparedLexicon(words, prefixes, phrases, len(seen))


def _applies(e: LexEntry, langs: list[str]) -> bool:
    return e.lang == "any" or e.lang in langs or "unknown" in langs


def match_lexicon(tokens: list[str], lex: PreparedLexicon, langs: list[str]) -> list[tuple]:
    """Returns [(term, category, severity)] worst first, like the backend."""
    found: dict = {}

    def add(e: LexEntry):
        found[f"{e.category}|{e.severity}|{e.term}"] = (e.term, e.category, e.severity)

    for t in tokens:
        for e in lex.words.get(t, []):
            if _applies(e, langs):
                add(e)
        for k in range(3, len(t) + 1):
            for e in lex.prefixes.get(t[:k], []):
                if _applies(e, langs):
                    add(e)
    hay = " " + " ".join(tokens) + " "
    for e, key in lex.phrases:
        if _applies(e, langs) and (" " + key + " ") in hay:
            add(e)
    return sorted(found.values(), key=lambda h: (-h[2], h[1], h[0]))


# ---- language guess (TextMod.detectLanguage) ----
_KURDISH_ONLY = {0x0695, 0x06B5, 0x06C6, 0x06CE, 0x06D5, 0x06A4}
_PERSIAN_LIKE = {0x067E, 0x0686, 0x0698, 0x06AF, 0x06A9, 0x06CC}
_ARABIC_ONLY = {0x064A, 0x0643, 0x0629, 0x0649}
_KMR_WORDS = {"\u00FB", "ez", "tu", "ew", "em", "h\u00FBn", "ji", "di", "bi", "li", "ne", "ku", "ev", "na", "er\u00EA", "b\u00EA", "j\u00EE", "\u00E7i", "k\u00EE", "\u00E7awa", "ba\u015F", "spas"}
_EN_WORDS = {"the", "and", "is", "you", "are", "to", "of", "a", "in", "that", "it", "for", "i", "not", "with", "this", "be", "on", "my", "me", "your", "what", "do", "have"}


def _arabic_script(c: int) -> bool:
    return 0x0600 <= c <= 0x06FF or 0x0750 <= c <= 0x077F or 0xFB50 <= c <= 0xFDFF or 0xFE70 <= c <= 0xFEFF


def _latin_letter(c: int) -> bool:
    return 0x41 <= c <= 0x5A or 0x61 <= c <= 0x7A or (0xC0 <= c <= 0x24F and c not in (0xD7, 0xF7))


def detect_language(text: str) -> list[str]:
    """Returns the 'langs' list of TextMod.detectLanguage (main language first)."""
    arabic = latin = other = kurdish = persian = arabic_only = turkish = kmr_letters = 0
    for ch in text:
        c = ord(ch)
        if _arabic_script(c):
            if not is_letter(ch):
                continue
            arabic += 1
            if c in _KURDISH_ONLY:
                kurdish += 1
            elif c in _PERSIAN_LIKE:
                persian += 1
            elif c in _ARABIC_ONLY:
                arabic_only += 1
        elif _latin_letter(c):
            latin += 1
            if c in (0x11F, 0x131, 0xF6, 0xFC, 0x130, 0xD6, 0xDC, 0x11E):
                turkish += 1
            if c in (0xEA, 0xEE, 0xFB, 0xCA, 0xCE, 0xDB):
                kmr_letters += 1
        elif is_letter(ch):
            other += 1
    total = arabic + latin + other
    if total < 3:
        return ["unknown"]
    parts = []
    if arabic > 0:
        if kurdish >= 1:
            parts.append(("ckb", arabic))
        elif arabic_only >= 1 and persian == 0:
            parts.append(("ar", arabic))
        elif persian >= 1:
            parts.append(("other", arabic))
        else:
            parts.append(("ar", arabic))
    if latin > 0:
        kmr = en = 0
        for w in re.split(r"[\W\d_]+", text.lower()):
            if not w:
                continue
            if w in _KMR_WORDS:
                kmr += 1
            if w in _EN_WORDS:
                en += 1
        if turkish >= 1 and kmr_letters == 0:
            parts.append(("other", latin))
        elif kmr > en or (kmr_letters >= 1 and en == 0):
            parts.append(("kmr", latin))
        else:
            parts.append(("en", latin))
    if other > 0:
        parts.append(("other", other))
    parts.sort(key=lambda p: -p[1])
    main = parts[0][0]
    langs = []
    for lang, n in parts:
        if n / total >= 0.25 and lang not in langs:
            langs.append(lang)
    if main not in langs:
        langs.insert(0, main)
    return langs
