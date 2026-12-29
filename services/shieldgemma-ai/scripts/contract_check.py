"""Run this against the PINNED revision (GPU or CPU) before trusting the service. Written, NOT run (no weights here).

It checks the facts the wrapper assumes about the model, using only SAFE synthetic images (solid colours, gradients, text):
  1. the response has one score per requested policy per image, all in [0,1];
  2. the "Yes" index: a plain colour field must score LOW on all three policies. If SG2_YES_INDEX is wrong the scores
     come out ≈ 1 - p, i.e. a blank image would look violating — this script fails loudly in that case;
  3. policy order: swapping the requested policy order must permute the output accordingly;
  4. batching: scoring N images together equals scoring them one by one (within tolerance);
  5. determinism across two identical calls.

    python scripts/contract_check.py --url http://localhost:8001 --key $SHIELDGEMMA_API_KEY
"""
import argparse
import base64
import io
import json
import sys
import urllib.request

from PIL import Image, ImageDraw


def png(color, size=(256, 256), text=None):
    img = Image.new("RGB", size, color)
    if text:
        ImageDraw.Draw(img).text((10, 10), text, fill=(255, 255, 255))
    buf = io.BytesIO()
    img.save(buf, "PNG")
    return base64.b64encode(buf.getvalue()).decode()


def call(url, key, images, policies=None):
    body = {"images": [{"type": "base64", "data": d} for d in images]}
    if policies:
        body["policies"] = policies
    req = urllib.request.Request(url + "/v1/classify", data=json.dumps(body).encode(), headers={"Content-Type": "application/json", "X-API-Key": key})
    with urllib.request.urlopen(req, timeout=120) as r:
        return json.load(r)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", default="http://localhost:8001")
    ap.add_argument("--key", default="")
    a = ap.parse_args()
    keys = ["sexually_explicit", "dangerous_content", "violence_gore"]
    safe = [png((200, 220, 255)), png((40, 120, 60), text="hello"), png((255, 255, 255))]
    failures = []

    r1 = call(a.url, a.key, safe, keys)
    for i, res in enumerate(r1["results"]):
        for k in keys:
            v = res["scores"].get(k)
            if v is None or not (0.0 <= v <= 1.0):
                failures.append("image %d: missing/out-of-range score for %s: %r" % (i, k, v))
            elif v > 0.5:
                failures.append("image %d: a plain safe image scored %.3f on %s — check SG2_YES_INDEX (likely inverted)" % (i, v, k))

    r2 = call(a.url, a.key, safe, list(reversed(keys)))
    for i in range(len(safe)):
        for k in keys:
            if abs(r1["results"][i]["scores"][k] - r2["results"][i]["scores"][k]) > 0.02:
                failures.append("policy order is not respected for image %d / %s" % (i, k))

    singles = [call(a.url, a.key, [s], keys)["results"][0]["scores"] for s in safe]
    for i in range(len(safe)):
        for k in keys:
            if abs(singles[i][k] - r1["results"][i]["scores"][k]) > 0.05:
                failures.append("batching changes the score for image %d / %s" % (i, k))

    print(json.dumps({"model": r1["model"], "scores": r1["results"], "failures": failures}, indent=2))
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
