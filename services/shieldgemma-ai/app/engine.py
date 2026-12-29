"""Inference. The model is loaded ONCE, warmed up, and run under ``torch.inference_mode()`` on a single worker thread
behind a bounded queue, so concurrent requests can never exhaust memory (they are refused with 503 + Retry-After).

!! NOT RUN in the repository's authoring environment: no GPU, no weights, no torch/transformers were available. The
!! parts marked VERIFY encode assumptions about ``transformers``' ShieldGemma 2 classes that MUST be confirmed with
!! ``scripts/contract_check.py`` on the pinned revision before this service is trusted.
"""
from __future__ import annotations

import threading
import time
from concurrent.futures import ThreadPoolExecutor
from typing import Dict, List, Protocol

from .policies import PolicyPack
from .weights import read_revision, verify_manifest


class Overloaded(Exception):
    def __init__(self, retry_after: int = 5):
        super().__init__("queue full")
        self.retry_after = retry_after


class NotReady(Exception):
    pass


class Engine(Protocol):
    name: str
    revision: str

    @property
    def ready(self) -> bool: ...

    def classify(self, images: list, policy_keys: List[str]) -> List[Dict[str, float]]: ...


class TransformersEngine:
    """google/shieldgemma-2-4b-it via transformers (ShieldGemma2ForImageClassification)."""

    def __init__(self, model_path: str, name: str, revision: str, pack: PolicyPack, device: str, dtype: str,
                 yes_index: int, verify: bool = True):
        self.model_path = model_path
        self.name = name
        self.revision = revision or read_revision(model_path) or "unknown"
        self.pack = pack
        self.device_pref = device
        self.dtype_name = dtype
        self.yes_index = yes_index
        self.verify = verify
        self._model = None
        self._processor = None
        self._torch = None
        self._ready = False

    @property
    def ready(self) -> bool:
        return self._ready

    def load(self) -> None:
        if self.verify:
            problems = verify_manifest(self.model_path)
            if problems:
                raise RuntimeError("weights failed integrity verification: %s" % "; ".join(problems[:5]))
        import torch  # noqa: WPS433 — heavy, imported lazily so the pure modules stay testable without it
        from transformers import AutoProcessor, ShieldGemma2ForImageClassification  # VERIFY: class name on the pinned transformers

        self._torch = torch
        device = ("cuda" if torch.cuda.is_available() else "cpu") if self.device_pref == "auto" else self.device_pref
        dtype = getattr(torch, self.dtype_name) if device != "cpu" else torch.float32
        # local_files_only: HF_HUB_OFFLINE=1 / TRANSFORMERS_OFFLINE=1 are also set in the container; weights come from the volume only.
        self._processor = AutoProcessor.from_pretrained(self.model_path, local_files_only=True)
        self._model = ShieldGemma2ForImageClassification.from_pretrained(
            self.model_path, torch_dtype=dtype, local_files_only=True).to(device).eval()
        self._device = device
        self._warmup()
        self._ready = True

    def _warmup(self) -> None:
        from PIL import Image
        blank = Image.new("RGB", (256, 256), (127, 127, 127))
        self.classify([blank], self.pack.keys())

    def classify(self, images: list, policy_keys: List[str]) -> List[Dict[str, float]]:
        if not self._ready and self._model is None:
            raise NotReady("model not loaded")
        torch = self._torch
        with torch.inference_mode():
            # VERIFY: ShieldGemma2Processor accepts ``policies`` (subset, ordered) and ``custom_policies`` (key -> text)
            # as keyword arguments, and returns inputs for len(images) * len(policies) prompts in image-major order.
            inputs = self._processor(images=images, policies=policy_keys, custom_policies=self.pack.texts,
                                     return_tensors="pt").to(self._device)
            out = self._model(**inputs)
            probs = out.probabilities.float().cpu()          # VERIFY: shape (n_images * n_policies, 2), [Yes, No] order
        n, k = len(images), len(policy_keys)
        probs = probs.reshape(n, k, -1)
        yes = probs[:, :, self.yes_index]
        return [{policy_keys[j]: float(yes[i, j]) for j in range(k)} for i in range(n)]


class Runner:
    """One worker thread + a bounded count of waiting requests."""

    def __init__(self, engine: Engine, max_queue: int, timeout_s: int):
        self.engine = engine
        self.max_queue = max_queue
        self.timeout_s = timeout_s
        self._pool = ThreadPoolExecutor(max_workers=1, thread_name_prefix="sg2")
        self._lock = threading.Lock()
        self._pending = 0

    @property
    def depth(self) -> int:
        return self._pending

    def classify(self, images: list, policy_keys: List[str]):
        if not self.engine.ready:
            raise NotReady("model not ready")
        with self._lock:
            if self._pending >= self.max_queue:
                raise Overloaded(retry_after=5)
            self._pending += 1
        started = time.monotonic()
        try:
            fut = self._pool.submit(self.engine.classify, images, policy_keys)
            result = fut.result(timeout=self.timeout_s)
        finally:
            with self._lock:
                self._pending -= 1
        return result, int((time.monotonic() - started) * 1000)

    def shutdown(self) -> None:
        self._pool.shutdown(wait=True, cancel_futures=False)
