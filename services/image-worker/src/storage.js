/**
 * Object storage for the worker: reads the private original, writes immutable derived files.
 * Two drivers behind one interface — S3-compatible (Cloudflare R2, MinIO, AWS) for production and a plain
 * directory for local runs and tests, so the whole pipeline can be exercised without any cloud credentials.
 */
import fs from 'node:fs/promises';
import path from 'node:path';
import { cacheControlFor } from './keys.js';
import { TransientError, PermanentError } from './retry.js';

export async function createStorage(infra) {
  return infra.storage === 'fs' ? new FsStorage(infra.fsRoot) : await S3Storage.create(infra.s3);
}

class FsStorage {
  constructor(root) { this.root = path.resolve(root); }
  full(key) {
    const p = path.resolve(this.root, key);
    if (!p.startsWith(this.root + path.sep)) throw new PermanentError('IMAGE_CORRUPT', 'bad storage key');
    return p;
  }
  async get(key) {
    try { return await fs.readFile(this.full(key)); }
    catch (e) { throw e.code === 'ENOENT' ? new PermanentError('IMAGE_MISSING', 'original not found') : new TransientError('STORAGE_READ', e.message, e); }
  }
  async put(key, buf) {
    const p = this.full(key);
    await fs.mkdir(path.dirname(p), { recursive: true });
    await fs.writeFile(p, buf);                    // deterministic key + content: rewriting is harmless (idempotent)
  }
  async exists(key) { try { await fs.access(this.full(key)); return true; } catch { return false; } }
}

class S3Storage {
  static async create(cfg) {
    if (!cfg.bucket || !cfg.accessKeyId) throw new Error('S3_BUCKET / S3_ACCESS_KEY_ID / S3_SECRET_ACCESS_KEY are required (or STORAGE_DRIVER=fs)');
    const { S3Client, GetObjectCommand, PutObjectCommand, HeadObjectCommand } = await import('@aws-sdk/client-s3');
    const client = new S3Client({
      region: cfg.region, endpoint: cfg.endpoint, forcePathStyle: !!cfg.endpoint,
      credentials: { accessKeyId: cfg.accessKeyId, secretAccessKey: cfg.secretAccessKey },
      maxAttempts: 1,                              // retries belong to the queue, with backoff, not hidden in the SDK
      requestHandler: { requestTimeout: 30_000, connectionTimeout: 5_000 },
    });
    return new S3Storage(client, cfg.bucket, { GetObjectCommand, PutObjectCommand, HeadObjectCommand });
  }
  constructor(client, bucket, cmds) { this.client = client; this.bucket = bucket; this.cmds = cmds; }
  async get(key) {
    try {
      const r = await this.client.send(new this.cmds.GetObjectCommand({ Bucket: this.bucket, Key: key }));
      return Buffer.from(await r.Body.transformToByteArray());
    } catch (e) {
      if (e?.name === 'NoSuchKey' || e?.$metadata?.httpStatusCode === 404) throw new PermanentError('IMAGE_MISSING', 'original not found');
      throw new TransientError('STORAGE_READ', e?.message, e);
    }
  }
  async put(key, buf, mime) {
    try {
      await this.client.send(new this.cmds.PutObjectCommand({
        Bucket: this.bucket, Key: key, Body: buf, ContentType: mime, CacheControl: cacheControlFor(key),
      }));
    } catch (e) { throw new TransientError('STORAGE_WRITE', e?.message, e); }
  }
  async exists(key) {
    try { await this.client.send(new this.cmds.HeadObjectCommand({ Bucket: this.bucket, Key: key })); return true; }
    catch { return false; }
  }
}
