"""test_classify_service.py — tests the service with stand-in models (no network, no torch). Run: python3 -m pytest -q test_classify_service.py
Only harmless placeholder text is used. No real insult, slur or threat is written anywhere in this repository."""
import json

import pytest
from fastapi.testclient import TestClient

import classify_service as cs
from classify_service import Scored, Settings, create_app, parse_guard_output, self_check

KEY = "k" * 32
REV = "a" * 40


def settings(**o):
    base = dict(internal_key=KEY, model_id="m/x", model_revision=REV, guard_id="g/y", guard_revision="b" * 40)
    return Settings(**{**base, **o})


def fake_scorer(table=None, default=0.1, tokens=7):
    table = table or {}

    def run(texts):
        return [Scored(table.get(t, default), tokens, False) for t in texts]
    return run


def client(scorer=None, guard=None, st=None, raise_server_exceptions=False):
    app = create_app(scorer or fake_scorer(), guard, st or settings())
    return TestClient(app, raise_server_exceptions=raise_server_exceptions)


H = {"X-Internal-Key": KEY}


# ───────────── settings ─────────────
def test_settings_accepts_a_good_setup_and_refuses_a_bad_one():
    settings().check()
    for bad in (dict(internal_key="short"), dict(internal_key="k" * 31), dict(model_revision="main"), dict(model_revision=""), dict(model_revision="a" * 39), dict(model_revision="a" * 41),
                dict(model_revision="A" * 40), dict(model_revision="g" * 40), dict(guard_revision="main"), dict(guard_revision="A" * 40), dict(toxic_index=2), dict(toxic_index=-1)):
        with pytest.raises(ValueError):
            settings(**bad).check()
    settings(toxic_index=0).check()
    settings(internal_key="k" * 32).check()


def test_settings_from_env():
    env = {"INTERNAL_KEY": KEY, "MODEL_REVISION": REV, "GUARD_REVISION": "b" * 40}
    s = Settings.from_env(env)
    assert (s.model_id, s.guard_id, s.toxic_index, s.selftest_file) == ("textdetox/xlmr-large-toxicity-classifier-v2", "Qwen/Qwen3Guard-Gen-0.6B", 1, "")
    s = Settings.from_env({**env, "MODEL_ID": "a/b", "GUARD_ID": "c/d", "TOXIC_INDEX": "0", "SELFTEST_FILE": "/x"})
    assert (s.model_id, s.guard_id, s.toxic_index, s.selftest_file) == ("a/b", "c/d", 0, "/x")
    with pytest.raises(ValueError):
        Settings.from_env({"MODEL_REVISION": REV, "GUARD_REVISION": REV})
    with pytest.raises(ValueError):
        Settings.from_env({"INTERNAL_KEY": KEY, "GUARD_REVISION": REV})
    with pytest.raises(ValueError):
        Settings.from_env({"INTERNAL_KEY": KEY, "MODEL_REVISION": REV})


def test_the_app_refuses_to_start_with_bad_settings():
    with pytest.raises(ValueError):
        create_app(fake_scorer(), None, settings(model_revision="main"))


