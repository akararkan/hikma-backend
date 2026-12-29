// Pure-logic tests: no sharp, no network, no pixels from a decoder. Run with `node --test test/`.
import test from 'node:test';
import assert from 'node:assert/strict';
import { planVariants, forLane, fitLongEdge } from '../src/variants.js';
import { searchQuality, startQuality } from '../src/quality.js';
import { candidatesFor, pickKept, noGain, isTiny } from '../src/formats.js';
import { nextStep, classify, PermanentError, TransientError, isPermanent } from '../src/retry.js';
import { sniffFormat, readDimensions, validateInput, hasAppendedPayload } from '../src/sniff.js';
import { hasRealAlpha, sampleStats, classify as classifyContent, dHash, hamming, toHex } from '../src/analyze.js';
import { ssimLuma, scoreRaw, createMetric, FALLBACK_TARGETS } from '../src/metric.js';
import { variantKey, safeExt } from '../src/keys.js';
import { DEFAULTS, merge, RETRY } from '../src/config.js';

const cfg = DEFAULTS;
const plan = (w, h, o) => planVariants({ width: w, height: h }, cfg, o);
const byName = (p, n) => p.find((x) => x.variant === n);

// ── §5 variants ──────────────────────────────────────────────────────────────

test('#4 a 500×400 original is never upscaled; MEDIUM/LARGE/FULL collapse to ONE file + aliases', () => {
  const p = plan(500, 400);
  assert.deepEqual([byName(p, 'MEDIUM').width, byName(p, 'MEDIUM').height], [500, 400]);
  for (const v of p) assert.ok(v.width <= 500 && v.height <= 500, `${v.variant} ${v.width}x${v.height} exceeds the source`);
  const owners = p.filter((v) => !v.aliasOf && ['MEDIUM', 'LARGE', 'FULL'].includes(v.variant));
  assert.equal(owners.length, 1, 'only one of medium/large/full owns bytes');
  assert.equal(byName(p, 'LARGE').aliasOf, 'MEDIUM');
  assert.equal(byName(p, 'FULL').aliasOf, 'MEDIUM');
});

test('a big photo gets the five documented sizes, aspect preserved, long edge capped', () => {
  const p = plan(4000, 3000);
  assert.equal(byName(p, 'SMALL').width, 320);
  assert.equal(byName(p, 'MEDIUM').width, 640);
  assert.equal(byName(p, 'LARGE').width, 1080);
  assert.equal(byName(p, 'FULL').width, 2048);
  assert.equal(byName(p, 'FULL').height, 1536);                 // 4:3 preserved
  assert.deepEqual([byName(p, 'THUMB').width, byName(p, 'THUMB').height], [150, 150]);
  assert.ok(byName(p, 'THUMB').square);
  assert.deepEqual([byName(p, 'THUMB2X').width, byName(p, 'THUMB2X').height], [300, 300]);
  assert.deepEqual([byName(p, 'SHARE').width, byName(p, 'SHARE').height], [1200, 630]);
  assert.equal(p.filter((v) => v.aliasOf).length, 0);
});

test('tiny images: thumbs never upscale, no retina twin, share shrinks to the same ratio', () => {
  const p = plan(100, 80);
  assert.equal(byName(p, 'THUMB').width, 80);                   // largest square the source can fill
  assert.equal(byName(p, 'THUMB2X'), undefined);
  assert.ok(byName(p, 'SHARE').width <= 100);
  const ratio = byName(p, 'SHARE').width / byName(p, 'SHARE').height;
  assert.ok(Math.abs(ratio - 1200 / 630) < 0.05);
});

test('portrait photos fit the long edge, not the width', () => {
  const p = plan(3024, 4032);
  assert.equal(byName(p, 'LARGE').height, 1080);
  assert.equal(byName(p, 'LARGE').width, 810);
});

test('a data-saver tier cap clamps every variant', () => {
  const p = plan(4000, 3000, { tierCap: 1080 });
  assert.ok(p.every((v) => Math.max(v.width, v.height) <= 1080));
  assert.equal(byName(p, 'FULL').aliasOf, 'LARGE');            // both landed on 1080
  assert.equal(byName(p, 'THUMB2X').width, 300);
});

