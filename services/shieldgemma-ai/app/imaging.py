"""Defensive image intake (spec §3.1). The service accepts BYTES only — there is no URL mode, so it has no outbound
fetch and no SSRF surface. Every image is validated by content, bounded in pixels, flattened onto a neutral background
if it has transparency, and converted to RGB.
"""
from __future__ import annotations

import base64
import binascii
import io
from typing import Tuple

from PIL import Image, ImageFile

ALLOWED_FORMATS = {"JPEG", "PNG", "WEBP", "GIF", "BMP"}
NEUTRAL_BACKGROUND = (127, 127, 127)

ImageFile.LOAD_TRUNCATED_IMAGES = False


class ImageRejected(Exception):
    """The FILE is unusable (HTTP 4xx). Distinct from the service being unavailable (5xx)."""

    def __init__(self, code: str, message: str, status: int = 422):
        super().__init__(message)
        self.code = code
        self.status = status


def decode_b64(data: str, max_bytes: int) -> bytes:
    if not isinstance(data, str) or not data:
        raise ImageRejected("EMPTY_IMAGE", "image data is empty", 422)
    if len(data) > (max_bytes * 4) // 3 + 16:
        raise ImageRejected("IMAGE_TOO_LARGE", "image exceeds the size limit", 413)
    try:
        raw = base64.b64decode(data, validate=True)
    except (binascii.Error, ValueError):
        raise ImageRejected("BAD_BASE64", "image data is not valid base64", 400)
    if not raw:
        raise ImageRejected("EMPTY_IMAGE", "image data is empty", 422)
    if len(raw) > max_bytes:
        raise ImageRejected("IMAGE_TOO_LARGE", "image exceeds the size limit", 413)
    return raw


def prepare(raw: bytes, max_pixels: int, min_side: int) -> Image.Image:
    """Validate and normalise to an RGB image. Raises :class:`ImageRejected` for anything unusable."""
    Image.MAX_IMAGE_PIXELS = max_pixels   # Pillow warns at 1x and raises DecompressionBombError at 2x
    try:
        img = Image.open(io.BytesIO(raw))
    except Image.DecompressionBombError:
        raise ImageRejected("IMAGE_BOMB", "image has too many pixels", 413)
    except Exception:
        raise ImageRejected("UNSUPPORTED_IMAGE", "not a decodable image", 415)

    if img.format not in ALLOWED_FORMATS:
        raise ImageRejected("UNSUPPORTED_FORMAT", "unsupported image format", 415)
    width, height = img.size
    if width * height > max_pixels:
        raise ImageRejected("IMAGE_BOMB", "image has too many pixels", 413)
    if min(width, height) < min_side:
        raise ImageRejected("IMAGE_TOO_SMALL", "image is too small to classify", 422)

    try:
        img.seek(0)          # animated GIF/WebP: first frame only
        img.load()
    except (Image.DecompressionBombError, Image.DecompressionBombWarning):
        raise ImageRejected("IMAGE_BOMB", "image has too many pixels", 413)
    except Exception:
        raise ImageRejected("CORRUPT_IMAGE", "image is corrupt or truncated", 422)

    return to_rgb(img)


def to_rgb(img: Image.Image) -> Image.Image:
    has_alpha = img.mode in ("RGBA", "LA", "PA") or (img.mode == "P" and "transparency" in img.info)
    if has_alpha:
        rgba = img.convert("RGBA")
        canvas = Image.new("RGB", rgba.size, NEUTRAL_BACKGROUND)
        canvas.paste(rgba, mask=rgba.getchannel("A"))
        return canvas
    return img.convert("RGB")


def decode_all(images, max_images: int, max_bytes: int, max_pixels: int, min_side: int) -> Tuple[list, list]:
    """images: list of {"type": "base64", "data": ...}. Returns (PIL images, raw sha256-less raw bytes list)."""
    if not isinstance(images, list) or not images:
        raise ImageRejected("NO_IMAGES", "at least one image is required", 422)
    if len(images) > max_images:
        raise ImageRejected("TOO_MANY_IMAGES", "at most %d images per request" % max_images, 422)
    out = []
    for item in images:
        if not isinstance(item, dict) or item.get("type") != "base64":
            # A "url" (or any other) type is refused outright: this service never fetches anything.
            raise ImageRejected("UNSUPPORTED_INPUT", "only {type: base64, data: ...} is accepted", 422)
        raw = decode_b64(item.get("data"), max_bytes)
        out.append(prepare(raw, max_pixels, min_side))
    return out, []
