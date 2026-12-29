"""Environment-driven configuration. Nothing here reads a secret except the API key, which is never logged."""
from __future__ import annotations

import os
from dataclasses import dataclass


def _int(name: str, default: int) -> int:
    try:
        return int(os.environ.get(name, default))
    except ValueError:
        raise SystemExit("%s must be an integer" % name)


@dataclass(frozen=True)
class Settings:
    model_path: str
    model_name: str
    model_revision: str
    policy_pack_dir: str
    policy_pack: str
    api_key: str
    max_images: int
    max_body_bytes: int
    max_pixels: int
    min_side: int
    max_queue: int
    request_timeout_s: int
    device: str
    dtype: str
    yes_index: int
    allow_no_key: bool
    verify_manifest: bool

    @staticmethod
    def from_env() -> "Settings":
        return Settings(
            model_path=os.environ.get("MODEL_PATH", "/models/shieldgemma2"),
            model_name=os.environ.get("MODEL_NAME", "google/shieldgemma-2-4b-it"),
            model_revision=os.environ.get("MODEL_REVISION", ""),
            policy_pack_dir=os.environ.get("POLICY_PACK_DIR", os.path.join(os.path.dirname(os.path.dirname(__file__)), "policies")),
            policy_pack=os.environ.get("POLICY_PACK", "default-v1"),
            api_key=os.environ.get("SHIELDGEMMA_API_KEY", ""),
            max_images=max(1, min(4, _int("MAX_IMAGES", 4))),
            max_body_bytes=_int("MAX_BODY_BYTES", 16 * 1024 * 1024),
            max_pixels=_int("MAX_PIXELS", 50_000_000),
            min_side=_int("MIN_SIDE", 8),
            max_queue=max(1, _int("MAX_QUEUE", 8)),
            request_timeout_s=_int("REQUEST_TIMEOUT_S", 60),
            device=os.environ.get("DEVICE", "auto"),
            dtype=os.environ.get("DTYPE", "bfloat16"),
            # Index of the "Yes" (policy violated) probability in the model's 2-way output. VERIFY on the pinned
            # revision with scripts/contract_check.py — it is a fact about the model, not a guess to leave unchecked.
            yes_index=_int("SG2_YES_INDEX", 0),
            allow_no_key=os.environ.get("SG2_ALLOW_NO_KEY", "") == "1",
            verify_manifest=os.environ.get("SG2_VERIFY_MANIFEST", "1") != "0",
        )
