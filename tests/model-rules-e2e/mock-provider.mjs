#!/usr/bin/env node
/**
 * Local OpenAI-compatible mock LLM provider for isolated Model Rules E2E tests.
 * Zero external dependencies. Supports streaming (SSE) and non-streaming JSON,
 * per-provider/per-model fault injection (500/429/404/401/timeout/malformed),
 * artificial latency for concurrency testing, and full request/concurrency telemetry.
 */
import http from 'node:http';

const DEFAULT_PORT = Number(process.env.MOCK_PROVIDER_PORT || 6195);

function parseArgs(argv) {
  let port = DEFAULT_PORT;
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === '--port' && argv[i + 1]) {
      port = Number(argv[i + 1]);
      i++;
    }
  }
  return { port };
}

export function createMockProviderState() {
  return {
    // key: "provider/model" or "provider/*" or "*"
    behaviors: new Map(),
    inFlightByProvider: new Map(),
    peakInFlightByProvider: new Map(),
    inFlightByModel: new Map(),
    peakInFlightByModel: new Map(),
    requests: [],
    nextId: 1,
  };
}

function incMap(map, key) {
  const next = (map.get(key) || 0) + 1;
  map.set(key, next);
  return next;
}

function decMap(map, key) {
  const cur = map.get(key) || 0;
  map.set(key, Math.max(0, cur - 1));
}

function updatePeak(peakMap, key, current) {
  const prev = peakMap.get(key) || 0;
  if (current > prev) peakMap.set(key, current);
}

function resolveBehavior(state, providerId, model) {
  return (
    state.behaviors.get(`${providerId}/${model}`) ||
    state.behaviors.get(`${providerId}/*`) ||
    state.behaviors.get(model) ||
    state.behaviors.get('*') || { mode: 'ok', delayMs: 0 }
  );
}

function readJsonBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    req.on('data', (c) => chunks.push(c));
    req.on('end', () => {
      const raw = Buffer.concat(chunks).toString('utf8');
      if (!raw.trim()) return resolve({});
      try {
        resolve(JSON.parse(raw));
      } catch (err) {
        reject(err);
      }
    });
    req.on('error', reject);
  });
}

function sendJson(res, status, obj, extraHeaders = {}) {
  const body = JSON.stringify(obj);
  res.writeHead(status, {
    'Content-Type': 'application/json',
    'Content-Length': Buffer.byteLength(body),
    ...extraHeaders,
  });
  res.end(body);
}

function extractPathInfo(urlPath) {
  // Expected: /<providerId>/v1/chat/completions or /v1/chat/completions
  const clean = urlPath.split('?')[0];
  const m = clean.match(/^\/([^/]+)\/v1\/(chat\/completions|models)$/);
  if (m) return { providerId: m[1], endpoint: m[2] };
  const m2 = clean.match(/^\/v1\/(chat\/completions|models)$/);
  if (m2) return { providerId: 'default', endpoint: m2[1] };
  return null;
}

