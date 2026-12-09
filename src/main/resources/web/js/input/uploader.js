// input/uploader.js — Binary HTTP chunked/streaming uploader with controlled concurrency & retry.
// Pure leaf module (no imports from chat.js / input.js / ws.js / attachments.js).

import { getActiveDeviceId, appendDeviceRouteQuery } from '../deviceScope.js';

export const UPLOAD_CHUNK_SIZE = 2 * 1024 * 1024; // 2 MiB (relay-friendly, zero base64 overhead)
export const UPLOAD_MAX_CONCURRENT = 4;
export const UPLOAD_MAX_RETRIES = 3;
const RETRY_DELAYS_MS = [500, 1500, 3500];
const REQUEST_TIMEOUT_MS = 60000;

// Global bounded concurrency pool across all active file/chunk uploads
let activeCount = 0;
const waitQueue = [];

function pumpQueue() {
  while (activeCount < UPLOAD_MAX_CONCURRENT && waitQueue.length > 0) {
    const entry = waitQueue.shift();
    if (!entry) continue;
    if (entry.signal && entry.signal.aborted) {
      entry.reject(new DOMException('Upload aborted', 'AbortError'));
      continue;
    }
    activeCount++;
    Promise.resolve()
      .then(() => entry.task())
      .then(
        (res) => {
          activeCount--;
          pumpQueue();
          entry.resolve(res);
        },
        (err) => {
          activeCount--;
          pumpQueue();
          entry.reject(err);
        },
      );
  }
}

function enqueueTask(task, signal) {
  if (signal && signal.aborted) {
    return Promise.reject(new DOMException('Upload aborted', 'AbortError'));
  }
  return new Promise((resolve, reject) => {
    const entry = { task, signal, resolve, reject };
    if (signal) {
      const onAbort = () => {
        const idx = waitQueue.indexOf(entry);
        if (idx >= 0) {
          waitQueue.splice(idx, 1);
          reject(new DOMException('Upload aborted', 'AbortError'));
        }
      };
      signal.addEventListener('abort', onAbort, { once: true });
    }
    waitQueue.push(entry);
    pumpQueue();
  });
}

function sleepWithAbort(ms, signal) {
  return new Promise((resolve, reject) => {
    if (signal && signal.aborted) {
      reject(new DOMException('Upload aborted', 'AbortError'));
      return;
    }
    const timer = setTimeout(() => {
      if (signal) signal.removeEventListener('abort', onAbort);
      resolve();
    }, ms);
    const onAbort = () => {
      clearTimeout(timer);
      reject(new DOMException('Upload aborted', 'AbortError'));
    };
    if (signal) signal.addEventListener('abort', onAbort, { once: true });
  });
}

function isRetryableStatus(status) {
  return status === 0 || status === 408 || status === 429 || (status >= 500 && status <= 599);
}

function xhrUploadBinary(url, method, bodyBlob, { timeoutMs = REQUEST_TIMEOUT_MS, signal, onProgress } = {}) {
  return new Promise((resolve, reject) => {
    if (signal && signal.aborted) {
      reject(new DOMException('Upload aborted', 'AbortError'));
      return;
    }
    const xhr = new XMLHttpRequest();
    const routedUrl = appendDeviceRouteQuery(url);
    xhr.open(method, routedUrl, true);
    xhr.withCredentials = true;
    xhr.timeout = timeoutMs;
    xhr.setRequestHeader('Content-Type', 'application/octet-stream');
    const devId = getActiveDeviceId();
    if (devId) xhr.setRequestHeader('X-Neblink-Device-Id', devId);

    const cleanup = () => {
      if (signal) signal.removeEventListener('abort', onAbort);
    };
    const onAbort = () => {
      try { xhr.abort(); } catch { /* ignore */ }
      cleanup();
      reject(new DOMException('Upload aborted', 'AbortError'));
    };
    if (signal) signal.addEventListener('abort', onAbort, { once: true });

    if (xhr.upload && typeof onProgress === 'function') {
      xhr.upload.onprogress = (e) => {
        if (e.lengthComputable) onProgress(e.loaded, e.total);
      };
    }

    xhr.onload = () => {
      cleanup();
      let json = null;
      try { json = JSON.parse(xhr.responseText || '{}'); } catch { /* ignore */ }
      if (xhr.status >= 200 && xhr.status < 300 && json && json.ok !== false) {
        resolve(json);
      } else {
        const msg = (json && (json.error || json.message)) || `HTTP ${xhr.status}`;
        const err = new Error(msg);
        err.status = xhr.status;
        err.code = json && json.code;
        err.retryable = isRetryableStatus(xhr.status);
        reject(err);
      }
    };

    xhr.onerror = () => {
      cleanup();
      const err = new Error('Network error during upload');
      err.status = 0;
      err.retryable = true;
      reject(err);
    };

    xhr.ontimeout = () => {
      cleanup();
      const err = new Error('Upload request timed out');
      err.status = 408;
      err.retryable = true;
      reject(err);
    };

    xhr.send(bodyBlob);
  });
}

