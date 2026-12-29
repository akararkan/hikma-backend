/**
 * The test corpus (spec §15.1), generated deterministically so no binary fixtures live in the repository.
 * Requires sharp. Hostile files are built byte-by-byte and need nothing at all.
 */
let sharp = null;
try { sharp = (await import('sharp')).default; } catch { /* the pixel tests skip themselves */ }
export const HAVE_SHARP = !!sharp;

let seed = 7;
const rnd = () => (seed = (seed * 1103515245 + 12345) & 0x7fffffff) / 0x7fffffff;

/** A photo-like RGB buffer: smooth gradients plus noise, so it compresses like a photograph. */
function photoRaw(w, h, channels = 3) {
  const b = Buffer.alloc(w * h * channels);
  for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) {
    const i = (y * w + x) * channels;
    b[i] = (80 + 120 * Math.sin(x / 37) + rnd() * 24) & 255;
    b[i + 1] = (110 + 90 * Math.cos(y / 29) + rnd() * 24) & 255;
    b[i + 2] = (90 + 60 * Math.sin((x + y) / 53) + rnd() * 24) & 255;
    if (channels === 4) b[i + 3] = 255;
  }
  return b;
}

/** An upright marker image: red top-left, green top-right, blue bottom-left, white bottom-right. */
export function markerRaw(w, h) {
  const b = Buffer.alloc(w * h * 3);
  for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) {
    const i = (y * w + x) * 3; const right = x >= w / 2, bottom = y >= h / 2;
    [b[i], b[i + 1], b[i + 2]] = !right && !bottom ? [255, 0, 0] : right && !bottom ? [0, 255, 0] : !right && bottom ? [0, 0, 255] : [255, 255, 255];
  }
  return b;
}

const raw = (buf, w, h, c = 3) => sharp(buf, { raw: { width: w, height: h, channels: c } });

export async function jpegPhoto(w = 1600, h = 1200) { return raw(photoRaw(w, h), w, h).jpeg({ quality: 92 }).toBuffer(); }

/** JPEG tagged with EXIF orientation n 1–8. The pixels are stored as-is; only the tag differs. */
export async function jpegWithOrientation(n, w = 600, h = 400) {
  return raw(photoRaw(w, h), w, h).jpeg({ quality: 90 }).withMetadata({ orientation: n }).toBuffer();
}

/**
 * A marker image stored so that a viewer applying orientation `n` sees it UPRIGHT, for the orientations whose inverse
 * is a pure rotation (3, 6, 8) — used to prove the pixels, not just the dimensions, end up the right way round.
 */
export async function rotatedMarker(n) {
  const w = 400, h = 300;
  const base = raw(markerRaw(w, h), w, h);
  const inv = { 3: 180, 6: 270, 8: 90 }[n];
  return base.rotate(inv).jpeg({ quality: 95, chromaSubsampling: '4:4:4' }).withMetadata({ orientation: n }).toBuffer();
}

export async function pngTransparent(w = 400, h = 300) {
  const b = photoRaw(w, h, 4);
  for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) b[(y * w + x) * 4 + 3] = Math.hypot(x - w / 2, y - h / 2) < 110 ? 255 : 0;
  return raw(b, w, h, 4).png().toBuffer();
}

export async function pngOpaqueAlpha(w = 400, h = 300) { return raw(photoRaw(w, h, 4), w, h, 4).png().toBuffer(); }
export async function tinyPng(w = 24, h = 24) { return raw(photoRaw(w, h), w, h).png().toBuffer(); }
export async function smallJpeg() { return raw(photoRaw(500, 400), 500, 400).jpeg({ quality: 85 }).toBuffer(); }
export async function optimizedWebp() { return raw(photoRaw(640, 480), 640, 480).webp({ quality: 60 }).toBuffer(); }

export async function screenshot(w = 900, h = 600) {
  const b = Buffer.alloc(w * h * 3, 250);
  for (let y = 20; y < h - 20; y += 22) for (let x = 24; x < w - 24; x++) if ((x >> 1) % 7 < 4 && (y + (x >> 4)) % 22 < 12) { const i = (y * w + x) * 3; b[i] = b[i + 1] = b[i + 2] = 30; }
  return raw(b, w, h).png().toBuffer();
}

export async function logo(w = 500, h = 500) {
  const b = Buffer.alloc(w * h * 3, 255);
  for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) if (Math.hypot(x - w / 2, y - h / 2) < 160) { const i = (y * w + x) * 3; b[i] = 0; b[i + 1] = 33; b[i + 2] = 71; }
  return raw(b, w, h).png().toBuffer();
}

export async function displayP3() { return raw(photoRaw(400, 300), 400, 300).jpeg({ quality: 90 }).withMetadata({ icc: 'p3' }).toBuffer(); }
export async function cmykJpeg() { return raw(photoRaw(400, 300), 400, 300).toColourspace('cmyk').jpeg({ quality: 90 }).toBuffer(); }
export async function grayscale() { return raw(photoRaw(400, 300), 400, 300).greyscale().jpeg({ quality: 90 }).toBuffer(); }
export async function sixteenBit() { return sharp({ create: { width: 300, height: 200, channels: 3, background: { r: 120, g: 80, b: 200 } } }).toColourspace('rgb16').png().toBuffer(); }

// ── hostile / malformed — built byte by byte, no decoder involved ─────────────

/** A minimal two-frame 1×1 animated GIF, assembled byte by byte. */
function buildGif() {
  const hex = (s) => Buffer.from(s.replace(/\s+/g, ''), 'hex');
  return Buffer.concat([
    hex('474946383961 0100 0100 80 00 00 000000 FFFFFF'),
    hex('21FF0B 4E45545343415045322E30 03 01 0000 00'),
    hex('21F904 00 0A00 00 00'), hex('2C 0000 0000 0100 0100 00'), hex('02 02 44 01 00'),
    hex('21F904 00 0A00 00 00'), hex('2C 0000 0000 0100 0100 00'), hex('02 02 4C 01 00'),
    hex('3B'),
  ]);
}
export const animatedGifBytes = buildGif();

export async function truncatedJpeg() { const j = await jpegPhoto(800, 600); return j.subarray(0, Math.floor(j.length * 0.55)); }
export const zeroBytes = Buffer.alloc(0);
export const svgWithScript = Buffer.from('<svg xmlns="http://www.w3.org/2000/svg" onload="alert(1)"><script>alert(1)</script></svg>');
export function polyglotJpeg(jpeg) { return Buffer.concat([jpeg, Buffer.from('\n<?php system($_GET["c"]); ?>')]); }
export function bombPng() {
  const be = (n) => { const b = Buffer.alloc(4); b.writeUInt32BE(n); return b; };
  return Buffer.concat([Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]), be(13), Buffer.from('IHDR'), be(60_000), be(60_000), Buffer.from([8, 6, 0, 0, 0]), be(0), be(0), Buffer.from('IEND'), be(0)]);
}
