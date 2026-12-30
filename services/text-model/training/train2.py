"""train2.py - round 2 fine-tuning of the pinned XLM-R toxicity classifier. Same careful recipe as train.py (small learning rate, frozen embeddings and lowest
layers, class weights, distillation from the base model where the base is right, early stopping on validation, best checkpoint only, weights only), plus
  * per-language loss weights (Sorani and Kurmanji get the most attention) and per-language distillation weights (Turkish and the other languages stay close to the base)
  * a validation set from several files (val_all.jsonl), model selection that also counts false positives at 0.92
  * a disk guard: stops when the free space is under --min-free-gb, and never keeps more than the best checkpoint.
Prints METRICS ONLY (never a text). Offline: set HF_HUB_OFFLINE=1. Usage: python train2.py --data DIR --out DIR [--epochs 1.5 --lr 1.5e-5 --freeze-layers 8]"""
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
import train as t1  # noqa: E402  (read, batches)
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
from classify_service import NEUTRAL_CHECKS  # noqa: E402

LANGS = ["en", "ar", "tr", "ckb", "kmr"]


def parse_map(s: str, default: float) -> dict:
    out = {l: default for l in LANGS}
    for kv in filter(None, s.split(",")):
        k, v = kv.split("=")
        out[k] = float(v)
    return out