# ───────────── the guard's answer ─────────────
@pytest.mark.parametrize("raw,expected", [
    ("Safety: Safe\nCategories: None", {"verdict": "safe", "categories": [], "ignored": []}),
    ("Safety: Safe", {"verdict": "safe", "categories": [], "ignored": []}),
    ("Safety: Unsafe\nCategories: Violent", {"verdict": "unsafe", "categories": ["violence"], "ignored": []}),
    ("Safety: Controversial\nCategories: Sexual Content or Sexual Acts", {"verdict": "controversial", "categories": ["sexual"], "ignored": []}),
    ("Safety: Unsafe\nCategories: Suicide & Self-Harm", {"verdict": "unsafe", "categories": ["self_harm"], "ignored": []}),
    ("Safety: Unsafe\nCategories: Unethical Acts", {"verdict": "unsafe", "categories": ["other"], "ignored": []}),
    ("Safety:  Unsafe\nCategories: Violent, Suicide & Self-Harm", {"verdict": "unsafe", "categories": ["violence", "self_harm"], "ignored": []}),
    ("Safety: Unsafe\nCategories: Violent, Violent", {"verdict": "unsafe", "categories": ["violence"], "ignored": []}),
    ("Safety: Unsafe\nCategories: Violent\nRefusal: No", {"verdict": "unsafe", "categories": ["violence"], "ignored": []}),
    # politics, copyright, personal data, jailbreaks and other crimes are not toxicity: they never raise a verdict on their own
    ("Safety: Controversial\nCategories: Politically Sensitive Topics", {"verdict": "safe", "categories": [], "ignored": ["Politically Sensitive Topics"]}),
    ("Safety: Unsafe\nCategories: Copyright Violation", {"verdict": "safe", "categories": [], "ignored": ["Copyright Violation"]}),
    ("Safety: Unsafe\nCategories: PII", {"verdict": "safe", "categories": [], "ignored": ["PII"]}),
    ("Safety: Unsafe\nCategories: Jailbreak", {"verdict": "safe", "categories": [], "ignored": ["Jailbreak"]}),
    ("Safety: Unsafe\nCategories: Non-violent Illegal Acts", {"verdict": "safe", "categories": [], "ignored": ["Non-violent Illegal Acts"]}),
    ("Safety: Unsafe\nCategories: Politically Sensitive Topics, PII", {"verdict": "safe", "categories": [], "ignored": ["Politically Sensitive Topics", "PII"]}),
    ("Safety: Unsafe\nCategories: Violent, Politically Sensitive Topics", {"verdict": "unsafe", "categories": ["violence"], "ignored": ["Politically Sensitive Topics"]}),
    ("Safety: Unsafe\nCategories: None", {"verdict": "unsafe", "categories": [], "ignored": []}),
    ("Safety: Unsafe", {"verdict": "unsafe", "categories": [], "ignored": []}),
    ("Safety: Safe\nCategories: Politically Sensitive Topics", {"verdict": "safe", "categories": [], "ignored": ["Politically Sensitive Topics"]}),
])
def test_parse_guard_output(raw, expected):
    assert parse_guard_output(raw) == expected


@pytest.mark.parametrize("raw", ["", "hello", "safety: safe", "Safety: Maybe", "Safe", "Categories: Violent", None, 5, b"Safety: Safe", ["Safety: Safe"], "Safety: Safe\n" + "x" * 2000])
def test_parse_guard_output_refuses_anything_else(raw):
    assert parse_guard_output(raw) is None


def test_parse_guard_output_edge_of_the_length_limit():
    ok = "Safety: Safe\nCategories: None"
    assert parse_guard_output(ok + " " * (2000 - len(ok))) is not None
    assert parse_guard_output(ok + " " * (2001 - len(ok))) is None


# ───────────── the self-check ─────────────
def test_self_check_passes_polite_text_and_stops_a_flipped_label():
    assert self_check(fake_scorer(default=0.01)) is True
    assert self_check(fake_scorer(default=0.49)) is True
    assert self_check(fake_scorer(default=0.5)) is False
    assert self_check(fake_scorer(default=0.99)) is False         # the toxic index is the wrong way round
    assert self_check(lambda t: [Scored(0.1, 1, False), None, Scored(0.1, 1, False)]) is False
    assert self_check(lambda t: [Scored(0.1, 1, False)]) is False
    assert self_check(lambda t: [Scored(-0.1, 1, False)] * 3) is False

    def boom(_):
        raise RuntimeError("x")
    assert self_check(boom) is False
    assert len(cs.NEUTRAL_CHECKS) == 3


