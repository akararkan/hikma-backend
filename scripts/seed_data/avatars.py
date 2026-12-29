# -*- coding: utf-8 -*-
"""
Profile pictures for the demo accounts, drawn with Pillow (the only non-standard
module the seed scripts use, and only here — without it the callers fall back to
a plain gradient).

* People get a monogram: a gradient in one of a dozen palettes, a faint eight-pointed
  star (khatam) behind a large letter — the first LETTER OF THEIR NAME IN THEIR OWN
  SCRIPT (ن for نور, ش for شیرین, Z for Zehra, ...). Nobody's face is invented.
* News desks and institutions get a photograph of the place they cover (a centre crop of a
  Wikimedia Commons picture already downloaded for the posts), or the Nibras N on navy.
"""
import hashlib
import io
import math
import os

try:
    from PIL import Image, ImageDraw, ImageFont
except ImportError:                      # pragma: no cover - callers check AVAILABLE
    Image = None

AVAILABLE = Image is not None
SIZE = 512

PALETTES = [
    ((12, 62, 84), (72, 170, 160)),     # teal
    ((72, 36, 104), (186, 132, 206)),   # plum
    ((120, 52, 24), (236, 176, 96)),    # amber
    ((20, 52, 108), (112, 168, 226)),   # blue
    ((22, 86, 52), (146, 204, 120)),    # green
    ((104, 26, 48), (232, 126, 140)),   # rose
    ((44, 48, 64), (150, 160, 186)),    # slate
    ((112, 84, 14), (240, 208, 112)),   # gold
    ((8, 70, 96), (110, 196, 214)),     # sea
    ((84, 30, 80), (214, 120, 180)),    # magenta
    ((52, 72, 24), (186, 204, 100)),    # olive
    ((96, 40, 16), (214, 120, 70)),     # terracotta
]
NAVY = (0, 32, 74)

TITLES = {"د.", "دکتر", "ڈاکٹر", "مامۆستا", "Mamoste", "Ustaz", "Dr.", "Dr", "Doç.", "Mwalimu", "Prof."}

FONT_LATIN = [("/System/Library/Fonts/Avenir Next.ttc", 1), ("/System/Library/Fonts/HelveticaNeue.ttc", 1),
              ("/System/Library/Fonts/Helvetica.ttc", 1), ("/Library/Fonts/Arial Bold.ttf", 0),
              ("/System/Library/Fonts/Supplemental/Arial Bold.ttf", 0)]
FONT_ARABIC = [("/System/Library/Fonts/SFArabic.ttf", 0), ("/System/Library/Fonts/GeezaPro.ttc", 0),
               ("/System/Library/Fonts/Supplemental/Arial Unicode.ttf", 0), ("/Library/Fonts/Arial Unicode.ttf", 0)]

# The Nibras N and its dot, in the 1036 x 1232 box of the brand mark.
N_PATH = [(0, 0), (223, 168), (783, 868), (783, 503), (1007, 671), (1007, 1232), (783, 1232), (223, 531), (223, 1232), (0, 1232)]
N_DOT = [(895, 0), (1036, 140), (895, 280), (755, 140)]


def _font(candidates, size):
    for path, index in candidates:
        if os.path.exists(path):
            try:
                return ImageFont.truetype(path, size, index=index)
            except Exception:
                continue
    return ImageFont.load_default()


def _is_arabic_script(ch):
    return "؀" <= ch <= "ۿ" or "ݐ" <= ch <= "ݿ"


def monogram(display, fallback):
    """The letter(s) drawn on the avatar: one letter for Arabic script, two initials for Latin."""
    words = [w for w in (display or fallback).replace("-", " ").split() if w not in TITLES and not w.endswith(".")]
    if not words:
        words = (fallback or "?").split()
    first = words[0]
    if _is_arabic_script(first[0]):
        # Arabic names written «نور الهدى» read best with the very first letter.
        letters = [ch for ch in first if _is_arabic_script(ch)]
        while len(letters) > 1 and letters[0] in "ئآأإا":      # a name starting with hamza + alef reads best from its next letter
            letters = letters[1:]
        return letters[0], True
    letters = [w[0] for w in words[:2] if w[0].isalpha()]
    return ("".join(letters) or fallback[:1]).upper(), False


