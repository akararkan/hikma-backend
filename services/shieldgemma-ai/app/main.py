"""FastAPI surface (spec §3.1): GET /health/, GET /health/model, POST /v1/classify. Internal network only, behind an
API key. No interactive docs, no URL input, no outbound network, no image content or secrets in logs."""
from __future__ import annotations

import hmac
import json
import logging
import sys
import threading
import time
import uuid
from typing import Optional

from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse, PlainTextResponse

from .config import Settings
from .engine import Engine, NotReady, Overloaded, Runner, TransformersEngine
from .imaging import ImageRejected, decode_all
from .policies import PolicyError, PolicyPack, load_pack

log = logging.getLogger("shieldgemma")


def _configure_logging() -> None:
    handler = logging.StreamHandler(sys.stdout)
    handler.setFormatter(logging.Formatter('{"ts":"%(asctime)s","level":"%(levelname)s","msg":%(message)s}'))
    log.handlers[:] = [handler]
    log.setLevel(logging.INFO)
    log.propagate = False


def _event(**fields) -> str:
    return json.dumps(fields, separators=(",", ":"))


class Metrics:
    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.requests = 0
        self.errors = {}
        self.latency_sum_ms = 0
        self.latency_count = 0

    def ok(self, ms: int) -> None:
        with self.lock:
            self.requests += 1
            self.latency_sum_ms += ms
            self.latency_count += 1

    def err(self, code: str) -> None:
        with self.lock:
            self.errors[code] = self.errors.get(code, 0) + 1

    def render(self, depth: int, ready: bool) -> str:
        with self.lock:
            lines = ["shieldgemma_requests_total %d" % self.requests,
                     "shieldgemma_latency_ms_sum %d" % self.latency_sum_ms,
                     "shieldgemma_latency_ms_count %d" % self.latency_count,
                     "shieldgemma_queue_depth %d" % depth,
                     "shieldgemma_model_ready %d" % (1 if ready else 0)]
            for code, n in sorted(self.errors.items()):
                lines.append('shieldgemma_errors_total{code="%s"} %d' % (code, n))
        try:   # GPU memory when available (best effort)
            import torch
            if torch.cuda.is_available():
                lines.append("shieldgemma_gpu_memory_allocated_bytes %d" % torch.cuda.memory_allocated())
        except Exception:
            pass
        return "\n".join(lines) + "\n"


