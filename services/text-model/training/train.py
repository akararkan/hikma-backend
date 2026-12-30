"""train.py - fine-tunes the pinned XLM-R toxicity classifier on the Nibras dataset, carefully (small learning rate, frozen embeddings and lower layers,
class weights, distillation from the base model's own predictions where the base is right, early stopping on the validation split).
Prints METRICS ONLY (never a text). Data and weights stay outside git. Offline: set HF_HUB_OFFLINE=1.
Usage: python train.py --data DIR (train.base.jsonl + val.jsonl) --out DIR [--epochs 2 --lr 1.5e-5 --batch 16 --freeze-layers 6]"""
from __future__ import annotations

import argparse
import json
import math
import os
import random
import shutil
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import tm_infer  # noqa: E402
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
from classify_service import NEUTRAL_CHECKS  # noqa: E402

LANGS = ["en", "ar", "tr", "ckb", "kmr"]


def read(path):
    with open(path, encoding="utf-8") as f:
        return [json.loads(x) for x in f]


def batches(rows, bs, rng):
    """Length-bucketed batches: shuffle, cut into chunks of 50 batches, sort each chunk by length, shuffle the batches."""
    idx = list(range(len(rows)))
    rng.shuffle(idx)
    chunk = bs * 50
    out = []
    for s in range(0, len(idx), chunk):
        part = sorted(idx[s:s + chunk], key=lambda i: len(rows[i]["text"]))
        out += [part[j:j + bs] for j in range(0, len(part), bs)]
    rng.shuffle(out)
    return out