async function withRetry(fn, signal) {
  let lastErr = null;
  for (let attempt = 0; attempt <= UPLOAD_MAX_RETRIES; attempt++) {
    if (signal && signal.aborted) {
      throw new DOMException('Upload aborted', 'AbortError');
    }
    try {
      return await enqueueTask(fn, signal);
    } catch (err) {
      if (err && err.name === 'AbortError') throw err;
      lastErr = err;
      const canRetry = err && err.retryable !== false && attempt < UPLOAD_MAX_RETRIES;
      if (!canRetry) throw err;
      const delay = RETRY_DELAYS_MS[Math.min(attempt, RETRY_DELAYS_MS.length - 1)];
      await sleepWithAbort(delay, signal);
    }
  }
  throw lastErr || new Error('Upload failed');
}

/**
 * Upload a File or Blob over binary HTTP (single-shot for <= 2 MiB, chunked for > 2 MiB).
 * @param {{
 *   sessionId: string,
 *   blob: Blob,
 *   name: string,
 *   mimeType?: string,
 *   signal?: AbortSignal,
 *   onProgress?: (info: { loaded: number, total: number, fraction: number }) => void,
 * }} opts
 * @returns {Promise<{ ok: true, uploadId: string, path: string, resourceKey: string, name: string, mimeType: string, size: number, sha256: string }>}
 */
export async function uploadAttachmentBinary({ sessionId, blob, name, mimeType, signal, onProgress }) {
  const total = blob ? blob.size : 0;
  const mime = mimeType || (blob && blob.type) || 'application/octet-stream';
  const emitProgress = (loaded) => {
    if (typeof onProgress !== 'function') return;
    const clamped = Math.max(0, Math.min(total, loaded));
    const fraction = total > 0 ? clamped / total : 1;
    onProgress({ loaded: clamped, total, fraction });
  };

  if (total <= UPLOAD_CHUNK_SIZE) {
    const qs = new URLSearchParams({
      sessionId,
      name: name || 'file',
      mimeType: mime,
    });
    const res = await withRetry(
      () => xhrUploadBinary(`/api/uploads/single?${qs.toString()}`, 'POST', blob, {
        signal,
        onProgress: (loaded) => emitProgress(loaded),
      }),
      signal,
    );
    emitProgress(total);
    return res;
  }

  // Large file (> 2 MiB): init -> parallel binary chunks -> complete
  const chunkSize = UPLOAD_CHUNK_SIZE;
  const totalChunks = Math.ceil(total / chunkSize);
  const fetchJsonWithRetry = (url, bodyObj, fallbackLabel) => withRetry(async () => {
    let resp;
    try {
      resp = await fetch(url, {
        method: 'POST',
        credentials: 'include',
        headers: { 'Content-Type': 'application/json' },
        signal,
        body: JSON.stringify(bodyObj),
      });
    } catch (netErr) {
      if (netErr && netErr.name === 'AbortError') throw netErr;
      const err = new Error((netErr && netErr.message) || 'Network error during upload');
      err.status = 0;
      err.retryable = true;
      throw err;
    }
    const json = await resp.json().catch(() => ({}));
    if (!resp.ok || !json.ok) {
      const err = new Error(json.error || `${fallbackLabel} (HTTP ${resp.status})`);
      err.status = resp.status;
      err.code = json.code;
      err.retryable = isRetryableStatus(resp.status);
      throw err;
    }
    return json;
  }, signal);

  const initJson = await fetchJsonWithRetry(
    '/api/uploads/init',
    {
      sessionId,
      name: name || 'file',
      mimeType: mime,
      size: total,
      chunkSize,
      totalChunks,
    },
    'Upload init failed',
  );
  if (!initJson.uploadId) {
    throw new Error('Upload init failed (missing uploadId)');
  }

  const uploadId = initJson.uploadId;
  const serverChunkSize = initJson.chunkSize || chunkSize;
  const serverTotalChunks = initJson.totalChunks || totalChunks;
  const chunkLoaded = new Array(serverTotalChunks).fill(0);

  const reportTotal = () => {
    let sum = 0;
    for (let i = 0; i < chunkLoaded.length; i++) sum += chunkLoaded[i];
    emitProgress(sum);
  };

  const chunkTasks = [];
  for (let i = 0; i < serverTotalChunks; i++) {
    const start = i * serverChunkSize;
    const end = Math.min(total, start + serverChunkSize);
    const slice = blob.slice(start, end);
    const idx = i;
    chunkTasks.push(
      withRetry(
        () => {
          chunkLoaded[idx] = 0;
          return xhrUploadBinary(`/api/uploads/${encodeURIComponent(uploadId)}/chunks/${idx}`, 'PUT', slice, {
            signal,
            onProgress: (loaded) => {
              chunkLoaded[idx] = Math.min(slice.size, loaded);
              reportTotal();
            },
          }).then((r) => {
            chunkLoaded[idx] = slice.size;
            reportTotal();
            return r;
          });
        },
        signal,
      ),
    );
  }

  await Promise.all(chunkTasks);

  const completeJson = await fetchJsonWithRetry(
    `/api/uploads/${encodeURIComponent(uploadId)}/complete`,
    {},
    'Upload complete failed',
  );
  if (!completeJson.path) {
    throw new Error('Upload complete failed (missing path)');
  }

  emitProgress(total);
  return completeJson;
}
