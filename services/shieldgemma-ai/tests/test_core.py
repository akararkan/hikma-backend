"""Pure-logic tests: policy pack + hash, defensive image intake, weight manifest. Standard library ``unittest`` only
(pytest also collects them). Uses SAFE synthetic images generated in memory — no real or harmful imagery.

Run:  python3 -m unittest discover -s tests -v      (from services/shieldgemma-ai)
Needs Pillow for the imaging tests (skipped when it is missing)."""
import base64
import io
import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from app import policies, weights  # noqa: E402

try:
    from PIL import Image
    from app import imaging
    HAVE_PIL = True
except ImportError:  # pragma: no cover
    HAVE_PIL = False

PACK_DIR = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "policies")


def png_bytes(size=(64, 64), color=(10, 120, 200), mode="RGB") -> bytes:
    buf = io.BytesIO()
    Image.new(mode, size, color).save(buf, "PNG")
    return buf.getvalue()


class PolicyPackTests(unittest.TestCase):
    def test_default_pack_has_the_three_policies_and_a_stable_hash(self):
        p = policies.load_pack(PACK_DIR, "default-v1")
        self.assertEqual(set(p.texts), set(policies.REQUIRED_POLICIES))
        self.assertTrue(p.policy_hash.startswith("sha256:") and len(p.policy_hash) == 71)
        self.assertEqual(p.policy_hash, policies.load_pack(PACK_DIR, "default-v1").policy_hash)

    def test_any_wording_change_changes_the_hash(self):
        p = policies.load_pack(PACK_DIR, "default-v1")
        edited = dict(p.texts)
        edited["violence_gore"] += " "
        self.assertNotEqual(p.policy_hash, policies.compute_hash(edited))

    def test_hash_does_not_depend_on_key_order(self):
        a = {"a": "x", "b": "y"}
        b = {"b": "y", "a": "x"}
        self.assertEqual(policies.compute_hash(a), policies.compute_hash(b))

    def test_bad_packs_are_rejected(self):
        with tempfile.TemporaryDirectory() as d:
            def write(name, obj):
                with open(os.path.join(d, name + ".json"), "w") as fh:
                    json.dump(obj, fh)
            write("missing", {"policies": {"sexually_explicit": "x"}})
            write("extra", {"policies": {k: "t" for k in policies.REQUIRED_POLICIES + ("hate",)}})
            write("empty", {"policies": {k: " " for k in policies.REQUIRED_POLICIES}})
            for name in ("missing", "extra", "empty"):
                with self.assertRaises(policies.PolicyError, msg=name):
                    policies.load_pack(d, name)
            with open(os.path.join(d, "broken.json"), "w") as fh:
                fh.write("{not json")
            with self.assertRaises(policies.PolicyError):
                policies.load_pack(d, "broken")
        for bad in ("../x", "a/b", "", ".."):
            with self.assertRaises(policies.PolicyError):
                policies.load_pack(PACK_DIR, bad)