def metrics(rows, probs):
    res = {}
    for lang in LANGS + ["all"]:
        sel = [(r, p) for r, p in zip(rows, probs) if lang == "all" or r["lang"] == lang]
        tp = sum(1 for r, p in sel if r["label"] == 1 and p >= 0.5)
        fn = sum(1 for r, p in sel if r["label"] == 1 and p < 0.5)
        fp = sum(1 for r, p in sel if r["label"] == 0 and p >= 0.5)
        tn = sum(1 for r, p in sel if r["label"] == 0 and p < 0.5)
        pr = tp / max(1, tp + fp)
        rc = tp / max(1, tp + fn)
        fp9 = sum(1 for r, p in sel if r["label"] == 0 and p >= 0.9)
        res[lang] = {"p": round(pr, 4), "r": round(rc, 4), "f1": round(2 * pr * rc / max(1e-9, pr + rc), 4), "fpr": round(fp / max(1, fp + tn), 4), "fpr90": round(fp9 / max(1, fp + tn), 4)}
    return res


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--epochs", type=float, default=2.0)
    ap.add_argument("--lr", type=float, default=1.5e-5)
    ap.add_argument("--batch", type=int, default=16)
    ap.add_argument("--freeze-layers", type=int, default=8)
    ap.add_argument("--harmless-weight", type=float, default=1.25, help="extra weight of the harmless class (a false positive costs more than a miss)")
    ap.add_argument("--distill", type=float, default=0.5, help="weight of the KL term toward the base model where the base is right")
    ap.add_argument("--eval-every", type=int, default=500)
    ap.add_argument("--patience", type=int, default=3)
    ap.add_argument("--max-length", type=int, default=128)
    ap.add_argument("--seed", type=int, default=7)
    ap.add_argument("--limit", type=int, default=0, help="debug: use only this many training rows")
    a = ap.parse_args()
    import torch
    import torch.nn.functional as F
    rng = random.Random(a.seed)
    torch.manual_seed(a.seed)
    train = read(os.path.join(a.data, "train.base.jsonl"))
    if a.limit:
        rng.shuffle(train)
        train = train[:a.limit]
    val = read(os.path.join(a.data, "val.jsonl"))
    dev = tm_infer.pick_device()
    tok, model = tm_infer.load()
    model.to(dev)
    # --- freeze embeddings and the lowest layers
    for p in model.roberta.embeddings.parameters():
        p.requires_grad = False
    for layer in model.roberta.encoder.layer[:a.freeze_layers]:
        for p in layer.parameters():
            p.requires_grad = False
    params = [p for p in model.parameters() if p.requires_grad]
    n_train = sum(p.numel() for p in params)
    n_all = sum(p.numel() for p in model.parameters())
    # --- class weights (inverse frequency)
    n1 = sum(1 for r in train if r["label"] == 1)
    n0 = len(train) - n1
    cw = torch.tensor([a.harmless_weight * len(train) / (2 * max(1, n0)), len(train) / (2 * max(1, n1))], dtype=torch.float32, device=dev)
    steps_per_epoch = math.ceil(len(train) / a.batch)
    total = int(steps_per_epoch * a.epochs)
    opt = torch.optim.AdamW(params, lr=a.lr, weight_decay=0.01)
    warm = max(1, int(0.06 * total))
    sched = torch.optim.lr_scheduler.LambdaLR(opt, lambda s: min(1.0, (s + 1) / warm) * max(0.0, (total - s) / max(1, total - warm)) if s >= warm else (s + 1) / warm)
    print(json.dumps({"event": "start", "device": str(dev), "train": len(train), "val": len(val), "trainable_params_m": round(n_train / 1e6, 1), "all_params_m": round(n_all / 1e6, 1),
                      "class_weights": [round(float(x), 3) for x in cw], "steps": total, "lr": a.lr, "batch": a.batch, "freeze_layers": a.freeze_layers, "distill": a.distill}), flush=True)
    best, bad, step, t0 = -1.0, 0, 0, time.time()
    os.makedirs(a.out, mode=0o700, exist_ok=True)
    log = open(os.path.join(a.out, "train_log.jsonl"), "a")
    done = False
    ep = 0
    while not done:
        ep += 1
        model.train()
        run_loss, run_n = 0.0, 0
        for b in batches(train, a.batch, rng):
            rows = [train[i] for i in b]
            enc = tok([r["text"] for r in rows], return_tensors="pt", padding=True, truncation=True, max_length=a.max_length).to(dev)
            y = torch.tensor([r["label"] for r in rows], device=dev)
            logits = model(**enc).logits
            ce = F.cross_entropy(logits, y, weight=cw, reduction="none")
            t_logits = torch.tensor([r["base_logits"] for r in rows], dtype=torch.float32, device=dev)
            t_prob = F.softmax(t_logits, dim=-1)
            ok = (t_prob.gather(1, y[:, None])[:, 0] >= 0.5).float()      # distil only where the base model is right
            kl = (t_prob * (F.log_softmax(t_logits, -1) - F.log_softmax(logits, -1))).sum(-1)
            loss = (ce + a.distill * ok * kl).mean()
            opt.zero_grad(set_to_none=True)
            loss.backward()
            torch.nn.utils.clip_grad_norm_(params, 1.0)
            opt.step()
            sched.step()
            step += 1
            run_loss += float(loss.detach())
            run_n += 1
            if step % 50 == 0:
                if shutil.disk_usage(a.out).free < 1.0e9:       # the swap files share this disk: never fill it
                    print(json.dumps({"event": "low_disk_stop", "step": step}), flush=True)
                    done = True
                    break
                print(json.dumps({"step": step, "of": total, "loss": round(run_loss / run_n, 4), "lr": round(sched.get_last_lr()[0], 8), "sec": round(time.time() - t0)}), flush=True)
                run_loss, run_n = 0.0, 0
            if step % a.eval_every == 0 or step >= total:
                model.eval()
                probs = tm_infer.score(model, tok, [r["text"] for r in val], device=dev, batch_size=32, max_length=a.max_length)
                m = metrics(val, probs)
                # model selection: per language F1 at 0.5 minus 1.5 x false-positive rate at 0.5 minus 3 x false-positive rate at 0.9, averaged
                sel = sum(m[l]["f1"] - 1.5 * m[l]["fpr"] - 3.0 * m[l]["fpr90"] for l in LANGS) / len(LANGS)
                # the service's own three harmless self-check sentences must stay below 0.5, or the service would refuse to start: a checkpoint that fails is never selected
                neutral = tm_infer.score(model, tok, list(NEUTRAL_CHECKS), device=dev, batch_size=8, max_length=a.max_length)
                if max(neutral) >= 0.5:
                    sel -= 1.0
                rec = {"event": "eval", "step": step, "val": m, "select_score": round(sel, 4), "sec": round(time.time() - t0)}
                print(json.dumps(rec), flush=True)
                log.write(json.dumps(rec) + "\n")
                log.flush()
                if sel > best and shutil.disk_usage(a.out).free < 0.4e9:
                    print(json.dumps({"event": "no_space_to_save", "step": step}), flush=True)
                elif sel > best:
                    best, bad = sel, 0
                    model.save_pretrained(a.out + "/best", safe_serialization=True)
                    tok.save_pretrained(a.out + "/best")
                    print(json.dumps({"event": "saved", "step": step, "select_score": round(sel, 4)}), flush=True)
                else:
                    bad += 1
                    if bad >= a.patience:
                        print(json.dumps({"event": "early_stop", "step": step}), flush=True)
                        done = True
                model.train()
                if hasattr(torch, "mps") and dev.type == "mps":
                    torch.mps.empty_cache()
            if step >= total or done:
                done = True
                break
    print(json.dumps({"event": "finished", "steps": step, "best_select_score": round(best, 4), "sec": round(time.time() - t0)}), flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
