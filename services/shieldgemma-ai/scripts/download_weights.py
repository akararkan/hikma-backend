"""INIT JOB ONLY (compose profile `init`). The ONLY place HF_TOKEN exists and the ONLY step with internet access.

Downloads google/shieldgemma-2-4b-it at an EXACT pinned commit into the weights volume, then writes SHA256SUMS and
.revision so the runtime container (read-only volume, no egress, no token) can verify integrity at startup.

The Gemma licence must have been accepted on the model page by the account that owns HF_TOKEN, and the Gemma Terms of
Use / Prohibited Use Policy reviewed by the owner (and counsel) — see docs/moderation/SHIELDGEMMA2.md §Licence.

    HF_TOKEN=... SG2_REVISION=<40-hex commit> python scripts/download_weights.py
"""
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
from app.weights import write_manifest  # noqa: E402


def main() -> int:
    token = os.environ.get("HF_TOKEN", "")
    revision = os.environ.get("SG2_REVISION", "")
    target = os.environ.get("MODEL_PATH", "/models/shieldgemma2")
    repo = os.environ.get("MODEL_NAME", "google/shieldgemma-2-4b-it")
    if not token:
        print("HF_TOKEN is required (and must belong to an account that accepted the Gemma licence)", file=sys.stderr)
        return 2
    if not re.fullmatch(r"[0-9a-f]{40}", revision):
        print("SG2_REVISION must be an exact 40-hex commit hash — a branch name or tag is NOT a pin", file=sys.stderr)
        return 2
    from huggingface_hub import snapshot_download   # only the init image installs this

    snapshot_download(repo_id=repo, revision=revision, local_dir=target, token=token,
                      allow_patterns=["*.json", "*.safetensors", "*.model", "*.txt", "tokenizer*", "*.jinja"])
    write_manifest(target, revision)
    print("installed %s @ %s into %s (manifest written; the token is not stored anywhere in the volume)" % (repo, revision, target))
    return 0


if __name__ == "__main__":
    sys.exit(main())
