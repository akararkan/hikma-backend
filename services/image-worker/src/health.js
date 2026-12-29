/** Container health: a heartbeat file the main loop refreshes while healthy, and the check that reads its age. */
import fs from 'node:fs';
import path from 'node:path';

export const HEARTBEAT_FILE = 'heartbeat';
export const MAX_AGE_MS = 45_000;

export function writeHeartbeat(file) {
  if (!file) return;
  try { fs.mkdirSync(path.dirname(file), { recursive: true }); fs.writeFileSync(file, String(Date.now())); } catch { /* health is advisory */ }
}

/** @returns {boolean} true when the heartbeat is fresh enough */
export function isFresh(file, now = Date.now(), maxAgeMs = MAX_AGE_MS) {
  try { return now - fs.statSync(file).mtimeMs <= maxAgeMs; } catch { return false; }
}
