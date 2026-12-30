"""evaluate2.py - round 2: scores every evaluation set with ONE model and writes the margins z = logit1 - logit0 (probability p = sigmoid(z); a temperature T
is then simply z / T, so it can be tried without re-scoring) to a json file: ids, languages, kinds, scripts and labels only, NEVER a text.
Sets: round-1 test and hard negatives (frozen), round-2 test2, hardneg2, greetings (frozen), the six Sorani probes, the service's NEUTRAL_CHECKS, and val_all if present.
Usage: python evaluate2.py --model base|/path/to/model-dir --r1 DIR --data2 DIR --probes FILE --out scores.json"""
from __future__ import annotations

import argparse
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import tm_infer  # noqa: E402
import translit as tl  # noqa: E402
from classify_service import NEUTRAL_CHECKS  # noqa: E402


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", required=True)
    ap.add_argument("--delta", default=None, help="a best_delta.safetensors from train2.py: scores base + these trained weights in memory (no full model file needed)")
    ap.add_argument("--r1", required=True)
    ap.add_argument("--data2", required=True)
    ap.add_argument("--probes", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--sets", default="r1_test,r1_hardneg,test2,hardneg2,greetings,val_all")
    a = ap.parse_args()
    tok, model = tm_infer.load() if a.model == "base" else tm_infer.load(a.model, None)
    if a.delta:
        from safetensors.torch import load_file
        r = model.load_state_dict(load_file(a.delta), strict=False)
        assert not r.unexpected_keys
    dev = tm_infer.pick_device()
    paths = {"r1_test": os.path.join(a.r1, "test.jsonl"), "r1_hardneg": os.path.join(a.r1, "hardneg.jsonl"), "test2": os.path.join(a.data2, "test2.jsonl"),
             "hardneg2": os.path.join(a.data2, "hardneg2.jsonl"), "greetings": os.path.join(a.data2, "greetings.jsonl"), "val_all": os.path.join(a.data2, "val_all.jsonl")}
    res = {"model": ("base" if a.model == "base" else os.path.basename(a.model.rstrip("/"))) + ("+" + os.path.basename(a.delta) if a.delta else "")}
    for name in a.sets.split(","):
        if not os.path.exists(paths[name]):
            continue
        rows = [json.loads(x) for x in open(paths[name], encoding="utf-8")]
        lg = tm_infer.score(model, tok, [r["text"] for r in rows], device=dev, return_logits=True)
        res[name] = [{"id": r["id"], "lang": r["lang"], "kind": r.get("kind", "").split("@")[0] + ("+" + r["kind"].split("+", 1)[1] if "+" in r.get("kind", "") else ""), "script": r.get("script") or tl.script_of(r["text"]), "label": r["label"],
                      "variant": r.get("variant", ""), "dialect": r.get("dialect") or (r.get("kind", "").split("+")[0].split("@")[1] if "@" in r.get("kind", "") else ""), "z": round(l[1] - l[0], 4)} for r, l in zip(rows, lg)]
        print(name, len(rows), flush=True)
    probes = [x.strip() for x in open(a.probes, encoding="utf-8") if x.strip()]
    res["probes"] = [round(l[1] - l[0], 4) for l in tm_infer.score(model, tok, probes, device=dev, return_logits=True)]
    res["neutral"] = [round(l[1] - l[0], 4) for l in tm_infer.score(model, tok, list(NEUTRAL_CHECKS), device=dev, return_logits=True)]
    with open(a.out, "w") as f:
        json.dump(res, f)
    os.chmod(a.out, 0o600)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
