"""Tests of the training tools. Only harmless placeholder words are used (alpha, beta, gamma ...): no real insult, slur or threat is written in this repository.
Run from this folder:  python -m pytest -q test_training_tools.py   (needs fastapi, like the service tests; no torch, no network)"""
import csv
import json
import os
import subprocess
import sys

import pytest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import build_dataset as bd  # noqa: E402
import build_lexicon as bl  # noqa: E402
import lexcheck as lc  # noqa: E402
import lexmatch as lm  # noqa: E402
import report as rp  # noqa: E402
from classify_service import local_model_pin  # noqa: E402


# ───────────── lexmatch: the same folding and matching as the backend ─────────────
def toks(t):
    return lm.skeleton(t).tokens


def test_skeleton_folds_case_letters_digits_and_repeats():
    assert toks("ALPHA") == ["alpha"]
    assert toks("aaalpha") == ["alpha"]                       # repeated letters collapse
    assert toks("4lph4") == ["alpha"]                         # look-alike digits in Latin words
    assert toks("q w e r") == ["qwer"]                        # spaced-out letters of 3 or more are joined
    assert toks("q w") == ["q", "w"]                          # fewer than three are not
    assert toks("al-pha") == ["al", "pha"]                    # a hyphen splits
    assert toks("\u064A\u0643") == toks("\u06CC\u06A9")       # Arabic ي ك fold to the Persian/Kurdish forms
    assert toks("caf\u00E9") == ["cafe"]                      # accents go
    assert toks("12 \u0661\u0662") == ["12", "12"]            # digits are ASCII
    assert lm.pre_clean("al\u200Bpha") == "alpha"             # format characters are removed first


def test_prepare_lexicon_rules_and_codes():
    E = lm.LexEntry
    with pytest.raises(lm.Refused) as e:
        lm.prepare_lexicon([E("alpha", "en", "profanity", 1, "word"), E("alpha", "en", "hate", 1, "word")])
    assert e.value.code == "conflict"
    for bad, code in ((E("two words", "en", "profanity", 1, "word"), "tokens"), (E("single", "en", "profanity", 1, "phrase"), "tokens"), (E("ab", "en", "profanity", 1, "prefix"), "short_prefix"),
                      (E("a", "en", "profanity", 1, "word"), "short_word"), (E("alpha", "xx", "profanity", 1, "word"), "entry"), (E("alpha", "en", "profanity", 4, "word"), "entry")):
        with pytest.raises(lm.Refused) as e:
            lm.prepare_lexicon([bad])
        assert e.value.code == code
    lex = lm.prepare_lexicon([E("alpha", "en", "profanity", 1, "word"), E("alpha", "en", "profanity", 3, "word"), E("alphaa", "en", "profanity", 2, "word")])
    assert lex.size == 1 and lex.words["alpha"][0].severity == 3     # same skeleton, higher severity wins


def test_match_lexicon_word_prefix_phrase_and_language_scope():
    E = lm.LexEntry
    lex = lm.prepare_lexicon([E("alpha", "en", "profanity", 1, "word"), E("delt", "en", "hate", 2, "prefix"), E("beta gamma", "en", "harassment", 2, "phrase"), E("omega", "ckb", "profanity", 1, "word"),
                              E("sigma", "any", "profanity", 1, "word")])
    m = lambda t, langs=("en",): [(h[0], h[1], h[2]) for h in lm.match_lexicon(toks(t), lex, list(langs))]       # noqa: E731
    assert m("an alpha here") == [("alpha", "profanity", 1)]
    assert m("alphabet") == []                                 # a word entry is a whole token
    assert m("deltoid") == [("delt", "hate", 2)] and m("de") == []
    assert m("beta gamma") != [] and m("beta, gamma") != [] and m("beta zeta gamma") == []
    assert m("omega") == [] and m("omega", ("ckb",)) != []     # other languages' entries are ignored
    assert m("omega", ("unknown",)) != []
    assert m("sigma", ("ar",)) != []                           # "any" applies everywhere
    assert m("alpha delt beta gamma")[0][2] == 2               # worst first


