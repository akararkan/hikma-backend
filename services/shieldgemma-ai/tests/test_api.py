"""HTTP contract tests with a STUB engine injected through ``create_app(engine=...)`` — the stub cannot be selected
from the environment, so it can never run in production. Needs fastapi + httpx; skipped when they are not installed
(they were NOT installed where this was written, so these tests have never been run — see docs/moderation/SHIELDGEMMA2.md)."""
import base64
import io
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

try:
    from fastapi.testclient import TestClient
    from PIL import Image
    from app.config import Settings
    from app.main import create_app
    from app.policies import load_pack
    HAVE = True
except ImportError:  # pragma: no cover
    HAVE = False

PACK_DIR = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "policies")


class StubEngine:
    name = "stub"
    revision = "stub-rev"
    ready = True

    def __init__(self, delay=0.0, fail=None):
        self.calls = 0

    def classify(self, images, keys):
        self.calls += 1
        return [{k: 0.01 for k in keys} for _ in images]


def settings(**over):
    base = dict(model_path="/nonexistent", model_name="google/shieldgemma-2-4b-it", model_revision="r", policy_pack_dir=PACK_DIR,
                policy_pack="default-v1", api_key="secret", max_images=4, max_body_bytes=2_000_000, max_pixels=4_000_000, min_side=8,
                max_queue=8, request_timeout_s=5, device="cpu", dtype="float32", yes_index=0, allow_no_key=False, verify_manifest=False)
    base.update(over)
    return Settings(**base)


def img_b64():
    buf = io.BytesIO()
    Image.new("RGB", (64, 64), (1, 2, 3)).save(buf, "PNG")
    return base64.b64encode(buf.getvalue()).decode()


@unittest.skipUnless(HAVE, "fastapi/httpx/Pillow not installed")
class ApiTests(unittest.TestCase):
    def client(self, **kw):
        eng = StubEngine()
        app = create_app(settings(**kw), engine=eng, pack=load_pack(PACK_DIR, "default-v1"))
        return TestClient(app), eng

    H = {"X-API-Key": "secret"}

    def test_requires_the_api_key_and_hides_docs(self):
        with self.client()[0] as c:
            body = {"images": [{"type": "base64", "data": img_b64()}]}
            self.assertEqual(c.post("/v1/classify", json=body).status_code, 401)
            self.assertEqual(c.post("/v1/classify", json=body, headers={"X-API-Key": "nope"}).status_code, 401)
            for path in ("/docs", "/redoc", "/openapi.json"):
                self.assertEqual(c.get(path).status_code, 404, path)

    def test_contract_shape(self):
        with self.client()[0] as c:
            r = c.post("/v1/classify", headers=self.H, json={"images": [{"type": "base64", "data": img_b64()}],
                                                              "policies": ["sexually_explicit", "dangerous_content", "violence_gore"]})
            self.assertEqual(r.status_code, 200, r.text)
            j = r.json()
            self.assertEqual(set(j["results"][0]["scores"]), {"sexually_explicit", "dangerous_content", "violence_gore"})
            self.assertTrue(j["model"]["policy_hash"].startswith("sha256:"))
            self.assertIn("revision", j["model"])
            self.assertIn("processing_time_ms", j)

    def test_no_url_mode_and_bad_input_are_4xx(self):
        with self.client()[0] as c:
            for body in ({"images": [{"type": "url", "data": "http://example.com/x.png"}]}, {"images": []}, {"images": "x"},
                         {"images": [{"type": "base64", "data": "!!!"}]}):
                self.assertIn(c.post("/v1/classify", headers=self.H, json=body).status_code, (400, 422), body)
            ok_img = [{"type": "base64", "data": img_b64()}]
            self.assertEqual(c.post("/v1/classify", headers=self.H, json={"images": ok_img, "policies": ["hate"]}).status_code, 422)
            self.assertEqual(c.post("/v1/classify", headers=self.H, json={"images": ok_img * 5}).status_code, 422)

    def test_body_cap(self):
        with self.client(max_body_bytes=1000)[0] as c:
            r = c.post("/v1/classify", headers=self.H, json={"images": [{"type": "base64", "data": "A" * 5000}]})
            self.assertEqual(r.status_code, 413)

    def test_health(self):
        with self.client()[0] as c:
            self.assertEqual(c.get("/health/").status_code, 200)
            m = c.get("/health/model")
            self.assertEqual(m.status_code, 200)
            self.assertTrue(m.json()["ready"])

    def test_key_is_required_to_start_unless_explicitly_waived(self):
        with self.assertRaises(SystemExit):
            create_app(settings(api_key=""), engine=StubEngine(), pack=load_pack(PACK_DIR, "default-v1"))


if __name__ == "__main__":
    unittest.main()
