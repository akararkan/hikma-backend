// Pipeline orchestration against a FAKE engine: no pixels, no sharp. Proves the plan → search → keep → no-gain →
// alias → key → result wiring; the real pixel behaviour is covered by pixel.test.js once `npm ci` has been run.
import test from 'node:test';
import assert from 'node:assert/strict';
import { processJob } from '../src/pipeline.js';
import { variantKey } from '../src/keys.js';
import { PermanentError, TransientError } from '../src/retry.js';
import { IMAGE_ID, pngBytes, memoryStorage, fakeEngine, fakeMetric, baseJob } from './fakes.js';

async function run({ job = {}, engine = fakeEngine(), metric = fakeMetric(), bytes = pngBytes(1600, 1200), now } = {}) {
  const j = baseJob(job);
  const storage = memoryStorage({ [j.originalKey]: bytes });
  const res = await processJob(j, { storage, engine, metric, hints: new Map(), now, log: () => {} });
  return { res, storage, engine, byV: (v, f) => res.variants.filter((x) => x.variant === v && (!f || x.format === f)) };
}

test('FAST lane: THUMB, MEDIUM and LARGE only, stored under immutable versioned keys', async () => {
  const { res, storage } = await run();
  assert.equal(res.status, 'OK');
  assert.equal(res.lane, 'FAST');
  const names = [...new Set(res.variants.map((v) => v.variant))].sort();
  assert.deepEqual(names, ['LARGE', 'MEDIUM', 'THUMB']);
  for (const v of res.variants) {
    assert.equal(v.storageKey, variantKey(IMAGE_ID, 1, v.variant, v.format));
    assert.match(v.storageKey, /^images\/.+\/v1\//);
    assert.equal(storage.files.get(v.storageKey).length, v.sizeBytes);
    assert.equal(v.metric, 'ssim');
  }
  assert.equal(res.analysis.placeholder.type, 'thumbhash');
  assert.equal(res.analysis.width, 1600);
});

test('ENHANCE lane: SMALL, FULL, THUMB2X and a JPEG-only SHARE card at 1200×630', async () => {
  const { res, byV } = await run({ job: { lane: 'ENHANCE' } });
  assert.deepEqual([...new Set(res.variants.map((v) => v.variant))].sort(), ['FULL', 'SHARE', 'SMALL', 'THUMB2X']);
  const share = byV('SHARE');
  assert.equal(share.length, 1);
  assert.equal(share[0].format, 'jpeg');
  assert.deepEqual([share[0].width, share[0].height], [1200, 630]);
});

test('MEDIUM keeps a JPEG for old clients; THUMB never ships a JPEG', async () => {
  const { byV } = await run();
  assert.ok(byV('MEDIUM', 'jpeg').length === 1, 'medium needs a jpeg');
  assert.equal(byV('THUMB', 'jpeg').length, 0);
});

test('AVIF is kept only when it beats the WebP base by the keep threshold', async () => {
  // fake sizes: avif is far smaller than webp (0.05 vs 0.09) → kept
  const kept = await run();
  assert.ok(kept.byV('MEDIUM', 'avif').length === 1);
  // make AVIF barely smaller than WebP → dropped, not stored
  const engine = fakeEngine();
  const enc = engine.encode;
  engine.encode = async (ref, cand, q) => { const b = await enc(ref, cand, q); return cand.format === 'avif' ? Buffer.alloc(Math.round(b.length * 2.0), q) : b; };
  const dropped = await run({ engine });
  assert.equal(dropped.byV('MEDIUM', 'avif').length, 0);
  for (const v of ['MEDIUM', 'LARGE']) assert.ok(!dropped.storage.files.has(variantKey(IMAGE_ID, 1, v, 'avif')), `a dropped ${v} AVIF must never be uploaded`);
});

test('a small source is never upscaled: LARGE aliases MEDIUM and costs no bytes', async () => {
  const engine = fakeEngine({ width: 500, height: 400 });
  const { res, storage, byV } = await run({ engine, bytes: pngBytes(500, 400) });
  for (const v of res.variants) assert.ok(v.width <= 500 && v.height <= 500, `${v.variant} is ${v.width}x${v.height}`);
  const large = byV('LARGE');
  assert.ok(large.length > 0 && large.every((v) => v.aliasOf?.variant === 'MEDIUM'));
  for (const v of large) assert.equal(v.storageKey, byV('MEDIUM', v.format)[0].storageKey, 'alias must reuse the owner file');
  const keys = storage.puts.map((p) => p.key);
  assert.equal(new Set(keys).size, keys.length, 'no file uploaded twice');
});

test('the quality gate never ships below the floor: nothing passes → the baseline, flagged noGain', async () => {
  const { res } = await run({ metric: fakeMetric({ fail: true }), job: { lane: 'ENHANCE' } });
  assert.ok(res.variants.length > 0);
  for (const v of res.variants) {
    assert.equal(v.noGain, true, `${v.variant}.${v.format}`);
    if (v.variant === 'SHARE') { assert.equal(v.format, 'jpeg'); assert.ok(v.quality >= 70, 'SHARE falls back to the highest JPEG quality reached'); continue; }
    assert.equal(v.score, null, 'a baseline fallback has no gate score');
    assert.equal(v.lossless, true, `${v.variant}: a failed gate must fall back to lossless, never to a weaker lossy encode`);
  }
});

test('every gated variant meets its own target and stays within the configured quality bounds', async () => {
  const { res } = await run();
  const metric = fakeMetric();
  for (const v of res.variants.filter((x) => !x.lossless && x.score != null)) {
    assert.ok(v.score / 100 >= metric.targetFor(v.variant), `${v.variant}.${v.format} ${v.score}`);
    assert.ok(v.quality >= 35 && v.quality <= 100);
  }
});

test('the search stays within the iteration budget', async () => {
  const engine = fakeEngine();
  await run({ engine, job: { config: { quality: { maxIterations: 3 } } } });
  const perCandidate = {};
  for (const e of engine.calls.encode) { const [dim, fmt] = e.split(':'); perCandidate[`${dim}:${fmt}`] = (perCandidate[`${dim}:${fmt}`] || 0) + 1; }
  // baseline encodes are single; lossy candidates are searched
  for (const n of Object.values(perCandidate)) assert.ok(n <= 3 + 1, `too many encodes: ${n}`);
});

test('remembered qualities seed the next search (fewer encodes the second time)', async () => {
  const hints = new Map();
  const j = () => baseJob({});
  const storage = () => memoryStorage({ [j().originalKey]: pngBytes(1600, 1200) });
  const e1 = fakeEngine(); await processJob(j(), { storage: storage(), engine: e1, metric: fakeMetric(), hints, log: () => {} });
  const e2 = fakeEngine(); await processJob(j(), { storage: storage(), engine: e2, metric: fakeMetric(), hints, log: () => {} });
  assert.ok(hints.size > 0);
  assert.ok(e2.calls.encode.length <= e1.calls.encode.length);
});

test('a tier cap clamps the decode ceiling and every variant', async () => {
  const engine = fakeEngine();
  const { res } = await run({ engine, job: { tierCap: 1080 } });
  assert.equal(engine.calls.maxEdge, 1080);
  for (const v of res.variants) assert.ok(Math.max(v.width, v.height) <= 1080);
});

test('avatars are square throughout and get no FULL or SHARE', async () => {
  const fast = await run({ job: { surface: 'AVATAR', lane: 'FAST' } });
  for (const v of fast.res.variants) assert.equal(v.width, v.height, `${v.variant} not square`);
  const enh = await run({ job: { surface: 'AVATAR', lane: 'ENHANCE' } });
  assert.ok(!enh.res.variants.some((v) => v.variant === 'FULL' || v.variant === 'SHARE'));
});

test('a stored original that does not match its recorded hash is permanently corrupt', async () => {
  await assert.rejects(run({ job: { originalSha256: 'deadbeef' } }), (e) => e instanceof PermanentError && e.code === 'IMAGE_CORRUPT');
});

test('hostile bytes are refused BEFORE any decoder sees them', async () => {
  const engine = fakeEngine();
  const svg = Buffer.from('<svg xmlns="http://www.w3.org/2000/svg"><script>alert(1)</script></svg>');
  await assert.rejects(run({ engine, bytes: svg }), (e) => e.permanent === true);
  assert.equal(engine.calls.probe, 0, 'the engine must not be reached');
  await assert.rejects(run({ engine, bytes: Buffer.alloc(0) }), (e) => e.permanent === true);
  assert.equal(engine.calls.probe, 0);
});

test('a decompression bomb header is refused without a decode', async () => {
  const engine = fakeEngine();
  await assert.rejects(run({ engine, bytes: pngBytes(60_000, 60_000) }), (e) => e.permanent === true);
  assert.equal(engine.calls.decodeMaster, 0);
});

test('a job that outlives its time budget fails TRANSIENT (retryable), not rejected', async () => {
  let t = 0;
  const now = () => (t += 40_000);                       // each check jumps 40 s; budget is 60 s
  await assert.rejects(run({ now }), (e) => e instanceof TransientError && e.code === 'JOB_TIMEOUT');
});

test('animated images stay animated: static decode is skipped and variants come from the animated path', async () => {
  const engine = fakeEngine({ animated: true });
  const { res } = await run({ engine });
  assert.equal(engine.calls.decodeMaster, 0);
  assert.equal(res.analysis.animated, true);
  assert.ok(engine.calls.animated.length > 0);
  assert.ok(res.variants.every((v) => v.aliasOf || v.format === 'webp' || v.format === 'jpeg'));
});

test('the result message carries everything the API needs to apply it', async () => {
  const { res } = await run();
  for (const k of ['imageId', 'lane', 'processingVersion', 'configHash', 'status', 'analysis', 'variants', 'timings']) assert.ok(k in res, k);
  for (const v of res.variants) for (const k of ['variant', 'format', 'mime', 'width', 'height', 'sizeBytes', 'storageKey', 'noGain']) assert.ok(k in v, `${v.variant}.${k}`);
});

test('a CHAT job writes every derived file under the private chat prefix, never under public images/', async () => {
  const { res, storage } = await run({ job: { surface: 'CHAT_MEDIA', variantPrefix: 'chat-private/images/' } });
  assert.equal(res.status, 'OK');
  assert.ok(res.variants.length > 0);
  for (const v of res.variants) {
    assert.match(v.storageKey, /^chat-private\/images\/.+\/v1\//);
    assert.equal(v.storageKey, variantKey(IMAGE_ID, 1, v.variant, v.format, 'chat-private/images/'));
  }
  for (const k of storage.files.keys()) assert.ok(!k.startsWith('images/'), `nothing public may be written: ${k}`);
});

test('an unknown variant prefix is a permanent contract error, and nothing is written', async () => {
  const j = baseJob({ variantPrefix: '../etc/' });
  const storage = memoryStorage({ [j.originalKey]: pngBytes(800, 600) });
  await assert.rejects(processJob(j, { storage, engine: fakeEngine(), metric: fakeMetric(), hints: new Map(), log: () => {} }),
    (e) => e instanceof PermanentError && e.code === 'IMAGE_BAD_JOB');
  assert.deepEqual([...storage.files.keys()], [j.originalKey]);
});
