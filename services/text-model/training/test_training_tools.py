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


# ───────────── round 2: translit, build_dataset2, make_eval_sets, build_lexicon2, report2, train2 ─────────────
import random  # noqa: E402

import build_dataset2 as bd2  # noqa: E402
import build_lexicon2 as bl2  # noqa: E402
import make_eval_sets as mes  # noqa: E402
import report2 as rp2  # noqa: E402
import translit as tl  # noqa: E402


def test_translit_scripts_and_variants():
    assert tl.script_of("hello") == "latn" and tl.script_of("\u0633\u0644\u0627\u0645") == "arab" and tl.script_of("hello \u0633\u0644\u0627\u0645") == "mixed" and tl.script_of("123") == "other"
    latin = tl.ckb_to_latin("\u0633\u06B5\u0627\u0648 \u0628\u0627\u0634", random.Random(1))
    assert tl.script_of(latin) == "latn"
    arabizi = tl.ar_to_arabizi("\u0634\u0643\u0631\u0627 \u0639\u0644\u0649 \u0627\u0644\u062C\u0645\u064A\u0644", random.Random(2))
    assert tl.script_of(arabizi) == "latn" and any(c.isdigit() for c in arabizi)
    assert tl.ascii_fold("\u00EA\u00EE\u00FB\u015F\u00E7") == "eiusc"
    v = tl.kurdish_arabic_variants("\u06D5\u06CE\u06C6\u0695\u06B5 \u06CC\u06A9", random.Random(3))
    assert isinstance(v, str) and len(v) >= 5
    assert tl.ckb_to_latin("", random.Random(1)) == ""


SRC2 = """@slot name
Anna | Omar | Sara | John | Layla | Daniel | Mariam | Peter | Yusuf | Emma | Karim | Julia
@slot place
Paris | Rome | Oslo | Lima
@slot t2_name
Zed | Qux | Wim | Yan | Vik | Uli | Tor | Sol
@slot t2_place
Bergen | Cadiz | Dover | Ghent
@slot t2_bad
alphaterm | gammaterm
@terms train n
alphaterm, betaterm, gammaterm, gammaword, deltaword, epsilonword, zetaword, etaword, thetaword
@terms val n
iotaword, kappaword
@terms test2 n
alphaterm, omegaword, sigmaword, tauword
@toxic
train|n|Hello {T} train{name}
train|n|Again {T} and {T2} in {place}
val|n|Val {T} {name}
test2|n|Held {T} at {t2_place} with {t2_name}
test2|n|Bad {T} {name}
@harmless
train|plain|Hello {name} in {place} trainframe
train|plain|See {name} at {place} trainframe two
val|plain|Valframe {name}
test2|plain|Heldframe {t2_name} in {t2_place}
test2|plain|Badframe {name}
test2|plain|Badslot {t2_bad}
hardneg2|plain|Hardframe {t2_name} {t2_place}
@sentences
train|plain|A fixed training sentence.
test2|plain|A fixed held-out sentence.
@tsentences
train|insult|A toxic hand sentence for training.
test2|insult|A toxic hand sentence for testing.
@wrap
train|pre|Okay
train|post|thanks
"""


def make_r1(d):
    d.mkdir()
    for name in ("test", "hardneg", "val"):
        with open(d / f"{name}.jsonl", "w", encoding="utf-8") as f:
            f.write(json.dumps({"id": name + "0", "text": f"round one {name} sentence", "label": 0, "lang": "en", "kind": "plain"}) + "\n")
    with open(d / "train.base.jsonl", "w", encoding="utf-8") as f:
        f.write(json.dumps({"id": "t0", "text": "round one train sentence", "label": 0, "lang": "tr", "kind": "plain", "base_logits": [1.0, -1.0]}) + "\n")
        f.write(json.dumps({"id": "t1", "text": "round one test sentence", "label": 0, "lang": "tr", "kind": "plain", "base_logits": [1.0, -1.0]}) + "\n")     # equals a frozen text: must be dropped


def run_build2(tmp_path, monkeypatch, scale=0.02, seed=5):
    src = tmp_path / "src2"
    src.mkdir(exist_ok=True)
    (src / "en.txt").write_text(SRC2, encoding="utf-8")
    terms1 = tmp_path / "terms1.jsonl"
    terms1.write_text(json.dumps({"term": "iotaword", "lang": "en", "type": "n", "split": "train", "words": 1}) + "\n" + json.dumps({"term": "r1testword", "lang": "en", "type": "n", "split": "test", "words": 1}) + "\n", encoding="utf-8")
    r1 = tmp_path / "r1"
    if not r1.exists():
        make_r1(r1)
    out = tmp_path / f"out{seed}"
    monkeypatch.setattr(sys, "argv", ["build_dataset2", "--src", str(src), "--out", str(out), "--terms1", str(terms1), "--r1", str(r1), "--langs", "en", "--scale", str(scale), "--seed", str(seed)])
    assert bd2.main() == 0
    return out


