/**
 * One job, end to end (spec §3–§7, §9.3). Orchestration only — every DECISION (which sizes, which formats, which
 * quality, keep or drop) lives in the pure modules next to it and is unit-tested there; every PIXEL operation lives
 * behind the `engine` seam (engine.js), so this file runs unchanged against a fake engine in tests.
 *
 *   fetch original → validate bytes → probe → decode ONE master → analyse → for each planned variant of this lane:
 *   render it from the master → try the candidate formats (quality-searched against the metric) → keep per policy →
 *   upload → report.
 *
 * Real sharp execution is NOT verified in the sandbox this was written in (sharp could not be installed there).
 */
import crypto from 'node:crypto';
import { merge, DEFAULTS } from './config.js';
import { validateInput } from './sniff.js';
import { planVariants, forLane, allowAvif } from './variants.js';
import { searchQuality, startQuality } from './quality.js';
import { candidatesFor, pickKept, noGain, isTiny } from './formats.js';
import { variantKey, MIME_OF, resolvePrefix } from './keys.js';
import { createMetric } from './metric.js';
import { TransientError, PermanentError } from './retry.js';

/** Converged qualities remembered per (class, variant, format) to start the next search near the answer (§4.2). */
const sharedHints = new Map();
const hintKey = (cls, variant, format) => `${cls}:${variant}:${format}`;

const sha256 = (b) => crypto.createHash('sha256').update(b).digest('hex');

let defaultEngine = null;
async function engineOf(deps) {
  if (deps.engine) return deps.engine;
  if (!defaultEngine) defaultEngine = (await import('./engine.js')).createSharpEngine(deps.infra);
  return defaultEngine;
}

/**
 * @param {object} job   JobMessage from the API (imageId, lane, originalKey, processingVersion, surface, tierCap, config…)
 * @param {{storage:object, metric?:object, engine?:object, hints?:Map, log?:Function, now?:()=>number}} deps
 * @returns {Promise<object>} ResultMessage
 */
export async function processJob(job, deps) {
  const now = deps.now || Date.now;
  const t0 = now();
  const cfg = merge(DEFAULTS, job.config);
  const deadline = t0 + cfg.limits.jobTimeoutSeconds * 1000;
  const { storage, log } = deps;
  const metric = deps.metric || createMetric(cfg);
  const engine = await engineOf(deps);
  const hints = deps.hints || sharedHints;
  const checkTime = () => { if (now() > deadline) throw new TransientError('JOB_TIMEOUT', 'The job exceeded its time budget.'); };

  // Where derived files go is decided by the API (public `images/` or private `chat-private/images/`); an unknown
  // prefix is a contract violation, not a transient problem — refuse the job instead of writing anywhere else.
  try { resolvePrefix(job.variantPrefix); } catch (e) { throw new PermanentError('IMAGE_BAD_JOB', e.message); }

  // ── 1. the original, validated by CONTENT before any decoder sees it ──
  const bytes = await storage.get(job.originalKey);
  const sha = sha256(bytes);
  if (job.originalSha256 && job.originalSha256 !== sha && job.source === 'UPLOAD') {
    throw new PermanentError('IMAGE_CORRUPT', 'The stored original does not match its recorded hash.');
  }
  const sniffed = validateInput(bytes, null, { ...cfg.limits, maxBytes: cfg.limits.maxBytes ?? 26_214_400 });
  const info = await engine.probe(bytes, sniffed, cfg.limits);
  checkTime();

  // ── 2. one decoded master, then everything else derives from it ──
  const maxEdge = Math.min(cfg.variants.full, job.tierCap || Infinity);
  const plan = planVariants({ width: info.orientedWidth, height: info.orientedHeight }, cfg, { surface: job.surface, tierCap: job.tierCap });
  const analysisBase = {
    format: sniffed.format, mime: sniffed.mime, width: info.orientedWidth, height: info.orientedHeight,
    animated: info.animated, orientation: info.orientation || 1, sha256: sha, sizeBytes: bytes.length,
  };

  if (info.animated) {
    const variants = await processAnimated(bytes, job, cfg, plan, storage, engine);
    return result(job, now, t0, 'animated', { ...analysisBase, hasRealAlpha: !!info.hasAlpha, contentClass: 'GRAPHIC' }, variants);
  }

  const master = await engine.decodeMaster(bytes, cfg.limits, maxEdge);
  const a = await engine.analyseMaster(master, sniffed.format);
  const analysis = { ...analysisBase, hasRealAlpha: a.hasRealAlpha, contentClass: a.contentClass, placeholder: a.placeholder, phash: a.phash };
  checkTime();

  // ── 3. this lane's variants (owners first, then aliases) ──
  const mine = forLane(plan, job.lane);
  const variants = [];
  const kept = new Map();                              // variant → [{format, key, size, ...}]
  for (const p of mine.filter((x) => !x.aliasOf)) {
    checkTime();
    const out = await buildVariant(p, master, a, sniffed, job, cfg, { metric, storage, engine, hints, checkTime, log });
    kept.set(p.variant, out);
    variants.push(...out);
  }
  for (const p of mine.filter((x) => x.aliasOf)) {
    // collapse() keeps an alias in its owner's lane, so the owner is always in `kept` here.
    for (const t of kept.get(p.aliasOf) || []) {
      variants.push({ ...t, variant: p.variant, width: p.width, height: p.height, aliasOf: { variant: p.aliasOf, format: t.format } });
    }
  }
  return result(job, now, t0, 'static', analysis, variants);
}

