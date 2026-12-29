/**
 * The perceptual quality gate (spec §4.2) — pure: the encoder and the metric are injected, so the search logic
 * is testable without a single pixel.
 *
 * Goal: the LOWEST quality that still meets the target score, within [floor, ceiling] and at most `maxIterations`
 * encodes. Never accept an encode below the floor, never search forever, and when even the ceiling fails say so
 * (the caller then falls back to another candidate rather than lowering quality — §4.2 step 4).
 */

/**
 * @param {object} p
 * @param {(q:number)=>Promise<Buffer>|Buffer} p.encode    encode at quality q
 * @param {(buf:Buffer)=>Promise<number>|number} p.measure score of an encoded buffer vs the reference (higher = better)
 * @param {number} p.target   minimum acceptable score
 * @param {number} p.start    starting quality (a remembered per-content-class answer is welcome here)
 * @param {number} p.floor
 * @param {number} p.ceiling
 * @param {number} [p.maxIterations=5]
 * @returns {Promise<{passed:boolean, quality:number, score:number, buffer:Buffer, iterations:number, floorHit:boolean}>}
 */
export async function searchQuality({ encode, measure, target, start, floor, ceiling, maxIterations = 5 }) {
  if (floor > ceiling) throw new Error('quality floor above ceiling');
  const tried = new Map();                       // quality → {buffer, score}
  let iterations = 0;

  const probe = async (q) => {
    q = Math.round(Math.min(ceiling, Math.max(floor, q)));
    if (tried.has(q)) return { q, ...tried.get(q) };
    iterations += 1;
    const buffer = await encode(q);
    const score = await measure(buffer);
    tried.set(q, { buffer, score });
    return { q, buffer, score };
  };

  let lo = floor;                                // lowest quality not yet known to be too low
  let hi = ceiling;                              // highest quality still worth trying
  let best = null;                               // the lowest quality seen that PASSES
  let cur = Math.min(ceiling, Math.max(floor, Math.round(start)));

  while (iterations < maxIterations) {
    // Nothing has passed and this is the last encode we may spend: go to the ceiling (§4.2 step 4) rather than
    // bisecting toward a value the budget can no longer reach.
    if (!best && iterations >= maxIterations - 1 && !tried.has(ceiling)) cur = ceiling;
    const r = await probe(cur);
    if (r.score >= target) {
      if (!best || r.q < best.q) best = r;
      hi = r.q - 1;                              // passes: look lower for a smaller file
    } else {
      lo = r.q + 1;                              // fails: go higher
    }
    if (lo > hi) break;                          // bracket closed
    const next = Math.round((lo + hi) / 2);
    if (tried.has(next)) break;                  // nothing new to learn
    cur = next;
  }

  if (best) {
    return { passed: true, quality: best.q, score: best.score, buffer: best.buffer, iterations, floorHit: best.q === floor };
  }

  // Nothing passed. A start that undershot may never have reached the ceiling: give it exactly one try there.
  if (iterations < maxIterations && !tried.has(ceiling)) {
    const r = await probe(ceiling);
    if (r.score >= target) return { passed: true, quality: r.q, score: r.score, buffer: r.buffer, iterations, floorHit: false };
  }
  const [q, top] = [...tried.entries()].sort((a, b) => b[1].score - a[1].score)[0];
  return { passed: false, quality: q, score: top.score, buffer: top.buffer, iterations, floorHit: false };
}

/** Starting point of the search: a converged quality remembered for this content class, clamped to the bounds. */
export function startQuality(codec, hint) {
  const h = Number.isFinite(hint) ? hint : codec.start;
  return Math.min(codec.max, Math.max(codec.min, h));
}