test('avatars are square all the way and have no full / share', () => {
  const p = plan(2000, 1500, { surface: 'AVATAR' });
  assert.ok(p.every((v) => v.width === v.height));
  assert.equal(byName(p, 'FULL'), undefined);
  assert.equal(byName(p, 'SHARE'), undefined);
});

test('§9.3 lanes: thumb/medium/large are FAST, the rest ENHANCE; aliases follow their target', () => {
  const p = plan(4000, 3000);
  assert.deepEqual(forLane(p, 'FAST').map((v) => v.variant).sort(), ['LARGE', 'MEDIUM', 'THUMB']);
  assert.deepEqual(forLane(p, 'ENHANCE').map((v) => v.variant).sort(), ['FULL', 'SHARE', 'SMALL', 'THUMB2X']);
  const q = plan(500, 400);
  assert.equal(byName(q, 'LARGE').lane, byName(q, 'MEDIUM').lane);
});

test('§5.1 format policy per variant', () => {
  const p = plan(4000, 3000);
  assert.deepEqual(byName(p, 'THUMB').formats, ['webp', 'avif']);
  assert.ok(byName(p, 'MEDIUM').formats.includes('jpeg'));
  assert.deepEqual(byName(p, 'SHARE').formats, ['jpeg']);
  assert.ok(!byName(p, 'LARGE').formats.includes('jpeg'));
});

test('fitLongEdge never upscales', () => {
  assert.deepEqual(fitLongEdge(300, 200, 1000), { width: 300, height: 200 });
  assert.deepEqual(fitLongEdge(2000, 1000, 1000), { width: 1000, height: 500 });
});

// ── §4.2 quality search ──────────────────────────────────────────────────────

/** A fake codec: score rises with quality. */
const fake = (scoreAt) => {
  const calls = [];
  return {
    calls,
    encode: async (q) => { calls.push(q); return Buffer.from([q]); },
    measure: async (buf) => scoreAt(buf[0]),
  };
};

test('the search finds the LOWEST passing quality inside the bounds', async () => {
  const f = fake((q) => q / 100);                                // passes at >= 60
  const r = await searchQuality({ ...f, target: 0.6, start: 75, floor: 40, ceiling: 90, maxIterations: 6 });
  assert.equal(r.passed, true);
  assert.ok(r.quality >= 60 && r.quality <= 62, `converged to ${r.quality}`);
  assert.ok(r.score >= 0.6);
});

test('it never accepts an encode below the floor and never exceeds maxIterations', async () => {
  const f = fake(() => 0.99);                                    // everything passes
  const r = await searchQuality({ ...f, target: 0.5, start: 75, floor: 60, ceiling: 85, maxIterations: 5 });
  assert.equal(r.passed, true);
  assert.ok(r.quality >= 60);
  assert.ok(f.calls.length <= 5);
  assert.ok(f.calls.every((q) => q >= 60 && q <= 85));
  assert.equal(r.quality, 60);
  assert.equal(r.floorHit, true);
});

test('when even the ceiling fails it reports failure instead of lowering quality (fallback is the caller\'s job)', async () => {
  const f = fake(() => 0.2);
  const r = await searchQuality({ ...f, target: 0.9, start: 50, floor: 35, ceiling: 65, maxIterations: 5 });
  assert.equal(r.passed, false);
  assert.ok(f.calls.length <= 5);
  assert.ok(f.calls.every((q) => q >= 35 && q <= 65));
  assert.ok(f.calls.includes(65), 'the ceiling is tried before giving up');
});

test('a start that undershoots still reaches the ceiling to pass there', async () => {
  const f = fake((q) => (q >= 64 ? 0.9 : 0.5));
  const r = await searchQuality({ ...f, target: 0.8, start: 36, floor: 35, ceiling: 65, maxIterations: 4 });
  assert.equal(r.passed, true);
  assert.ok(r.quality >= 64);
});

test('startQuality clamps a remembered hint into the codec bounds', () => {
  const c = { start: 50, min: 35, max: 65 };
  assert.equal(startQuality(c, undefined), 50);
  assert.equal(startQuality(c, 10), 35);
  assert.equal(startQuality(c, 99), 65);
  assert.equal(startQuality(c, 58), 58);
});

// ── §5.1 / §4.3 format policy ────────────────────────────────────────────────

const pol = (extra = {}) => ({ allowed: ['avif', 'webp', 'jpeg'], keepSecondFormatThreshold: 0.08, keepJpegCompat: false, ...extra });
const c = (format, size, passed = true) => ({ format, size, passed });

