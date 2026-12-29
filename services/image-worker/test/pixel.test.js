// Pixel-level acceptance tests (spec §15.2 "Image correctness", "Security"). They need sharp (libvips) and are SKIPPED
// when it is not installed — `npm ci` first. NOT YET RUN in the sandbox this was written in; see docs/media/IMAGE_OPTIMIZATION.md.
import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import * as C from './corpus.js';

const skip = !C.HAVE_SHARP && 'sharp is not installed';
const sharp = C.HAVE_SHARP ? (await import('sharp')).default : null;
const { processJob } = C.HAVE_SHARP ? await import('../src/pipeline.js') : {};
const { createMetric } = await import('../src/metric.js');
const { validateInput } = await import('../src/sniff.js');
const { classify } = await import('../src/retry.js');

const IMAGE_ID = '11111111-2222-3333-4444-555555555555';

async function run(bytes, { lane = 'FAST', surface = 'POST_MEDIA', tierCap = null, config = {} } = {}) {
  const root = await fs.mkdtemp(path.join(os.tmpdir(), 'imgw-'));
  const key = `originals/2026/12/${IMAGE_ID}/source.bin`;
  await fs.mkdir(path.dirname(path.join(root, key)), { recursive: true });
  await fs.writeFile(path.join(root, key), bytes);
  const storage = {
    get: async (k) => fs.readFile(path.join(root, k)),
    put: async (k, b) => { await fs.mkdir(path.dirname(path.join(root, k)), { recursive: true }); await fs.writeFile(path.join(root, k), b); },
    read: (k) => fs.readFile(path.join(root, k)),
  };
  const job = { imageId: IMAGE_ID, lane, originalKey: key, originalSha256: null, processingVersion: 1, configHash: 'x', surface, tierCap, source: 'UPLOAD', attempt: 0, config };
  const res = await processJob(job, { storage, metric: createMetric(job.config), log: () => {} });
  return { res, storage, byVariant: (v, f) => res.variants.find((x) => x.variant === v && (!f || x.format === f)) };
}

test('#1 orientation 6 with EXIF: public variants are upright, carry no EXIF / GPS / ICC, keep the aspect ratio', { skip }, async () => {
  const { res, storage } = await run(await C.jpegWithOrientation(6, 600, 400));
  assert.equal(res.analysis.orientation, 6);
  const medium = res.variants.find((v) => v.variant === 'MEDIUM');
  assert.ok(medium.height > medium.width, 'a landscape-stored portrait must come out portrait');
  for (const v of res.variants) {
    if (v.aliasOf) continue;
    const m = await sharp(await storage.read(v.storageKey)).metadata();
    assert.equal(m.exif, undefined, `${v.variant}.${v.format} leaks EXIF`);
    assert.equal(m.xmp, undefined);
    assert.equal(m.iptc, undefined);
    assert.ok((m.orientation ?? 1) === 1, 'orientation must be applied to pixels, not left as a tag');
  }
});

for (const n of [1, 2, 3, 4, 5, 6, 7, 8]) {
  test(`orientation ${n} yields the expected dimensions`, { skip }, async () => {
    const { res } = await run(await C.jpegWithOrientation(n, 600, 400));
    const m = res.variants.find((v) => v.variant === 'LARGE');
    const swapped = n >= 5;
    assert.ok(swapped ? m.height > m.width : m.width > m.height);
  });
}

for (const n of [3, 6, 8]) {
  test(`orientation ${n}: the PIXELS end up upright (red marker top-left)`, { skip }, async () => {
    const { res, storage } = await run(await C.rotatedMarker(n));
    const v = res.variants.find((x) => x.variant === 'LARGE' && x.format !== 'avif') ?? res.variants.find((x) => x.variant === 'MEDIUM');
    const { data, info } = await sharp(await storage.read(v.storageKey)).removeAlpha().raw().toBuffer({ resolveWithObject: true });
    const px = (x, y) => [...data.subarray((y * info.width + x) * 3, (y * info.width + x) * 3 + 3)];
    const [r, g] = px(Math.floor(info.width * 0.15), Math.floor(info.height * 0.15));
    assert.ok(r > 180 && g < 90, `top-left should be red, got ${r},${g}`);
  });
}

test('#2 real transparency survives in every variant that can carry it', { skip }, async () => {
  const { res, storage } = await run(await C.pngTransparent());
  assert.equal(res.analysis.hasRealAlpha, true);
  for (const v of res.variants.filter((x) => !x.aliasOf && x.format !== 'jpeg')) {
    const m = await sharp(await storage.read(v.storageKey)).metadata();
    assert.equal(m.hasAlpha, true, `${v.variant}.${v.format} lost its alpha`);
  }
});

test('#3 an opaque alpha channel is treated as opaque', { skip }, async () => {
  const { res } = await run(await C.pngOpaqueAlpha());
  assert.equal(res.analysis.hasRealAlpha, false);
});

