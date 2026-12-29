/** Fakes for the pixel-free orchestration tests: an engine, a metric, in-memory storage and an AMQP stand-in. */
import { createMetric } from '../src/metric.js';

export const IMAGE_ID = '11111111-2222-3333-4444-555555555555';

/** A syntactically valid PNG (signature + IHDR + IEND) of the given size — enough for header-level validation. */
export function pngBytes(width, height) {
  const be = (n) => { const b = Buffer.alloc(4); b.writeUInt32BE(n); return b; };
  return Buffer.concat([Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
    be(13), Buffer.from('IHDR'), be(width), be(height), Buffer.from([8, 6, 0, 0, 0]), be(0),
    be(0), Buffer.from('IEND'), be(0)]);
}

export function memoryStorage(initial = {}) {
  const files = new Map(Object.entries(initial));
  const puts = [];
  return {
    files, puts,
    async get(k) { if (!files.has(k)) throw new Error(`missing ${k}`); return files.get(k); },
    async put(k, b, mime) { files.set(k, b); puts.push({ key: k, size: b.length, mime }); },
  };
}

const FACTOR = { avif: 0.05, webp: 0.09, jpeg: 0.12, png: 0.5 };

/**
 * Fake engine. Encoded buffers carry their quality in byte 0 and a size model by format, so the REAL quality search,
 * keep policy and no-gain logic run end to end against deterministic numbers.
 */
export function fakeEngine(over = {}) {
  const calls = { probe: 0, decodeMaster: 0, render: [], encode: [], animated: [] };
  const e = {
    name: 'fake', calls,
    width: 1600, height: 1200, animated: false, alpha: false, contentClass: 'PHOTO', orientation: 1,
    async probe() { calls.probe++; return { orientedWidth: e.width, orientedHeight: e.height, animated: e.animated, orientation: e.orientation, hasAlpha: e.alpha }; },
    async decodeMaster(bytes, limits, maxEdge) { calls.decodeMaster++; calls.maxEdge = maxEdge; return { data: Buffer.alloc(4), info: { width: e.width, height: e.height, channels: 4 } }; },
    async analyseMaster() { return { hasRealAlpha: e.alpha, contentClass: e.contentClass, placeholder: { type: 'thumbhash', value: 'AAAA', dominantColor: '#002147' }, phash: '42' }; },
    async renderVariant(master, p) { calls.render.push(p.variant); return { data: Buffer.alloc(4), info: { width: p.width, height: p.height, channels: e.alpha ? 4 : 3 } }; },
    async encode(ref, cand, q) {
      calls.encode.push(`${ref.info.width}x${ref.info.height}:${cand.format}:${cand.mode}:${q}`);
      const k = cand.mode === 'lossless' ? 0.3 : (FACTOR[cand.format] * (0.3 + (q ?? 100) / 100));
      const b = Buffer.alloc(Math.max(16, Math.round(ref.info.width * ref.info.height * k)));
      b[0] = Math.min(255, q ?? 100);
      return b;
    },
    async decodeForMetric(buf) { return { data: buf, info: {} }; },
    async animatedVariant(bytes, p) { calls.animated.push(p.variant); const jpeg = p.variant === 'SHARE'; return { buffer: Buffer.alloc(500), format: jpeg ? 'jpeg' : 'webp', mime: jpeg ? 'image/jpeg' : 'image/webp', quality: 75 }; },
    ...over,
  };
  return e;
}

/** score = 0.90 + q/1000: quality 55 → 0.955. `fail` makes every encode miss every target. */
export function fakeMetric({ fail = false, targets } = {}) {
  const base = createMetric({});
  return { ...base, name: 'ssim', targetFor: targets ? (v) => targets[v.toLowerCase()] ?? 0.955 : base.targetFor, score: (ref, dist) => (fail ? 0.5 : 0.9 + dist[0] / 1000) };
}

export function baseJob(over = {}) {
  return {
    imageId: IMAGE_ID, ownerId: 'o', lane: 'FAST', originalKey: 'originals/x/source.png', originalSha256: null,
    processingVersion: 1, configHash: 'cfg', surface: 'POST_MEDIA', tierCap: null, source: 'UPLOAD', attempt: 0,
    config: {}, ...over,
  };
}

// ── AMQP stand-in ──────────────────────────────────────────────────────────

export function fakeAmqp({ confirmFails = false } = {}) {
  const events = [];                       // ordered log: ['publish', key] | ['ack', ch] | ['nack', ch, requeue]
  const mkChannel = (name) => {
    const ch = {
      name, consumers: {}, prefetchN: null, cancelled: [],
      async prefetch(n) { ch.prefetchN = n; },
      async consume(queue, fn) { ch.consumers[queue] = fn; return { consumerTag: `${name}:${queue}` }; },
      async cancel(tag) { ch.cancelled.push(tag); },
      publish(exchange, key, body, opts) { events.push(['publish', key, JSON.parse(body.toString()), opts, exchange]); return true; },
      async waitForConfirms() { if (confirmFails) throw new Error('broker nack'); },
      ack() { events.push(['ack', name]); },
      nack(m, all, requeue) { events.push(['nack', name, requeue]); },
    };
    return ch;
  };
  const handlers = {};
  const conn = { channels: [], closed: false, handlers,
    on(ev, fn) { (handlers[ev] ||= []).push(fn); return conn; },
    emit(ev, ...a) { (handlers[ev] || []).forEach((f) => f(...a)); },
    async createConfirmChannel() { const c = mkChannel('confirm'); conn.channels.push(c); return c; },
    async createChannel() { const c = mkChannel('plain'); conn.channels.push(c); return c; },
    async close() { conn.closed = true; } };
  return { events, conn, connect: async (url) => { conn.url = url; return conn; },
    published: (key) => events.filter((e) => e[0] === 'publish' && (!key || e[1] === key)).map((e) => e[2]) };
}

export const delivery = (job) => ({ content: Buffer.from(typeof job === 'string' ? job : JSON.stringify(job)) });
