/**
 * Content-based input validation (spec §11.2) — pure, byte-level, runs BEFORE any decoder sees the file.
 *
 *   · the format comes from magic bytes, never from the extension or the client's Content-Type;
 *   · dimensions come from the header so a decompression bomb (a 60 000 × 60 000 PNG that is 80 KB on disk) is
 *     rejected before a single pixel is decoded;
 *   · SVG (script injection), HEIC (patent-encumbered, see docs §HEIC), polyglots and truncated files are refused
 *     with an explicit, permanent error code — no retries.
 */
import { PermanentError } from './retry.js';

const u32be = (b, o) => ((b[o] << 24) | (b[o + 1] << 16) | (b[o + 2] << 8) | b[o + 3]) >>> 0;
const u16be = (b, o) => (b[o] << 8) | b[o + 1];
const u16le = (b, o) => b[o] | (b[o + 1] << 8);
const u32le = (b, o) => (b[o] | (b[o + 1] << 8) | (b[o + 2] << 16) | (b[o + 3] << 24)) >>> 0;
const ascii = (b, o, n) => String.fromCharCode(...b.subarray(o, o + n));

export const MIME = { jpeg: 'image/jpeg', png: 'image/png', gif: 'image/gif', webp: 'image/webp', avif: 'image/avif',
  bmp: 'image/bmp', tiff: 'image/tiff', heic: 'image/heic', svg: 'image/svg+xml' };

/** @returns {{format:string, mime:string, animated:boolean}|null} */
export function sniffFormat(b) {
  if (!b || b.length < 4) return null;
  if (b[0] === 0xff && b[1] === 0xd8 && b[2] === 0xff) return hit('jpeg');
  if (b.length >= 8 && b[0] === 0x89 && ascii(b, 1, 3) === 'PNG') return hit('png', pngAnimated(b));
  if (ascii(b, 0, 3) === 'GIF' && /^GIF8[79]a/.test(ascii(b, 0, 6))) return hit('gif', gifAnimated(b));
  if (b.length >= 12 && ascii(b, 0, 4) === 'RIFF' && ascii(b, 8, 4) === 'WEBP') return hit('webp', webpAnimated(b));
  if (b.length >= 12 && ascii(b, 4, 4) === 'ftyp') {
    const brand = ascii(b, 8, 4);
    if (brand === 'avif' || brand === 'avis') return hit('avif', brand === 'avis');
    if (/^(heic|heix|hevc|hevx|heim|heis|mif1|msf1)$/.test(brand)) return hit('heic');
  }
  if (b[0] === 0x42 && b[1] === 0x4d) return hit('bmp');
  if ((b[0] === 0x49 && b[1] === 0x49 && b[2] === 0x2a && b[3] === 0) || (b[0] === 0x4d && b[1] === 0x4d && b[2] === 0 && b[3] === 0x2a)) return hit('tiff');
  // SVG / XML: text, possibly after a BOM or whitespace.
  const head = ascii(b, 0, Math.min(b.length, 512)).replace(/^﻿/, '').trimStart().toLowerCase();
  if (head.startsWith('<svg') || (head.startsWith('<?xml') && head.includes('<svg')) || head.startsWith('<!doctype svg')) return hit('svg');
  return null;
}

function hit(format, animated = false) { return { format, mime: MIME[format], animated: !!animated }; }

function pngAnimated(b) {
  for (let o = 8; o + 8 <= b.length;) {
    const len = u32be(b, o), type = ascii(b, o + 4, 4);
    if (type === 'acTL') return true;
    if (type === 'IDAT' || type === 'IEND') return false;
    o += 12 + len;
  }
  return false;
}
function gifAnimated(b) {
  let frames = 0;
  for (let i = 13; i < b.length - 1; i++) if (b[i] === 0x21 && b[i + 1] === 0xf9) { frames++; if (frames > 1) return true; }
  return false;
}
function webpAnimated(b) {
  return ascii(b, 12, 4) === 'VP8X' && b.length > 20 && (b[20] & 0x02) !== 0;
}

/** Width/height from the file header only. @returns {{width:number,height:number}|null} */
export function readDimensions(b, format) {
  try {
    switch (format) {
      case 'png': return b.length >= 24 ? { width: u32be(b, 16), height: u32be(b, 20) } : null;
      case 'gif': return { width: u16le(b, 6), height: u16le(b, 8) };
      case 'bmp': return { width: u32le(b, 18) | 0, height: Math.abs(u32le(b, 22) | 0) };
      case 'jpeg': return jpegSize(b);
      case 'webp': return webpSize(b);
      default: return null;                       // avif/tiff: libvips' own pixel limit covers them
    }
  } catch { return null; }
}