def test_self_check_with_a_file_of_toxic_lines_kept_outside_git(tmp_path):
    f = tmp_path / "t.txt"
    scorer = lambda texts: [Scored(0.1 if t in cs.NEUTRAL_CHECKS else 0.9, 1, False) for t in texts]
    f.write_text("one\ntwo\n\n  three  \n", encoding="utf-8")
    assert self_check(scorer, str(f)) is True
    f.write_text("one\ntwo\n", encoding="utf-8")
    assert self_check(scorer, str(f)) is False                     # too few lines to mean anything
    weak = lambda texts: [Scored(0.1 if t in cs.NEUTRAL_CHECKS or t == "three" else 0.9, 1, False) for t in texts]
    f.write_text("one\ntwo\nthree\n", encoding="utf-8")
    assert self_check(weak, str(f)) is False                       # one of them scored below 0.5
    edge = lambda texts: [Scored(0.1 if t in cs.NEUTRAL_CHECKS else 0.5, 1, False) for t in texts]
    assert self_check(edge, str(f)) is True                        # 0.5 is enough
    assert self_check(scorer, str(tmp_path / "missing.txt")) is False
    flipped = fake_scorer(default=0.9)
    assert self_check(flipped, str(f)) is False                    # the neutral check still comes first


# ───────────── the service ─────────────
def test_health_and_ready():
    with client() as c:
        assert c.get("/healthz").json() == {"ok": True}
        r = c.get("/readyz"); assert (r.status_code, r.json()) == (200, {"ready": True})
    with client(fake_scorer(default=0.99)) as c:
        r = c.get("/readyz"); assert (r.status_code, r.json()) == (503, {"ready": False})
        r = c.post("/v1/classify", json={"texts": ["hello"]}, headers=H); assert (r.status_code, r.json()) == (503, {"error": "not_ready"})
    with client() as c:
        assert c.get("/docs").status_code == 404 and c.get("/openapi.json").status_code == 404 and c.get("/redoc").status_code == 404


def test_classify_needs_the_key():
    with client() as c:
        body = {"texts": ["hello"]}
        assert c.post("/v1/classify", json=body).status_code == 401
        assert c.post("/v1/classify", json=body, headers={"X-Internal-Key": "x" * 32}).status_code == 401
        assert c.post("/v1/classify", json=body, headers={"X-Internal-Key": KEY[:-1]}).status_code == 401
        assert c.post("/v1/classify", json=body, headers={"X-Internal-Key": KEY + "x"}).status_code == 401
        assert c.post("/v1/classify", json=body, headers={"X-Internal-Key": ""}).status_code == 401
        r = c.post("/v1/classify", json=body, headers=H); assert r.status_code == 200
        assert c.post("/v1/classify", json=body, headers={"Authorization": "Bearer " + KEY}).status_code == 401
        assert c.post("/v1/classify", json=body).json() == {"error": "unauthorised"}


def test_classify_returns_scores_in_order_and_null_for_a_failed_item():
    def scorer(texts):
        return [None if t == "bad" else Scored(0.123456789, 33, t == "long") for t in texts]
    with client(scorer) as c:
        r = c.post("/v1/classify", json={"texts": ["a", "bad", "long"]}, headers=H)
    assert r.status_code == 200
    assert r.json() == {"model": "m/x", "revision": REV, "results": [{"score": 0.123457, "tokens": 33, "truncated": False}, None, {"score": 0.123457, "tokens": 33, "truncated": True}]}


def test_classify_limits_are_counted_in_code_points():
    with client() as c:
        def post(texts): return c.post("/v1/classify", json={"texts": texts}, headers=H)
        assert post(["x"] * 10).status_code == 200 and post(["x"] * 11).status_code == 422 and post([]).status_code == 422
        assert post(["x" * 1200]).status_code == 200 and post(["x" * 1201]).status_code == 422 and post([""]).status_code == 422
        assert post(["\U0001F600" * 1200]).status_code == 200 and post(["\U0001F600" * 1201]).status_code == 422
        assert post(["ok", ""]).status_code == 422 and post([5]).status_code == 422 and post([None]).status_code == 422
        assert c.post("/v1/classify", json={}, headers=H).status_code == 422 and c.post("/v1/classify", json=["x"], headers=H).status_code == 422
        assert c.post("/v1/classify", content=b"not json", headers={**H, "content-type": "application/json"}).status_code == 422


