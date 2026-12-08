import test from 'node:test';
import assert from 'node:assert/strict';
import { open } from '../src/main/resources/web/js/subscriptionRead.js';

function createFakeEnv() {
  let nowMs = 1000;
  let nextTimerId = 1;
  const timers = new Map();
  let hidden = false;
  const visListeners = new Set();

  return {
    setTimeout(fn, delay) {
      const id = nextTimerId++;
      timers.set(id, { id, at: nowMs + Math.max(0, delay), fn });
      return id;
    },
    clearTimeout(id) {
      timers.delete(id);
    },
    now() {
      return nowMs;
    },
    AbortController,
    isHidden() {
      return hidden;
    },
    onVisibilityChange(cb) {
      visListeners.add(cb);
      return () => visListeners.delete(cb);
    },
    // Test helpers:
    setHidden(val) {
      hidden = Boolean(val);
      for (const cb of [...visListeners]) cb();
    },
    async advanceBy(ms) {
      const target = nowMs + ms;
      while (true) {
        let earliest = null;
        for (const t of timers.values()) {
          if (t.at <= target && (!earliest || t.at < earliest.at)) earliest = t;
        }
        if (!earliest) break;
        timers.delete(earliest.id);
        nowMs = earliest.at;
        earliest.fn();
        await Promise.resolve();
      }
      nowMs = target;
    },
    activeTimerCount() {
      return timers.size;
    },
    visListenerCount() {
      return visListeners.size;
    },
  };
}

function deferred() {
  let resolve, reject;
  const promise = new Promise((res, rej) => { resolve = res; reject = rej; });
  return { promise, resolve, reject };
}

test('10 triggers during in-flight coalesce to current + 1 follow-up (2 reads total)', async () => {
  const env = createFakeEnv();
  const reads = [];
  const applied = [];

  const handle = open(
    'scope-1',
    { intervalMs: 5000 },
    async (ctx) => {
      const d = deferred();
      reads.push({ ctx, d });
      return d.promise;
    },
    (res, ctx) => {
      applied.push({ res, gen: ctx.generation, reason: ctx.reason });
    },
    env
  );

  assert.equal(reads.length, 1);
  // Trigger 10 times while first read is in-flight
  for (let i = 0; i < 10; i++) {
    handle.invalidate({ reason: `burst-${i}` });
  }
  assert.equal(reads.length, 1, 'must keep single in-flight read');

  // Complete first read
  reads[0].d.resolve('v1');
  await new Promise((r) => setTimeout(r, 0));
  await Promise.resolve();

  assert.equal(reads.length, 2, '10 triggers during in-flight must coalesce to exactly 1 follow-up read');
  reads[1].d.resolve('v2');
  await new Promise((r) => setTimeout(r, 0));
  await Promise.resolve();

  assert.equal(applied.length, 2);
  assert.deepEqual(applied.map((a) => a.res), ['v1', 'v2']);
  handle.close();
  assert.equal(env.activeTimerCount(), 0);
  assert.equal(env.visListenerCount(), 0);
});

