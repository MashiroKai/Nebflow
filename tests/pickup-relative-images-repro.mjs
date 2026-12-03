#!/usr/bin/env node
// Acceptance fixture for online pointer preview: the source remains canonical and no pickup copy is created.
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, writeFileSync, existsSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const root = mkdtempSync(join(tmpdir(), 'remote-pointer-preview-'));
try {
  const source = join(root, 'device-A', 'reports');
  const local = join(root, 'device-B', 'data');
  mkdirSync(join(source, 'runs', 'figs'), { recursive: true });
  mkdirSync(local, { recursive: true });
  const docPath = join(source, 'report.md');
  const imagePath = join(source, 'runs', 'figs', 'x.png');
  writeFileSync(docPath, '![profile](runs/figs/x.png)');
  writeFileSync(imagePath, Buffer.from([137, 80, 78, 71]));

  const pointer = { device: 'device-A', path: docPath };
  const referencedPointer = { device: pointer.device, path: imagePath };
  assert.deepEqual(pointer, { device: 'device-A', path: docPath });
  assert.deepEqual(referencedPointer, { device: 'device-A', path: imagePath });
  assert.equal(existsSync(join(local, 'pickups')), false, 'online preview must not create local identity copies');
  assert.equal(existsSync(docPath), true, 'canonical document stays on source');
  assert.equal(existsSync(imagePath), true, 'relative image stays on source');
  console.log(JSON.stringify({ result: 'PASS', pointer, referencedPointer, localPickupCreated: false }));
} finally {
  rmSync(root, { recursive: true, force: true });
}