def _gradient(size, top, bottom):
    img = Image.new("RGB", (size, size))
    px = img.load()
    for y in range(size):
        t = y / float(size - 1)
        rgb = tuple(int(top[i] + (bottom[i] - top[i]) * t) for i in range(3))
        for x in range(size):
            # a soft diagonal so it does not look like a flat bar
            k = (x - size / 2) / size * 0.18
            px[x, y] = tuple(max(0, min(255, int(c * (1 + k)))) for c in rgb)
    return img


def _star(draw, cx, cy, radius, rotate, width, fill):
    """Eight-pointed star made of two squares, with a circle around it."""
    for turn in (0, 45):
        pts = []
        for i in range(4):
            a = math.radians(rotate + turn + 90 * i + 45)
            pts.append((cx + radius * math.cos(a), cy + radius * math.sin(a)))
        draw.line(pts + [pts[0]], fill=fill, width=width, joint="curve")
    draw.ellipse([cx - radius * 1.02, cy - radius * 1.02, cx + radius * 1.02, cy + radius * 1.02], outline=fill, width=width)


def person(key, display, fallback_name):
    top, bottom = PALETTES[int(hashlib.md5(key.encode()).hexdigest(), 16) % len(PALETTES)]
    img = _gradient(SIZE, top, bottom).convert("RGBA")
    overlay = Image.new("RGBA", img.size, (0, 0, 0, 0))
    d = ImageDraw.Draw(overlay)
    c = SIZE / 2
    _star(d, c, c, SIZE * 0.47, 0, 3, (255, 255, 255, 46))
    _star(d, c, c, SIZE * 0.34, 22.5, 2, (255, 255, 255, 34))
    img = Image.alpha_composite(img, overlay)

    text, arabic = monogram(display, fallback_name)
    font = _font(FONT_ARABIC if arabic else FONT_LATIN, int(SIZE * (0.52 if arabic else 0.40 if len(text) == 1 else 0.34)))
    d = ImageDraw.Draw(img)
    box = d.textbbox((0, 0), text, font=font)
    w, h = box[2] - box[0], box[3] - box[1]
    x = c - w / 2 - box[0]
    y = c - h / 2 - box[1] - (SIZE * 0.015 if arabic else 0)
    shadow = Image.new("RGBA", img.size, (0, 0, 0, 0))
    ImageDraw.Draw(shadow).text((x + 3, y + 6), text, font=font, fill=(0, 0, 0, 70))      # a soft shadow
    img = Image.alpha_composite(img, shadow)
    ImageDraw.Draw(img).text((x, y), text, font=font, fill=(255, 255, 255, 255))
    return _png(img)


def nibras_mark():
    img = Image.new("RGB", (SIZE, SIZE), NAVY)
    d = ImageDraw.Draw(img)
    h = SIZE * 0.52
    s = h / 1232.0
    ox, oy = (SIZE - 1036 * s) / 2, (SIZE - 1232 * s) / 2
    for poly in (N_PATH, N_DOT):
        d.polygon([(ox + x * s, oy + y * s) for x, y in poly], fill=(255, 255, 255))
    return _png(img)


def photo(path, focus=0.5):
    """Centre crop of a photograph, square. `focus` slides the crop sideways (0 = left, 1 = right)."""
    im = Image.open(path).convert("RGB")
    w, h = im.size
    side = min(w, h)
    left = int((w - side) * focus)
    top = int((h - side) * 0.45)
    return _png(im.crop((left, top, left + side, top + side)).resize((SIZE, SIZE), Image.LANCZOS))


def _png(img):
    buf = io.BytesIO()
    img.convert("RGB").save(buf, "PNG", optimize=True)
    return buf.getvalue()