function result(job, now, t0, kind, analysis, variants) {
  return {
    imageId: job.imageId, lane: job.lane, processingVersion: job.processingVersion, configHash: job.configHash,
    status: 'OK', analysis, variants, error: null, workerId: null,
    timings: { totalMs: now() - t0, kind },
  };
}

// ─────────────────────────────────────────────────────────────────────────────

async function buildVariant(p, master, a, sniffed, job, cfg, { metric, storage, engine, hints, checkTime, log }) {
  const t0 = Date.now();
  const share = p.variant === 'SHARE';
  const ref = await engine.renderVariant(master, p, { hasRealAlpha: a.hasRealAlpha, background: cfg.variants.shareBackground });
  const channels = ref.info.channels;

  // Candidates the content class suggests, narrowed to what this variant may be (§5.1) and what is sensible (§7.1).
  const tiny = isTiny(p.width, p.height, null);
  let cands = candidatesFor({ contentClass: a.contentClass, hasRealAlpha: a.hasRealAlpha && !share, variant: p.variant })
    .filter((c) => p.formats.includes(c.format))
    .filter((c) => !(c.format === 'avif' && (tiny || !allowAvif(p.width, p.height))));
  if (!cands.length) cands = [{ format: p.formats.includes('webp') ? 'webp' : p.formats[0], mode: 'lossy' }];

  const target = metric.targetFor(p.variant);
  const measured = [];
  for (const cand of cands) {
    checkTime();
    measured.push(await tryCandidate(cand, p, ref, channels, a, cfg, { metric, engine, hints, target, checkTime }));
  }

  // The safely re-encoded baseline of the SAME size, for the no-gain rule (§4.3, §7.3).
  const baseline = await baselineFor(sniffed.format, ref, channels, cfg, a, engine);

  const policy = { allowed: p.formats, keepSecondFormatThreshold: cfg.quality.keepSecondFormatThreshold, keepJpegCompat: p.variant === 'MEDIUM' || share };
  let { keep } = pickKept(measured.map((m) => ({ format: m.cand.format, size: m.buffer.length, passed: m.passed, _m: m })), policy);

  let noGainFlag = false;
  const baselineAllowed = p.formats.includes(baseline.cand.format);
  const asBaseline = () => [{ format: baseline.cand.format, size: baseline.buffer.length, passed: true, _m: { ...baseline, passed: true, score: null } }];
  if (!keep.length) {
    // No candidate passed the gate: ship the baseline (never a lower-quality encode — §4.2). If the baseline's format
    // is not one this variant may exist in, the highest-quality encode we tried is the safest alternative.
    if (baselineAllowed) keep = asBaseline();
    else if (p.formats.includes('webp')) {
      // A PNG / GIF-family baseline is not a format any variant may exist in; lossless WebP is the gate-proof
      // equivalent (identical pixels, so it passes any perceptual target by construction).
      const cand = { format: 'webp', mode: 'lossless' };
      const buffer = await engine.encode(ref, cand, null, cfg);
      keep = [{ format: 'webp', size: buffer.length, passed: true, _m: { cand, buffer, passed: true, quality: null, score: null, lossless: true } }];
    } else {
      // SHARE (JPEG only): the highest-quality encode the search reached — never a lower one.
      const best = [...measured].sort((x, y) => (y.score ?? 0) - (x.score ?? 0))[0];
      keep = [{ format: best.cand.format, size: best.buffer.length, passed: false, _m: best }];
    }
    noGainFlag = true;
  } else {
    const g = noGain(keep[0].size, baseline.buffer.length, cfg.quality.noGainThreshold);
    if (g.useBaseline) {
      noGainFlag = true;
      if (baselineAllowed && baseline.cand.format !== keep[0].format) keep = asBaseline();   // else: same family, keep and flag
    }
  }

  const out = [];
  const encodeMs = Date.now() - t0;
  for (const k of keep) {
    const m = k._m;
    const key = variantKey(job.imageId, job.processingVersion, p.variant, k.format, job.variantPrefix);
    await storage.put(key, m.buffer, MIME_OF[k.format]);
    out.push({
      variant: p.variant, format: k.format, mime: MIME_OF[k.format], width: p.width, height: p.height,
      sizeBytes: m.buffer.length, quality: m.lossless ? null : m.quality, lossless: !!m.lossless,
      effort: k.format === 'avif' ? cfg.quality.avif.effort : k.format === 'webp' ? (cfg.quality.webp.effort ?? 4) : null,
      metric: m.score == null ? null : metric.name, score: m.score == null ? null : Math.round(m.score * 10000) / 100,
      noGain: noGainFlag, aliasOf: null, storageKey: key, encodeMs,
    });
    if (!m.lossless && m.quality) hints.set(hintKey(a.contentClass, p.variant, k.format), m.quality);
  }
  log?.('variant', { imageId: job.imageId, variant: p.variant, kept: out.map((o) => `${o.format}:${o.sizeBytes}`), noGain: noGainFlag, ms: encodeMs });
  return out;
}

