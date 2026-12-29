"""Weight integrity (spec §3.3): the init job records SHA-256 of every file next to the pinned revision; the runtime
verifies them at startup so an unexpected change to the read-only volume is detected, not served."""
from __future__ import annotations

import hashlib
import os
from typing import Dict, List

MANIFEST = "SHA256SUMS"
REVISION_FILE = ".revision"


def hash_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def build_manifest(root: str) -> Dict[str, str]:
    out: Dict[str, str] = {}
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = sorted(d for d in dirnames if not d.startswith("."))
        for name in sorted(filenames):
            if name in (MANIFEST, REVISION_FILE) or name.startswith("."):
                continue
            full = os.path.join(dirpath, name)
            out[os.path.relpath(full, root)] = hash_file(full)
    return out


def write_manifest(root: str, revision: str) -> None:
    manifest = build_manifest(root)
    with open(os.path.join(root, MANIFEST), "w", encoding="utf-8") as fh:
        for rel in sorted(manifest):
            fh.write("%s  %s\n" % (manifest[rel], rel))
    with open(os.path.join(root, REVISION_FILE), "w", encoding="utf-8") as fh:
        fh.write(revision.strip() + "\n")


def read_revision(root: str) -> str:
    try:
        with open(os.path.join(root, REVISION_FILE), "r", encoding="utf-8") as fh:
            return fh.read().strip()
    except FileNotFoundError:
        return ""


def verify_manifest(root: str) -> List[str]:
    """Returns a list of problems (empty = intact). Missing manifest is itself a problem."""
    path = os.path.join(root, MANIFEST)
    if not os.path.exists(path):
        return ["%s is missing — weights were not installed by the init job" % MANIFEST]
    expected: Dict[str, str] = {}
    with open(path, "r", encoding="utf-8") as fh:
        for line in fh:
            line = line.rstrip("\n")
            if not line:
                continue
            digest, _, rel = line.partition("  ")
            expected[rel] = digest
    problems: List[str] = []
    actual = build_manifest(root)
    for rel, digest in expected.items():
        if rel not in actual:
            problems.append("missing file: %s" % rel)
        elif actual[rel] != digest:
            problems.append("hash mismatch: %s" % rel)
    for rel in actual:
        if rel not in expected:
            problems.append("unexpected file: %s" % rel)
    return problems
