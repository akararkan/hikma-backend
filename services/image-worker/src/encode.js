/**
 * Encoders (sharp / libvips). Every output is re-encoded from decoded pixels and carries NO metadata — sharp drops
 * EXIF, XMP, IPTC, GPS and ICC unless asked to keep them, and we never ask (rule 2). Pixels arrive already oriented
 * and in sRGB (see decode.js), so omitting an ICC profile is correct, not lossy.
 *
 * NOT RUN in this repository's CI sandbox: the worker's dependencies were not installable there. The decision logic
 * around these calls is covered by test/pure.test.js; the pixel behaviour by test/pixel.test.js once `npm ci` runs.
 */
import sharp from 'sharp';

/** @param {{data:Buffer,info:{width:number,height:number,channels:number}}} raw  8-bit pixels */
const from = (raw) => sharp(raw.data, { raw: { width: raw.info.width, height: raw.info.height, channels: raw.info.channels } });

export async function encode(raw, cand, quality, cfg) {
  const img = from(raw);
  switch (cand.format) {
    case 'avif':
      return img.avif({ quality, effort: cfg.quality.avif.effort, chromaSubsampling: cand.chroma || '4:2:0', bitdepth: 8 }).toBuffer();
    case 'webp':
      if (cand.mode === 'lossless') return img.webp({ lossless: true, effort: 6 }).toBuffer();
      if (cand.mode === 'nearLossless') return img.webp({ nearLossless: true, quality, effort: 5, smartSubsample: true }).toBuffer();
      return img.webp({ quality, effort: cfg.quality.webp.effort ?? 4, smartSubsample: true, alphaQuality: Math.min(100, quality + 15) }).toBuffer();
    case 'jpeg':
      // mozjpeg: trellis quantisation + optimised Huffman tables + progressive scans. 4:2:0 for photos.
      return img.jpeg({ quality, mozjpeg: true, progressive: true, chromaSubsampling: '4:2:0' }).toBuffer();
    case 'png':
      return img.png({ compressionLevel: 9, adaptiveFiltering: true, effort: 10, palette: false }).toBuffer();
    default:
      throw new Error(`unknown format ${cand.format}`);
  }
}

/** Decode an encoded candidate back to pixels for the metric, matching the reference's channel layout. */
export async function decodeForMetric(buf, channels) {
  let img = sharp(buf, { failOn: 'none' });
  img = channels === 4 ? img.ensureAlpha() : img.removeAlpha();
  const { data, info } = await img.raw({ depth: 'uchar' }).toBuffer({ resolveWithObject: true });
  return { data, info };
}

/** Animated WebP: frames and timing preserved (§7.4). */
export function encodeAnimatedWebp(input, width, quality) {
  return sharp(input, { animated: true, limitInputPixels: false })
    .rotate()
    .resize({ width, withoutEnlargement: true, kernel: 'lanczos3' })
    .webp({ quality, effort: 4, smartSubsample: true })
    .toBuffer({ resolveWithObject: true });
}
