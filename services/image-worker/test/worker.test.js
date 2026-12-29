// The worker message protocol against a fake AMQP broker: claim → process → result → ack, retry / DLQ / reject
// publishing, nack when a result cannot be reported, per-lane channels, graceful shutdown. No sharp, no network.
import test from 'node:test';
import assert from 'node:assert/strict';
import { createWorker, QUEUES } from '../src/worker.js';
import { RETRY, DEFAULTS, merge } from '../src/config.js';
import { PermanentError, TransientError, classify, nextStep } from '../src/retry.js';
import { createMetric, FALLBACK_TARGETS } from '../src/metric.js';
import { fakeAmqp, delivery, baseJob, IMAGE_ID } from './fakes.js';

const infra = { amqpUrl: 'amqp://x', exchange: 'irc.topic.exchange', workerId: 'w1', fastWorkers: 2, enhanceWorkers: 1 };
const okResult = (job) => ({ imageId: job.imageId, lane: job.lane, status: 'OK', variants: [{}], timings: { totalMs: 5 } });

function build({ claim = { claimed: true }, process, amqp = fakeAmqp(), onConnectionLost } = {}) {
  const claims = [];
  const worker = createWorker({
    infra, amqp,
    api: { claim: async (j) => { claims.push(j); return typeof claim === 'function' ? claim(j) : claim; } },
    processJob: process || (async (job) => okResult(job)),
    createMetric, retry: RETRY, log: () => {}, onConnectionLost,
  });
  return { worker, amqp, claims };
}
const fastCh = (amqp) => amqp.conn.channels[0];
const enhCh = (amqp) => amqp.conn.channels[1];

test('start: a confirm channel for FAST and a separate channel for ENHANCE, each with its own prefetch', async () => {
  const { worker, amqp } = build();
  await worker.start();
  assert.equal(amqp.conn.url, 'amqp://x');
  assert.equal(fastCh(amqp).prefetchN, 2);
  assert.equal(enhCh(amqp).prefetchN, 1);
  assert.ok(QUEUES.FAST in fastCh(amqp).consumers);
  assert.ok(QUEUES.ENHANCE in enhCh(amqp).consumers);
});

test('success: claimed, processed, the result is published and ONLY THEN is the message acknowledged', async () => {
  const { worker, amqp, claims } = build();
  await worker.start();
  const job = baseJob();
  await worker.handleMessage('FAST', fastCh(amqp), delivery(job));
  assert.equal(claims.length, 1);
  const kinds = amqp.events.map((e) => e[0] + (e[1] && e[0] === 'publish' ? `:${e[1]}` : ''));
  assert.deepEqual(kinds, ['publish:image.result.ok', 'ack']);
  const [res] = amqp.published('image.result.ok');
  assert.equal(res.workerId, 'w1');
  assert.equal(amqp.events[0][3].persistent, true);
  assert.equal(amqp.events[0][4], 'irc.topic.exchange');
});

test('not claimed (a duplicate or already-done delivery): acknowledged, nothing processed, nothing published', async () => {
  let processed = 0;
  const { worker, amqp } = build({ claim: { claimed: false, reason: 'ALREADY_DONE' }, process: async (j) => { processed++; return okResult(j); } });
  await worker.start();
  await worker.handleMessage('FAST', fastCh(amqp), delivery(baseJob()));
  assert.equal(processed, 0);
  assert.deepEqual(amqp.events.map((e) => e[0]), ['ack']);
});

test('a permanent error is REPORTED as rejected and acknowledged — never retried, never dead-lettered', async () => {
  const { worker, amqp } = build({ process: async () => { throw new PermanentError('IMAGE_SVG_REJECTED', 'no svg'); } });
  await worker.start();
  await worker.handleMessage('FAST', fastCh(amqp), delivery(baseJob()));
  const [r] = amqp.published('image.result.rejected');
  assert.equal(r.status, 'REJECTED');
  assert.equal(r.error.code, 'IMAGE_SVG_REJECTED');
  assert.equal(r.error.permanent, true);
  assert.equal(amqp.published('image.dead').length, 0);
  assert.ok(!amqp.events.some((e) => e[0] === 'publish' && String(e[1]).startsWith('image.retry')));
  assert.equal(amqp.events.at(-1)[0], 'ack');
});

test('a transient error goes to the FIRST retry queue of its lane, reports RETRY, and bumps the attempt', async () => {
  const { worker, amqp } = build({ process: async () => { throw new TransientError('STORAGE_READ', 'r2 down'); } });
  await worker.start();
  await worker.handleMessage('FAST', fastCh(amqp), delivery(baseJob({ attempt: 0 })));
  assert.equal(amqp.published('image.result.retry')[0].status, 'RETRY');
  const [again] = amqp.published('image.retry.fast.1');
  assert.equal(again.attempt, 1);
  assert.equal(again.imageId, IMAGE_ID);
  assert.equal(amqp.events.at(-1)[0], 'ack');
});

