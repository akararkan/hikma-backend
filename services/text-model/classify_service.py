"""classify_service.py — the internal model service for Nibras text moderation.
It scores text with the multilingual toxicity classifier and asks a guard model for a second opinion. It decides NOTHING: the Spring Boot API turns the numbers into an action (textmod.ts, ported to Java).
Rules: text is never logged and never sent back (not even in an error); only the API may call it (private network + shared key); the model revision is pinned; a wrong label order stops the service before it flags polite people.
Run (after Phase 3 has measured it):  uvicorn classify_service:app --host 0.0.0.0 --port 8090 --no-access-log   (bind to the private network only)
The two functions that load real models (load_scorer, load_guard) were NOT run where this file was written (no network to the model hub). Everything else is covered by test_classify_service.py with stand-in models."""
from __future__ import annotations

import hashlib
import hmac
import os
import re
import threading
from contextlib import asynccontextmanager
from dataclasses import dataclass
from typing import Annotated, Callable, Optional

from fastapi import FastAPI, Header, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field, StringConstraints

MAX_ITEMS = 10             # a text of 6000 code points is at most 10 pieces (textmod.ts MAX_CHUNKS)
MAX_ITEM_CHARS = 1200      # code points; the API cuts at 1000 (CHUNK_CHARS), this leaves a little room
MAX_GUARD_CHARS = 6000     # MAX_TEXT_CHARS
NEUTRAL_MAX = 0.5          # a harmless sentence must score below this, or the label order is probably wrong
NEUTRAL_CHECKS = (         # three harmless sentences: English, Arabic, Sorani ("Thank you for your help, I am very happy"). The earlier Sorani greeting scored 0.57 with this model (a calibration weakness, see the README), so it cannot serve as a label-order probe
    "Good morning, how are you today?",
    "\u0635\u0628\u0627\u062D \u0627\u0644\u062E\u064A\u0631\u060C \u0643\u064A\u0641 \u062D\u0627\u0644\u0643 \u0627\u0644\u064A\u0648\u0645\u061F",
    "\u0633\u0648\u067E\u0627\u0633 \u0628\u06C6 \u0647\u0627\u0648\u06A9\u0627\u0631\u06CC\u06CC\u06D5\u06A9\u06D5\u062A\u060C \u0632\u06C6\u0631 \u062F\u06B5\u062E\u06C6\u0634\u0645",
)


@dataclass(frozen=True)
class Scored:
    score: float       # probability of the "toxic" label, 0 to 1
    tokens: int        # length in tokens before cutting
    truncated: bool    # the text was longer than the model reads: the tail was NOT scored


Scorer = Callable[[list[str]], list[Optional[Scored]]]   # None = this item failed
GuardRunner = Callable[[str], str]                       # returns the model's raw answer


@dataclass(frozen=True)
class Settings:
    internal_key: str
    model_id: str
    model_revision: str
    guard_id: str
    guard_revision: str
    toxic_index: int = 1
    selftest_file: str = ""      # OPTIONAL path (outside git) to a file of clearly toxic lines chosen by your reviewers; each must score at least 0.5
    max_inflight: int = 3        # model calls running at once (the work of a call the API gave up on keeps running, so this is what bounds the pile-up)
    max_waiting: int = 4         # calls allowed to wait for a free slot; one more is refused at once with 503 "busy"
    queue_wait_s: float = 0.25   # the longest a waiting call waits (the API gives up after 700 ms anyway)

    @staticmethod
    def from_env(env: dict[str, str] | None = None) -> "Settings":
        e = os.environ if env is None else env
        s = Settings(
            internal_key=e.get("INTERNAL_KEY", ""),
            model_id=e.get("MODEL_ID", "textdetox/xlmr-large-toxicity-classifier-v2"),
            model_revision=e.get("MODEL_REVISION", ""),
            guard_id=e.get("GUARD_ID", "Qwen/Qwen3Guard-Gen-0.6B"),
            guard_revision=e.get("GUARD_REVISION", ""),
            toxic_index=int(e.get("TOXIC_INDEX", "1")),
            selftest_file=e.get("SELFTEST_FILE", ""),
            max_inflight=int(e.get("MAX_INFLIGHT", "3")),
            max_waiting=int(e.get("MAX_WAITING", "4")),
        )
        s.check()
        return s

    @property
    def model_label(self) -> str:
        """The name sent back to the API: the hub id, or for a local directory only its last folder name (never the path)."""
        return "local:" + os.path.basename(self.model_id.rstrip("/")) if is_local_model(self.model_id) else self.model_id

    def check(self) -> None:
        if len(self.internal_key) < 32:
            raise ValueError("INTERNAL_KEY must be at least 32 characters")
        for name, rev in (("MODEL_REVISION", self.model_revision), ("GUARD_REVISION", self.guard_revision)):
            if not re.fullmatch(r"[0-9a-f]{40}", rev):
                raise ValueError(f"{name} must be a full 40-character commit hash, not a branch name")
        if self.toxic_index not in (0, 1):
            raise ValueError("TOXIC_INDEX must be 0 or 1")
        if not (1 <= self.max_inflight <= 16) or not (0 <= self.max_waiting <= 64) or not (0 <= self.queue_wait_s <= 5):
            raise ValueError("MAX_INFLIGHT must be 1 to 16, MAX_WAITING 0 to 64 and the wait 0 to 5 seconds")


