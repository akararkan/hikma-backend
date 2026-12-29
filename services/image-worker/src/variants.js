/**
 * Variant planning (spec §5) — pure, no pixels.
 *
 * Given the oriented source size and the job config, decide WHICH files exist and at what size:
 *   · never upscale;
 *   · variants that would have identical dimensions collapse into ONE file plus aliases;
 *   · `thumb` is a square cover crop, `thumb2x` its retina twin (only when the source can fill it);
 *   · tier caps (data-saver uploads) clamp every long edge;
 *   · avatars (surface AVATAR) are square throughout and get no `full` / `share`.
 * Each planned variant carries its lane (§9.3) and the formats it may be built in (§5.1).
 */

export const LANES = { FAST: 'FAST', ENHANCE: 'ENHANCE' };

/** Variant → lane. FAST makes the image displayable; ENHANCE improves it. */
const LANE_OF = { THUMB: 'FAST', MEDIUM: 'FAST', LARGE: 'FAST', SMALL: 'ENHANCE', FULL: 'ENHANCE', THUMB2X: 'ENHANCE', SHARE: 'ENHANCE' };

/**
 * Formats a variant may exist in (§5.1):
 *   thumb/small     webp, plus avif only when it beats webp by the keep threshold · no jpeg
 *   medium          webp, avif, and a jpeg for old clients / mail / crawlers
 *   large/full      webp, avif
 *   share           jpeg only (link-preview crawlers do not reliably read webp/avif)
 */
const FORMATS_OF = {
  THUMB: ['webp', 'avif'], THUMB2X: ['webp'], SMALL: ['webp', 'avif'],
  MEDIUM: ['webp', 'avif', 'jpeg'], LARGE: ['webp', 'avif'], FULL: ['webp', 'avif'], SHARE: ['jpeg'],
};

/** Fit inside a long-edge cap, preserving aspect, never upscaling. */
export function fitLongEdge(w, h, cap) {
  const long = Math.max(w, h);
  if (long <= cap) return { width: w, height: h };
  const k = cap / long;
  return { width: Math.max(1, Math.round(w * k)), height: Math.max(1, Math.round(h * k)) };
}

/**
 * @param {{width:number,height:number}} src   size AFTER orientation
 * @param {object} cfg                         job config (variants)
 * @param {{surface?:string, tierCap?:number|null}} [opts]
 * @returns {Array<{variant:string,width:number,height:number,square:boolean,lane:string,formats:string[],aliasOf:string|null}>}
 *          aliasOf = the variant whose file this one reuses (no bytes of its own)
 */
export function planVariants(src, cfg, opts = {}) {
  const v = cfg.variants;
  const cap = opts.tierCap && opts.tierCap > 0 ? opts.tierCap : Infinity;
  const avatar = String(opts.surface || '').toUpperCase() === 'AVATAR';
  const planned = [];
  const sq = Math.min(src.width, src.height);     // the largest square the source can fill

  // thumb: square cover crop, never upscaled — a 100px source yields a 100px thumb, not 150.
  const thumbEdge = Math.max(1, Math.min(v.thumb, sq, cap));
  planned.push(entry('THUMB', thumbEdge, thumbEdge, true));
  if (v.thumbRetina && sq >= v.thumb * 2 * 0.9 && cap >= v.thumb * 2) {
    const e = Math.min(v.thumb * 2, sq);
    planned.push(entry('THUMB2X', e, e, true));
  }

  const rungs = [['SMALL', v.small], ['MEDIUM', v.medium], ['LARGE', v.large]];
  if (!avatar) rungs.push(['FULL', v.full]);
  for (const [name, edge] of rungs) {
    if (avatar) {
      const e = Math.max(1, Math.min(edge, sq, cap));
      planned.push(entry(name, e, e, true));
    } else {
      const d = fitLongEdge(src.width, src.height, Math.min(edge, cap));
      planned.push(entry(name, d.width, d.height, false));
    }
  }

  if (v.share && !avatar) {
    // The Open Graph card is a fixed shape (cover crop), but a small source gets a proportionally smaller card
    // of the same ratio rather than an upscaled one.
    const ratio = v.shareWidth / v.shareHeight;
    const w = Math.max(1, Math.min(v.shareWidth, src.width, Math.floor(src.height * ratio), cap));
    planned.push(entry('SHARE', w, Math.max(1, Math.round(w / ratio)), true));
  }

  return collapse(planned);
}

function entry(variant, width, height, square) {
  return { variant, width, height, square, lane: LANE_OF[variant], formats: FORMATS_OF[variant].slice(), aliasOf: null };
}

/**
 * §5 "Collapse duplicates": identical dimensions share one file. The owner is the first in this order, so the
 * highest-traffic name keeps the bytes. A crop is never aliased to a non-crop (different picture), and SHARE
 * is never aliased (it has its own format).
 */
function collapse(list) {
  const order = ['MEDIUM', 'LARGE', 'FULL', 'SMALL', 'THUMB', 'THUMB2X'];
  const owner = new Map();
  for (const e of [...list].sort((a, b) => order.indexOf(a.variant) - order.indexOf(b.variant))) {
    if (e.variant === 'SHARE') continue;
    const key = `${e.width}x${e.height}:${e.square ? 'sq' : 'fit'}`;
    if (!owner.has(key)) owner.set(key, e);
    else e.aliasOf = owner.get(key).variant;
  }
  // An alias is produced in the SAME lane as the file it points at, or a lane could finish with a dangling reference.
  for (const e of list) {
    if (e.aliasOf) e.lane = list.find((x) => x.variant === e.aliasOf).lane;
  }
  return list;
}

/** Variants a lane must produce (aliases included — they cost no pixels, only a row). */
export function forLane(plan, lane) {
  return plan.filter((p) => p.lane === lane);
}

/** §7.1: skip lossy AVIF for tiny outputs — container overhead eats the gain. */
export function allowAvif(width, height, minPixels = 96 * 96) {
  return width * height >= minPixels;
}
