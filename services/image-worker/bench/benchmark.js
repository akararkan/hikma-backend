/**
 * Benchmark (spec §16): runs the real pipeline over a folder of images and reports bytes saved per variant/format,
 * score distribution, and time. REQUIRES sharp (`npm ci`). Produces numbers only when YOU run it on a representative
 * corpus — this repository ships none and quotes none.
 *
 *   node bench/benchmark.js /path/to/photos [--out bench/out/report.json]
 */
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { processJob } from '../src/pipeline.js';
import { createMetric } from '../src/metric.js';
import { configureSharp } from '../src/decode.js';
import { infra } from '../src/config.js';

const dir = process.argv[2];
if (!dir) { console.error('usage: node bench/benchmark.js <image-dir> [--out file.json]'); process.exit(2); }
const outIdx = process.argv.indexOf('--out');
const outFile = outIdx > 0 ? process.argv[outIdx + 1] : 'bench/out/report.json';

configureSharp(infra());
const files = (await fs.readdir(dir)).filter((f) => /\.(jpe?g|png|webp|gif|avif|tiff?)$/i.test(f));
const root = await fs.mkdtemp(path.join(os.tmpdir(), 'imgbench-'));
const storage = {
  get: (k) => fs.readFile(path.join(root, k)),
  put: async (k, b) => { await fs.mkdir(path.dirname(path.join(root, k)), { recursive: true }); await fs.writeFile(path.join(root, k), b); },
};

const rows = [];
for (const [i, f] of files.entries()) {
  const bytes = await fs.readFile(path.join(dir, f));
  const id = `00000000-0000-0000-0000-${String(i).padStart(12, '0')}`;
  const key = `originals/bench/${id}/source.bin`;
  await storage.put(key, bytes);
  for (const lane of ['FAST', 'ENHANCE']) {
    const job = { imageId: id, lane, originalKey: key, processingVersion: 1, configHash: 'bench', surface: 'POST_MEDIA', tierCap: null, source: 'UPLOAD', attempt: 0, config: {} };
    const t0 = Date.now();
    try {
      const r = await processJob(job, { storage, metric: createMetric({}), log: () => {} });
      rows.push({ file: f, lane, originalBytes: bytes.length, ms: Date.now() - t0, contentClass: r.analysis.contentClass, variants: r.variants.map((v) => ({ variant: v.variant, format: v.format, bytes: v.sizeBytes, q: v.quality, score: v.score, noGain: v.noGain, alias: !!v.aliasOf })) });
    } catch (e) { rows.push({ file: f, lane, error: e.code || e.message }); }
  }
}

const agg = {};
for (const r of rows) for (const v of r.variants || []) {
  if (v.alias) continue;
  const k = `${v.variant}.${v.format}`;
  (agg[k] ||= { n: 0, bytes: 0, orig: 0 });
  agg[k].n++; agg[k].bytes += v.bytes; agg[k].orig += r.originalBytes;
}
console.log('variant.format        n   total bytes   ratio-to-original');
for (const [k, a] of Object.entries(agg).sort()) console.log(k.padEnd(20), String(a.n).padStart(4), String(a.bytes).padStart(13), (a.bytes / a.orig).toFixed(3).padStart(10));
console.log(`\n${files.length} images, ${rows.filter((r) => r.error).length} job errors, metric: ssim (fallback, uncalibrated)`);
await fs.mkdir(path.dirname(outFile), { recursive: true });
await fs.writeFile(outFile, JSON.stringify({ metric: 'ssim-fallback', rows }, null, 1));
console.log('wrote', outFile);