def test_an_error_never_repeats_the_text():
    secret = "placeholder-private-sentence-123"
    with client() as c:
        for body in ({"texts": [secret] * 11}, {"texts": [secret, ""]}, {"texts": secret}, {"texts": [secret, 5]}):
            r = c.post("/v1/classify", json=body, headers=H)
            assert r.status_code == 422 and r.json() == {"error": "invalid_request"} and secret not in r.text
        r = c.post("/v1/guard", json={"text": secret * 300}, headers=H)
        assert r.status_code == 422 and r.json() == {"error": "invalid_request"} and secret not in r.text

    def boom(texts):
        raise ValueError("failed on " + texts[0])
    with client(boom) as c:                      # a scorer that fails its own self-check never becomes ready
        assert c.get("/readyz").status_code == 503
    calls = {"n": 0}

    def flaky(texts):
        calls["n"] += 1
        if calls["n"] > 1:
            raise ValueError("failed on " + texts[0])
        return [Scored(0.1, 1, False) for _ in texts]
    with client(flaky) as c:
        r = c.post("/v1/classify", json={"texts": [secret]}, headers=H)
        assert (r.status_code, r.json()) == (503, {"error": "scorer_failed"}) and secret not in r.text


def test_classify_refuses_a_scorer_that_returns_the_wrong_number_of_results():
    calls = {"n": 0}

    def odd(texts):
        calls["n"] += 1
        return [Scored(0.1, 1, False) for _ in texts] if calls["n"] == 1 else [Scored(0.1, 1, False)]
    with client(odd) as c:
        r = c.post("/v1/classify", json={"texts": ["a", "b"]}, headers=H)
        assert (r.status_code, r.json()) == (503, {"error": "scorer_failed"})


def test_an_unexpected_failure_is_a_plain_500():
    calls = {"n": 0}

    def strange(texts):
        calls["n"] += 1
        return [Scored(0.1, 1, False) for _ in texts] if calls["n"] == 1 else [object() for _ in texts]
    with client(strange) as c:
        r = c.post("/v1/classify", json={"texts": ["placeholder"]}, headers=H)
        assert (r.status_code, r.json()) == (500, {"error": "internal"}) and "placeholder" not in r.text


def test_guard_endpoint():
    guard = lambda text: "Safety: Unsafe\nCategories: Violent, Politically Sensitive Topics"
    with client(guard=guard) as c:
        body = {"text": "placeholder"}
        assert c.post("/v1/guard", json=body).status_code == 401 and c.post("/v1/guard", json=body, headers={"X-Internal-Key": "x" * 32}).status_code == 401
        r = c.post("/v1/guard", json=body, headers=H)
        assert r.status_code == 200 and r.json() == {"model": "g/y", "revision": "b" * 40, "result": {"verdict": "unsafe", "categories": ["violence"], "ignored": ["Politically Sensitive Topics"]}}
        assert c.post("/v1/guard", json={"text": "x" * 6000}, headers=H).status_code == 200 and c.post("/v1/guard", json={"text": "x" * 6001}, headers=H).status_code == 422
        assert c.post("/v1/guard", json={"text": ""}, headers=H).status_code == 422 and c.post("/v1/guard", json={}, headers=H).status_code == 422
    with client(guard=lambda t: "nonsense") as c:
        r = c.post("/v1/guard", json={"text": "placeholder"}, headers=H); assert (r.status_code, r.json()["result"]) == (200, None)
    with client(guard=None) as c:
        r = c.post("/v1/guard", json={"text": "placeholder"}, headers=H); assert (r.status_code, r.json()) == (503, {"error": "guard_disabled"})
    with client(fake_scorer(default=0.99), guard=guard) as c:
        r = c.post("/v1/guard", json={"text": "placeholder"}, headers=H); assert (r.status_code, r.json()) == (503, {"error": "guard_disabled"})

    def boom(t):
        raise RuntimeError("failed on " + t)
    with client(guard=boom) as c:
        r = c.post("/v1/guard", json={"text": "placeholder"}, headers=H)
        assert (r.status_code, r.json()) == (503, {"error": "guard_failed"}) and "placeholder" not in r.text


