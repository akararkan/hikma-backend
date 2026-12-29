/**
 * Worker configuration. The API sends the quality/variant/limit slice in EVERY job (Spring is the single source of
 * truth), so these defaults only matter for local runs and tests; infrastructure settings come from the environment.
 */
export const DEFAULTS = Object.freeze({
  processingVersion: 1,
  limits: { maxPixels: 80_000_000, maxSide: 16_384, maxFrames: 200, maxAnimationPixels: 200_000_000, jobTimeoutSeconds: 60, maxBytes: 26_214_400 },
  quality: {
    metric: 'ssim', maxIterations: 5, noGainThreshold: 0.05, keepSecondFormatThreshold: 0.08,
    avif: { start: 50, min: 35, max: 65, effort: 4 }, webp: { start: 75, min: 60, max: 85, effort: 4 }, jpeg: { start: 80, min: 70, max: 88, effort: 0 },
    targets: { thumb: 65, small: 65, medium: 70, large: 75, full: 75 },          // SSIMULACRA2 scale (not wired yet)
    ssimTargets: { thumb: 0.935, thumb2x: 0.94, small: 0.94, medium: 0.955, large: 0.965, full: 0.97, share: 0.955 },
  },
  variants: { thumb: 150, thumbRetina: true, small: 320, medium: 640, large: 1080, full: 2048, share: true, shareWidth: 1200, shareHeight: 630, shareBackground: '#ffffff' },
});

const isObj = (v) => v && typeof v === 'object' && !Array.isArray(v);

export function merge(base, over) {
  if (!isObj(over)) return structuredClone(base);
  const out = structuredClone(base);
  for (const [k, v] of Object.entries(over)) out[k] = isObj(v) && isObj(out[k]) ? merge(out[k], v) : v;
  return out;
}

/** Retry policy is the worker's own (it owns the queues); the API only mirrors the numbers for its sweeper. */
export const RETRY = Object.freeze({ maxAttempts: 5, backoffSeconds: [5, 30, 120, 600, 1800] });

export function infra(env = process.env) {
  return {
    amqpUrl: env.AMQP_URL || 'amqp://guest:guest@localhost:5672',
    exchange: env.AMQP_EXCHANGE || 'irc.topic.exchange',
    apiBase: (env.API_BASE_URL || 'http://localhost:8080').replace(/\/$/, ''),
    internalToken: env.IMAGES_INTERNAL_TOKEN || '',
    workerId: env.WORKER_ID || `img-${process.pid}`,
    fastWorkers: Number(env.FAST_LANE_WORKERS || 2),
    enhanceWorkers: Number(env.ENHANCE_LANE_WORKERS || 1),
    storage: env.STORAGE_DRIVER || 's3',                 // s3 | fs
    fsRoot: env.STORAGE_FS_ROOT || './.image-worker-storage',
    s3: { endpoint: env.S3_ENDPOINT, region: env.S3_REGION || 'auto', bucket: env.S3_BUCKET, accessKeyId: env.S3_ACCESS_KEY_ID, secretAccessKey: env.S3_SECRET_ACCESS_KEY },
    tmpDir: env.TMP_DIR || '/tmp/image-worker',
    vipsConcurrency: Number(env.VIPS_CONCURRENCY || 1),
    sharpCacheMb: Number(env.SHARP_CACHE_MB || 50),
  };
}