test('ENHANCE retries use the enhance retry queues and are acknowledged on the ENHANCE channel', async () => {
  const { worker, amqp } = build({ process: async () => { throw new TransientError('X', 'x'); } });
  await worker.start();
  await worker.handleMessage('ENHANCE', enhCh(amqp), delivery(baseJob({ lane: 'ENHANCE', attempt: 2 })));
  assert.equal(amqp.published('image.retry.enhance.3')[0].attempt, 3);
  assert.deepEqual(amqp.events.at(-1), ['ack', 'plain']);
});

test('backoff grows and the retry queue index tracks the attempt', () => {
  const q = (a) => nextStep(new TransientError('X'), a, 'FAST', RETRY);
  assert.deepEqual([1, 2, 3, 4].map((a) => q(a).queue), ['image.retry.fast.1', 'image.retry.fast.2', 'image.retry.fast.3', 'image.retry.fast.4']);
  assert.deepEqual([1, 2, 3, 4].map((a) => q(a).delaySeconds), [5, 30, 120, 600]);
  assert.equal(q(5).action, 'DEAD');
});

test('the last attempt is dead-lettered with its reason and reported FAILED, then acknowledged', async () => {
  const { worker, amqp } = build({ process: async () => { throw new TransientError('STORAGE_WRITE', 'r2 down'); } });
  await worker.start();
  await worker.handleMessage('FAST', fastCh(amqp), delivery(baseJob({ attempt: RETRY.maxAttempts - 1 })));
  const [dead] = amqp.published('image.dead');
  assert.equal(dead.deadReason, 'STORAGE_WRITE');
  assert.equal(dead.attempt, RETRY.maxAttempts);
  assert.equal(amqp.published('image.result.failed')[0].status, 'FAILED');
  assert.equal(amqp.events.at(-1)[0], 'ack');
});

test('an unreachable API is transient (retry), not a rejection', async () => {
  const { worker, amqp } = build({ claim: async () => { throw new TransientError('API_UNREACHABLE', 'down'); } });
  await worker.start();
  await worker.handleMessage('FAST', fastCh(amqp), delivery(baseJob()));
  assert.equal(amqp.published('image.result.rejected').length, 0);
  assert.equal(amqp.published('image.retry.fast.1').length, 1);
});

test('if the result cannot be reported the message is NACKed for redelivery — the job is never lost', async () => {
  const amqp = fakeAmqp({ confirmFails: true });
  const { worker } = build({ amqp });
  await worker.start();
  await worker.handleMessage('FAST', fastCh(amqp), delivery(baseJob()));
  assert.ok(amqp.events.some((e) => e[0] === 'nack' && e[2] === true), 'must requeue');
  assert.ok(!amqp.events.some((e) => e[0] === 'ack'), 'must not ack an unreported job');
});

test('a malformed message is dropped (acknowledged) instead of poisoning the queue', async () => {
  const { worker, amqp, claims } = build();
  await worker.start();
  await worker.handleMessage('FAST', fastCh(amqp), delivery('{not json'));
  assert.equal(claims.length, 0);
  assert.deepEqual(amqp.events.map((e) => e[0]), ['ack']);
});

test('graceful shutdown: stop consuming, FINISH in-flight work, then close; a second call is a no-op', async () => {
  let release;
  const gate = new Promise((r) => { release = r; });
  const { worker, amqp } = build({ process: async (job) => { await gate; return okResult(job); } });
  await worker.start();
  fastCh(amqp).consumers[QUEUES.FAST](delivery(baseJob()));       // a slow job is now in flight
  await new Promise((r) => setImmediate(r));
  assert.equal(worker.inflightCount(), 1);
  const stopping = worker.shutdown('SIGTERM');
  await new Promise((r) => setImmediate(r));
  assert.equal(amqp.conn.closed, false, 'must not close while a job is running');
  assert.deepEqual(fastCh(amqp).cancelled, [`confirm:${QUEUES.FAST}`]);
  assert.deepEqual(enhCh(amqp).cancelled, [`plain:${QUEUES.ENHANCE}`]);
  release();
  assert.equal(await stopping, true);
  assert.equal(amqp.conn.closed, true);
  assert.ok(amqp.published('image.result.ok').length === 1, 'the in-flight job completed and reported');
  assert.equal(await worker.shutdown('SIGINT'), false);
});

test('a consumer-cancel notification (null message) is ignored', async () => {
  const { worker, amqp } = build();
  await worker.start();
  assert.doesNotThrow(() => fastCh(amqp).consumers[QUEUES.FAST](null));
});

