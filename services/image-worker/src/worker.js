/**
 * The worker's message loop, with every collaborator injected (amqplib, storage, the API client, the pipeline, the
 * metric factory) so the whole claim → process → result → ack protocol can be tested with fakes (test/worker.test.js).
 * main.js wires the real ones.
 *
 *   message → claim (exactly-once, via the API) → process → publish result (confirmed) → ACK
 *
 * ACK happens only AFTER the result is safely published, so a crash redelivers the job and the claim timeout lets
 * another worker take it (§9.4). Permanent errors are reported as REJECTED and acknowledged — never retried, never in
 * the DLQ. Transient errors go to the TTL retry queues with growing delays; the last failure is dead-lettered with a
 * reason and reported FAILED. If a result cannot be published the message is NACKed back to the broker rather than lost.
 */
import { classify, nextStep } from './retry.js';

export const QUEUES = Object.freeze({ FAST: 'irc.queue.image.fast', ENHANCE: 'irc.queue.image.enhance' });
export const KEYS = Object.freeze({ dead: 'image.dead', result: (s) => `image.result.${s}` });

/**
 * @param {object} d
 * @param {object} d.infra        {amqpUrl, exchange, workerId, fastWorkers, enhanceWorkers}
 * @param {object} d.amqp         amqplib-shaped: connect(url) → conn
 * @param {object} d.api          {claim(job) → {claimed, reason}}
 * @param {Function} d.processJob (job, {metric, log}) → ResultMessage
 * @param {Function} d.createMetric (config) → metric
 * @param {object} d.retry        {maxAttempts, backoffSeconds}
 * @param {Function} [d.log]
 */
export function createWorker({ infra, amqp, api, processJob, createMetric, retry, log = () => {}, onConnectionLost = () => {} }) {
  const inflight = new Set();
  let stopping = false;
  let alive = false;
  let conn, ch, ch2, fast, enhance;

  const publish = async (key, body) => {
    ch.publish(infra.exchange, key, Buffer.from(JSON.stringify(body)), { contentType: 'application/json', persistent: true });
    await ch.waitForConfirms();
  };

  /** Handle ONE delivery to completion (resolves after ack/nack). Exposed for tests. */
  const handleMessage = async (lane, inCh, msg) => {
    let job;
    try { job = JSON.parse(msg.content.toString('utf8')); } catch { log('bad_message', { lane }); inCh.ack(msg); return; }
    const attempt = (job.attempt || 0) + 1;
    try {
      const claim = await api.claim(job);
      if (!claim.claimed) { log('skip', { imageId: job.imageId, lane, reason: claim.reason }); inCh.ack(msg); return; }
      const metric = createMetric(job.config);
      const res = await processJob(job, { metric, log });
      res.workerId = infra.workerId;
      await publish(KEYS.result('ok'), res);
      log('done', { imageId: job.imageId, lane, ms: res.timings?.totalMs, variants: res.variants?.length, metric: metric.name });
      inCh.ack(msg);
    } catch (e) {
      const err = classify(e);
      const step = nextStep(err, attempt, lane, retry);
      const base = { imageId: job.imageId, lane, processingVersion: job.processingVersion, configHash: job.configHash, workerId: infra.workerId };
      log('failed', { imageId: job.imageId, lane, code: err.code, action: step.action, attempt });
      try {
        if (step.action === 'REJECT') {
          await publish(KEYS.result('rejected'), { ...base, status: 'REJECTED', error: { code: err.code, message: err.message, permanent: true } });
        } else if (step.action === 'RETRY') {
          await publish(KEYS.result('retry'), { ...base, status: 'RETRY', error: { code: err.code, message: err.message, permanent: false } });
          await publish(step.queue, { ...job, attempt });
        } else {
          await publish(KEYS.dead, { ...job, attempt, deadReason: err.code });
          await publish(KEYS.result('failed'), { ...base, status: 'FAILED', error: { code: err.code, message: err.message, permanent: false } });
        }
        inCh.ack(msg);
      } catch (pubErr) {
        log('publish_failed', { error: pubErr.message });
        inCh.nack(msg, false, true);                 // could not report: let the broker redeliver rather than lose the job
      }
    }
  };

  const consumer = (lane, inCh) => (msg) => {
    if (!msg) return;                               // consumer cancelled by the broker
    const work = handleMessage(lane, inCh, msg).catch((e) => log('handler_crashed', { error: e?.message }));
    inflight.add(work);
    work.finally(() => inflight.delete(work));
  };

  return {
    handleMessage,
    inflightCount: () => inflight.size,
    /** Connected and not shutting down — what the container health check reports. */
    isHealthy: () => alive && !stopping,

    async start() {
      conn = await amqp.connect(infra.amqpUrl);
      alive = true;
      // A lost broker connection is fatal for this process: exit and let the supervisor (docker / k8s) restart it,
      // which re-declares consumers cleanly. In-flight messages were never acked, so the broker redelivers them.
      conn.on?.('error', (e) => log('connection_error', { error: e?.message }));
      conn.on?.('close', () => { alive = false; if (!stopping) { log('connection_closed'); onConnectionLost(); } });
      ch = await conn.createConfirmChannel();
      await ch.prefetch(Math.max(1, infra.fastWorkers));
      fast = await ch.consume(QUEUES.FAST, consumer('FAST', ch), { noAck: false });
      // Separate channel so the ENHANCE lane has its own prefetch (= its concurrency) and cannot starve FAST.
      ch2 = await conn.createChannel();
      await ch2.prefetch(Math.max(1, infra.enhanceWorkers));
      enhance = await ch2.consume(QUEUES.ENHANCE, consumer('ENHANCE', ch2), { noAck: false });
      log('started', { fastWorkers: infra.fastWorkers, enhanceWorkers: infra.enhanceWorkers });
    },

    /** Stop consuming, finish what is in flight, close. Idempotent. */
    async shutdown(sig) {
      if (stopping) return false;
      stopping = true;
      log('shutdown', { sig });
      await ch?.cancel(fast.consumerTag).catch(() => {});
      await ch2?.cancel(enhance.consumerTag).catch(() => {});
      await Promise.allSettled([...inflight]);
      await conn?.close().catch(() => {});
      return true;
    },
  };
}
