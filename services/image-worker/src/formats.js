/**
 * Format policy (spec §4.3, §5.1, §6.2) — pure decisions over measured candidates.
 */

/** Candidate encodes to try, by content class and transparency (§6.2). Order = expected efficiency. */
export function candidatesFor({ contentClass, hasRealAlpha, variant }) {
  if (variant === 'SHARE') return [{ format: 'jpeg', mode: 'lossy' }];
  const photo = [{ format: 'avif', mode: 'lossy', chroma: '4:2:0' }, { format: 'webp', mode: 'lossy' }, { format: 'jpeg', mode: 'lossy' }];
  const graphic = [{ format: 'webp', mode: 'lossless' }, { format: 'png', mode: 'lossless' }, { format: 'avif', mode: 'lossy', chroma: '4:4:4' }];
  const screenshot = [{ format: 'webp', mode: 'nearLossless' }, { format: 'webp', mode: 'lossless' }, { format: 'png', mode: 'lossless' },
                      { format: 'avif', mode: 'lossy', chroma: '4:4:4' }];
  switch (contentClass) {
    case 'GRAPHIC': return graphic;
    case 'SCREENSHOT': return screenshot;
    case 'MIXED': return dedupe([photo[0], photo[1], graphic[0], graphic[1]]);
    default: return hasRealAlpha ? photo.filter((c) => c.format !== 'jpeg') : photo;   // JPEG cannot carry real alpha
  }
}

function dedupe(list) {
  const seen = new Set();
  return list.filter((c) => { const k = `${c.format}:${c.mode}`; if (seen.has(k)) return false; seen.add(k); return true; });
}

/**
 * Which passing candidates to KEEP for one variant (§5.1):
 *   · the BASE is the smallest broadly-supported file (webp / png; jpeg only if nothing else exists);
 *   · AVIF is kept only when it is at least `keepSecondFormatThreshold` smaller than that base — otherwise two nearly
 *     identical files are not worth storing or serving, and the AVIF is deleted (acceptance #7);
 *   · a JPEG is kept additionally when the variant's policy asks for one (MEDIUM: old clients, mail, crawlers).
 *
 * @param {Array<{format:string,size:number,passed:boolean}>} cands   measured candidates (lossless always passed)
 * @param {{allowed:string[], keepSecondFormatThreshold:number, keepJpegCompat?:boolean}} policy
 * @returns {{keep:Array, dropped:Array<{format:string,reason:string}>}}   keep is ordered best-first (avif, webp/png, jpeg)
 */
export function pickKept(cands, policy) {
  const dropped = cands.filter((c) => !c.passed).map((c) => ({ format: c.format, reason: 'FAILED_QUALITY_GATE' }));
  const usable = cands.filter((c) => c.passed && policy.allowed.includes(c.format));
  for (const c of cands) if (c.passed && !policy.allowed.includes(c.format)) dropped.push({ format: c.format, reason: 'NOT_ALLOWED_FOR_VARIANT' });
  const smallest = (fmts) => usable.filter((c) => fmts.includes(c.format)).sort((a, b) => a.size - b.size)[0];

  const base = smallest(['webp', 'png']) ?? smallest(['jpeg']) ?? smallest(['avif']);
  if (!base) return { keep: [], dropped };
  const keep = [base];

  const avif = smallest(['avif']);
  if (avif && avif !== base) {
    if ((base.size - avif.size) / base.size >= policy.keepSecondFormatThreshold) keep.unshift(avif);
    else dropped.push({ format: 'avif', reason: 'BELOW_KEEP_THRESHOLD' });
  }
  const jpeg = smallest(['jpeg']);
  if (jpeg && jpeg !== base && policy.keepJpegCompat) keep.push(jpeg);
  else if (jpeg && jpeg !== base) dropped.push({ format: 'jpeg', reason: 'NOT_NEEDED' });
  return { keep, dropped };
}

/**
 * The no-gain rule (§4.3, §7.3): an optimized variant must be at least `threshold` smaller than the safely
 * re-encoded baseline of the SAME dimensions, otherwise the baseline is what is published and the variant is flagged.
 */
export function noGain(optimizedBytes, baselineBytes, threshold) {
  if (!(baselineBytes > 0)) return { useBaseline: false, savedRatio: 0 };
  const saved = (baselineBytes - optimizedBytes) / baselineBytes;
  return { useBaseline: saved < threshold, savedRatio: saved };
}

/** §7.1 tiny outputs: skip lossy AVIF, prefer lossless WebP / PNG. */
export function isTiny(width, height, sizeHintBytes) {
  return width * height <= 64 * 64 || (sizeHintBytes != null && sizeHintBytes < 2048);
}