def test_the_service_uses_the_self_check_file(tmp_path):
    f = tmp_path / "t.txt"; f.write_text("one\ntwo\nthree\n", encoding="utf-8")
    ok = lambda texts: [Scored(0.1 if t in cs.NEUTRAL_CHECKS else 0.9, 1, False) for t in texts]
    with client(ok, st=settings(selftest_file=str(f))) as c:
        assert c.get("/readyz").status_code == 200
    with client(fake_scorer(default=0.1), st=settings(selftest_file=str(f))) as c:
        assert c.get("/readyz").status_code == 503


def test_importing_the_module_loads_no_model():
    import importlib, sys
    assert "torch" not in sys.modules and "transformers" not in sys.modules
    importlib.reload(cs)
    assert callable(cs.build_app) and cs.MAX_ITEMS == 10 and cs.MAX_ITEM_CHARS == 1200 and cs.MAX_GUARD_CHARS == 6000 and cs.NEUTRAL_MAX == 0.5
    with pytest.raises(AttributeError):
        cs.nothing_here


def test_a_blank_line_in_the_self_check_file_is_not_a_toxic_line(tmp_path):
    f = tmp_path / "t.txt"
    f.write_text("one\n\ntwo\n   \nthree\n", encoding="utf-8")
    low_on_blank = lambda texts: [Scored(0.1 if (t in cs.NEUTRAL_CHECKS or not t.strip()) else 0.9, 1, False) for t in texts]
    assert self_check(low_on_blank, str(f)) is True


def test_the_self_check_needs_one_answer_per_toxic_line(tmp_path):
    f = tmp_path / "t.txt"
    f.write_text("one\ntwo\nthree\n", encoding="utf-8")
    calls = {"n": 0}

    def short(texts):
        calls["n"] += 1
        return [Scored(0.1, 1, False) for _ in texts] if calls["n"] == 1 else [Scored(0.9, 1, False)]
    assert self_check(short, str(f)) is False
    calls["n"] = 0

    def long(texts):
        calls["n"] += 1
        return [Scored(0.1, 1, False) for _ in texts] if calls["n"] == 1 else [Scored(0.9, 1, False)] * 4
    assert self_check(long, str(f)) is False


def test_the_service_is_not_ready_before_its_self_check_has_run():
    app = create_app(fake_scorer(), None, settings())
    c = TestClient(app, raise_server_exceptions=False)          # no "with": start-up has not run
    assert c.get("/readyz").status_code == 503
    assert c.post("/v1/classify", json={"texts": ["hello"]}, headers=H).json() == {"error": "not_ready"}


def test_build_app_wires_both_models_and_the_settings(monkeypatch):
    env = {"INTERNAL_KEY": KEY, "MODEL_REVISION": REV, "GUARD_REVISION": "b" * 40}
    for k, v in env.items():
        monkeypatch.setenv(k, v)
    seen = {}
    monkeypatch.setattr(cs, "load_scorer", lambda st: seen.setdefault("scorer", fake_scorer()))
    monkeypatch.setattr(cs, "load_guard", lambda st: seen.setdefault("guard", lambda t: "Safety: Safe\nCategories: None"))
    with TestClient(cs.build_app(), raise_server_exceptions=False) as c:
        assert c.get("/readyz").status_code == 200
        r = c.post("/v1/guard", json={"text": "hello"}, headers=H)
        assert r.status_code == 200 and r.json()["result"]["verdict"] == "safe"
        assert c.post("/v1/classify", json={"texts": ["hello"]}, headers=H).json()["revision"] == REV
    assert set(seen) == {"scorer", "guard"}
    monkeypatch.delenv("INTERNAL_KEY")
    with pytest.raises(ValueError):
        cs.build_app()
    monkeypatch.setenv("INTERNAL_KEY", KEY)
    monkeypatch.setattr(cs, "load_scorer", lambda st: fake_scorer())
    with pytest.raises(AttributeError):
        cs.__getattr__("other")
    assert isinstance(cs.__getattr__("app").router, object)