def test_build_dataset2_keeps_heldout_terms_slots_and_frames_apart(tmp_path, monkeypatch, capsys):
    out = run_build2(tmp_path, monkeypatch)
    log = capsys.readouterr().out
    assert "alphaterm" not in log and "betaterm" not in log                      # counts only
    rows = {sp: [json.loads(x) for x in open(out / f"{sp}.jsonl", encoding="utf-8")] for sp in ("train", "val", "test2", "hardneg2")}
    assert all(rows[sp] for sp in rows)
    texts = {sp: {r["text"] for r in rows[sp]} for sp in rows}
    for a_, b_ in (("train", "test2"), ("train", "hardneg2"), ("train", "val"), ("test2", "hardneg2")):
        assert not (texts[a_] & texts[b_])                                       # no identical text across splits
    assert "round one test sentence" not in texts["train"] and "round one train sentence" in texts["train"]     # round-1 rows kept, frozen texts dropped
    # the test2 term that is also a training term was removed: it appears only in the training split
    assert not any("alphaterm" in t.lower() or "gammaterm" in t.lower() for t in texts["test2"] if "Held" in t)
    assert any("omegaword" in t or "sigmaword" in t or "tauword" in t for t in texts["test2"])
    assert not any("Bad" in t for t in texts["test2"])                           # frames with a non-held-out slot were dropped
    assert not any("Badslot" in t for t in texts["test2"]) and not any("trainframe" in t for t in list(texts["test2"]) + list(texts["hardneg2"]))
    assert all(r["label"] == 0 for r in rows["hardneg2"])
    for r in rows["test2"]:
        assert r["script"] in ("latn", "mixed", "arab", "other") and r["lang"] == "en"
    assert (out / "train.jsonl").stat().st_mode & 0o777 == 0o600


def test_build_dataset2_is_reproducible_and_seeded(tmp_path, monkeypatch):
    a1 = (run_build2(tmp_path, monkeypatch, seed=5) / "test2.jsonl").read_text(encoding="utf-8")
    a2 = (run_build2(tmp_path, monkeypatch, seed=5) / "test2.jsonl").read_text(encoding="utf-8")
    a3 = (run_build2(tmp_path, monkeypatch, seed=6) / "test2.jsonl").read_text(encoding="utf-8")
    assert a1 == a2 and a1 != a3


def test_make_eval_sets_writes_greetings_and_prunes_near_copies(tmp_path, monkeypatch, capsys):
    src, data = tmp_path / "src", tmp_path / "data"
    src.mkdir()
    data.mkdir()
    for lg in mes.LANGS:
        (src / f"greetings_{lg}.txt").write_text(("hello there my friend how are you today\nthank you very much indeed\n" if lg == "en" else f"{lg} sentence one\n{lg} sentence two\n"), encoding="utf-8")
    with open(data / "train.jsonl", "w", encoding="utf-8") as f:
        for t in ("hello there my friend how are you today", "hello there my friend how are you today!", "something entirely different about trains", "thank you very much indeed"):
            f.write(json.dumps({"text": t, "label": 0, "lang": "en"}) + "\n")
    monkeypatch.setattr(sys, "argv", ["make_eval_sets", "--src", str(src), "--data", str(data)])
    assert mes.main() == 0
    g = [json.loads(x) for x in open(data / "greetings.jsonl", encoding="utf-8")]
    assert {r["lang"] for r in g} == set(mes.LANGS) and all(r["label"] == 0 and r["kind"] == "greeting" for r in g)
    kept = [json.loads(x)["text"] for x in open(data / "train.jsonl", encoding="utf-8")]
    assert kept == ["something entirely different about trains"]                 # the exact copy and the near copies are gone
    assert "hello" not in capsys.readouterr().out


def test_build_lexicon2_keeps_round_one_and_adds_forms_without_duplicates(tmp_path, monkeypatch, capsys):
    src = tmp_path / "src"
    src.mkdir()
    for lg in ("ckb", "kmr", "ar", "en"):
        (src / f"{lg}.txt").write_text("@terms train n\nalphaword, betaword\n@terms test2 x\ngammaword\n", encoding="utf-8")
    r1 = tmp_path / "r1.csv"
    r1.write_text("term,lang,category,severity,match\nalphaword,en,harassment,1,word\n", encoding="utf-8")
    out = tmp_path / "lex2.csv"
    monkeypatch.setattr(sys, "argv", ["build_lexicon2", "--src", str(src), "--r1", str(r1), "--out", str(out)])
    assert bl2.main() == 0
    rows = list(csv.DictReader(open(out, encoding="utf-8")))
    keys = [(r["match"], r["lang"], lm.skeleton(r["term"]).text) for r in rows]
    assert len(keys) == len(set(keys))                                             # no skeleton twice
    assert sum(1 for r in rows if r["term"] == "alphaword" and r["lang"] == "en") == 1
    assert any(r["term"] == "betaword" and r["lang"] == "kmr" for r in rows) and any(r["term"] == "gammaword" and r["category"] == "profanity" for r in rows)
    assert all(r["match"] in ("word", "phrase") for r in rows)
    assert "alphaword" not in capsys.readouterr().out
    lm.prepare_lexicon([lm.LexEntry(r["term"], r["lang"], r["category"], int(r["severity"]), r["match"]) for r in rows])


