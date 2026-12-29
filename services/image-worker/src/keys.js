/** Storage key layout (spec §8) — kept identical to the Java ImageKeys; the contract test pins both. */
const SAFE_EXT = new Set(['jpg', 'jpeg', 'png', 'gif', 'webp', 'avif', 'heic', 'heif', 'bmp', 'tif', 'tiff']);
export const EXT = { avif: 'avif', webp: 'webp', jpeg: 'jpg', png: 'png' };
export const MIME_OF = { avif: 'image/avif', webp: 'image/webp', jpeg: 'image/jpeg', png: 'image/png' };

/**
 * Where a job's derived files go. Public surfaces use `images/` (served by the media proxy / CDN). Private chat
 * photos use `chat-private/images/`, which the proxy refuses: they are only reachable through short-lived URLs the
 * API signs per chat member. The API sends the prefix in the job; anything else falls back to the public default,
 * and an unknown value is refused rather than trusted (it would be a path-injection vector).
 */
export const PUBLIC_PREFIX = 'images/';
export const PRIVATE_CHAT_PREFIX = 'chat-private/images/';
const ALLOWED_PREFIXES = new Set([PUBLIC_PREFIX, PRIVATE_CHAT_PREFIX]);

export function resolvePrefix(prefix) {
  if (prefix == null || prefix === '') return PUBLIC_PREFIX;
  if (!ALLOWED_PREFIXES.has(prefix)) throw new Error(`refusing unknown variant prefix ${JSON.stringify(prefix)}`);
  return prefix;
}

export function variantKey(imageId, version, variant, format, prefix = PUBLIC_PREFIX) {
  const name = variant === 'THUMB2X' ? 'thumb@2x' : variant.toLowerCase();
  return `${resolvePrefix(prefix)}${imageId}/v${version}/${name}.${EXT[format]}`;
}

export function isPrivateKey(key) { return typeof key === 'string' && key.startsWith('chat-private/'); }

export function safeExt(ext) {
  const e = String(ext || '').toLowerCase().replace(/^\./, '');
  return SAFE_EXT.has(e) ? e : 'bin';
}

/** Immutable, versioned, public-by-key files: cache forever, ETag from the (content-addressed) key. */
export const DERIVED_CACHE_CONTROL = 'public, max-age=31536000, immutable';
/** Private chat files: immutable too, but never storable by shared caches (the URL itself is a short-lived grant). */
export const PRIVATE_CACHE_CONTROL = 'private, max-age=31536000, immutable';
export const cacheControlFor = (key) => (isPrivateKey(key) ? PRIVATE_CACHE_CONTROL : DERIVED_CACHE_CONTROL);