async function tryCandidate(cand, p, ref, channels, a, cfg, { metric, engine, hints, target, checkTime }) {
  if (cand.mode === 'lossless') {
    const buffer = await engine.encode(ref, cand, null, cfg);
    return { cand, buffer, passed: true, quality: null, score: 1, lossless: true };
  }
  const codec = codecFor(cand, cfg);
  const r = await searchQuality({
    encode: async (q) => { checkTime(); return engine.encode(ref, cand, q, cfg); },
    measure: async (buf) => {
      const dec = await engine.decodeForMetric(buf, channels);
      return metric.score(ref.data, dec.data, ref.info.width, ref.info.height, channels);
    },
    target, start: startQuality(codec, hints.get(hintKey(a.contentClass, p.variant, cand.format))),
    floor: codec.min, ceiling: codec.max, maxIterations: cfg.quality.maxIterations,
  });
  return { cand, buffer: r.buffer, passed: r.passed, quality: r.quality, score: r.score, lossless: false };
}

function codecFor(cand, cfg) {
  if (cand.format === 'webp' && cand.mode === 'nearLossless') return { start: 85, min: 60, max: 100 };
  return cfg.quality[cand.format];
}

/**
 * Baseline = what a careful re-encode of the same pixels would cost in the SOURCE's own family: lossless for
 * PNG-like sources, a single high-quality (ceiling) lossy encode for JPEG / WebP / AVIF sources. Used only to decide
 * whether optimization gained anything.
 */
async function baselineFor(srcFormat, ref, channels, cfg, a, engine) {
  if (srcFormat === 'jpeg' && channels === 3) {
    const cand = { format: 'jpeg', mode: 'lossy' };
    return { cand, buffer: await engine.encode(ref, cand, cfg.quality.jpeg.max, cfg), quality: cfg.quality.jpeg.max, lossless: false };
  }
  if (['png', 'gif', 'bmp', 'tiff'].includes(srcFormat) || a.contentClass === 'GRAPHIC') {
    const cand = { format: 'png', mode: 'lossless' };
    return { cand, buffer: await engine.encode(ref, cand, null, cfg), quality: null, lossless: true };
  }
  const cand = { format: 'webp', mode: 'lossy' };
  return { cand, buffer: await engine.encode(ref, cand, cfg.quality.webp.max, cfg), quality: cfg.quality.webp.max, lossless: false };
}

// ─────────────────────────────────────────────────────────────────────────────
//  Animated inputs (§7.4): animation is preserved as animated WebP, within frame / pixel limits — never flattened to
//  frame 1. Thumbnails and the share card are static (first frame). Not quality-searched: scoring every frame would
//  blow the time budget; fixed quality, recorded as such. GIF → MP4 is a documented future improvement.
// ─────────────────────────────────────────────────────────────────────────────

async function processAnimated(bytes, job, cfg, plan, storage, engine) {
  const out = [];
  const lane = job.lane;
  const wanted = plan.filter((p) => p.lane === lane && !p.aliasOf && ['THUMB', 'MEDIUM', 'LARGE', 'SHARE'].includes(p.variant));
  for (const p of wanted) {
    const r = await engine.animatedVariant(bytes, p, cfg);
    const key = variantKey(job.imageId, job.processingVersion, p.variant, r.format, job.variantPrefix);
    await storage.put(key, r.buffer, r.mime);
    out.push({ variant: p.variant, format: r.format, mime: r.mime, width: p.width, height: p.height, sizeBytes: r.buffer.length,
      quality: r.quality, lossless: false, effort: 4, metric: null, score: null, noGain: false, aliasOf: null, storageKey: key, encodeMs: null });
  }
  // MEDIUM / LARGE may alias each other exactly as for stills.
  for (const p of plan.filter((x) => x.lane === lane && x.aliasOf && ['MEDIUM', 'LARGE'].includes(x.aliasOf))) {
    const t = out.find((o) => o.variant === p.aliasOf);
    if (t) out.push({ ...t, variant: p.variant, width: p.width, height: p.height, aliasOf: { variant: p.aliasOf, format: t.format } });
  }
  return out;
}
