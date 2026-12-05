#!/usr/bin/env node
// cdn-static-standin.mjs — 官网 CDN 的**本地替身**（应用级前端缓存与设备分级 · CDN
// 基座批 2026-12-05 的验证夹具；不是产品代码）。
//
// 为什么需要它：`stand.console.cdn.base` 配的地址要满足三件真事才叫「CDN 级真的被
// 命中」——① 跨源可取（CORS，SW 以 `mode:'cors'` 取）；② 路径布局 = SW 拼的
// `${base}/${version}/${relPath}`（`manifest.version` 段必须精确，混版即 404）；
// ③ 命中可数（每个 200 都是一次真实命中的读数）。真实 CDN（mystand.space 或迁移后
// 的新域名）只差「把 dist 同步上去」这一步；本夹具把这三件在本地跑通，域名一换只改
// 配置里那一行 base。
//
// 用法：
//   node scripts/cdn-static-standin.mjs --dist build/web-dist --port 8899 [--log <file>]
// 输出：每个请求一行 `HIT|MISS <relPath> <bytes> <gzip|id>`，结束时打印命中数。
// 退出：SIGINT/SIGTERM 即停。

import { createServer } from 'node:http';
import { createReadStream, readFileSync, existsSync, statSync, appendFileSync } from 'node:fs';
import { join, normalize, extname } from 'node:path';
import { gzipSync } from 'node:zlib';

function arg(name, dflt) {
  const i = process.argv.indexOf(`--${name}`);
  if (i < 0) return dflt;
  const v = process.argv[i + 1];
  return v && !v.startsWith('--') ? v : true;
}

const DIST = String(arg('dist', 'build/web-dist'));
const PORT = Number(arg('port', 8899));
const LOG = String(arg('log', ''));

const manifestPath = join(DIST, 'assets', 'manifest.json');
if (!existsSync(manifestPath)) {
  console.error(`cdn-static-standin: no manifest at ${manifestPath}`);
  process.exit(1);
}
const MANIFEST = JSON.parse(readFileSync(manifestPath, 'utf8'));
const VERSION = String(MANIFEST.version || '');
if (!VERSION) {
  console.error('cdn-static-standin: manifest has no version');
  process.exit(1);
}

const GZIP_EXT = new Set(['.js', '.mjs', '.css', '.html', '.json', '.svg', '.txt', '.map']);
let hits = 0;
let misses = 0;
let bytesServed = 0;

function note(line) {
  console.log(line);
  if (LOG) { try { appendFileSync(LOG, line + '\n'); } catch { /* 日志面非关键 */ } }
}

const server = createServer((req, res) => {
  const cors = {
    'Access-Control-Allow-Origin': '*',
    'Access-Control-Allow-Methods': 'GET, HEAD, OPTIONS',
    'Access-Control-Allow-Headers': '*',
    'Cross-Origin-Resource-Policy': 'cross-origin',
    'Access-Control-Max-Age': '600',
  };
  if (req.method === 'OPTIONS') { res.writeHead(204, cors); res.end(); return; }
  const url = new URL(req.url, `http://127.0.0.1:${PORT}`);
  // 布局：/${version}/${relPath} —— version 段必须精确等于本 dist 的 manifest.version
  // （混版不许静默给旧文件：直接 404，客户端回落隧道，绝不混版）。
  const parts = url.pathname.replace(/^\/+/, '').split('/');
  const ver = parts.shift() || '';
  const rel = parts.join('/').replace(/\/+$/, '');
  const target = normalize(join(DIST, rel || 'index.html'));
  if (ver !== VERSION || !target.startsWith(normalize(DIST)) || !existsSync(target) || !statSync(target).isFile()) {
    misses += 1;
    note(`MISS /${ver}/${rel} (expect ${VERSION})`);
    res.writeHead(404, { ...cors, 'Content-Type': 'text/plain' });
    res.end('not found');
    return;
  }
  let body = readFileSync(target);
  const type = extname(target);
  const headers = {
    ...cors,
    'Content-Type': type === '.js' || type === '.mjs' ? 'text/javascript; charset=utf-8'
      : type === '.css' ? 'text/css; charset=utf-8'
      : type === '.html' ? 'text/html; charset=utf-8'
      : type === '.json' ? 'application/json; charset=utf-8'
      : type === '.svg' ? 'image/svg+xml'
      : 'application/octet-stream',
    // 内容寻址面：relPath 变即内容变（构建产物带指纹），可长缓存。
    'Cache-Control': 'public, max-age=31536000, immutable',
  };
  if (GZIP_EXT.has(type) && /gzip/.test(String(req.headers['accept-encoding'] || ''))) {
    body = gzipSync(body);
    headers['Content-Encoding'] = 'gzip';
    headers['Vary'] = 'Accept-Encoding';
  }
  headers['Content-Length'] = String(body.length);
  hits += 1;
  bytesServed += body.length;
  note(`HIT ${rel} ${body.length} ${headers['Content-Encoding'] === 'gzip' ? 'gzip' : 'id'}`);
  res.writeHead(200, headers);
  if (req.method === 'HEAD') res.end(); else res.end(body);
});

server.listen(PORT, '127.0.0.1', () => {
  note(`cdn-static-standin: http://127.0.0.1:${PORT}/<version>/... dist=${DIST} version=${VERSION}`);
});

function shutdown() {
  note(`cdn-static-standin: hits=${hits} misses=${misses} bytes=${bytesServed}`);
  server.close(() => process.exit(0));
  setTimeout(() => process.exit(0), 1500).unref();
}
process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);
