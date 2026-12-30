"""evaluate.py - scores the frozen test, validation and hard-negative sets (and the neutral self-check sentences) with ONE model and writes the
probabilities to a json file (ids only, no text). report.py turns two of these files (base and fine-tuned) into the results table.
Prints counts only. Usage: python evaluate.py --model base|/path/to/model-dir --data DIR --extra FILE_OF_SORANI_SENTENCES --out scores.json"""
from __future__ import annotations

import argparse
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import tm_infer  # noqa: E402
from classify_service import NEUTRAL_CHECKS  # noqa: E402


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", required=True)
    ap.add_argument("--data", required=True)
    ap.add_argument("--extra", default=None, help="a text file, one harmless Sorani sentence per line")
    ap.add_argument("--out", required=True)
    a = ap.parse_args()
    tok, model = tm_infer.load() if a.model == "base" else tm_infer.load(a.model, None)
    dev = tm_infer.pick_device()
    res = {"model": "base" if a.model == "base" else os.path.basename(a.model.rstrip("/"))}
    for split in ("test", "hardneg", "val"):
        rows = [json.loads(x) for x in open(os.path.join(a.data, split + ".jsonl"), encoding="utf-8")]
        p = tm_infer.score(model, tok, [r["text"] for r in rows], device=dev)
        res[split] = [{"id": r["id"], "lang": r["lang"], "kind": r["kind"], "label": r["label"], "p": round(x, 6)} for r, x in zip(rows, p)]
        print(split, len(rows), flush=True)
    res["neutral_checks"] = [round(x, 6) for x in tm_infer.score(model, tok, list(NEUTRAL_CHECKS), device=dev)]
    if a.extra:
        lines = [x.strip() for x in open(a.extra, encoding="utf-8") if x.strip()]
        res["sorani_harmless"] = [round(x, 6) for x in tm_infer.score(model, tok, lines, device=dev)]
    with open(a.out, "w") as f:
        json.dump(res, f)
    os.chmod(a.out, 0o600)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