export function startMockProvider({ port = DEFAULT_PORT, quiet = false } = {}) {
  const state = createMockProviderState();

  const server = http.createServer(async (req, res) => {
    const urlPath = (req.url || '/').split('?')[0];

    // Control plane
    if (urlPath === '/_mock/health' && req.method === 'GET') {
      return sendJson(res, 200, { ok: true });
    }

    if (urlPath === '/_mock/stats' && req.method === 'GET') {
      return sendJson(res, 200, {
        inFlightByProvider: Object.fromEntries(state.inFlightByProvider),
        peakInFlightByProvider: Object.fromEntries(state.peakInFlightByProvider),
        inFlightByModel: Object.fromEntries(state.inFlightByModel),
        peakInFlightByModel: Object.fromEntries(state.peakInFlightByModel),
        totalRequests: state.requests.length,
        requests: state.requests,
      });
    }

    if (urlPath === '/_mock/reset' && req.method === 'POST') {
      state.behaviors.clear();
      state.inFlightByProvider.clear();
      state.peakInFlightByProvider.clear();
      state.inFlightByModel.clear();
      state.peakInFlightByModel.clear();
      state.requests = [];
      return sendJson(res, 200, { reset: true });
    }

    if (urlPath === '/_mock/behavior' && req.method === 'POST') {
      try {
        const body = await readJsonBody(req);
        if (Array.isArray(body.rules)) {
          for (const item of body.rules) {
            if (item && item.target) {
              state.behaviors.set(item.target, item);
            }
          }
        } else if (body.target) {
          state.behaviors.set(body.target, body);
        } else {
          return sendJson(res, 400, { error: 'target or rules[] required' });
        }
        return sendJson(res, 200, {
          ok: true,
          behaviors: Object.fromEntries(state.behaviors),
        });
      } catch (err) {
        return sendJson(res, 400, { error: String(err) });
      }
    }

    // OpenAI data plane
    const info = extractPathInfo(urlPath);
    if (!info) {
      return sendJson(res, 404, { error: { message: `Not found: ${urlPath}` } });
    }

    if (info.endpoint === 'models' && req.method === 'GET') {
      return sendJson(res, 200, {
        object: 'list',
        data: [
          { id: 'mock-a', object: 'model', owned_by: info.providerId },
          { id: 'mock-b', object: 'model', owned_by: info.providerId },
        ],
      });
    }

    if (info.endpoint === 'chat/completions' && req.method === 'POST') {
      let body;
      try {
        body = await readJsonBody(req);
      } catch (err) {
        return sendJson(res, 400, { error: { message: `Invalid JSON: ${err}` } });
      }

      const model = body.model || 'unknown';
      const stream = Boolean(body.stream);
      const ref = `${info.providerId}/${model}`;
      const reqId = state.nextId++;
      const startMs = Date.now();
      const behavior = resolveBehavior(state, info.providerId, model);

      const curProv = incMap(state.inFlightByProvider, info.providerId);
      updatePeak(state.peakInFlightByProvider, info.providerId, curProv);
      const curModel = incMap(state.inFlightByModel, ref);
      updatePeak(state.peakInFlightByModel, ref, curModel);

      let released = false;
      const release = (status) => {
        if (released) return;
        released = true;
        decMap(state.inFlightByProvider, info.providerId);
        decMap(state.inFlightByModel, ref);
        state.requests.push({
          id: reqId,
          ts: new Date(startMs).toISOString(),
          providerId: info.providerId,
          model,
          ref,
          stream,
          status,
          durationMs: Date.now() - startMs,
        });
      };

      res.on('close', () => release('aborted'));

      const delayMs = Number(behavior.delayMs || 0);
      if (delayMs > 0) {
        await new Promise((r) => setTimeout(r, delayMs));
      }

      if (res.destroyed || res.writableEnded) {
        release('aborted');
        return;
      }

      const mode = behavior.mode || 'ok';
      if (mode === 'timeout') {
        // Hold socket open until client times out or hangMs elapses
        const hangMs = Number(behavior.hangMs || 120000);
        setTimeout(() => {
          if (!res.writableEnded && !res.destroyed) {
            release(504);
            sendJson(res, 504, { error: { message: 'Mock gateway timeout', type: 'timeout' } });
          }
        }, hangMs);
        return;
      }

      if (mode === 'http500') {
        release(500);
        return sendJson(res, 500, {
          error: { message: `Mock 500 error for ${ref}`, type: 'server_error', code: 'internal_error' },
        });
      }

      if (mode === 'http429') {
        release(429);
        return sendJson(
          res,
          429,
          { error: { message: `Mock 429 rate limit for ${ref}`, type: 'rate_limit_error', code: 'rate_limit_exceeded' } },
          { 'Retry-After': String(behavior.retryAfterSec || 1) }
        );
      }

      if (mode === 'http404') {
        release(404);
        return sendJson(res, 404, {
          error: { message: `The model '${model}' does not exist`, type: 'invalid_request_error', code: 'model_not_found' },
        });
      }

      if (mode === 'http401') {
        release(401);
        return sendJson(res, 401, {
          error: { message: `Invalid API key for ${info.providerId}`, type: 'authentication_error', code: 'invalid_api_key' },
        });
      }

      if (mode === 'malformed') {
        release(200);
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end('{not-valid-json');
        return;
      }

      const lastMsg = Array.isArray(body.messages) ? body.messages[body.messages.length - 1] : null;
      const lastText =
        lastMsg && lastMsg.role === 'user'
          ? typeof lastMsg.content === 'string'
            ? lastMsg.content
            : JSON.stringify(lastMsg.content || '')
          : '';
      const spawnMatch = lastText.match(/E2E_SPAWN_DELEGATES:(\d+)/);
      const spawnCount = spawnMatch ? Math.min(20, Math.max(1, Number(spawnMatch[1]))) : 0;
      const toolCalls =
        spawnCount > 0
          ? Array.from({ length: spawnCount }, (_, idx) => ({
              id: `call_e2e_${reqId}_${idx}`,
              type: 'function',
              function: {
                name: 'Delegate',
                arguments: JSON.stringify({
                  name: `e2e-d-${idx + 1}`,
                  mode: 'kernel',
                  task: `E2E_CHILD_TASK_${idx + 1}: reply briefly with OK.`,
                }),
              },
            }))
          : null;

      const contentText = behavior.replyText || `MOCK_OK provider=${info.providerId} model=${model} req=${reqId}`;
      const completionId = `chatcmpl-mock-${reqId}`;
      const created = Math.floor(Date.now() / 1000);

      if (stream) {
        res.writeHead(200, {
          'Content-Type': 'text/event-stream; charset=utf-8',
          'Cache-Control': 'no-cache',
          Connection: 'keep-alive',
        });
        const chunk1 = toolCalls
          ? {
              id: completionId,
              object: 'chat.completion.chunk',
              created,
              model,
              choices: [
                {
                  index: 0,
                  delta: {
                    role: 'assistant',
                    content: null,
                    tool_calls: toolCalls.map((tc, i) => ({ index: i, ...tc })),
                  },
                  finish_reason: null,
                },
              ],
            }
          : {
              id: completionId,
              object: 'chat.completion.chunk',
              created,
              model,
              choices: [{ index: 0, delta: { role: 'assistant', content: contentText }, finish_reason: null }],
            };
        const chunk2 = {
          id: completionId,
          object: 'chat.completion.chunk',
          created,
          model,
          choices: [{ index: 0, delta: {}, finish_reason: toolCalls ? 'tool_calls' : 'stop' }],
          usage: { prompt_tokens: 10, completion_tokens: 8, total_tokens: 18 },
        };
        res.write(`data: ${JSON.stringify(chunk1)}\n\n`);
        res.write(`data: ${JSON.stringify(chunk2)}\n\n`);
        res.write('data: [DONE]\n\n');
        release(200);
        res.end();
        return;
      }

      const payload = {
        id: completionId,
        object: 'chat.completion',
        created,
        model,
        choices: [
          {
            index: 0,
            message: toolCalls
              ? { role: 'assistant', content: null, tool_calls: toolCalls }
              : { role: 'assistant', content: contentText },
            finish_reason: toolCalls ? 'tool_calls' : 'stop',
          },
        ],
        usage: { prompt_tokens: 10, completion_tokens: 8, total_tokens: 18 },
      };
      release(200);
      return sendJson(res, 200, payload);
    }

    return sendJson(res, 405, { error: { message: `Method ${req.method} not allowed` } });
  });

  return new Promise((resolve, reject) => {
    server.on('error', reject);
    server.listen(port, '127.0.0.1', () => {
      if (!quiet) {
        console.log(`[mock-provider] listening on http://127.0.0.1:${port}`);
      }
      resolve({ server, state, port, url: `http://127.0.0.1:${port}` });
    });
  });
}

if (import.meta.url === `file://${process.argv[1].replace(/\\/g, '/')}` || process.argv[1]?.endsWith('mock-provider.mjs')) {
  const { port } = parseArgs(process.argv.slice(2));
  startMockProvider({ port }).catch((err) => {
    console.error('[mock-provider] failed to start:', err);
    process.exit(1);
  });
}
