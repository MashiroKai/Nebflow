// Pure, DOM/business/route-agnostic subscription read lifecycle.
// Provides open(scope, policy, read, apply, env) -> { generation, scope, invalidate, close, isClosed }.

let nextGeneration = 1;

function defaultEnv(custom) {
  const g = typeof globalThis !== 'undefined' ? globalThis : {};
  const doc = typeof document !== 'undefined' ? document : null;
  return {
    setTimeout: (custom && custom.setTimeout) || g.setTimeout.bind(g),
    clearTimeout: (custom && custom.clearTimeout) || g.clearTimeout.bind(g),
    now: (custom && custom.now) || (() => Date.now()),
    AbortController: (custom && custom.AbortController) || g.AbortController,
    isHidden: (custom && custom.isHidden) || (() => Boolean(doc && doc.visibilityState === 'hidden')),
    onVisibilityChange: (custom && custom.onVisibilityChange) || ((cb) => {
      if (!doc || typeof doc.addEventListener !== 'function') return () => {};
      const handler = () => cb();
      doc.addEventListener('visibilitychange', handler);
      return () => doc.removeEventListener('visibilitychange', handler);
    }),
  };
}

/**
 * Open a managed subscription read lifecycle.
 *
 * @template S, R
 * @param {S} scope
 * @param {{
 *   intervalMs?: number,
 *   immediate?: boolean,
 *   visibility?: 'pause-when-hidden' | 'none',
 *   backoff?: { baseMs?: number, maxMs?: number, factor?: number, maxFailures?: number },
 *   maxTotalMs?: number,
 *   canRead?: () => boolean,
 *   onError?: (err: any, failCount: number, ctx: any) => void,
 *   onFailureLimit?: (err: any, failCount: number, ctx: any) => void,
 *   onBudgetExhausted?: (ctx: any) => void,
 * }} policy
 * @param {(ctx: { scope: S, generation: number, signal: AbortSignal, attempt: number, reason: string }) => Promise<R>} read
 * @param {(result: R, ctx: { scope: S, generation: number, signal: AbortSignal, attempt: number, reason: string }) => (void | { done?: boolean, intervalMs?: number } | Promise<void | { done?: boolean, intervalMs?: number }>)} apply
 * @param {object} [customEnv]
 */