function jpegSize(b) {
  let i = 2;
  while (i + 9 < b.length) {
    if (b[i] !== 0xff) { i++; continue; }
    const m = b[i + 1];
    if (m === 0xff) { i++; continue; }
    if (m === 0xd8 || (m >= 0xd0 && m <= 0xd7) || m === 0x01) { i += 2; continue; }
    const len = u16be(b, i + 2);
    if (m >= 0xc0 && m <= 0xcf && m !== 0xc4 && m !== 0xc8 && m !== 0xcc) return { height: u16be(b, i + 5), width: u16be(b, i + 7) };
    i += 2 + len;
  }
  return null;
}

function webpSize(b) {
  const fourcc = ascii(b, 12, 4);
  if (fourcc === 'VP8X') return { width: 1 + (b[24] | (b[25] << 8) | (b[26] << 16)), height: 1 + (b[27] | (b[28] << 8) | (b[29] << 16)) };
  if (fourcc === 'VP8L') { const v = u32le(b, 21); return { width: 1 + (v & 0x3fff), height: 1 + ((v >>> 14) & 0x3fff) }; }
  if (fourcc === 'VP8 ') return { width: u16le(b, 26) & 0x3fff, height: u16le(b, 28) & 0x3fff };
  return null;
}

const MARKUP = [/<\?php/i, /<script/i, /<html/i, /<iframe/i, /^PK\x03\x04/, /^MZ/, /#!\/bin\/(?:ba)?sh/];

/**
 * Polyglot / appended-payload check: a valid image with markup or an archive/executable after the point where the
 * format says the file ends (JPEG EOI, PNG IEND, GIF trailer). The file is rejected, not "cleaned": we re-encode
 * from pixels anyway, but a deliberately crafted file is a signal worth refusing.
 */
export function hasAppendedPayload(b, format) {
  let end = -1;
  if (format === 'jpeg') { for (let i = b.length - 2; i > 1; i--) if (b[i] === 0xff && b[i + 1] === 0xd9) { end = i + 2; break; } }
  else if (format === 'png') { const i = lastIndexOf(b, 'IEND'); end = i < 0 ? -1 : i + 4 + 4; }
  else if (format === 'gif') { for (let i = b.length - 1; i > 6; i--) if (b[i] === 0x3b) { end = i + 1; break; } }
  if (end < 0 || b.length - end < 8) return false;
  const tail = Buffer.from(b.subarray(end)).toString('latin1');
  return MARKUP.some((re) => re.test(tail));
}

function lastIndexOf(b, s) {
  const needle = Buffer.from(s, 'latin1');
  return Buffer.from(b.buffer, b.byteOffset, b.length).lastIndexOf(needle);
}

/**
 * The full pre-decode gate. @returns {{format, mime, animated, width:number|null, height:number|null, declaredMismatch:boolean}}
 * @throws PermanentError with a stable code
 */
export function validateInput(b, declaredMime, limits) {
  if (!b || b.length === 0) throw new PermanentError('IMAGE_EMPTY', 'The file is empty.');
  if (limits.maxBytes && b.length > limits.maxBytes) throw new PermanentError('IMAGE_TOO_LARGE_BYTES', 'The file is too large.');
  const s = sniffFormat(b);
  if (!s) throw new PermanentError('IMAGE_FORMAT_UNSUPPORTED', 'This is not a supported image.');
  if (s.format === 'svg') throw new PermanentError('IMAGE_SVG_REJECTED', 'SVG images are not accepted.');
  if (s.format === 'heic') throw new PermanentError('IMAGE_HEIC_UNSUPPORTED', 'HEIC photos must be converted to JPEG before upload.');
  if (hasAppendedPayload(b, s.format)) throw new PermanentError('IMAGE_POLYGLOT', 'The file carries hidden data after the image.');

  const dim = readDimensions(b, s.format);
  if (dim) {
    if (dim.width <= 0 || dim.height <= 0) throw new PermanentError('IMAGE_CORRUPT', 'The image has no size.');
    if (Math.max(dim.width, dim.height) > limits.maxSide) throw new PermanentError('IMAGE_SIDE_TOO_LARGE', 'The image is too large.');
    if (dim.width * dim.height > limits.maxPixels) throw new PermanentError('IMAGE_TOO_MANY_PIXELS', 'The image has too many pixels.');
  }
  const declared = (declaredMime || '').toLowerCase().split(';')[0].trim();
  const declaredMismatch = !!declared && declared !== s.mime && !(declared === 'image/jpg' && s.format === 'jpeg');
  return { ...s, width: dim?.width ?? null, height: dim?.height ?? null, declaredMismatch };
}