def test_detect_language_follows_the_backend_guess():
    assert lm.detect_language("the dog is in the garden and you are here") == ["en"]
    assert lm.detect_language("\u0633\u0644\u0627\u0645 \u0639\u0644\u064A\u0643\u0645 \u0643\u064A\u0641 \u062D\u0627\u0644\u0643")[0] == "ar"
    assert lm.detect_language("\u0633\u06C6\u067E\u0627\u0633 \u0628\u06C6 \u0647\u0627\u0648\u06A9\u0627\u0631\u06CC\u06CC\u06D5\u06A9\u06D5\u062A")[0] == "ckb"
    assert lm.detect_language("ab") == ["unknown"]
    assert lm.detect_language("\u00F6\u011F\u0131rendim ki bug\u00FCn \u00E7ok g\u00FCzel")[0] == "other"       # Turkish letters
    assert lm.detect_language("ez \u00FB tu ji bo te \u00EA")[0] == "kmr"


# ───────────── build_lexicon ─────────────
def write_src(tmp_path):
    src = tmp_path / "src"
    src.mkdir()
    (src / "lex_en.txt").write_text("@lang en\n# harassment 1 word n\nalpha, beta, alpha\n# harassment 2 phrase p\ndelta epsilon, zetaone\n# harassment 1 phrase p\nalpha\n"
                                    "# profanity 1 word x\ngamma\n# - 0 ml a\nsoftword\n", encoding="utf-8")
    for lang in ("ar", "tr", "ckb", "kmr"):
        (src / f"lex_{lang}.txt").write_text(f"@lang {'other' if lang == 'tr' else lang}\n# profanity 1 word x\nterm{lang}\n# threat 1 word t\nverb{lang}\n", encoding="utf-8")
    return src


def test_build_lexicon_writes_csv_and_term_table(tmp_path, capsys, monkeypatch):
    src = write_src(tmp_path)
    out = tmp_path / "out"
    monkeypatch.setattr(sys, "argv", ["build_lexicon", "--src", str(src), "--out", str(out)])
    assert bl.main() == 0
    rows = list(csv.DictReader(open(out / "lexicon.csv", encoding="utf-8")))
    terms = {(r["term"], r["lang"], r["match"]) for r in rows}
    assert ("alpha", "en", "word") in terms and ("delta epsilon", "en", "phrase") in terms
    assert ("zetaone", "en", "word") in terms                  # a single token listed as a phrase becomes a word
    assert not any(r["term"] == "softword" for r in rows)      # model-only terms are never in the CSV
    assert sum(1 for r in rows if r["term"] == "alpha") == 1   # a duplicate skeleton is written once (the first listing wins)
    assert os.stat(out / "lexicon.csv").st_mode & 0o777 == 0o600
    table = [json.loads(x) for x in open(out / "terms.jsonl", encoding="utf-8")]
    assert any(t["term"] == "softword" and t["kind"] == "ml" for t in table)
    assert all(t["split"] in ("train", "val", "test") for t in table)
    prepared = lm.prepare_lexicon([lm.LexEntry(r["term"], r["lang"], r["category"], int(r["severity"]), r["match"]) for r in rows])   # the backend accepts the file
    assert prepared.size == len(rows)
    assert "lexicon entries" in capsys.readouterr().out


def test_term_split_is_deterministic_and_keeps_variants_together():
    assert bl.split_of("alphabet beta") == bl.split_of("alphabet beta")
    assert bl.split_of("i will alphabet you") == bl.split_of("ill alphabet you")       # the same long word, the same split
    counts = {s: 0 for s in ("train", "val", "test")}
    for i in range(2000):
        counts[bl.split_of(f"word{i}x")] += 1
    assert 1250 < counts["train"] < 1550 and 150 < counts["val"] < 260 and 300 < counts["test"] < 500      # about 70 / 10 / 20


def test_exclude_keeps_a_term_for_the_model_but_not_in_the_csv(tmp_path, monkeypatch):
    src = write_src(tmp_path)
    ex = tmp_path / "ex.txt"
    ex.write_text("# comment\nbeta\n", encoding="utf-8")
    out = tmp_path / "out"
    monkeypatch.setattr(sys, "argv", ["build_lexicon", "--src", str(src), "--out", str(out), "--exclude", str(ex)])
    bl.main()
    assert not any(r["term"] == "beta" for r in csv.DictReader(open(out / "lexicon.csv", encoding="utf-8")))
    assert any(json.loads(x)["term"] == "beta" for x in open(out / "terms.jsonl", encoding="utf-8"))