export function open(scope, policy = {}, read, apply, customEnv = null) {
  const env = defaultEnv(customEnv);
  const generation = nextGeneration++;
  const visibilityMode = policy.visibility === 'none' ? 'none' : 'pause-when-hidden';
  const backoffCfg = policy.backoff || {};
  const baseBackoffMs = Number.isFinite(backoffCfg.baseMs) ? Math.max(1, backoffCfg.baseMs) : 1000;
  const maxBackoffMs = Number.isFinite(backoffCfg.maxMs) ? Math.max(baseBackoffMs, backoffCfg.maxMs) : 30000;
  const backoffFactor = Number.isFinite(backoffCfg.factor) ? Math.max(1, backoffCfg.factor) : 2;
  const maxFailures = Number.isFinite(backoffCfg.maxFailures) ? backoffCfg.maxFailures : Infinity;

  let intervalMs = Number.isFinite(policy.intervalMs) && policy.intervalMs > 0 ? policy.intervalMs : 0;
  let closed = false;
  let inFlight = false;
  let pendingFollowUp = false;
  let pendingReason = 'invalidate';
  let failCount = 0;
  let attempt = 0;
  let pollTimer = null;
  let retryTimer = null;
  let totalTimer = null;
  let activeAbort = null;
  let unsubVisibility = null;

  function clearPollTimer() {
    if (pollTimer !== null) {
      env.clearTimeout(pollTimer);
      pollTimer = null;
    }
  }

  function clearRetryTimer() {
    if (retryTimer !== null) {
      env.clearTimeout(retryTimer);
      retryTimer = null;
    }
  }

  function clearTotalTimer() {
    if (totalTimer !== null) {
      env.clearTimeout(totalTimer);
      totalTimer = null;
    }
  }

  function scheduleNextPoll() {
    clearPollTimer();
    if (closed || intervalMs <= 0) return;
    if (visibilityMode === 'pause-when-hidden' && env.isHidden()) return;
    pollTimer = env.setTimeout(() => {
      pollTimer = null;
      if (closed) return;
      if (visibilityMode === 'pause-when-hidden' && env.isHidden()) return;
      trigger('poll');
    }, intervalMs);
  }

  function close() {
    if (closed) return;
    closed = true;
    pendingFollowUp = false;
    clearPollTimer();
    clearRetryTimer();
    clearTotalTimer();
    if (unsubVisibility) {
      try { unsubVisibility(); } catch { /* ignore */ }
      unsubVisibility = null;
    }
    if (activeAbort) {
      try { activeAbort.abort(); } catch { /* ignore */ }
      activeAbort = null;
    }
  }

  async function runRead(reason) {
    if (closed) return;
    if (policy.canRead && !policy.canRead()) {
      scheduleNextPoll();
      return;
    }
    inFlight = true;
    clearPollTimer();
    clearRetryTimer();
    const ctl = new env.AbortController();
    activeAbort = ctl;
    const currentAttempt = ++attempt;
    const ctx = { scope, generation, signal: ctl.signal, attempt: currentAttempt, reason };

    let outcome = null;
    let readErr = null;
    let readFailed = false;
    try {
      outcome = await read(ctx);
    } catch (err) {
      readFailed = true;
      readErr = err;
    }

    if (activeAbort === ctl) activeAbort = null;
    inFlight = false;

    // Stale/closed guard: late result or error must never render, mutate cursor, arm timers, or report.
    if (closed || ctl.signal.aborted) {
      return;
    }

    if (readFailed) {
      failCount += 1;
      if (failCount >= maxFailures) {
        if (typeof policy.onFailureLimit === 'function') {
          try { policy.onFailureLimit(readErr, failCount, ctx); } catch { /* ignore */ }
        }
        close();
        return;
      }
      if (typeof policy.onError === 'function') {
        try { policy.onError(readErr, failCount, ctx); } catch { /* ignore */ }
      }
      if (closed) return;
      if (pendingFollowUp) {
        const nextReason = pendingReason;
        pendingFollowUp = false;
        runRead(nextReason);
        return;
      }
      const delay = Math.min(maxBackoffMs, Math.round(baseBackoffMs * Math.pow(backoffFactor, failCount - 1)));
      retryTimer = env.setTimeout(() => {
        retryTimer = null;
        if (!closed) trigger('backoff');
      }, delay);
      return;
    }

    failCount = 0;
    let applyRes = null;
    if (typeof apply === 'function') {
      applyRes = await apply(outcome, ctx);
    }
    if (closed || ctl.signal.aborted) {
      return;
    }

    if (applyRes && typeof applyRes.intervalMs === 'number') {
      intervalMs = applyRes.intervalMs > 0 ? applyRes.intervalMs : 0;
    }
    if (applyRes && applyRes.done) {
      close();
      return;
    }

    if (pendingFollowUp) {
      const nextReason = pendingReason;
      pendingFollowUp = false;
      runRead(nextReason);
      return;
    }

    scheduleNextPoll();
  }

  function trigger(reason = 'invalidate', opts = {}) {
    if (closed) return;
    if (visibilityMode === 'pause-when-hidden' && env.isHidden() && !opts.force) {
      return;
    }
    if (inFlight) {
      pendingFollowUp = true;
      pendingReason = reason;
      return;
    }
    clearRetryTimer();
    runRead(reason);
  }

  function invalidate(opts = {}) {
    const reason = (opts && opts.reason) || 'invalidate';
    trigger(reason, opts);
  }

  if (visibilityMode === 'pause-when-hidden') {
    unsubVisibility = env.onVisibilityChange(() => {
      if (closed) return;
      if (env.isHidden()) {
        clearPollTimer();
      } else {
        invalidate({ reason: 'visible' });
      }
    });
  }

  if (Number.isFinite(policy.maxTotalMs) && policy.maxTotalMs > 0) {
    totalTimer = env.setTimeout(() => {
      totalTimer = null;
      if (closed) return;
      if (typeof policy.onBudgetExhausted === 'function') {
        try { policy.onBudgetExhausted({ scope, generation }); } catch { /* ignore */ }
      }
      close();
    }, policy.maxTotalMs);
  }

  if (policy.immediate !== false) {
    trigger('open', { force: true });
  } else {
    scheduleNextPoll();
  }

  return {
    generation,
    scope,
    invalidate,
    close,
    isClosed: () => closed,
  };
}
