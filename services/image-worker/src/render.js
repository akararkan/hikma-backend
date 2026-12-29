/**
 * The two sharp operations that build a variant's PIXELS (everything else is decision logic in the pure modules).
 * Isolated here so pipeline.js has no static dependency on sharp and can be driven by a fake engine in tests.
 *
 * NOT RUN in the sandbox this was written in (sharp could not be installed) — see docs/media/IMAGE_OPTIMIZATION.md.
 */
import sharp from 'sharp';

/**
 * Resize the shared master to one planned variant and return raw 8-bit pixels (the reference for the quality gate
 * and the input of every encoder). Transparency is preserved except for SHARE (link-preview crawlers), which is
 * flattened onto a set background (§7.2).
 * @returns {Promise<{data:Buffer, info:{width:number,height:number,channels:number}}>}
 */
export async function renderVariant(master, p, { hasRealAlpha, background }) {
  const { info } = master;
  let img = sharp(master.data, { raw: { width: info.width, height: info.height, channels: 4 } });
  img = p.square
    ? img.resize(p.width, p.height, { fit: 'cover', position: sharp.strategy.attention, kernel: 'lanczos3' })
    : img.resize(p.width, p.height, { fit: 'fill', kernel: 'lanczos3' });
  const share = p.variant === 'SHARE';
  if (share) img = img.flatten({ background });
  else if (!hasRealAlpha) img = img.removeAlpha();
  return img.raw({ depth: 'uchar' }).toBuffer({ resolveWithObject: true });
}

/**
 * Animated inputs (§7.4): MEDIUM / LARGE stay animated WebP; THUMB and SHARE are static first frames. Fixed quality
 * (scoring every frame would blow the time budget), recorded as such.
 * @returns {Promise<{buffer:Buffer, format:string, mime:string, quality:number}>}
 */
export async function animatedVariant(bytes, p, cfg) {
  if (p.variant === 'MEDIUM' || p.variant === 'LARGE') {
    const { encodeAnimatedWebp } = await import('./encode.js');
    const { data } = await encodeAnimatedWebp(bytes, p.width, cfg.quality.webp.start);
    return { buffer: data, format: 'webp', mime: 'image/webp', quality: cfg.quality.webp.start };
  }
  const still = sharp(bytes, { pages: 1 }).rotate()
    .resize(p.width, p.height, { fit: 'cover', position: sharp.strategy.attention });
  if (p.variant === 'SHARE') {
    const buffer = await still.flatten({ background: cfg.variants.shareBackground })
      .jpeg({ quality: cfg.quality.jpeg.start, mozjpeg: true, progressive: true }).toBuffer();
    return { buffer, format: 'jpeg', mime: 'image/jpeg', quality: cfg.quality.jpeg.start };
  }
  const buffer = await still.webp({ quality: cfg.quality.webp.start, effort: 4 }).toBuffer();
  return { buffer, format: 'webp', mime: 'image/webp', quality: cfg.quality.webp.start };
}