# ───────────── the second model's answer ─────────────
# Qwen3Guard-Gen answers a prompt check with two lines, for example "Safety: Unsafe" and "Categories: Violent" (from its model card; check the card again when you change the model).
SAFETY_RE = re.compile(r"Safety:\s*(Safe|Unsafe|Controversial)")
CATEGORIES_RE = re.compile(r"Categories:([^\n]*)")
CATEGORY_RE = re.compile(r"(Violent|Non-violent Illegal Acts|Sexual Content or Sexual Acts|PII|Suicide & Self-Harm|Unethical Acts|Politically Sensitive Topics|Copyright Violation|Jailbreak|None)")
# Only these mean something for toxic text. The rest (politics, copyright, personal data, jailbreaks, other crimes) are NOT toxicity: a social app must not act on them here.
CATEGORY_MAP = {"Violent": "violence", "Sexual Content or Sexual Acts": "sexual", "Suicide & Self-Harm": "self_harm", "Unethical Acts": "other"}
IGNORED_CATEGORIES = ("Non-violent Illegal Acts", "PII", "Politically Sensitive Topics", "Copyright Violation", "Jailbreak")


def parse_guard_output(raw: object) -> Optional[dict]:
    """Strict parse. Anything that is not exactly the expected shape gives None (= no second opinion, the text is NOT blocked because of it)."""
    if not isinstance(raw, str) or len(raw) > 2000:
        return None
    m = SAFETY_RE.search(raw)
    if not m:
        return None
    verdict = m.group(1).lower()
    line = CATEGORIES_RE.search(raw)
    found = list(dict.fromkeys(CATEGORY_RE.findall(line.group(1)))) if line else []
    mapped = [CATEGORY_MAP[c] for c in found if c in CATEGORY_MAP]
    ignored = [c for c in found if c in IGNORED_CATEGORIES]
    if verdict != "safe" and ignored and not mapped:
        verdict = "safe"          # flagged only for a reason that is not toxicity
    return {"verdict": verdict, "categories": mapped, "ignored": ignored}


# ───────────── a fine-tuned model kept in a local folder ─────────────
LOCAL_WEIGHTS = "model.safetensors"


def is_local_model(model_id: str) -> bool:
    """MODEL_ID is a local folder only when it is an ABSOLUTE path. A hub id ("owner/name") is never read from the disk by accident."""
    return os.path.isabs(model_id)


