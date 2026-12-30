"""add_base_logits.py - writes train.base.jsonl: every training row with the BASE model's two logits (for the distillation term of train.py). Rows that already
carry `base_logits` (round 1) are kept; the others are scored (hub id + pinned revision, offline). Also writes val_all.jsonl (round-2 val + any extra val files).
Prints counts only. Usage: python add_base_logits.py --data DIR [--extra-val FILE...]"""
from __future__ import annotations

import argparse
import json
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import tm_infer  # noqa: E402


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", required=True)
    ap.add_argument("--extra-val", nargs="*", default=[])
    a = ap.parse_args()
    rows = [json.loads(x) for x in open(os.path.join(a.data, "train.jsonl"), encoding="utf-8")]
    need = [r for r in rows if "base_logits" not in r]
    print("rows", len(rows), "need base logits", len(need), flush=True)
    if need:
        tok, model = tm_infer.load()
        dev = tm_infer.pick_device()
        t0 = time.time()
        step = 4096
        for s in range(0, len(need), step):
            part = need[s:s + step]
            lg = tm_infer.score(model, tok, [r["text"] for r in part], device=dev, batch_size=64, return_logits=True)
            for r, l in zip(part, lg):
                r["base_logits"] = [round(x, 4) for x in l]
            print(json.dumps({"scored": s + len(part), "of": len(need), "sec": round(time.time() - t0)}), flush=True)
    with open(os.path.join(a.data, "train.base.jsonl"), "w", encoding="utf-8") as f:
        for r in rows:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")
    os.chmod(os.path.join(a.data, "train.base.jsonl"), 0o600)
    val = [json.loads(x) for x in open(os.path.join(a.data, "val.jsonl"), encoding="utf-8")]
    for p in a.extra_val:
        val += [json.loads(x) for x in open(p, encoding="utf-8")]
    with open(os.path.join(a.data, "val_all.jsonl"), "w", encoding="utf-8") as f:
        for r in val:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")
    os.chmod(os.path.join(a.data, "val_all.jsonl"), 0o600)
    print("val rows", len(val))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