def create_app(settings: Optional[Settings] = None, engine: Optional[Engine] = None, pack: Optional[PolicyPack] = None) -> FastAPI:
    _configure_logging()
    cfg = settings or Settings.from_env()
    if not cfg.api_key and not cfg.allow_no_key:
        raise SystemExit("SHIELDGEMMA_API_KEY is required (set SG2_ALLOW_NO_KEY=1 only for local development)")
    policy_pack = pack or load_pack(cfg.policy_pack_dir, cfg.policy_pack)

    # Interactive docs would expose the schema on an internal service for no benefit.
    app = FastAPI(title="shieldgemma-ai", docs_url=None, redoc_url=None, openapi_url=None)
    state = {"engine": engine, "runner": None, "load_error": None}
    metrics = Metrics()

    def _load() -> None:
        try:
            eng = state["engine"] or TransformersEngine(cfg.model_path, cfg.model_name, cfg.model_revision, policy_pack,
                                                       cfg.device, cfg.dtype, cfg.yes_index, cfg.verify_manifest)
            if hasattr(eng, "load") and not eng.ready:
                eng.load()
            state["engine"] = eng
            state["runner"] = Runner(eng, cfg.max_queue, cfg.request_timeout_s)
            log.info(_event(event="model_ready", model=eng.name, revision=eng.revision, policy_hash=policy_pack.policy_hash))
        except Exception as exc:   # the process stays up and reports not-ready; the orchestrator's health check decides
            state["load_error"] = str(exc)
            log.error(_event(event="model_load_failed", error=str(exc)))

    @app.on_event("startup")
    def _startup() -> None:
        threading.Thread(target=_load, name="sg2-load", daemon=True).start()

    @app.on_event("shutdown")
    def _shutdown() -> None:
        runner = state["runner"]
        if runner is not None:
            runner.shutdown()   # drain in-flight work (SIGTERM → uvicorn graceful shutdown → here)

    def _authorized(request: Request) -> bool:
        if cfg.allow_no_key and not cfg.api_key:
            return True
        supplied = request.headers.get("x-api-key", "")
        return hmac.compare_digest(supplied.encode("utf-8"), cfg.api_key.encode("utf-8"))

    def _model_info() -> dict:
        eng = state["engine"]
        return {"name": cfg.model_name, "revision": getattr(eng, "revision", cfg.model_revision or "unknown"),
                "policy_hash": policy_pack.policy_hash, "policy_pack": policy_pack.name}

    @app.get("/health/")
    def health() -> dict:
        return {"status": "ok"}

    @app.get("/health/model")
    def health_model():
        eng = state["engine"]
        if eng is None or not eng.ready:
            return JSONResponse({"ready": False, "error": state["load_error"] or "loading"}, status_code=503)
        return {"ready": True, "model": _model_info()}

    @app.get("/metrics")
    def prom(request: Request):
        if not _authorized(request):
            return JSONResponse({"detail": "unauthorized"}, status_code=401)
        runner = state["runner"]
        eng = state["engine"]
        return PlainTextResponse(metrics.render(runner.depth if runner else 0, bool(eng and eng.ready)))

    @app.post("/v1/classify")
    async def classify(request: Request):
        rid = request.headers.get("x-request-id") or uuid.uuid4().hex[:12]
        if not _authorized(request):
            metrics.err("unauthorized")
            return JSONResponse({"detail": "unauthorized"}, status_code=401)

        # Body cap enforced while reading — a lying Content-Length cannot make us buffer more.
        declared = request.headers.get("content-length")
        if declared and declared.isdigit() and int(declared) > cfg.max_body_bytes:
            metrics.err("body_too_large")
            return JSONResponse({"detail": "body too large", "code": "BODY_TOO_LARGE"}, status_code=413)
        chunks, total = [], 0
        async for chunk in request.stream():
            total += len(chunk)
            if total > cfg.max_body_bytes:
                metrics.err("body_too_large")
                return JSONResponse({"detail": "body too large", "code": "BODY_TOO_LARGE"}, status_code=413)
            chunks.append(chunk)
        try:
            body = json.loads(b"".join(chunks) or b"{}")
        except ValueError:
            metrics.err("bad_json")
            return JSONResponse({"detail": "invalid JSON", "code": "BAD_JSON"}, status_code=400)
        if not isinstance(body, dict):
            return JSONResponse({"detail": "expected an object", "code": "BAD_JSON"}, status_code=400)

        policies = body.get("policies") or policy_pack.keys()
        if not isinstance(policies, list) or not policies or any(p not in policy_pack.texts for p in policies) or len(set(policies)) != len(policies):
            metrics.err("bad_policies")
            return JSONResponse({"detail": "unknown or duplicate policy", "code": "BAD_POLICIES"}, status_code=422)

        try:
            images, _ = decode_all(body.get("images"), cfg.max_images, cfg.max_body_bytes, cfg.max_pixels, cfg.min_side)
        except ImageRejected as exc:
            metrics.err(exc.code.lower())
            return JSONResponse({"detail": str(exc), "code": exc.code}, status_code=exc.status)

        runner = state["runner"]
        if runner is None:
            metrics.err("not_ready")
            return JSONResponse({"detail": "model not ready"}, status_code=503, headers={"Retry-After": "15"})
        try:
            import anyio
            scores, elapsed = await anyio.to_thread.run_sync(runner.classify, images, policies)
        except Overloaded as exc:
            metrics.err("overloaded")
            return JSONResponse({"detail": "overloaded"}, status_code=503, headers={"Retry-After": str(exc.retry_after)})
        except NotReady:
            metrics.err("not_ready")
            return JSONResponse({"detail": "model not ready"}, status_code=503, headers={"Retry-After": "15"})
        except MemoryError:
            metrics.err("oom")
            return JSONResponse({"detail": "out of memory (retryable)"}, status_code=503, headers={"Retry-After": "30"})
        except Exception as exc:
            name = exc.__class__.__name__
            metrics.err("inference_error")
            log.error(_event(event="inference_error", request=rid, error=name))
            retryable = "out of memory" in str(exc).lower() or name in ("OutOfMemoryError", "TimeoutError")
            return JSONResponse({"detail": "inference failed"}, status_code=503 if retryable else 500,
                                headers={"Retry-After": "30"} if retryable else None)

        metrics.ok(elapsed)
        log.info(_event(event="classified", request=rid, images=len(images), ms=elapsed, queue=runner.depth))
        return {"results": [{"scores": {k: round(v, 5) for k, v in r.items()}} for r in scores],
                "model": _model_info(), "processing_time_ms": elapsed}

    return app


def app_from_env() -> FastAPI:   # uvicorn app.main:app_from_env --factory
    return create_app()
