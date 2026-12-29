// `node src/healthcheck.js` — exit 0 when the worker's heartbeat is fresh. Used by the compose / orchestrator health check.
import { isFresh, HEARTBEAT_FILE } from './health.js';
const dir = process.env.TMP_DIR || '/tmp/image-worker';
process.exit(isFresh(`${dir}/${HEARTBEAT_FILE}`) ? 0 : 1);