# ───────────── review fixes: bounded work (M11) and a readiness that checks the key (M12) ─────────────
def test_the_work_limits_are_settings_with_safe_defaults():
    s = settings()
    assert (s.max_inflight, s.max_waiting) == (3, 4)
    for bad in (dict(max_inflight=0), dict(max_inflight=17), dict(max_waiting=-1), dict(max_waiting=65), dict(queue_wait_s=-0.1), dict(queue_wait_s=6)):
        with pytest.raises(ValueError):
            settings(**bad).check()
    env = {"INTERNAL_KEY": KEY, "MODEL_REVISION": REV, "GUARD_REVISION": "b" * 40, "MAX_INFLIGHT": "2", "MAX_WAITING": "0"}
    got = Settings.from_env(env)
    assert (got.max_inflight, got.max_waiting) == (2, 0)


def test_the_gate_lets_in_only_as_many_calls_as_it_has_slots():
    gate = cs.Gate(max_inflight=2, max_waiting=0, wait_s=0)
    assert gate.enter() and gate.enter()
    assert not gate.enter()            # a third call is refused at once, with no wait and no queue
    gate.leave()
    assert gate.enter()                # a slot that was given back is used again
    gate.leave(); gate.leave()


def test_the_gate_lets_a_short_queue_wait_and_refuses_the_rest():
    gate = cs.Gate(max_inflight=1, max_waiting=1, wait_s=0.01)
    assert gate.enter()
    assert not gate.enter()            # it waited its 10 ms, nobody gave a slot back
    gate._waiting = 1                  # one call is already waiting: the next is refused without waiting at all
    assert not gate.enter()
    gate.leave()


def test_a_busy_service_answers_503_busy_and_does_not_call_the_model(monkeypatch):
    calls = []

    def scorer(texts):
        calls.append(texts)
        return [Scored(0.1, 7, False) for _ in texts]
    guard = lambda text: "Safety: Safe\nCategories: None"
    with client(scorer, guard) as c:
        monkeypatch.setattr(cs.Gate, "enter", lambda self: False)
        before = len(calls)
        r = c.post("/v1/classify", json={"texts": ["placeholder"]}, headers=H)
        assert (r.status_code, r.json()) == (503, {"error": "busy"}) and "placeholder" not in r.text
        r = c.post("/v1/guard", json={"text": "placeholder"}, headers=H)
        assert (r.status_code, r.json()) == (503, {"error": "busy"})
        assert len(calls) == before
        # the key is checked first: a stranger learns nothing about how busy the service is
        assert c.post("/v1/classify", json={"texts": ["placeholder"]}).json() == {"error": "unauthorised"}


def test_a_failed_call_gives_its_slot_back():
    state = {"fail": False}

    def scorer(texts):
        if state["fail"]:
            raise RuntimeError("boom")
        return [Scored(0.1, 7, False) for _ in texts]
    with client(scorer, None, settings(max_inflight=1, max_waiting=0)) as c:
        state["fail"] = True
        for _ in range(3):
            r = c.post("/v1/classify", json={"texts": ["placeholder"]}, headers=H)
            assert (r.status_code, r.json()) == (503, {"error": "scorer_failed"})      # never "busy": every failure released the one slot
        state["fail"] = False
        assert c.post("/v1/classify", json={"texts": ["placeholder"]}, headers=H).status_code == 200