# ───────────── lexcheck ─────────────
def test_lexcheck_removes_terms_that_hit_harmless_text_and_tightens_prefixes(tmp_path, monkeypatch, capsys):
    lex = tmp_path / "lex.csv"
    with open(lex, "w", encoding="utf-8", newline="") as f:
        w = csv.writer(f)
        w.writerow(["term", "lang", "category", "severity", "match"])
        w.writerows([["alpha", "en", "profanity", 1, "word"], ["beta", "en", "profanity", 1, "word"], ["gam", "en", "hate", 2, "prefix"], ["delta epsilon", "en", "harassment", 1, "phrase"]])
    ok = tmp_path / "ok.jsonl"
    with open(ok, "w", encoding="utf-8") as f:
        for t in ("we met alpha yesterday", "the gamma ray burst", "a delta and an epsilon"):
            f.write(json.dumps({"text": t, "label": 0, "lang": "en"}) + "\n")
        f.write(json.dumps({"text": "toxic row is ignored beta", "label": 1, "lang": "en"}) + "\n")
    out, rem, allowed = tmp_path / "final.csv", tmp_path / "removed.csv", tmp_path / "allowed.txt"
    monkeypatch.setattr(sys, "argv", ["lexcheck", "--lexicon", str(lex), "--harmless", str(ok), "--out", str(out), "--removed", str(rem), "--allowed-out", str(allowed)])
    assert lc.main() == 0
    final = {r["term"]: r for r in csv.DictReader(open(out, encoding="utf-8"))}
    assert "alpha" not in final                                 # hit a harmless sentence: removed
    assert "beta" in final                                      # only hit a toxic row, which is not part of the allowed list
    assert final["gam"]["match"] == "word"                      # the prefix hit "gamma", so it is now a whole-word entry
    assert "delta epsilon" in final                             # the phrase needs the two words next to each other
    assert "toxic row" not in allowed.read_text(encoding="utf-8") and "alpha yesterday" in allowed.read_text(encoding="utf-8")
    log = capsys.readouterr().out
    assert "alpha" not in log and "beta" not in log             # counts only, never a term


# ───────────── build_dataset ─────────────
FRAMES = """@toxic
train|n|Hey {T}, trainframe
val|n|Hey {T}, valframe
test|n|Hey {T}, testframe
@harmless
train|plain|Hello {name}, trainframe
val|plain|Hello {name}, valframe
test|plain|Hello {name}, testframe
hardneg|plain|Hello {name}, hardframe
@slot name
Anna | Omar | Sara | John | Layla | Daniel | Mariam | Peter | Yusuf | Emma | Karim | Julia
@sentences
test|plain|A fixed harmless sentence for the test.
"""


def make_terms(path):
    with open(path, "w", encoding="utf-8") as f:
        for i in range(60):
            t = f"termword{i}x"
            f.write(json.dumps({"term": t, "lang": "en", "type": "n", "category": "harassment", "severity": 1, "kind": "lex", "split": bl.split_of(t), "words": 1}) + "\n")


def run_dataset(tmp_path, monkeypatch, seed="1"):
    src = tmp_path / "src"
    src.mkdir(exist_ok=True)
    (src / "frames_en.txt").write_text(FRAMES, encoding="utf-8")
    make_terms(tmp_path / "terms.jsonl")
    out = tmp_path / f"ds{seed}"
    monkeypatch.setattr(sys, "argv", ["build_dataset", "--src", str(src), "--terms", str(tmp_path / "terms.jsonl"), "--out", str(out), "--langs", "en", "--scale", "0.05", "--seed", seed])
    assert bd.main() == 0
    return {s: [json.loads(x) for x in open(out / f"{s}.jsonl", encoding="utf-8")] for s in ("train", "val", "test", "hardneg")}