test('#7 AVIF less than 8% smaller than WebP is deleted; only WebP is kept', () => {
  const { keep, dropped } = pickKept([c('avif', 9300), c('webp', 10000)], pol());
  assert.deepEqual(keep.map((k) => k.format), ['webp']);
  assert.ok(dropped.some((d) => d.format === 'avif' && d.reason === 'BELOW_KEEP_THRESHOLD'));
});

test('AVIF at least 8% smaller than WebP is kept next to it, best first', () => {
  const { keep } = pickKept([c('avif', 8000), c('webp', 10000)], pol());
  assert.deepEqual(keep.map((k) => k.format), ['avif', 'webp']);
});

test('MEDIUM keeps a JPEG for old clients, mail and crawlers regardless of size', () => {
  const { keep } = pickKept([c('avif', 7000), c('webp', 10000), c('jpeg', 14000)], pol({ keepJpegCompat: true }));
  assert.deepEqual(keep.map((k) => k.format), ['avif', 'webp', 'jpeg']);
  const none = pickKept([c('webp', 10000), c('jpeg', 14000)], pol({ keepJpegCompat: false }));
  assert.deepEqual(none.keep.map((k) => k.format), ['webp']);
});

test('a candidate that failed the quality gate is never kept', () => {
  const { keep, dropped } = pickKept([c('avif', 5000, false), c('webp', 10000)], pol());
  assert.deepEqual(keep.map((k) => k.format), ['webp']);
  assert.ok(dropped.some((d) => d.format === 'avif' && d.reason === 'FAILED_QUALITY_GATE'));
});

test('graphics: lossless WebP vs PNG, the smaller wins as the base', () => {
  const { keep } = pickKept([c('png', 4000), c('webp', 3000)], pol({ allowed: ['webp', 'png', 'avif'] }));
  assert.equal(keep[0].format, 'webp');
});

test('SHARE is JPEG only', () => {
  assert.deepEqual(candidatesFor({ contentClass: 'PHOTO', hasRealAlpha: false, variant: 'SHARE' }), [{ format: 'jpeg', mode: 'lossy' }]);
});

test('§6.2 candidate matrix by class and alpha', () => {
  const fmts = (o) => candidatesFor({ variant: 'MEDIUM', ...o }).map((x) => `${x.format}:${x.mode}`);
  assert.deepEqual(fmts({ contentClass: 'PHOTO', hasRealAlpha: false }), ['avif:lossy', 'webp:lossy', 'jpeg:lossy']);
  assert.ok(!fmts({ contentClass: 'PHOTO', hasRealAlpha: true }).some((x) => x.startsWith('jpeg')), 'JPEG cannot carry real alpha');
  assert.equal(fmts({ contentClass: 'GRAPHIC', hasRealAlpha: false })[0], 'webp:lossless');
  assert.ok(fmts({ contentClass: 'SCREENSHOT', hasRealAlpha: false }).includes('webp:nearLossless'));
  assert.ok(fmts({ contentClass: 'MIXED', hasRealAlpha: false }).length >= 3);
});

test('#5 the no-gain rule: under 5% smaller than the baseline → keep the baseline', () => {
  assert.equal(noGain(9700, 10000, 0.05).useBaseline, true);
  assert.equal(noGain(9400, 10000, 0.05).useBaseline, false);
  assert.equal(noGain(10500, 10000, 0.05).useBaseline, true);   // bigger is certainly no gain
  assert.ok(Math.abs(noGain(9000, 10000, 0.05).savedRatio - 0.1) < 1e-9);
});

test('tiny outputs skip lossy AVIF', () => {
  assert.equal(isTiny(32, 32, null), true);
  assert.equal(isTiny(500, 500, 1500), true);
  assert.equal(isTiny(500, 500, 90000), false);
});

// ── §9.4 retry routing ───────────────────────────────────────────────────────

test('#12 a permanent error is rejected at once — never retried', () => {
  const e = new PermanentError('IMAGE_CORRUPT');
  assert.deepEqual(nextStep(e, 1, 'FAST', RETRY), { action: 'REJECT' });
  assert.equal(isPermanent({ code: 'IMAGE_POLYGLOT' }), true);
});