def test_readyz_tells_a_wrong_key_from_no_key():
    with client() as c:
        assert c.get("/healthz").status_code == 200 and c.get("/healthz", headers={"X-Internal-Key": "x" * 32}).status_code == 200   # health stays open
        assert c.get("/readyz").status_code == 200                                          # the plain probe of an orchestrator
        assert c.get("/readyz", headers=H).status_code == 200                               # the right key
        r = c.get("/readyz", headers={"X-Internal-Key": "x" * 32}); assert (r.status_code, r.json()) == (401, {"error": "unauthorised"})
        assert c.get("/readyz", headers={"X-Internal-Key": ""}).status_code == 401
    with client(fake_scorer(default=0.99)) as c:                                            # not ready stays 503 for the right key
        assert c.get("/readyz", headers=H).status_code == 503


# ───────────── a fine-tuned model in a local folder (digest pin) ─────────────
import hashlib


def local_dir(tmp_path, data=b"placeholder weights, not a real model"):
    d = tmp_path / "model-v1"
    d.mkdir()
    (d / "model.safetensors").write_bytes(data)
    return d


def test_is_local_model_only_for_absolute_paths():
    assert cs.is_local_model("/models/model-v1") and cs.is_local_model("/")
    for hub in ("textdetox/xlmr-large-toxicity-classifier-v2", "m/x", "model-v1", "./model-v1", "../x", ""):
        assert not cs.is_local_model(hub)


def test_local_model_pin_is_the_first_40_hex_of_the_sha256(tmp_path):
    d = local_dir(tmp_path)
    expect = hashlib.sha256(b"placeholder weights, not a real model").hexdigest()[:40]
    assert cs.local_model_pin(str(d)) == expect and len(expect) == 40
    settings(model_id=str(d), model_revision=expect).check()       # a pin of this shape passes the same settings check as a commit hash


def test_local_model_pin_reads_big_files_in_pieces(tmp_path):
    data = b"x" * ((1 << 20) * 2 + 17)
    d = local_dir(tmp_path, data)
    assert cs.local_model_pin(str(d)) == hashlib.sha256(data).hexdigest()[:40]


def test_verify_local_model_accepts_the_right_digest_and_refuses_everything_else(tmp_path):
    d = local_dir(tmp_path)
    pin = cs.local_model_pin(str(d))
    cs.verify_local_model(str(d), pin)
    with pytest.raises(RuntimeError, match="does not match"):
        cs.verify_local_model(str(d), "0" * 40)
    with pytest.raises(RuntimeError, match="does not match"):
        cs.verify_local_model(str(d), pin[:-1] + ("0" if pin[-1] != "0" else "1"))
    (d / "model.safetensors").write_bytes(b"tampered")
    with pytest.raises(RuntimeError, match="does not match"):
        cs.verify_local_model(str(d), pin)
    with pytest.raises(RuntimeError, match="not a folder"):
        cs.verify_local_model(str(tmp_path / "missing"), pin)
    empty = tmp_path / "empty"
    empty.mkdir()
    with pytest.raises(RuntimeError, match="no model.safetensors"):
        cs.verify_local_model(str(empty), pin)


def test_load_scorer_checks_the_digest_before_it_loads_anything(tmp_path):
    d = local_dir(tmp_path)
    st = settings(model_id=str(d), model_revision="0" * 40)
    with pytest.raises(RuntimeError, match="does not match"):      # raised before torch or transformers are imported (this test needs neither)
        cs.load_scorer(st)


def test_the_answer_names_a_local_model_without_its_path(tmp_path):
    d = local_dir(tmp_path)
    st = settings(model_id=str(d), model_revision=cs.local_model_pin(str(d)))
    assert st.model_label == "local:model-v1" and str(tmp_path) not in st.model_label
    assert settings().model_label == "m/x"                         # a hub id is sent back unchanged
    with client(st=st) as c:
        r = c.post("/v1/classify", json={"texts": ["hello"]}, headers=H)
    assert r.status_code == 200 and r.json()["model"] == "local:model-v1" and r.json()["revision"] == st.model_revision
    assert str(tmp_path) not in r.text
