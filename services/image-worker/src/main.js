/**
 * The worker process: wires the real collaborators into createWorker (worker.js) and handles signals.
 * Two consumers (FAST, ENHANCE) on the platform's RabbitMQ topology, which the Spring app declares.
 */
import amqp from 'amqplib';
import { infra as readInfra, RETRY } from './config.js';
import { createStorage } from './storage.js';
import { createApi } from './api.js';
import { createSharpEngine } from './engine.js';
import { processJob } from './pipeline.js';
import { createMetric } from './metric.js';
import { createWorker } from './worker.js';
import { writeHeartbeat, HEARTBEAT_FILE } from './health.js';

const infra = readInfra();
// Structured, never logs image content.
const log = (event, data = {}) => console.log(JSON.stringify({ t: new Date().toISOString(), event, worker: infra.workerId, ...data }));

async function main() {
  const storage = await createStorage(infra);
  const engine = await createSharpEngine(infra);
  const worker = createWorker({
    infra, amqp, api: createApi(infra), createMetric, retry: RETRY, log,
    onConnectionLost: () => process.exit(1),
    processJob: (job, deps) => processJob(job, { ...deps, storage, engine }),
  });
  await worker.start();
  // The container health check reads this file's age (the worker has no HTTP port): it is only refreshed while the
  // broker connection is up and the process is not shutting down.
  const beat = () => { if (worker.isHealthy()) writeHeartbeat(infra.tmpDir ? `${infra.tmpDir}/${HEARTBEAT_FILE}` : undefined); };
  beat();
  setInterval(beat, 10_000).unref();
  const stop = (sig) => worker.shutdown(sig).then((did) => did && process.exit(0));
  process.on('SIGTERM', () => stop('SIGTERM'));
  process.on('SIGINT', () => stop('SIGINT'));
}

main().catch((e) => { console.error(e); process.exit(1); });