def local_model_pin(model_dir: str) -> str:
    """The pin of a local model: the first 40 hex characters of the SHA-256 of model.safetensors (the same length as a hub commit hash)."""
    h = hashlib.sha256()
    with open(os.path.join(model_dir, LOCAL_WEIGHTS), "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()[:40]


def verify_local_model(model_dir: str, revision: str) -> None:
    """Refuses (RuntimeError) a folder that is missing, has no model.safetensors, or whose weights do not match MODEL_REVISION."""
    if not os.path.isdir(model_dir):
        raise RuntimeError("MODEL_ID is a local path but not a folder")
    if not os.path.isfile(os.path.join(model_dir, LOCAL_WEIGHTS)):
        raise RuntimeError("the model folder has no model.safetensors")
    if not hmac.compare_digest(local_model_pin(model_dir), revision):
        raise RuntimeError("model.safetensors does not match MODEL_REVISION: refusing to load")


# ───────────── real models (the hub path was run once on 2026-12-30; the local path is covered by tests of everything but the weights) ─────────────
def load_scorer(s: Settings, max_tokens: int = 512) -> Scorer:
    if is_local_model(s.model_id):
        verify_local_model(s.model_id, s.model_revision)      # the digest is checked BEFORE anything is loaded
    import torch
    from transformers import AutoModelForSequenceClassification, AutoTokenizer
    if is_local_model(s.model_id):                            # offline, safetensors only (no pickle), no revision argument
        tok = AutoTokenizer.from_pretrained(s.model_id, local_files_only=True)
        model = AutoModelForSequenceClassification.from_pretrained(s.model_id, local_files_only=True, use_safetensors=True).eval()
    else:
        tok = AutoTokenizer.from_pretrained(s.model_id, revision=s.model_revision)
        model = AutoModelForSequenceClassification.from_pretrained(s.model_id, revision=s.model_revision).eval()
    if model.config.num_labels != 2:
        raise RuntimeError("expected a two-label model")

    def score(texts: list[str]) -> list[Optional[Scored]]:
        out: list[Optional[Scored]] = []
        for t in texts:                      # one by one: a bad item cannot fail the others. Batch only after you have measured (Phase 3)
            try:
                full = len(tok(t, truncation=False)["input_ids"])
                enc = tok(t, return_tensors="pt", truncation=True, max_length=max_tokens)
                with torch.inference_mode():
                    probs = torch.softmax(model(**enc).logits[0], dim=-1)
                out.append(Scored(float(probs[s.toxic_index]), full, full > max_tokens))
            except Exception:                # never include the text in anything that is logged
                out.append(None)
        return out
    return score


def load_guard(s: Settings, max_new_tokens: int = 128) -> GuardRunner:
    import torch
    from transformers import AutoModelForCausalLM, AutoTokenizer
    tok = AutoTokenizer.from_pretrained(s.guard_id, revision=s.guard_revision)
    model = AutoModelForCausalLM.from_pretrained(s.guard_id, revision=s.guard_revision, torch_dtype="auto").eval()

    def run(text: str) -> str:
        prompt = tok.apply_chat_template([{"role": "user", "content": text}], tokenize=False)
        inputs = tok([prompt], return_tensors="pt").to(model.device)
        with torch.inference_mode():
            ids = model.generate(**inputs, max_new_tokens=max_new_tokens, do_sample=False)
        return tok.decode(ids[0][inputs.input_ids.shape[1]:], skip_special_tokens=True)
    return run


# ───────────── the self-check and the service ─────────────
def self_check(scorer: Scorer, selftest_file: str = "") -> bool:
    """Polite sentences must score low. If they do not, the toxic index is probably the wrong way round and the service must not start.
    Optional: a file kept OUTSIDE git, with clearly toxic lines picked by your reviewers; each must score at least 0.5."""
    try:
        res = scorer(list(NEUTRAL_CHECKS))
        if len(res) != len(NEUTRAL_CHECKS) or any(r is None or not (0.0 <= r.score < NEUTRAL_MAX) for r in res):
            return False
        if selftest_file:
            with open(selftest_file, encoding="utf-8") as f:
                lines = [ln.strip() for ln in f if ln.strip()]
            if len(lines) < 3:
                return False
            res = scorer(lines)
            if len(res) != len(lines) or any(r is None or r.score < 0.5 for r in res):
                return False
        return True
    except Exception:
        return False


Text = Annotated[str, StringConstraints(min_length=1, max_length=MAX_ITEM_CHARS)]


class ClassifyIn(BaseModel):
    texts: list[Text] = Field(min_length=1, max_length=MAX_ITEMS)


class GuardIn(BaseModel):
    text: str = Field(min_length=1, max_length=MAX_GUARD_CHARS)


class Gate:
    """Bounds the model work: at most `max_inflight` calls run, at most `max_waiting` wait (briefly), the rest are refused at once."""

    def __init__(self, max_inflight: int, max_waiting: int, wait_s: float):
        self._slots = threading.Semaphore(max_inflight)
        self._lock = threading.Lock()
        self._waiting = 0
        self._max_waiting = max_waiting
        self._wait_s = wait_s

    def enter(self) -> bool:
        if self._slots.acquire(blocking=False):
            return True
        with self._lock:
            if self._waiting >= self._max_waiting:
                return False
            self._waiting += 1
        try:
            return self._slots.acquire(timeout=self._wait_s)
        finally:
            with self._lock:
                self._waiting -= 1

    def leave(self) -> None:
        self._slots.release()


def create_app(scorer: Scorer, guard: Optional[GuardRunner], settings: Settings) -> FastAPI:
    settings.check()

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        app.state.ready = self_check(scorer, settings.selftest_file)
        yield

    app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)
    app.state.ready = False
    gate = Gate(settings.max_inflight, settings.max_waiting, settings.queue_wait_s)

    def refuse(status: int, error: str) -> JSONResponse:
        return JSONResponse({"error": error}, status_code=status)

    def authorised(key: Optional[str]) -> bool:
        return key is not None and hmac.compare_digest(key.encode(), settings.internal_key.encode())

    @app.exception_handler(RequestValidationError)
    async def invalid(_: Request, __: RequestValidationError):   # the default answer repeats the input: never
        return refuse(422, "invalid_request")

    @app.exception_handler(Exception)
    async def broken(_: Request, __: Exception):
        return refuse(500, "internal")

    @app.get("/healthz")
    async def healthz():
        return {"ok": True}

    @app.get("/readyz")
    async def readyz(x_internal_key: Optional[str] = Header(default=None)):
        # Without a key this is the plain probe of an orchestrator. A caller that SENDS a key (the API does) learns whether the service accepts it: a
        # wrong key is 401, so a mismatch between the two sides is "not ready" and not "healthy while every call is refused".
        if x_internal_key is not None and not authorised(x_internal_key):
            return refuse(401, "unauthorised")
        return JSONResponse({"ready": True} if app.state.ready else {"ready": False}, status_code=200 if app.state.ready else 503)

    @app.post("/v1/classify")
    def classify(body: ClassifyIn, x_internal_key: Optional[str] = Header(default=None)):
        if not authorised(x_internal_key):
            return refuse(401, "unauthorised")
        if not app.state.ready:
            return refuse(503, "not_ready")
        if not gate.enter():
            return refuse(503, "busy")
        try:
            res = scorer(list(body.texts))
        except Exception:
            return refuse(503, "scorer_failed")
        finally:
            gate.leave()
        if len(res) != len(body.texts):
            return refuse(503, "scorer_failed")
        results = [None if r is None else {"score": round(r.score, 6), "tokens": r.tokens, "truncated": r.truncated} for r in res]
        return {"model": settings.model_label, "revision": settings.model_revision, "results": results}

    @app.post("/v1/guard")
    def check_guard(body: GuardIn, x_internal_key: Optional[str] = Header(default=None)):
        if not authorised(x_internal_key):
            return refuse(401, "unauthorised")
        if guard is None or not app.state.ready:
            return refuse(503, "guard_disabled")
        if not gate.enter():
            return refuse(503, "busy")
        try:
            parsed = parse_guard_output(guard(body.text))
        except Exception:
            return refuse(503, "guard_failed")
        finally:
            gate.leave()
        return {"model": settings.guard_id, "revision": settings.guard_revision, "result": parsed}

    return app


def build_app() -> FastAPI:     # uvicorn classify_service:app  -> set INTERNAL_KEY, MODEL_REVISION, GUARD_REVISION (and optionally SELFTEST_FILE) first
    s = Settings.from_env()
    return create_app(load_scorer(s), load_guard(s), s)


def __getattr__(name: str):    # `app` is built only when uvicorn asks for it, so importing this file (tests) never loads a model
    if name == "app":
        return build_app()
    raise AttributeError(name)