@unittest.skipUnless(HAVE_PIL, "Pillow not installed")
class ImagingTests(unittest.TestCase):
    def b64(self, raw):
        return base64.b64encode(raw).decode()

    def test_accepts_a_normal_image_as_rgb(self):
        img = imaging.prepare(png_bytes(), 1_000_000, 8)
        self.assertEqual(img.mode, "RGB")

    def test_transparency_is_composited_onto_a_neutral_background(self):
        raw = png_bytes((32, 32), (255, 0, 0, 0), "RGBA")      # fully transparent
        img = imaging.prepare(raw, 1_000_000, 8)
        self.assertEqual(img.getpixel((5, 5)), imaging.NEUTRAL_BACKGROUND)
        opaque = imaging.prepare(png_bytes((32, 32), (255, 0, 0, 255), "RGBA"), 1_000_000, 8)
        self.assertEqual(opaque.getpixel((5, 5)), (255, 0, 0))

    def test_palette_image_with_transparency(self):
        buf = io.BytesIO()
        im = Image.new("P", (32, 32), 0)
        im.info["transparency"] = 0
        im.save(buf, "PNG", transparency=0)
        self.assertEqual(imaging.prepare(buf.getvalue(), 1_000_000, 8).mode, "RGB")

    def test_pixel_bomb_is_refused_before_decoding_pixels(self):
        with self.assertRaises(imaging.ImageRejected) as ctx:
            imaging.prepare(png_bytes((3000, 3000)), 1_000_000, 8)
        self.assertEqual((ctx.exception.code, ctx.exception.status), ("IMAGE_BOMB", 413))

    def test_garbage_empty_tiny_and_wrong_types(self):
        cases = [(b"not an image at all", "UNSUPPORTED_IMAGE", 415),
                 (b"GIF89a" + b"\x00" * 4, None, None)]
        with self.assertRaises(imaging.ImageRejected) as ctx:
            imaging.prepare(cases[0][0], 1_000_000, 8)
        self.assertEqual((ctx.exception.code, ctx.exception.status), ("UNSUPPORTED_IMAGE", 415))
        with self.assertRaises(imaging.ImageRejected) as tiny:
            imaging.prepare(png_bytes((4, 4)), 1_000_000, 8)
        self.assertEqual(tiny.exception.code, "IMAGE_TOO_SMALL")
        with self.assertRaises(imaging.ImageRejected):
            imaging.prepare(cases[1][0], 1_000_000, 8)

    def test_truncated_image_is_corrupt_not_a_crash(self):
        raw = png_bytes((200, 200))
        with self.assertRaises(imaging.ImageRejected) as ctx:
            imaging.prepare(raw[: len(raw) // 2], 1_000_000, 8)
        self.assertIn(ctx.exception.code, ("CORRUPT_IMAGE", "UNSUPPORTED_IMAGE"))

    def test_only_base64_bytes_are_accepted_never_a_url(self):
        for item in ({"type": "url", "data": "http://example.com/a.png"}, {"type": "base64"}, "http://x", {"url": "http://x"}):
            with self.assertRaises(imaging.ImageRejected):
                imaging.decode_all([item], 4, 1_000_000, 1_000_000, 8)

    def test_count_and_size_limits_and_bad_base64(self):
        good = {"type": "base64", "data": self.b64(png_bytes())}
        with self.assertRaises(imaging.ImageRejected) as many:
            imaging.decode_all([good] * 5, 4, 1_000_000, 1_000_000, 8)
        self.assertEqual(many.exception.code, "TOO_MANY_IMAGES")
        with self.assertRaises(imaging.ImageRejected) as none:
            imaging.decode_all([], 4, 1_000_000, 1_000_000, 8)
        self.assertEqual(none.exception.code, "NO_IMAGES")
        with self.assertRaises(imaging.ImageRejected) as big:
            imaging.decode_all([good], 4, 100, 1_000_000, 8)
        self.assertEqual(big.exception.status, 413)
        with self.assertRaises(imaging.ImageRejected) as bad:
            imaging.decode_all([{"type": "base64", "data": "%%%not-base64%%%"}], 4, 1_000_000, 1_000_000, 8)
        self.assertEqual(bad.exception.code, "BAD_BASE64")
        images, _ = imaging.decode_all([good, good], 4, 1_000_000, 1_000_000, 8)
        self.assertEqual(len(images), 2)


class WeightManifestTests(unittest.TestCase):
    def test_round_trip_and_tamper_detection(self):
        with tempfile.TemporaryDirectory() as d:
            os.makedirs(os.path.join(d, "sub"))
            for rel, content in (("model.safetensors", b"weights"), ("config.json", b"{}"), ("sub/tok.json", b"tok")):
                with open(os.path.join(d, rel), "wb") as fh:
                    fh.write(content)
            weights.write_manifest(d, "abc123")
            self.assertEqual(weights.read_revision(d), "abc123")
            self.assertEqual(weights.verify_manifest(d), [])
            with open(os.path.join(d, "model.safetensors"), "ab") as fh:
                fh.write(b"X")
            self.assertTrue(any("hash mismatch" in p for p in weights.verify_manifest(d)))
            os.remove(os.path.join(d, "config.json"))
            self.assertTrue(any("missing file" in p for p in weights.verify_manifest(d)))
            with open(os.path.join(d, "extra.bin"), "wb") as fh:
                fh.write(b"?")
            self.assertTrue(any("unexpected file" in p for p in weights.verify_manifest(d)))

    def test_missing_manifest_is_a_problem(self):
        with tempfile.TemporaryDirectory() as d:
            self.assertTrue(weights.verify_manifest(d))


if __name__ == "__main__":
    unittest.main()
