#!/usr/bin/env node
// Idempotent backup + prune script for legacy `completed` rows in event-tasks.json.
// Usage: node scripts/prune-completed-event-tasks.mjs [--data-root D:\stand-data] [--backup-dir ...]
import { copyFileSync, existsSync, mkdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs';
import { join, dirname } from 'node:path';

const args = process.argv.slice(2);
function getArg(name, fallback) {
  const i = args.indexOf(name);
  return i >= 0 && args[i + 1] ? args[i + 1] : fallback;
}

const dataRoot = getArg('--data-root', process.env.STAND_DATA_ROOT || 'D:\\stand-data');
const storePath = join(dataRoot, 'event-tasks', 'event-tasks.json');
const stamp = new Date().toISOString().slice(0, 10).replace(/-/g, '');
const backupDir = getArg('--backup-dir', join(dataRoot, 'memory-backups', `s5-prune-backup-${stamp}`));

if (!existsSync(storePath)) {
  console.log(`[prune-event-tasks] Store not found at ${storePath}; nothing to do.`);
  process.exit(0);
}

mkdirSync(backupDir, { recursive: true });
const backupPath = join(backupDir, 'event-tasks.json');
if (!existsSync(backupPath)) {
  copyFileSync(storePath, backupPath);
  console.log(`[prune-event-tasks] Backed up ${storePath} -> ${backupPath}`);
} else {
  console.log(`[prune-event-tasks] Backup already exists at ${backupPath}`);
}

const raw = readFileSync(storePath, 'utf-8').trim();
if (!raw) {
  console.log('[prune-event-tasks] Store is empty; nothing to prune.');
  process.exit(0);
}

const parsed = JSON.parse(raw);
const isArray = Array.isArray(parsed);
const tasks = isArray ? parsed : (Array.isArray(parsed.tasks) ? parsed.tasks : []);
const kept = tasks.filter((t) => String(t?.status || '').toLowerCase() !== 'completed');
const removed = tasks.length - kept.length;

if (removed === 0) {
  console.log(`[prune-event-tasks] 0 completed rows found (${tasks.length} kept). Idempotent no-op.`);
  process.exit(0);
}

const nextObj = isArray ? kept : { ...parsed, tasks: kept };
const tmpPath = join(dirname(storePath), `.event-tasks.json.tmp.${process.pid}`);
writeFileSync(tmpPath, JSON.stringify(nextObj, null, 2), 'utf-8');
renameSync(tmpPath, storePath);
console.log(`[prune-event-tasks] Pruned ${removed} completed row(s); ${kept.length} row(s) remain (running/paused/failed).`);