test('#11 a transient error walks the backoff queues, then dead-letters after the last attempt', () => {
  const t = new TransientError('STORAGE_TIMEOUT');
  assert.deepEqual(nextStep(t, 1, 'FAST', RETRY), { action: 'RETRY', queue: 'image.retry.fast.1', delaySeconds: 5 });
  assert.deepEqual(nextStep(t, 3, 'ENHANCE', RETRY), { action: 'RETRY', queue: 'image.retry.enhance.3', delaySeconds: 120 });
  assert.equal(nextStep(t, 5, 'FAST', RETRY).action, 'DEAD');
});

test('decoder messages classify correctly; unknown errors are transient, not wrongly rejected', () => {
  assert.equal(classify(new Error('VipsJpeg: premature end of JPEG image')).code, 'IMAGE_CORRUPT');
  assert.equal(classify(new Error('Input image exceeds pixel limit')).code, 'IMAGE_TOO_MANY_PIXELS');
  assert.equal(classify(new Error('Input buffer contains unsupported image format')).code, 'IMAGE_FORMAT_UNSUPPORTED');
  const other = classify(new Error('connect ECONNRESET'));
  assert.equal(other.permanent, false);
});

// ── §11 input validation ─────────────────────────────────────────────────────

const L = { maxBytes: 26_214_400, maxPixels: 80_000_000, maxSide: 16_384 };
const be32 = (n) => { const b = Buffer.alloc(4); b.writeUInt32BE(n); return b; };
const png = (w, h, extra = Buffer.alloc(0)) => Buffer.concat([
  Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]), be32(13), Buffer.from('IHDR'), be32(w), be32(h),
  Buffer.from([8, 6, 0, 0, 0]), be32(0), be32(0), Buffer.from('IDAT'), be32(0), be32(0), Buffer.from('IEND'), be32(0), extra]);
const jpeg = (w, h, tail = Buffer.alloc(0)) => Buffer.concat([
  Buffer.from([0xff, 0xd8, 0xff, 0xe0, 0, 4, 0, 0]),
  Buffer.from([0xff, 0xc0, 0, 17, 8, h >> 8, h & 255, w >> 8, w & 255, 3, 1, 0x22, 0, 2, 0x11, 1, 3, 0x11, 1]),
  Buffer.from([0xff, 0xda, 0, 2, 0xff, 0xd9]), tail]);

test('format comes from the bytes: a PNG named .jpg is a PNG (#9)', () => {
  const v = validateInput(png(10, 10), 'image/jpeg', L);
  assert.equal(v.format, 'png');
  assert.equal(v.declaredMismatch, true);
  assert.equal(validateInput(jpeg(10, 10), 'image/jpeg', L).declaredMismatch, false);
});

test('#8 a decompression bomb is rejected from its header, before any decode', () => {
  assert.throws(() => validateInput(png(60_000, 60_000), 'image/png', L), { code: 'IMAGE_SIDE_TOO_LARGE' });
  assert.throws(() => validateInput(png(12_000, 12_000), 'image/png', L), { code: 'IMAGE_TOO_MANY_PIXELS' });   // 144 MP
  assert.doesNotThrow(() => validateInput(png(4000, 3000), 'image/png', L));
  assert.throws(() => validateInput(jpeg(30_000, 100), 'image/jpeg', L), { code: 'IMAGE_SIDE_TOO_LARGE' });
});

test('empty, oversize, unknown and SVG inputs are refused with stable codes', () => {
  assert.throws(() => validateInput(Buffer.alloc(0), 'image/png', L), { code: 'IMAGE_EMPTY' });
  assert.throws(() => validateInput(Buffer.alloc(100, 7), 'image/png', L), { code: 'IMAGE_FORMAT_UNSUPPORTED' });
  assert.throws(() => validateInput(Buffer.from('<svg xmlns="http://www.w3.org/2000/svg"><script>alert(1)</script></svg>'), 'image/png', L), { code: 'IMAGE_SVG_REJECTED' });
  assert.throws(() => validateInput(Buffer.from('<?xml version="1.0"?><svg/>'), 'image/svg+xml', L), { code: 'IMAGE_SVG_REJECTED' });
  assert.throws(() => validateInput(png(10, 10), 'image/png', { ...L, maxBytes: 20 }), { code: 'IMAGE_TOO_LARGE_BYTES' });
});

