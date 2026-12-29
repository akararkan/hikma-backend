/**
 * The engine seam: every pixel-touching operation the pipeline needs, behind one object.
 *
 *   probe(bytes, sniffed, limits)            → {orientedWidth, orientedHeight, animated, orientation, hasAlpha}
 *   decodeMaster(bytes, limits, maxEdge)     → {data, info}            (oriented sRGB RGBA, never upscaled)
 *   analyseMaster(master, srcFormat)         → {hasRealAlpha, contentClass, placeholder, phash}
 *   renderVariant(master, plan, opts)        → {data, info}            (reference pixels of one variant)
 *   encode(ref, cand, quality, cfg)          → Buffer
 *   decodeForMetric(buffer, channels)        → {data, info}
 *   animatedVariant(bytes, plan, cfg)        → {buffer, format, mime, quality}
 *
 * The production engine is libvips (sharp), loaded lazily so that merely importing the pipeline needs no native
 * module. Tests inject a fake engine and exercise the whole orchestration — plan, search, keep policy, no-gain,
 * aliases, keys, result shape — with no pixels at all.
 */
export async function createSharpEngine(infra) {
  const [decode, encode, render] = await Promise.all([import('./decode.js'), import('./encode.js'), import('./render.js')]);
  if (infra) decode.configureSharp(infra);
  return {
    name: 'sharp',
    async probe(bytes, sniffed, limits) {
      const r = await decode.probe(bytes, sniffed, limits);
      return {
        orientedWidth: r.orientedWidth, orientedHeight: r.orientedHeight, animated: r.animated,
        orientation: r.meta.orientation || 1, hasAlpha: !!r.meta.hasAlpha,
      };
    },
    decodeMaster: decode.decodeMaster,
    analyseMaster: decode.analyseMaster,
    renderVariant: render.renderVariant,
    animatedVariant: render.animatedVariant,
    encode: encode.encode,
    decodeForMetric: encode.decodeForMetric,
  };
}