def _scores(zs_by_set):
    return {k: v for k, v in zs_by_set.items()}


def test_report2_applies_the_adoption_rule_and_lists_failed_checks(tmp_path):
    def rows(pairs, lang):
        return [{"id": str(i), "lang": lang, "kind": "plain", "script": "arab", "label": lab, "variant": "base", "z": z} for i, (lab, z) in enumerate(pairs)]

    def model(tox_z, neg_z):
        d = {}
        for name in ("r1_test", "test2"):
            d[name] = sum((rows([(1, tox_z)] * 10 + [(0, neg_z)] * 10, lg) for lg in rp2.LANGS5 if not (name == "test2" and lg == "tr")), [])
        for name in ("r1_hardneg", "hardneg2"):
            d[name] = sum((rows([(0, neg_z)] * 20, lg) for lg in rp2.LANGS5 if not (name == "hardneg2" and lg == "tr")), [])
        d["greetings"] = sum((rows([(0, neg_z)] * 20, lg) for lg in rp2.LANGS4), [])
        d["probes"] = [neg_z] * 6
        d["neutral"] = [neg_z] * 3
        return d

    good = model(5.0, -5.0)
    weak = model(-1.0, -5.0)                                  # misses all toxic rows
    for n, d in (("b", weak), ("v1", weak), ("v2", good)):
        json.dump(d, open(tmp_path / f"{n}.json", "w"))
    out, dec = tmp_path / "r.md", tmp_path / "d.json"
    sys.argv = ["report2", "--base", str(tmp_path / "b.json"), "--v1", str(tmp_path / "v1.json"), "--v2", str(tmp_path / "v2.json"), "--out", str(out), "--decision", str(dec)]
    assert rp2.main() == 0
    assert json.load(open(dec))["adopted"] is True
    # v2 equal to the base: strict improvement fails; a greeting scored high fails check C; probes at 0.99 fail check D
    bad = model(5.0, -5.0)
    bad["greetings"][0]["z"] = 6.0
    bad["probes"][0] = 6.0
    json.dump(bad, open(tmp_path / "v2.json", "w"))
    assert rp2.main() == 0
    d = json.load(open(dec))
    assert d["adopted"] is False and any(f.startswith("C:") for f in d["failed_checks"]) and any(f.startswith("D:") for f in d["failed_checks"])
    json.dump(good, open(tmp_path / "b.json", "w"))
    assert rp2.main() == 0 and any(f.startswith("A:") for f in json.load(open(dec))["failed_checks"])
    text = out.read_text()
    assert "Adoption decision" in text


def test_train2_helpers():
    import train2
    m = train2.parse_map("ckb=1.5,kmr=2", 1.0)
    assert m["ckb"] == 1.5 and m["kmr"] == 2.0 and m["en"] == 1.0
    rows = [{"lang": "en", "label": 1}, {"lang": "en", "label": 0}, {"lang": "en", "label": 0}]
    res = train2.metrics(rows, [0.95, 0.1, 0.93])
    assert res["en"]["r"] == 1.0 and res["en"]["fpr"] == 0.5 and res["en"]["fpr92"] == 0.5 and "ckb" not in res


def test_calibrate_fits_a_temperature_and_follows_the_decision_rule():
    import calibrate as cal
    over = [{"label": 1, "z": 6.0}] * 80 + [{"label": 1, "z": -3.0}] * 10 + [{"label": 0, "z": -6.0}] * 80 + [{"label": 0, "z": 3.0}] * 10     # over-confident: wrong rows are far from 0
    T = cal.fit_temperature(over)
    assert T > 1.0
    d = cal.decide(over)
    assert d["T_nll"] == T and "before" in d and d["after"]["recall50"] == d["before"]["recall50"]       # recall at 0.5 never changes
    sure = [{"label": 1, "z": 6.0}] * 50 + [{"label": 0, "z": -6.0}] * 50
    assert cal.decide(sure)["apply"] is False                                                               # nothing to fix: no change


def test_evaluate2_accepts_a_delta_option_and_train2_assembles_after_saving():
    """evaluate2 --delta scores base + saved trained weights; train2 removes the delta file only after the full folder was written."""
    import inspect
    import evaluate2
    import train2
    assert "--delta" in inspect.getsource(evaluate2)
    src = inspect.getsource(train2)
    assert src.index("save_pretrained(a.out + \"/best\"") < src.index("os.remove(delta_path)")
