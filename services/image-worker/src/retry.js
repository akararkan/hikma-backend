/**
 * Error taxonomy and retry routing (spec §9.4): permanent errors are REJECTED at once and never retried; transient
 * ones go through TTL retry queues with growing delays; after `maxAttempts` the job is dead-lettered.
 */

export class PermanentError extends Error {
  constructor(code, message) { super(message || code); this.code = code; this.permanent = true; }
}
export class TransientError extends Error {
  constructor(code, message, cause) { super(message || code); this.code = code; this.permanent = false; this.cause = cause; }
}

/** Codes that mean "this input will never work" — no retry, no DLQ flooding (acceptance #12). */
export const PERMANENT_CODES = new Set([
  'IMAGE_CORRUPT', 'IMAGE_TRUNCATED', 'IMAGE_EMPTY', 'IMAGE_FORMAT_UNSUPPORTED', 'IMAGE_HEIC_UNSUPPORTED',
  'IMAGE_MIME_MISMATCH', 'IMAGE_TOO_LARGE_BYTES', 'IMAGE_TOO_MANY_PIXELS', 'IMAGE_SIDE_TOO_LARGE',
  'IMAGE_TOO_MANY_FRAMES', 'IMAGE_POLYGLOT', 'IMAGE_SVG_REJECTED', 'IMAGE_ANIMATION_TOO_LARGE',
]);

export function isPermanent(err) {
  return err?.permanent === true || PERMANENT_CODES.has(err?.code);
}

/**
 * Where a failed attempt goes next.
 * @param {number} attempt   the attempt that just failed (1-based)
 */
export function nextStep(err, attempt, lane, retry) {
  if (isPermanent(err)) return { action: 'REJECT' };
  if (attempt >= retry.maxAttempts) return { action: 'DEAD' };
  const i = Math.min(attempt, retry.backoffSeconds.length) - 1;
  return { action: 'RETRY', queue: `image.retry.${lane.toLowerCase()}.${i + 1}`, delaySeconds: retry.backoffSeconds[i] };
}

/**
 * Decoder errors from libvips are permanent (the file is what it is); storage, network and resource pressure are
 * transient. An error we cannot name is treated as transient so it gets retried rather than wrongly rejected.
 */
export function classify(err) {
  if (isPermanent(err)) return err;
  const msg = String(err?.message || err);
  if (/unsupported image format/i.test(msg)) return new PermanentError('IMAGE_FORMAT_UNSUPPORTED', 'Unsupported image format.');
  if (/pixel limit/i.test(msg)) return new PermanentError('IMAGE_TOO_MANY_PIXELS', 'Image exceeds the decoded-pixel limit.');
  if (/VipsJpeg|premature end|truncated|corrupt|bad (?:seek|extend)|invalid|not a PNG|bad header|unexpected end/i.test(msg)) {
    return new PermanentError('IMAGE_CORRUPT', 'The image is damaged.');
  }
  if (err instanceof TransientError) return err;
  return new TransientError(err?.code || 'TRANSIENT', msg, err);
}