test('HEIC is refused with a clear, permanent code (policy: the mobile client converts to JPEG)', () => {
  const heic = Buffer.concat([be32(24), Buffer.from('ftypheic'), Buffer.alloc(16)]);
  assert.equal(sniffFormat(heic).format, 'heic');
  assert.throws(() => validateInput(heic, 'image/heic', L), { code: 'IMAGE_HEIC_UNSUPPORTED' });
  assert.equal(sniffFormat(Buffer.concat([be32(24), Buffer.from('ftypavif'), Buffer.alloc(16)])).format, 'avif');
});

test('a polyglot (valid image + markup/archive after its end) is rejected', () => {
  const evil = jpeg(10, 10, Buffer.from('\n<?php system($_GET["c"]); ?>'));
  assert.equal(hasAppendedPayload(evil, 'jpeg'), true);
  assert.throws(() => validateInput(evil, 'image/jpeg', L), { code: 'IMAGE_POLYGLOT' });
  assert.throws(() => validateInput(png(10, 10, Buffer.from('<script>alert(1)</script>')), 'image/png', L), { code: 'IMAGE_POLYGLOT' });
  assert.equal(hasAppendedPayload(jpeg(10, 10), 'jpeg'), false);
});

test('animation flags are read from the container', () => {
  const gif = Buffer.concat([Buffer.from('GIF89a'), Buffer.from([1, 0, 1, 0, 0, 0, 0]), Buffer.from([0x21, 0xf9, 4, 0, 0, 0, 0, 0, 0x2c]), Buffer.alloc(8), Buffer.from([0x21, 0xf9, 4, 0, 0, 0, 0, 0, 0x2c, 0x3b])]);
  assert.equal(sniffFormat(gif).format, 'gif');
  assert.equal(sniffFormat(gif).animated, true);
  const apng = png(4, 4);
  assert.equal(sniffFormat(apng).animated, false);
  assert.deepEqual(readDimensions(gif, 'gif'), { width: 1, height: 1 });
});

// ── §6.1 analysis ────────────────────────────────────────────────────────────

const rgba = (w, h, f) => { const b = new Uint8Array(w * h * 4); for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) { const [r, g, bl, a] = f(x, y); const i = (y * w + x) * 4; b[i] = r; b[i + 1] = g; b[i + 2] = bl; b[i + 3] = a ?? 255; } return b; };
let seed = 12345;
const rnd = () => (seed = (seed * 1103515245 + 12345) & 0x7fffffff) / 0x7fffffff;

test('#3 an alpha channel that is fully opaque is NOT real transparency; one transparent pixel is', () => {
  assert.equal(hasRealAlpha(rgba(8, 8, () => [10, 20, 30, 255])), false);
  assert.equal(hasRealAlpha(rgba(8, 8, (x, y) => [10, 20, 30, x === 3 && y === 3 ? 0 : 255])), true);
});

test('content classes: photo noise, flat logo, text-like UI', () => {
  const photo = rgba(200, 200, (x, y) => [(x * 3 + rnd() * 60) & 255, (y * 2 + rnd() * 60) & 255, ((x + y) + rnd() * 80) & 255]);
  const logo = rgba(200, 200, (x, y) => (x > 60 && x < 140 && y > 60 && y < 140 ? [200, 30, 30] : [255, 255, 255]));
  const ui = rgba(200, 200, (x, y) => ((x >> 1) % 5 === 0 && (y % 12) < 7 ? [20, 20, 20] : [250, 250, 250]));
  assert.equal(classifyContent(sampleStats(photo, 200, 200), 'jpeg'), 'PHOTO');
  assert.equal(classifyContent(sampleStats(logo, 200, 200), 'png'), 'GRAPHIC');
  assert.equal(classifyContent(sampleStats(ui, 200, 200), 'png'), 'SCREENSHOT');
});

test('dHash is stable for a gradient, flips with its direction, and hamming() measures the difference', () => {
  const left = new Uint8Array(72); const right = new Uint8Array(72);
  for (let y = 0; y < 8; y++) for (let x = 0; x < 9; x++) { left[y * 9 + x] = 255 - x * 25; right[y * 9 + x] = x * 25; }
  assert.equal(dHash(left), dHash(Uint8Array.from(left)));
  assert.equal(hamming(dHash(left), dHash(right)), 64);
  assert.equal(hamming(dHash(left), dHash(left)), 0);
  assert.ok(BigInt(dHash(left)) >= -(2n ** 63n) && BigInt(dHash(left)) < 2n ** 63n, 'fits a signed BIGINT');
  assert.equal(toHex(42, 77, 124), '#2a4d7c');
});

