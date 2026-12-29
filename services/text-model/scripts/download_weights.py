"""One-off job: download the two PINNED model revisions into HF_HOME (a volume). Needs the internet; the runtime does not.
Run only after the owner says yes (weights are about 2.2 GB and 1.2 GB). Never prints text, tokens or keys."""
import os
import re
import sys

from huggingface_hub import snapshot_download

PAIRS = (("MODEL_ID", "textdetox/xlmr-large-toxicity-classifier-v2", "MODEL_REVISION"),
         ("GUARD_ID", "Qwen/Qwen3Guard-Gen-0.6B", "GUARD_REVISION"))

for id_var, default_id, rev_var in PAIRS:
    repo, rev = os.environ.get(id_var, default_id), os.environ.get(rev_var, "")
    if not re.fullmatch(r"[0-9a-f]{40}", rev):
        sys.exit(f"{rev_var} must be a full 40-character commit hash")
    path = snapshot_download(repo_id=repo, revision=rev)
    print(f"ok {repo}@{rev[:8]} -> {os.path.basename(path)}")