// ── classification ─────────────────────────────────────────────────────────

test('libvips decode errors are permanent; storage / network errors are transient; unknown errors retry', () => {
  assert.equal(classify(new Error('VipsJpeg: premature end of JPEG file')).permanent, true);
  assert.equal(classify(new Error('Input buffer contains unsupported image format')).code, 'IMAGE_FORMAT_UNSUPPORTED');
  assert.equal(classify(new Error('Input image exceeds pixel limit')).code, 'IMAGE_TOO_MANY_PIXELS');
  assert.equal(classify(new TransientError('STORAGE_READ', 'x')).permanent, false);
  assert.equal(classify(new Error('ECONNRESET')).permanent, false);
});

// ── config merge ───────────────────────────────────────────────────────────

test('config merge: the job slice overrides deeply and leaves every other default in place; inputs are never mutated', () => {
  const snapshot = JSON.stringify(DEFAULTS);
  const m = merge(DEFAULTS, { quality: { webp: { max: 90 }, targets: { medium: 99 } }, variants: { thumb: 120 } });
  assert.equal(m.quality.webp.max, 90);
  assert.equal(m.quality.webp.min, DEFAULTS.quality.webp.min);
  assert.equal(m.quality.targets.medium, 99);
  assert.equal(m.quality.targets.thumb, DEFAULTS.quality.targets.thumb);
  assert.equal(m.variants.thumb, 120);
  assert.equal(m.variants.full, 2048);
  assert.equal(JSON.stringify(DEFAULTS), snapshot, 'DEFAULTS must not be mutated');
  assert.deepEqual(merge(DEFAULTS, undefined), JSON.parse(snapshot));
  assert.deepEqual(merge(DEFAULTS, { quality: { avif: null } }).quality.avif, null);   // an explicit null is honoured, not ignored
});

// ── metric / targets ───────────────────────────────────────────────────────

test('metric: targets are always in the scale of the metric that RUNS — SSIMULACRA2-scale numbers are never used for SSIM', () => {
  const m = createMetric({ quality: { metric: 'ssimulacra2', targets: { medium: 70 }, ssimTargets: { medium: 0.96 } } });
  assert.equal(m.name, 'ssim');
  assert.equal(m.wanted, 'ssimulacra2');
  assert.equal(m.fellBack, true);
  assert.equal(m.targetFor('MEDIUM'), 0.96);
  assert.equal(m.targetFor('large'), FALLBACK_TARGETS.large);
  // out-of-scale values in ssimTargets (65, 0, negatives) are refused and the built-in default stands
  const bad = createMetric({ quality: { ssimTargets: { medium: 65, large: 0, full: -1 } } });
  assert.equal(bad.targetFor('medium'), FALLBACK_TARGETS.medium);
  assert.equal(bad.targetFor('large'), FALLBACK_TARGETS.large);
  assert.equal(bad.fellBack, false);
});

test('metric: every planned variant has a target, including thumb2x and share', () => {
  const m = createMetric({});
  for (const v of ['THUMB', 'THUMB2X', 'SMALL', 'MEDIUM', 'LARGE', 'FULL', 'SHARE']) {
    const t = m.targetFor(v);
    assert.ok(t > 0.9 && t < 1, `${v} → ${t}`);
  }
});

// ── health & connection loss ───────────────────────────────────────────────

test('a lost broker connection is fatal (so the supervisor restarts the worker) and flips the health state', async () => {
  let lost = 0;
  const { worker, amqp } = build({ onConnectionLost: () => { lost++; } });
  await worker.start();
  assert.equal(worker.isHealthy(), true);
  amqp.conn.emit('close');
  assert.equal(lost, 1);
  assert.equal(worker.isHealthy(), false);
});

test('a deliberate shutdown closing the connection is NOT reported as a loss', async () => {
  let lost = 0;
  const { worker, amqp } = build({ onConnectionLost: () => { lost++; } });
  await worker.start();
  await worker.shutdown('SIGTERM');
  amqp.conn.emit('close');
  assert.equal(lost, 0);
  assert.equal(worker.isHealthy(), false);
});

test('heartbeat file: fresh when just written, stale when old or missing', async () => {
  const { writeHeartbeat, isFresh } = await import('../src/health.js');
  const os = await import('node:os'); const path = await import('node:path'); const fs = await import('node:fs');
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'hb-'));
  const f = path.join(dir, 'sub', 'heartbeat');
  assert.equal(isFresh(f), false);
  writeHeartbeat(f);
  assert.equal(isFresh(f), true);
  assert.equal(isFresh(f, Date.now() + 120_000), false);
});