// ── §4.2 SSIM metric ─────────────────────────────────────────────────────────

test('SSIM: identical = 1, mild noise high, heavy noise low — and monotonic', () => {
  const w = 128, h = 128;
  const base = new Uint8Array(w * h).map((_, i) => ((i % w) * 2 + Math.floor(i / w)) & 255);
  const noisy = (amp) => base.map((v) => Math.max(0, Math.min(255, v + Math.round((rnd() - 0.5) * amp))));
  assert.equal(ssimLuma(base, base, w, h), 1);
  const a = ssimLuma(base, noisy(10), w, h), b = ssimLuma(base, noisy(60), w, h), c2 = ssimLuma(base, noisy(200), w, h);
  assert.ok(a > 0.9 && a > b && b > c2, `${a} ${b} ${c2}`);
});

test('the chroma guard fails a colour shift that luma SSIM cannot see', () => {
  const w = 64, h = 64;
  const ref = new Uint8Array(w * h * 3).map((_, i) => 100 + (i % 7) * 5);
  const shifted = ref.map((v, i) => (i % 3 === 0 ? Math.min(255, v + 40) : i % 3 === 2 ? Math.max(0, v - 40) : v));
  assert.ok(scoreRaw(ref, ref, w, h, 3) === 1);
  assert.ok(scoreRaw(ref, shifted, w, h, 3) <= 0.5);
});

test('the metric reports honestly that it fell back from SSIMULACRA2', () => {
  const m = createMetric({ quality: { metric: 'ssimulacra2' } });
  assert.equal(m.name, 'ssim');
  assert.equal(m.fellBack, true);
  assert.equal(m.targetFor('LARGE'), FALLBACK_TARGETS.large);
  assert.ok(m.targetFor('thumb') < m.targetFor('full'), 'thumbnails tolerate more loss than full');
});

// ── keys & config ────────────────────────────────────────────────────────────

test('storage keys match the Java side exactly (images/{id}/v{n}/{variant}.{ext})', () => {
  const id = '11111111-2222-3333-4444-555555555555';
  assert.equal(variantKey(id, 3, 'MEDIUM', 'avif'), `images/${id}/v3/medium.avif`);
  assert.equal(variantKey(id, 1, 'THUMB2X', 'webp'), `images/${id}/v1/thumb@2x.webp`);
  assert.equal(variantKey(id, 2, 'SHARE', 'jpeg'), `images/${id}/v2/share.jpg`);
  assert.equal(safeExt('../../x'), 'bin');
  assert.equal(safeExt('.JPG'), 'jpg');
});

test('job config overrides defaults deeply without mutating them', () => {
  const m = merge(DEFAULTS, { quality: { avif: { start: 48 } }, variants: { medium: 720 } });
  assert.equal(m.quality.avif.start, 48);
  assert.equal(m.quality.avif.min, 35);
  assert.equal(m.variants.medium, 720);
  assert.equal(DEFAULTS.variants.medium, 640);
});

test('variant keys: private chat prefix, private cache control, and refusal of unknown prefixes', async () => {
  const { variantKey: vk, resolvePrefix, cacheControlFor, isPrivateKey } = await import('../src/keys.js');
  const id = 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee';
  assert.equal(vk(id, 2, 'MEDIUM', 'webp', 'chat-private/images/'), `chat-private/images/${id}/v2/medium.webp`);
  assert.equal(vk(id, 2, 'MEDIUM', 'webp', null), `images/${id}/v2/medium.webp`);
  assert.equal(resolvePrefix(undefined), 'images/');
  assert.throws(() => resolvePrefix('media/'));
  assert.throws(() => resolvePrefix('chat-private/../images/'));
  assert.ok(isPrivateKey(`chat-private/images/${id}/v1/thumb.webp`));
  assert.match(cacheControlFor(`chat-private/images/${id}/v1/thumb.webp`), /^private,/);
  assert.match(cacheControlFor(`images/${id}/v1/thumb.webp`), /^public,/);
});