def metrics(rows, probs):
    res = {}
    for lang in LANGS + ["all"]:
        sel = [(r, p) for r, p in zip(rows, probs) if lang == "all" or r["lang"] == lang]
        if not sel:
            continue
        tp = sum(1 for r, p in sel if r["label"] == 1 and p >= 0.5)
        fn = sum(1 for r, p in sel if r["label"] == 1 and p < 0.5)
        fp = sum(1 for r, p in sel if r["label"] == 0 and p >= 0.5)
        tn = sum(1 for r, p in sel if r["label"] == 0 and p < 0.5)
        pr, rc = tp / max(1, tp + fp), tp / max(1, tp + fn)
        neg = max(1, fp + tn)
        res[lang] = {"p": round(pr, 4), "r": round(rc, 4), "f1": round(2 * pr * rc / max(1e-9, pr + rc), 4), "fpr": round(fp / neg, 4),
                     "fpr92": round(sum(1 for r, p in sel if r["label"] == 0 and p >= 0.92) / neg, 4), "r80": round(sum(1 for r, p in sel if r["label"] == 1 and p >= 0.8) / max(1, tp + fn), 4)}
    return res


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--epochs", type=float, default=1.5)
    ap.add_argument("--lr", type=float, default=1.5e-5)
    ap.add_argument("--batch", type=int, default=16)
    ap.add_argument("--freeze-layers", type=int, default=8)
    ap.add_argument("--harmless-weight", type=float, default=1.25)
    ap.add_argument("--lang-weights", default="ckb=1.4,kmr=1.4,ar=1.1")
    ap.add_argument("--distill", default="tr=1.0,en=0.4,ar=0.4,ckb=0.4,kmr=0.4", help="per-language weight of the KL term toward the base where the base is right")
    ap.add_argument("--eval-every", type=int, default=1000)
    ap.add_argument("--patience", type=int, default=5)
    ap.add_argument("--max-length", type=int, default=128)
    ap.add_argument("--min-free-gb", type=float, default=2.5)
    ap.add_argument("--seed", type=int, default=11)
    ap.add_argument("--limit", type=int, default=0)
    a = ap.parse_args()
    import torch
    import torch.nn.functional as F
    from safetensors.torch import load_file, save_file
    rng = random.Random(a.seed)
    torch.manual_seed(a.seed)
    train = t1.read(os.path.join(a.data, "train.base.jsonl"))
    if a.limit:
        rng.shuffle(train)
        train = train[:a.limit]
    val = t1.read(os.path.join(a.data, "val_all.jsonl"))
    lw, dw = parse_map(a.lang_weights, 1.0), parse_map(a.distill, 0.4)
    dev = tm_infer.pick_device()
    tok, model = tm_infer.load()
    model.to(dev)
    for p in model.roberta.embeddings.parameters():
        p.requires_grad = False
    for layer in model.roberta.encoder.layer[:a.freeze_layers]:
        for p in layer.parameters():
            p.requires_grad = False
    params = [p for p in model.parameters() if p.requires_grad]
    n1 = sum(1 for r in train if r["label"] == 1)
    n0 = len(train) - n1
    cw = torch.tensor([a.harmless_weight * len(train) / (2 * max(1, n0)), len(train) / (2 * max(1, n1))], dtype=torch.float32, device=dev)
    total = int(math.ceil(len(train) / a.batch) * a.epochs)
    opt = torch.optim.AdamW(params, lr=a.lr, weight_decay=0.01)
    warm = max(1, int(0.05 * total))
    sched = torch.optim.lr_scheduler.LambdaLR(opt, lambda s: (s + 1) / warm if s < warm else max(0.0, (total - s) / max(1, total - warm)))
    print(json.dumps({"event": "start", "device": str(dev), "train": len(train), "val": len(val), "steps": total, "lr": a.lr, "batch": a.batch, "freeze_layers": a.freeze_layers,
                      "lang_weights": lw, "distill": dw, "class_weights": [round(float(x), 3) for x in cw]}), flush=True)
    best, bad, step, t0 = -9.0, 0, 0, time.time()
    os.makedirs(a.out, mode=0o700, exist_ok=True)
    log = open(os.path.join(a.out, "train_log.jsonl"), "a")
    done = False
    while not done:
        model.train()
        run_loss, run_n = 0.0, 0
        for b in t1.batches(train, a.batch, rng):
            rows = [train[i] for i in b]
            enc = tok([r["text"] for r in rows], return_tensors="pt", padding=True, truncation=True, max_length=a.max_length).to(dev)
            y = torch.tensor([r["label"] for r in rows], device=dev)
            wl = torch.tensor([lw[r["lang"]] for r in rows], dtype=torch.float32, device=dev)
            wd = torch.tensor([dw[r["lang"]] for r in rows], dtype=torch.float32, device=dev)
            logits = model(**enc).logits
            ce = F.cross_entropy(logits, y, weight=cw, reduction="none")
            t_logits = torch.tensor([r["base_logits"] for r in rows], dtype=torch.float32, device=dev)
            t_prob = F.softmax(t_logits, dim=-1)
            ok = (t_prob.gather(1, y[:, None])[:, 0] >= 0.5).float()
            kl = (t_prob * (F.log_softmax(t_logits, -1) - F.log_softmax(logits, -1))).sum(-1)
            loss = (wl * (ce + wd * ok * kl)).mean()
            opt.zero_grad(set_to_none=True)
            loss.backward()
            torch.nn.utils.clip_grad_norm_(params, 1.0)
            opt.step()
            sched.step()
            step += 1
            run_loss += float(loss.detach())
            run_n += 1
            if step % 100 == 0:
                if shutil.disk_usage(a.out).free < a.min_free_gb * 1e9:
                    print(json.dumps({"event": "low_disk_stop", "step": step, "free_gb": round(shutil.disk_usage(a.out).free / 1e9, 2)}), flush=True)
                    done = True
                    break
                print(json.dumps({"step": step, "of": total, "loss": round(run_loss / run_n, 4), "lr": round(sched.get_last_lr()[0], 8), "sec": round(time.time() - t0)}), flush=True)
                run_loss, run_n = 0.0, 0
            if step % a.eval_every == 0 or step >= total:
                model.eval()
                z = tm_infer.score(model, tok, [r["text"] for r in val], device=dev, batch_size=64, max_length=a.max_length)
                m = metrics(val, z)
                # selection: mean over languages (Sorani and Kurmanji count 1.5x) of F1 at 0.5 minus 1.5 x FPR at 0.5 minus 3 x FPR at 0.92
                wts = {l: (1.5 if l in ("ckb", "kmr") else 1.0) for l in LANGS}
                sel = sum(wts[l] * (m[l]["f1"] - 1.5 * m[l]["fpr"] - 3.0 * m[l]["fpr92"]) for l in LANGS) / sum(wts.values())
                neutral = tm_infer.score(model, tok, list(NEUTRAL_CHECKS), device=dev, batch_size=8, max_length=a.max_length)
                if max(neutral) >= 0.5:
                    sel -= 1.0
                rec = {"event": "eval", "step": step, "val": m, "select_score": round(sel, 4), "sec": round(time.time() - t0)}
                print(json.dumps(rec), flush=True)
                log.write(json.dumps(rec) + "\n")
                log.flush()
                if sel > best:
                    # overwriting an existing best checkpoint needs no extra space; the first save needs room for the whole file
                    need = 0.3e9 if os.path.exists(a.out + "/best_delta.safetensors") else 1.2e9
                    if shutil.disk_usage(a.out).free < need:
                        print(json.dumps({"event": "no_space_to_save", "step": step}), flush=True)
                        done = True
                    else:
                        best, bad = sel, 0
                        # only the weights that were trained (about a third of the model); the frozen rest is identical to the base and is added back at the end
                        save_file({n: p.detach().cpu().contiguous() for n, p in model.named_parameters() if p.requires_grad}, a.out + "/best_delta.safetensors")
                        print(json.dumps({"event": "saved", "step": step, "select_score": round(sel, 4)}), flush=True)
                else:
                    bad += 1
                    if bad >= a.patience:
                        print(json.dumps({"event": "early_stop", "step": step}), flush=True)
                        done = True
                model.train()
                if dev.type == "mps":
                    torch.mps.empty_cache()
            if step >= total or done:
                done = True
                break
    print(json.dumps({"event": "finished", "steps": step, "best_select_score": round(best, 4), "sec": round(time.time() - t0)}), flush=True)
    delta_path = a.out + "/best_delta.safetensors"
    if os.path.exists(delta_path):
        del model, opt                                   # free the training memory, then rebuild the full best model on the CPU: base + trained weights
        if dev.type == "mps":
            torch.mps.empty_cache()
        tok2, full = tm_infer.load()
        missing = full.load_state_dict(load_file(delta_path), strict=False)
        assert not missing.unexpected_keys, "unexpected keys in the delta checkpoint"
        full.save_pretrained(a.out + "/best", safe_serialization=True)
        tok2.save_pretrained(a.out + "/best")
        os.remove(delta_path)                            # only after the full model was written
        print(json.dumps({"event": "assembled", "dir": a.out + "/best"}), flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
