"""Versioned policy packs (spec §3.1: policy text lives in configuration, never in handlers).

``policy_hash`` is a digest of the exact policy texts; it is returned with every response so each stored score is
tied to the wording that produced it. Changing any word changes the hash and invalidates cached scores.
"""
from __future__ import annotations

import hashlib
import json
import os
from dataclasses import dataclass
from typing import Dict, List

REQUIRED_POLICIES = ("sexually_explicit", "dangerous_content", "violence_gore")


class PolicyError(Exception):
    pass


@dataclass(frozen=True)
class PolicyPack:
    name: str
    version: int
    texts: Dict[str, str]
    policy_hash: str

    def keys(self) -> List[str]:
        return list(REQUIRED_POLICIES)


def compute_hash(texts: Dict[str, str]) -> str:
    canonical = json.dumps({k: texts[k] for k in sorted(texts)}, ensure_ascii=False, separators=(",", ":"), sort_keys=True)
    return "sha256:" + hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def load_pack(directory: str, name: str) -> PolicyPack:
    if not name or "/" in name or "\\" in name or ".." in name:
        raise PolicyError("invalid policy pack name")
    path = os.path.join(directory, name + ".json")
    try:
        with open(path, "r", encoding="utf-8") as fh:
            raw = json.load(fh)
    except FileNotFoundError:
        raise PolicyError("policy pack not found: %s" % name)
    except ValueError as exc:
        raise PolicyError("policy pack is not valid JSON: %s" % exc)
    texts = raw.get("policies")
    if not isinstance(texts, dict):
        raise PolicyError("policy pack has no 'policies' object")
    for key in REQUIRED_POLICIES:
        value = texts.get(key)
        if not isinstance(value, str) or not value.strip():
            raise PolicyError("policy pack is missing text for '%s'" % key)
    extra = set(texts) - set(REQUIRED_POLICIES)
    if extra:
        raise PolicyError("unknown policies in pack: %s" % sorted(extra))
    clean = {k: texts[k] for k in REQUIRED_POLICIES}
    return PolicyPack(name=str(raw.get("pack", name)), version=int(raw.get("version", 1)), texts=clean, policy_hash=compute_hash(clean))