test('close is idempotent, aborts signal, and ignores late result or error', async () => {
  const env = createFakeEnv();
  const d = deferred();
  let aborted = false;
  let applyCalls = 0;
  let errorCalls = 0;
  let cursor = 0;

  const handle = open(
    'scope-close',
    {
      intervalMs: 2000,
      backoff: { baseMs: 500, maxMs: 5000, maxFailures: 3 },
      onError: () => { errorCalls++; },
      onFailureLimit: () => { errorCalls++; },
    },
    async (ctx) => {
      ctx.signal.addEventListener('abort', () => { aborted = true; });
      return d.promise;
    },
    (res) => {
      applyCalls++;
      cursor = res;
    },
    env
  );

  handle.close();
  handle.close(); // idempotent
  assert.equal(handle.isClosed(), true);
  assert.equal(aborted, true);
  assert.equal(env.activeTimerCount(), 0);
  assert.equal(env.visListenerCount(), 0);

  // Late resolve must not apply, mutate cursor, or arm timers
  d.resolve(42);
  await new Promise((r) => setTimeout(r, 0));
  assert.equal(applyCalls, 0);
  assert.equal(cursor, 0);
  assert.equal(env.activeTimerCount(), 0);
  assert.equal(errorCalls, 0);

  // Also test late rejection on a second handle
  const d2 = deferred();
  const h2 = open(
    'scope-close-err',
    {
      intervalMs: 2000,
      backoff: { baseMs: 500, maxFailures: 2 },
      onError: () => { errorCalls++; },
      onFailureLimit: () => { errorCalls++; },
    },
    () => d2.promise,
    () => { applyCalls++; },
    env
  );
  h2.close();
  d2.reject(new Error('late network error'));
  await new Promise((r) => setTimeout(r, 0));
  assert.equal(errorCalls, 0);
  assert.equal(applyCalls, 0);
  assert.equal(env.activeTimerCount(), 0);
});

test('A -> B -> A switching assigns distinct generations and discards stale responses', async () => {
  const env = createFakeEnv();
  const pending = [];
  const rendered = [];

  function openScope(scope) {
    return open(
      scope,
      { intervalMs: 5000 },
      (ctx) => {
        const d = deferred();
        pending.push({ scope, gen: ctx.generation, d });
        return d.promise;
      },
      (res, ctx) => {
        rendered.push({ scope: ctx.scope, gen: ctx.generation, res });
      },
      env
    );
  }

  const hA1 = openScope('A');
  const genA1 = hA1.generation;
  hA1.close();

  const hB = openScope('B');
  const genB = hB.generation;
  hB.close();

  const hA2 = openScope('A');
  const genA2 = hA2.generation;

  assert.notEqual(genA1, genB);
  assert.notEqual(genB, genA2);
  assert.notEqual(genA1, genA2);

  // Resolve stale A1 and B out of order
  pending[0].d.resolve('stale-A1');
  pending[1].d.resolve('stale-B');
  pending[2].d.resolve('fresh-A2');
  await new Promise((r) => setTimeout(r, 0));

  assert.deepEqual(rendered, [{ scope: 'A', gen: genA2, res: 'fresh-A2' }]);

  hA2.close();
  assert.equal(env.activeTimerCount(), 0);
  assert.equal(env.visListenerCount(), 0);
});

test('visibility pause/resume, exponential backoff, and stop cleanup', async () => {
  const env = createFakeEnv();
  let calls = 0;
  let shouldFail = true;
  const errors = [];

  const handle = open(
    'vis-backoff',
    {
      intervalMs: 5000,
      backoff: { baseMs: 1000, maxMs: 4000, factor: 2, maxFailures: 4 },
      onError: (_e, count) => errors.push(count),
    },
    async () => {
      calls++;
      if (shouldFail) throw new Error('transient');
      return 'ok';
    },
    () => {},
    env
  );

  await new Promise((r) => setTimeout(r, 0));
  assert.equal(calls, 1);
  assert.deepEqual(errors, [1]);

  // Backoff 1000ms
  await env.advanceBy(999);
  assert.equal(calls, 1);
  await env.advanceBy(1);
  assert.equal(calls, 2);
  assert.deepEqual(errors, [1, 2]);

  // Next backoff 2000ms; succeed now
  shouldFail = false;
  await env.advanceBy(2000);
  assert.equal(calls, 3);

  // Hide tab -> 5000ms passes without polling
  env.setHidden(true);
  await env.advanceBy(10000);
  assert.equal(calls, 3);

  // Show tab -> immediate visible catch-up read
  env.setHidden(false);
  await new Promise((r) => setTimeout(r, 0));
  assert.equal(calls, 4);

  handle.close();
  assert.equal(env.activeTimerCount(), 0);
  assert.equal(env.visListenerCount(), 0);
});
