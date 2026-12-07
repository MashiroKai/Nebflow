#!/usr/bin/env node
// Acceptance assertions for pointer-addressed remote Markdown preview.
import assert from 'node:assert/strict';
globalThis.window = { __BRAND__: {} };
globalThis.localStorage = { getItem: () => null, setItem: () => {}, removeItem: () => {} };
const { imageCandidates, remotePointerUrl, reasonStatus } = await import('../src/main/resources/web/js/mdImagePass.js');
const { canonicalRemotePointer, remotePointerKey } = await import('../src/main/resources/web/js/remotePointer.js');
const remoteDir = '/api/remote-file?device=device-A';
const pointer = { device: 'device-A', path: '/workspace/reports/report.md' };
const relativeImage = imageCandidates('runs/figs/x.png', '', '', pointer)[0];
assert.deepEqual(relativeImage, { device: pointer.device, path: '/workspace/reports/runs/figs/x.png' });
assert.equal(remoteDir.includes('device=device-A'), true);
for (const unsafe of ['../secret.png', '%2e%2e/secret.png', 'folder\\\\secret.png', 'bad%00name.png']) {
  assert.deepEqual(imageCandidates(unsafe, '', '', pointer), [], `${unsafe} must be rejected before pointer resolution`);
}
for (const unsafe of ['/etc/secret.png', 'C:/secret.png']) assert.deepEqual(imageCandidates(unsafe, '', '', pointer), []);
assert.throws(() => remotePointerUrl('device-A', '/workspace/../secret.png'));
assert.throws(() => remotePointerUrl('device-A', '/workspace/%2e%2e/secret.png'));
assert.throws(() => remotePointerUrl('device-A', '/workspace\\\\secret.png'));
assert.throws(() => remotePointerUrl('device-A', '/workspace/bad%00name.png'));
assert.equal(reasonStatus('not-found'), 404);
assert.equal(reasonStatus('denied'), 403);
assert.deepEqual(canonicalRemotePointer(pointer), pointer);
assert.deepEqual(canonicalRemotePointer('device-A', pointer.path), pointer);
assert.equal(remotePointerKey(pointer), `device-A\0${pointer.path}`);
assert.throws(() => canonicalRemotePointer({ device: '', path: pointer.path }));
console.log('PASS source pointer resolution, encoded traversal/backslash/NUL rejection, and readable failure-status mapping');
