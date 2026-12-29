"""Stage-1 go/no-go benchmark (spec §3.2). Written, NOT RUN: this machine has no NVIDIA GPU and the weights are not
installed. Run it on the real target hardware with realistic image sizes and record the numbers in
docs/moderation/SHIELDGEMMA2.md before choosing a mode.

Uses only synthetic images of realistic sizes (noise + gradients), so there is no harmful content anywhere.

    python scripts/benchmark.py --url http://localhost:8001 --key $KEY --n 200 --concurrency 1 --size 1080x1350
Output: p50 / p95 latency per image, images per minute, errors, and the required-capacity check against --images-per-hour.
"""
import argparse
import base64
import io
import json
import random
import statistics
import sys
import time
import urllib.error
import urllib.request

from PIL import Image


def synthetic(w, h, seed):
    rnd = random.Random(seed)
    img = Image.effect_noise((w, h), 40).convert("RGB")
    img = Image.blend(img, Image.new("RGB", (w, h), tuple(rnd.randrange(256) for _ in range(3))), 0.6)
    buf = io.BytesIO()
    img.save(buf, "JPEG", quality=85)
    return base64.b64encode(buf.getvalue()).decode()


def one(url, key, data):
    body = json.dumps({"images": [{"type": "base64", "data": data}]}).encode()
    req = urllib.request.Request(url + "/v1/classify", data=body, headers={"Content-Type": "application/json", "X-API-Key": key})
    t0 = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=180):
            return (time.perf_counter() - t0) * 1000, None
    except urllib.error.HTTPError as e:
        return (time.perf_counter() - t0) * 1000, "HTTP %d" % e.code
    except Exception as e:
        return (time.perf_counter() - t0) * 1000, e.__class__.__name__


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", default="http://localhost:8001")
    ap.add_argument("--key", default="")
    ap.add_argument("--n", type=int, default=100)
    ap.add_argument("--size", default="1080x1350")
    ap.add_argument("--warmup", type=int, default=5)
    ap.add_argument("--images-per-hour", type=float, default=0, help="expected peak load to compare capacity against")
    a = ap.parse_args()
    w, h = (int(x) for x in a.size.split("x"))
    pool = [synthetic(w, h, s) for s in range(8)]
    for i in range(a.warmup):
        one(a.url, a.key, pool[i % len(pool)])
    lat, errors = [], 0
    start = time.perf_counter()
    for i in range(a.n):
        ms, err = one(a.url, a.key, pool[i % len(pool)])
        if err:
            errors += 1
        else:
            lat.append(ms)
    wall = time.perf_counter() - start
    lat.sort()
    p = lambda q: lat[min(len(lat) - 1, int(q * len(lat)))] if lat else None
    per_min = (len(lat) / wall) * 60 if wall else 0
    out = {"images": a.n, "errors": errors, "p50_ms": p(0.5), "p95_ms": p(0.95), "mean_ms": statistics.mean(lat) if lat else None,
           "images_per_minute": round(per_min, 1), "size": a.size}
    if a.images_per_hour:
        out["capacity_ok"] = per_min * 60 >= a.images_per_hour * 1.5
        out["note"] = "capacity_ok requires >=1.5x headroom over the stated peak"
    print(json.dumps(out, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
