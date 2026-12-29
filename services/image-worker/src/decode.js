/**
 * Safe decoding (spec §3, §11): header limits first (sniff.js), then libvips with an explicit pixel limit, sequential
 * reads and shrink-on-load, applying orientation and converting to sRGB BEFORE any metadata is dropped.
 *
 * NOT RUN in this repository's CI sandbox — see encode.js.
 */
import sharp from 'sharp';
import { PermanentError } from './retry.js';
import { hasRealAlpha, sampleStats, classify, dHash, toHex } from './analyze.js';

export function configureSharp(infra) {
  sharp.cache({ memory: infra.sharpCacheMb, files: 0, items: 32 });   // bounded libvips cache
  sharp.concurrency(Math.max(1, infra.vipsConcurrency));              // AVIF must not starve the host
  sharp.simd(true);
}

const swaps = (o) => o >= 5 && o <= 8;

/**
 * @returns {Promise<{meta:object, orientedWidth:number, orientedHeight:number, animated:boolean}>}
 */
export async function probe(bytes, sniffed, limits) {
  let meta;
  try {
    meta = await sharp(bytes, { limitInputPixels: limits.maxPixels, failOn: 'error', animated: sniffed.animated }).metadata();
  } catch (e) {
    throw /pixel limit/i.test(e.message) ? new PermanentError('IMAGE_TOO_MANY_PIXELS', 'Image exceeds the decoded-pixel limit.') : e;
  }
  const o = meta.orientation || 1;
  const pageH = meta.pageHeight || meta.height;
  const w = swaps(o) ? pageH : meta.width, h = swaps(o) ? meta.width : pageH;
  const animated = (meta.pages || 1) > 1;
  if (animated) {
    if (meta.pages > limits.maxFrames) throw new PermanentError('IMAGE_TOO_MANY_FRAMES', 'The animation has too many frames.');
    if (meta.pages * meta.width * pageH > limits.maxAnimationPixels) throw new PermanentError('IMAGE_ANIMATION_TOO_LARGE', 'The animation is too large.');
  }
  return { meta, orientedWidth: w, orientedHeight: h, animated };
}

/**
 * The shared, lossless-in-memory master: oriented, sRGB, 8-bit RGBA, at most `maxEdge` on its long edge (never
 * upscaled). Variants are derived from THIS — never from another variant — so no derived file is ever re-compressed
 * (rule 3). shrink-on-load keeps a 24 MP JPEG from being fully decoded first.
 */
export async function decodeMaster(bytes, limits, maxEdge) {
  return sharp(bytes, { limitInputPixels: limits.maxPixels, failOn: 'error', sequentialRead: true })
    .rotate()                                   // EXIF orientation (all 8 values, mirrored included) → pixels
    .toColourspace('srgb')                      // ICC-aware: Display P3 / Adobe RGB / CMYK → sRGB, not just stripped
    .resize({ width: maxEdge, height: maxEdge, fit: 'inside', withoutEnlargement: true, kernel: 'lanczos3' })
    .ensureAlpha()
    .raw({ depth: 'uchar' })
    .toBuffer({ resolveWithObject: true });
}

/** Everything §6.1 asks for, from the master. */
export async function analyseMaster(master, srcFormat) {
  const { data, info } = master;
  const alpha = hasRealAlpha(data);
  const stats = sampleStats(data, info.width, info.height);
  const contentClass = classify(stats, srcFormat);

  const base = () => sharp(data, { raw: { width: info.width, height: info.height, channels: 4 } });
  const small = await base().resize({ width: 100, height: 100, fit: 'inside' }).raw({ depth: 'uchar' }).toBuffer({ resolveWithObject: true });
  const { rgbaToThumbHash } = await import('thumbhash');
  const placeholder = Buffer.from(rgbaToThumbHash(small.info.width, small.info.height, small.data)).toString('base64');

  const dom = (await base().removeAlpha().stats()).dominant;
  const gray = await base().removeAlpha().greyscale().resize(9, 8, { fit: 'fill' }).raw({ depth: 'uchar' }).toBuffer();
  return {
    hasRealAlpha: alpha,
    contentClass,
    placeholder: { type: 'thumbhash', value: placeholder, dominantColor: toHex(dom.r, dom.g, dom.b) },
    phash: dHash(gray),
  };
}
