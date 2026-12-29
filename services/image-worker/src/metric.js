/**
 * Perceptual quality metric (spec §4.2).
 *
 * The spec PREFERS SSIMULACRA2 and allows SSIM "as a fallback if the preferred tool is unavailable — record which
 * metric was used". Only SSIM is implemented and verified here; {@link createMetric} reports which one it used so
 * every variant row stores it (`quality_metric`). Because SSIM and SSIMULACRA2 are on different scales, SSIM carries
 * its own targets (`FALLBACK_TARGETS`) — UNCALIBRATED starting points that the benchmark (`npm run benchmark`) exists
 * to tune against the visual review sheet.
 *
 * SSIM: luma, 8×8 windows on a stride, constants per Wang et al. 2004. A chroma guard rejects colour shifts that luma
 * SSIM cannot see (red/saturated edges, banding in gradients).
 */

const C1 = (0.01 * 255) ** 2;
const C2 = (0.03 * 255) ** 2;

/** SSIM targets standing in for the SSIMULACRA2 targets of the spec table. UNCALIBRATED — see benchmark. */
export const FALLBACK_TARGETS = { thumb: 0.935, thumb2x: 0.94, small: 0.94, medium: 0.955, large: 0.965, full: 0.97, share: 0.955 };

/** Maximum mean absolute chroma error (0..255 scale) a candidate may have, whatever its luma score. */
export const CHROMA_GUARD = 3.0;

function toLuma(buf, w, h, channels) {
  const out = new Uint8Array(w * h);
  for (let i = 0, p = 0; i < out.length; i++, p += channels) {
    out[i] = channels >= 3 ? (buf[p] * 54 + buf[p + 1] * 183 + buf[p + 2] * 19) >> 8 : buf[p];
  }
  return out;
}

/** SSIM of two equally sized luma planes. 1 = identical. */
export function ssimLuma(a, b, w, h, win = 8, step = 4) {
  if (w < win || h < win) return meanSsimTiny(a, b);
  let total = 0, count = 0;
  const n = win * win;
  for (let y = 0; y + win <= h; y += step) {
    for (let x = 0; x + win <= w; x += step) {
      let sa = 0, sb = 0, saa = 0, sbb = 0, sab = 0;
      for (let j = 0; j < win; j++) {
        const row = (y + j) * w + x;
        for (let i = 0; i < win; i++) {
          const va = a[row + i], vb = b[row + i];
          sa += va; sb += vb; saa += va * va; sbb += vb * vb; sab += va * vb;
        }
      }
      const ma = sa / n, mb = sb / n;
      const va = saa / n - ma * ma, vb = sbb / n - mb * mb, cov = sab / n - ma * mb;
      total += ((2 * ma * mb + C1) * (2 * cov + C2)) / ((ma * ma + mb * mb + C1) * (va + vb + C2));
      count++;
    }
  }
  return count ? total / count : 1;
}

function meanSsimTiny(a, b) {            // images smaller than one window: a single global window
  const n = a.length;
  let sa = 0, sb = 0, saa = 0, sbb = 0, sab = 0;
  for (let i = 0; i < n; i++) { sa += a[i]; sb += b[i]; saa += a[i] * a[i]; sbb += b[i] * b[i]; sab += a[i] * b[i]; }
  const ma = sa / n, mb = sb / n, va = saa / n - ma * ma, vb = sbb / n - mb * mb, cov = sab / n - ma * mb;
  return ((2 * ma * mb + C1) * (2 * cov + C2)) / ((ma * ma + mb * mb + C1) * (va + vb + C2));
}

/** Mean absolute error of the Cb/Cr channels (integer BT.601 approximation). */
export function chromaError(ref, dist, w, h, channels) {
  if (channels < 3) return 0;
  let sum = 0;
  const px = w * h;
  for (let i = 0, p = 0; i < px; i++, p += channels) {
    const cbR = ref[p + 2] - ((ref[p] * 77 + ref[p + 1] * 150 + ref[p + 2] * 29) >> 8);
    const crR = ref[p] - ((ref[p] * 77 + ref[p + 1] * 150 + ref[p + 2] * 29) >> 8);
    const cbD = dist[p + 2] - ((dist[p] * 77 + dist[p + 1] * 150 + dist[p + 2] * 29) >> 8);
    const crD = dist[p] - ((dist[p] * 77 + dist[p + 1] * 150 + dist[p + 2] * 29) >> 8);
    sum += Math.abs(cbR - cbD) + Math.abs(crR - crD);
  }
  return sum / (px * 2);
}

/**
 * Score a candidate against its reference, both RAW pixels of identical size.
 * @returns {number} SSIM in [0,1], forced to 0 when the chroma guard or the alpha guard trips
 */
export function scoreRaw(ref, dist, w, h, channels) {
  const s = ssimLuma(toLuma(ref, w, h, channels), toLuma(dist, w, h, channels), w, h);
  if (chromaError(ref, dist, w, h, channels) > CHROMA_GUARD) return Math.min(s, 0.5);
  if (channels === 4) {
    let a = 0;
    for (let i = 3; i < ref.length; i += 4) a += Math.abs(ref[i] - dist[i]);
    if (a / (w * h) > 2.5) return Math.min(s, 0.5);               // halos / eaten edges on transparency
  }
  return s;
}

/**
 * The metric the worker will use. Only SSIM is implemented and verified; SSIMULACRA2 is the extension point: when a
 * verified implementation is wired in, it is returned here with its own scale and `quality.targets`.
 *
 * Targets are ALWAYS in the scale of the metric actually run. Spring sends `quality.ssimTargets` (0..1) next to
 * `quality.targets` (SSIMULACRA2 scale, 0..100); while SSIM runs, only the former is used — mixing the two would make
 * every comparison meaningless (65 vs a 0..1 score). Whatever ran is reported as `name`, per variant, in the result.
 */
export function createMetric(cfg) {
  const wanted = String(cfg?.quality?.metric || 'ssim').toLowerCase();
  const sent = cfg?.quality?.ssimTargets;
  const targets = { ...FALLBACK_TARGETS };
  if (sent && typeof sent === 'object') {
    for (const [k, v] of Object.entries(sent)) if (typeof v === 'number' && v > 0 && v <= 1) targets[k.toLowerCase()] = v;
  }
  return {
    name: 'ssim',
    wanted,
    fellBack: wanted !== 'ssim',
    score: scoreRaw,
    targetFor: (variant) => targets[String(variant).toLowerCase()] ?? 0.955,
  };
}
