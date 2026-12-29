/** The one synchronous call a worker makes to the API: the exactly-once claim (spec §9.5). Results travel on the queue. */
import { TransientError } from './retry.js';

export function createApi(infra) {
  return {
    /** @returns {Promise<{claimed:boolean, reason:string}>} */
    async claim(job) {
      let res;
      try {
        res = await fetch(`${infra.apiBase}/api/internal/media/images/claim`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json', 'X-Internal-Token': infra.internalToken },
          body: JSON.stringify({ imageId: job.imageId, lane: job.lane, processingVersion: job.processingVersion, configHash: job.configHash, workerId: infra.workerId }),
          signal: AbortSignal.timeout(10_000),
        });
      } catch (e) { throw new TransientError('API_UNREACHABLE', e.message, e); }
      if (res.status === 403) throw new Error('IMAGES_INTERNAL_TOKEN rejected by the API — check both sides of the shared secret');
      if (!res.ok) throw new TransientError('API_ERROR', `claim failed: HTTP ${res.status}`);
      return res.json();
    },
  };
}
