/**
 * Image analysis (spec §6.1) — pure functions over raw pixel buffers, so they are testable without a decoder.
 * Misclassification only ever costs efficiency, never correctness: every candidate still passes the quality gate.
 */

/** "An alpha channel exists" is not enough: only a pixel that is actually not opaque counts (§6.1, acceptance #3). */
export function hasRealAlpha(rgba) {
  for (let i = 3; i < rgba.length; i += 4) if (rgba[i] < 255) return true;
  return false;
}

const luma = (r, g, b) => (r * 54 + g * 183 + b * 19) >> 8;      // Rec.709, integer

/**
 * Cheap stats from a SAMPLE of the pixels: unique colours (5 bits/channel), flat ratio (a pixel equal to its right
 * and lower neighbour), edge density (strong luma step to the right neighbour), luma entropy.
 * @param {Uint8Array} rgba  w*h*4
 */
export function sampleStats(rgba, w, h) {
  const stride = Math.max(1, Math.floor(Math.sqrt((w * h) / 65536)));
  const colors = new Set();
  const hist = new Uint32Array(256);
  let n = 0, flat = 0, edges = 0, pairs = 0;
  for (let y = 0; y < h - 1; y += stride) {
    for (let x = 0; x < w - 1; x += stride) {
      const i = (y * w + x) * 4, right = i + 4, down = i + w * 4;
      const r = rgba[i], g = rgba[i + 1], b = rgba[i + 2];
      colors.add(((r >> 3) << 10) | ((g >> 3) << 5) | (b >> 3));
      const l = luma(r, g, b);
      hist[l]++; n++;
      if (rgba[right] === r && rgba[right + 1] === g && rgba[right + 2] === b
          && rgba[down] === r && rgba[down + 1] === g && rgba[down + 2] === b) flat++;
      pairs++;
      if (Math.abs(luma(rgba[right], rgba[right + 1], rgba[right + 2]) - l) > 24) edges++;
    }
  }
  let entropy = 0;
  for (const c of hist) if (c) { const p = c / n; entropy -= p * Math.log2(p); }
  return { uniqueColors: colors.size, flatRatio: n ? flat / n : 0, edgeDensity: pairs ? edges / pairs : 0, entropy, samples: n };
}

/**
 * PHOTO / GRAPHIC / SCREENSHOT / MIXED from the sampled stats and the source format hint.
 *   GRAPHIC     few colours and large flat areas (logos, flat illustrations)
 *   SCREENSHOT  large flat areas with dense hard edges (text, UI)
 *   PHOTO       many colours, little flat area, rich tonal range
 */
export function classify(stats, srcFormat) {
  const { uniqueColors: u, flatRatio: f, edgeDensity: e, entropy } = stats;
  // Text and UI: large flat areas crossed by many hard edges. Checked before GRAPHIC, because a two-colour page of
  // text also has "few colours and large flat areas" — the edge density is what tells it from a logo.
  if (f >= 0.45 && e >= 0.04 && u <= 3000) return 'SCREENSHOT';
  if (u <= 512 && f >= 0.5) return 'GRAPHIC';
  if (f >= 0.55) return (srcFormat === 'png' || srcFormat === 'gif') && u <= 2000 ? 'GRAPHIC' : 'MIXED';
  if (u >= 1500 && f < 0.35 && entropy >= 5.5) return 'PHOTO';
  return 'MIXED';
}

/**
 * 64-bit difference hash from a 9×8 greyscale thumbnail (72 bytes): bit i = left pixel brighter than its right
 * neighbour. Robust to resizing and re-encoding — the basis of duplicate-content detection (§8).
 * @returns {string} the hash as a SIGNED 64-bit decimal string (Postgres BIGINT; a string survives JSON exactly)
 */
export function dHash(gray9x8) {
  if (gray9x8.length !== 72) throw new Error('dHash needs a 9x8 greyscale buffer');
  let bits = 0n;
  for (let y = 0; y < 8; y++) {
    for (let x = 0; x < 8; x++) {
      bits = (bits << 1n) | (gray9x8[y * 9 + x] > gray9x8[y * 9 + x + 1] ? 1n : 0n);
    }
  }
  return BigInt.asIntN(64, bits).toString();
}

/** Hamming distance between two hashes returned by {@link dHash}. */
export function hamming(a, b) {
  let x = BigInt.asUintN(64, BigInt(a)) ^ BigInt.asUintN(64, BigInt(b));
  let n = 0;
  while (x) { n += Number(x & 1n); x >>= 1n; }
  return n;
}

export function toHex(r, g, b) {
  return '#' + [r, g, b].map((v) => Math.max(0, Math.min(255, Math.round(v))).toString(16).padStart(2, '0')).join('');
}
