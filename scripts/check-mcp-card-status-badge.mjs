#!/usr/bin/env node
import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const source = fs.readFileSync(path.join(root, 'src/main/resources/web/js/mcpCard.js'), 'utf8');
const timeMatch = source.match(/function formatTimeHHMM\(ms\) \{[\s\S]*?\n\}/);
const match = source.match(/function statusBadgeText\(status, changedCount, resolvedAtMs\) \{[\s\S]*?\n\}/);
assert.ok(timeMatch, 'formatTimeHHMM must exist in mcpCard.js');
assert.ok(match, 'statusBadgeText must exist in mcpCard.js');
const context = vm.createContext({});
vm.runInContext(`${timeMatch[0]}\n${match[0]}`, context);
const { statusBadgeText } = context;
const time = new Date(2026, 0, 1, 9, 7).getTime();
assert.equal(statusBadgeText('failed', 3, time), '执行失败 · 09:07');
assert.equal(statusBadgeText('invalidated', 3, time), '已失效 · 09:07');
assert.equal(statusBadgeText('unknown-terminal', 3, time), '已结束 · 09:07');
assert.equal(statusBadgeText('pending', 3, time), '待确认 · 已修改 3 项');
console.log('MCP card status badge checks passed: failed, invalidated, unknown terminal, pending');