def test_dataset_splits_never_share_frames_terms_or_texts(tmp_path, monkeypatch):
    ds = run_dataset(tmp_path, monkeypatch)
    assert all(ds[s] for s in ds)
    texts = [r["text"] for s in ds for r in ds[s]]
    assert len(texts) == len(set(texts))                       # no identical text anywhere
    assert all("trainframe" in r["text"] for r in ds["train"] if r["label"] == 1 and "frame" in r["text"])
    assert not any("testframe" in r["text"] or "valframe" in r["text"] for r in ds["train"])
    assert not any("trainframe" in r["text"] for r in ds["test"] + ds["val"])
    assert all(r["label"] == 0 for r in ds["hardneg"])
    split_of = {f"termword{i}x": bl.split_of(f"termword{i}x") for i in range(60)}
    for s in ("train", "val", "test"):
        for r in ds[s]:
            for t, sp in split_of.items():
                if t in r["text"].lower().replace(" ", ""):
                    assert sp == s, "a term of another split leaked into this one"
    assert all(set(r) >= {"id", "text", "label", "lang", "kind", "split", "frame"} for s in ds for r in ds[s])


def test_dataset_is_reproducible_and_depends_on_the_seed(tmp_path, monkeypatch):
    a = run_dataset(tmp_path, monkeypatch, "5")
    b = run_dataset(tmp_path, monkeypatch, "5")
    c = run_dataset(tmp_path, monkeypatch, "6")
    assert [r["text"] for r in a["train"]] == [r["text"] for r in b["train"]]
    assert [r["text"] for r in a["train"]] != [r["text"] for r in c["train"]]


def test_obfuscation_changes_a_word_but_keeps_it_recognisable_to_the_skeleton_rules():
    import random
    rng = random.Random(3)
    seen = set()
    for _ in range(200):
        seen.add(bd.obfuscate_word("sample", rng, "en"))
    assert len(seen) > 5 and all(len(x) >= 4 for x in seen)
    assert bd.obfuscate_word("ab", rng, "en") == "ab"           # too short to change
    assert bd.script_variant("\u0647\u06D5\u0648\u06CE", rng, "xx") == "\u0647\u06D5\u0648\u06CE"       # other languages untouched


# ───────────── report: the adoption rule ─────────────
def scores(p_toxic, p_harmless, hard, neutral=(0.01, 0.01, 0.01)):
    def rows(split, n_t, n_h, pt, ph):
        out = []
        for lang in rp.LANGS:
            out += [{"id": f"{split}{lang}t{i}", "lang": lang, "kind": "insult", "label": 1, "p": pt} for i in range(n_t)]
            out += [{"id": f"{split}{lang}h{i}", "lang": lang, "kind": "plain", "label": 0, "p": ph} for i in range(n_h)]
        return out
    return {"test": rows("t", 10, 10, p_toxic, p_harmless), "hardneg": rows("h", 0, 10, 0.0, hard), "val": [], "neutral_checks": list(neutral)}


def test_adoption_rule(tmp_path):
    base = scores(0.3, 0.1, 0.1)
    good = scores(0.99, 0.01, 0.01)
    bad_fpr = scores(0.99, 0.01, 0.6)                           # better recall but more false positives on hard negatives
    bad_neutral = scores(0.99, 0.01, 0.01, neutral=(0.01, 0.7, 0.01))
    for name, new, expect in (("good", good, True), ("fpr", bad_fpr, False), ("neutral", bad_neutral, False)):
        (tmp_path / "b.json").write_text(json.dumps(base))
        (tmp_path / "n.json").write_text(json.dumps(new))
        sys.argv = ["report", "--base", str(tmp_path / "b.json"), "--new", str(tmp_path / "n.json"), "--out", str(tmp_path / "r.md"), "--decision-json", str(tmp_path / "d.json")]
        rp.main()
        assert json.load(open(tmp_path / "d.json"))["adopt"] is expect, name
    assert "ADOPT" in (tmp_path / "r.md").read_text() or "KEEP THE BASE" in (tmp_path / "r.md").read_text()


# ───────────── compute_pin ─────────────
def test_compute_pin_script_prints_the_service_pin(tmp_path):
    d = tmp_path / "m"
    d.mkdir()
    (d / "model.safetensors").write_bytes(b"placeholder")
    out = subprocess.run([sys.executable, os.path.join(os.path.dirname(os.path.abspath(__file__)), "compute_pin.py"), str(d)], capture_output=True, text=True)
    assert out.returncode == 0 and out.stdout.strip() == local_model_pin(str(d)) and len(out.stdout.strip()) == 40
    bad = subprocess.run([sys.executable, os.path.join(os.path.dirname(os.path.abspath(__file__)), "compute_pin.py"), "relative/path"], capture_output=True, text=True)
    assert bad.returncode != 0