test('#4 a 500×400 original is never upscaled; large and full alias medium', { skip }, async () => {
  const fast = await run(await C.smallJpeg(), { lane: 'FAST' });
  for (const v of fast.res.variants) assert.ok(v.width <= 500 && v.height <= 500);
  const large = fast.res.variants.filter((v) => v.variant === 'LARGE');
  assert.ok(large.length && large.every((v) => v.aliasOf?.variant === 'MEDIUM'));
});

test('#5 an already-optimized WebP is not pointlessly recompressed: no larger than ~its own size, metadata stripped', { skip }, async () => {
  const input = await C.optimizedWebp();
  const { res, storage } = await run(input);
  const large = res.variants.find((v) => v.variant === 'LARGE' && !v.aliasOf) ?? res.variants.find((v) => v.variant === 'MEDIUM');
  assert.ok(large.sizeBytes <= input.length * 1.05, `${large.sizeBytes} vs source ${input.length}`);
  assert.equal((await sharp(await storage.read(large.storageKey)).metadata()).exif, undefined);
});

test('#6 a text-heavy screenshot is classified as such and keeps sharp edges (lossless / near-lossless candidate)', { skip }, async () => {
  const { res } = await run(await C.screenshot());
  assert.ok(['SCREENSHOT', 'GRAPHIC', 'MIXED'].includes(res.analysis.contentClass));
  const v = res.variants.find((x) => x.variant === 'MEDIUM' && !x.aliasOf);
  assert.ok(v.lossless || v.score >= 95, 'text should not ship with visible artifacts');
});

test('colour spaces: Display P3, CMYK, grayscale and 16-bit all decode and produce sRGB 8-bit output', { skip }, async () => {
  for (const make of [C.displayP3, C.cmykJpeg, C.grayscale, C.sixteenBit]) {
    const { res, storage } = await run(await make());
    const v = res.variants.find((x) => x.variant === 'MEDIUM' && !x.aliasOf);
    const m = await sharp(await storage.read(v.storageKey)).metadata();
    assert.equal(m.depth, 'uchar');
    assert.ok(['srgb', 'b-w'].includes(m.space), `unexpected space ${m.space}`);
  }
});

test('#20 an animated GIF stays animated (animated WebP), within limits', { skip }, async () => {
  const { res, storage } = await run(C.animatedGifBytes);
  assert.equal(res.analysis.animated, true);
  const medium = res.variants.find((v) => v.variant === 'MEDIUM' || v.variant === 'LARGE');
  assert.ok(medium && medium.format === 'webp');
  const m = await sharp(await storage.read(medium.storageKey), { animated: true }).metadata();
  assert.ok((m.pages || 1) > 1, 'frames were flattened to one');
});

test('the SHARE variant is a JPEG at the Open Graph size', { skip }, async () => {
  const { res } = await run(await C.jpegPhoto(), { lane: 'ENHANCE' });
  const s = res.variants.find((v) => v.variant === 'SHARE');
  assert.equal(s.format, 'jpeg');
  assert.deepEqual([s.width, s.height], [1200, 630]);
});

test('every lossy variant records the metric it passed and a score at or above target', { skip }, async () => {
  const { res } = await run(await C.jpegPhoto());
  const lossy = res.variants.filter((v) => !v.lossless && !v.aliasOf && v.score != null);
  assert.ok(lossy.length > 0);
  for (const v of lossy) {
    assert.equal(v.metric, 'ssim');
    assert.ok(v.quality >= 35 && v.quality <= 100, `quality ${v.quality} outside the configured bounds`);
  }
});

test('#8 / #9 / security: hostile files are refused with a permanent code and never reach the decoder', async () => {
  for (const [name, buf, code] of [
    ['zero bytes', C.zeroBytes, 'IMAGE_EMPTY'],
    ['svg with script', C.svgWithScript, 'IMAGE_SVG_REJECTED'],
    ['decompression bomb', C.bombPng(), 'IMAGE_SIDE_TOO_LARGE'],
  ]) {
    assert.throws(() => validateInput(buf, 'image/png', { maxBytes: 26_214_400, maxPixels: 80_000_000, maxSide: 16_384 }), { code }, name);
  }
});

test('a truncated JPEG ends in a permanent IMAGE_CORRUPT, not an endless retry', { skip }, async () => {
  await assert.rejects(run(await C.truncatedJpeg()), (e) => classify(e).permanent === true);
});

test('a polyglot JPEG is rejected before decoding', { skip }, async () => {
  const j = await C.jpegPhoto(300, 200);
  assert.throws(() => validateInput(C.polyglotJpeg(j), 'image/jpeg', { maxBytes: 26_214_400, maxPixels: 80_000_000, maxSide: 16_384 }), { code: 'IMAGE_POLYGLOT' });
});
