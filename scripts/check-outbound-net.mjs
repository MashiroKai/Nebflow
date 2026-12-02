#!/usr/bin/env node
// check-outbound-net.mjs — 出站连接静态闸（统一出站网络层 阶段 0a，2026-12-01）。
//
// 规则一句话：**创建出站连接客户端的语法命中，只允许出现在
// `src/main/scala/nebflow/net/`（统一 NetLayer 本体）；其余命中必须在具名豁免清单
// `scripts/check-outbound-net.exemptions.json` 里，否则违规。**
//
// Why a static gate（与 scala-layers / prompt-catalog-imports 同族的独立脚本路线：
// `check-scala-layers.mjs` 的边收集只认 `nebflow.*` import，JDK/sttp/Lark SDK 的连接
// 类不在它的边上；扩它要动 5 处锚点且搅浑豁免台账语义，故独立成闸）。判据在
// **剥注释与字符串之后**匹配（Scala 3：行注释 / 可嵌套块注释 / 三引号字符串 /
// 普通字符串 / 字符字面量全部置空；`${...}` 插值段是代码，原样保留——
// 剥法沿用 `check-scala-layers.mjs` 的 stripSource）。匹配在整份剥好的文本上跑，
// 接收者与 `.newBuilder()` 跨行分布（Scala 链式换行风格，如 `HttpClient\n.newBuilder()`）
// 同样命中。
//
// ⚠ 维护纪律：**新增出站构造形态时同步本清单**（下面的 PATTERNS 表）——本闸拦不住
// 未登记的新形态（第三方 SDK 自带连接、子进程 curl/wget、反射取数均不可静态见）。
// 新形态出现时：① 在 PATTERNS 加一条；② 真实树跑一遍；③ 新命中按清零时点入豁免
// 清单或迁进 nebflow/net/。
//
// 判决面（只认构造/拨号，不认入站监听——ServerSocket / ServerSocketChannel /
// AsynchronousServerSocketChannel / HTTP 服务端 bind/accept 一律不在模式表里）：
//   · JDK HttpClient 构造：`HttpClient.newBuilder(` / `HttpClient.newHttpClient(`
//     （含 `java.net.http.` FQN 形与跨行链）；`.newWebSocketBuilder(`（WS 拨号）。
//     `HttpRequest.newBuilder` 是请求构造器不是连接，接收者锚定天然排除。
//   · sttp backend 构造：`HttpClientSyncBackend` / `HttpClientFs2Backend` /
//     `Fs2HttpClientBackend` / `DefaultSyncBackend`（具名构造，import 行也算——
//     保守面，import 而不构造在今天树里为零例）；`SharedBackend.instance`
//     （仓内共享 sttp 单例的消费点——send 腿）。
//   · 裸套接字：`\bSocket(`（词边界：不误吞 ServerSocket / SocketChannel /
//     InetSocketAddress / *SocketException）、`SocketChannel.open` /
//     `AsynchronousSocketChannel.open`、`SSLSocketFactory`、`createSocket(`、
//     `DatagramSocket` / `DatagramChannel`（对外发送形态；当下零命中，保留作
//     负缓存——将来若出现**纯收听**的 UDP 需在豁免清单写明 inbound 理由）。
//   · URL 面：`.openConnection(` / `.openStream(`（点锚定——neblink 有私有同名
//     方法 `openConnection(...)`，无点调用不匹配）。
//   · 飞书 Lark SDK：`WsClient.Builder` / `com.lark.oapi.ws.Client`、
//     `LarkClient.newBuilder` / `com.lark.oapi.Client.newBuilder`
//     （SDK 持有连接的构造点；请求体 builder `CreateMessageReq.newBuilder` 等
//     不是连接，天然不匹配）。
//
// 豁免清单（`scripts/check-outbound-net.exemptions.json`）：entries[].{path, phase,
// reason}，path＝仓库相对 POSIX 路径、phase∈"1"|"2"|"3"（清零时点：1=neblink 腿、
// 2=LLM 腿、3=其余腿）、reason＝人读理由。**棘轮只减不增**：清单项对应文件在剥
// 注释/剥串后零命中（已迁进 nebflow/net/ 或已删除）⇒ 同样判红，提示删除条目。
// 新代码零豁免：新文件建连必须取道 nebflow/net/。
//
// Exit codes: 0 = 通过；1 = 违规（闸外未豁免命中 + 陈旧豁免项，逐条列出）；2 = 用法
// /配置错误（未知参数、src 或豁免清单缺席、JSON 损坏、条目缺字段/重复/path 非法）。
// Usage:
//   node scripts/check-outbound-net.mjs            # 闸本仓（CI / run-checks static 档）
//   node scripts/check-outbound-net.mjs --root <dir>  # 扫另一棵树（自测夹具 / 负控）

import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { isAbsolute, join, relative, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';

// —— 命中模式表（新增出站构造形态时同步本清单——见头部「维护纪律」） ——
// Scala 3 允许空括号省略（`HttpClient.newBuilder` 后直接换行链 `.version(...)`，
// perception 两腿即此形态），故方法名后缀只锚 `\b` 不锚 `(`；裸 `Socket(` 构造
// 恒带括号，仍锚 `(` 以免把类型注解 `: Socket` 误判为构造。
const PATTERNS = [
  { name: 'HttpClient.newBuilder', re: /\bHttpClient\s*\.\s*newBuilder\b/g },
  { name: 'HttpClient.newHttpClient', re: /\bHttpClient\s*\.\s*newHttpClient\b/g },
  { name: 'newWebSocketBuilder', re: /\.newWebSocketBuilder\b/g },
  { name: 'HttpClientSyncBackend', re: /\bHttpClientSyncBackend\b/g },
  { name: 'HttpClientFs2Backend', re: /\bHttpClientFs2Backend\b/g },
  { name: 'Fs2HttpClientBackend', re: /\bFs2HttpClientBackend\b/g },
  { name: 'DefaultSyncBackend', re: /\bDefaultSyncBackend\b/g },
  { name: 'SharedBackend.instance', re: /\bSharedBackend\.instance\b/g },
  { name: 'URL.openConnection', re: /\.openConnection\b/g },
  { name: 'URL.openStream', re: /\.openStream\b/g },
  { name: 'raw Socket', re: /\bSocket\s*\(/g },
  { name: 'SocketChannel.open', re: /\bSocketChannel\.open/g },
  { name: 'AsynchronousSocketChannel.open', re: /\bAsynchronousSocketChannel\.open/g },
  { name: 'SSLSocketFactory', re: /\bSSLSocketFactory\b/g },
  { name: 'createSocket', re: /\bcreateSocket\b/g },
  { name: 'DatagramSocket', re: /\bDatagramSocket\b/g },
  { name: 'DatagramChannel', re: /\bDatagramChannel\b/g },
  { name: 'lark ws.Client.Builder', re: /\bWsClient\.Builder\b/g },
  { name: 'com.lark.oapi.ws.Client', re: /\bcom\.lark\.oapi\.ws\.Client\b/g },
  { name: 'lark Client.newBuilder', re: /\bLarkClient\s*\.\s*newBuilder\b/g },
  { name: 'com.lark.oapi.Client.newBuilder', re: /\bcom\.lark\.oapi\.Client\s*\.\s*newBuilder\b/g },
];

// Scala 语法感知：追踪 import 别名重命名（`import pkg.{Cls => Alias}` / `import pkg.Cls as Alias`），
// 防止通过别名绕过静态构造检测。
const ALIAS_TARGETS = [
  { orig: 'HttpClient', memberRe: (a) => new RegExp(`\\b${a}\\s*\\.\\s*(newBuilder|newHttpClient)\\b`, 'g'), form: 'HttpClient(aliased)' },
  { orig: 'Socket', memberRe: (a) => new RegExp(`\\bnew\\s+${a}\\s*\\(`, 'g'), form: 'raw Socket(aliased)' },
  { orig: 'SocketChannel', memberRe: (a) => new RegExp(`\\b${a}\\s*\\.\\s*open\\b`, 'g'), form: 'SocketChannel.open(aliased)' },
  { orig: 'HttpClientSyncBackend', memberRe: (a) => new RegExp(`\\b${a}\\b`, 'g'), form: 'HttpClientSyncBackend(aliased)' },
  { orig: 'HttpClientFs2Backend', memberRe: (a) => new RegExp(`\\b${a}\\b`, 'g'), form: 'HttpClientFs2Backend(aliased)' },
  { orig: 'DefaultSyncBackend', memberRe: (a) => new RegExp(`\\b${a}\\b`, 'g'), form: 'DefaultSyncBackend(aliased)' },
];

function collectImportAliases(stripped) {
  const aliases = [];
  // 匹配单条重命名：import ... Orig as Alias 或 { ..., Orig => Alias, ... } / { ..., Orig as Alias, ... }
  const re = /\bimport\s+[^\n;]*(?:\b([A-Za-z_]\w*)\s*(?:=>|\bas\b)\s*([A-Za-z_]\w*))/g;
  // 为处理花括号多别名，先逐段扫 import 行中的 `Orig => Alias` / `Orig as Alias`
  for (const line of stripped.split('\n')) {
    if (!/^\s*import\b/.test(line)) continue;
    const pairRe = /\b([A-Za-z_]\w*)\s*(?:=>|\bas\b)\s*([A-Za-z_]\w*)/g;
    let m;
    while ((m = pairRe.exec(line)) !== null) {
      const [, orig, alias] = m;
      if (alias === '_' || orig === alias) continue;
      const target = ALIAS_TARGETS.find((t) => t.orig === orig);
      if (target) aliases.push({ alias, target });
    }
  }
  void re;
  return aliases;
}

const LAYER_PREFIX = 'src/main/scala/nebflow/net/';
const VALID_PHASES = new Set(['1', '2', '3']);

function usage(code) {
  const out = code === 0 ? console.log : console.error;
  out('usage: node scripts/check-outbound-net.mjs [--root <dir>]');
  out('  出站连接静态闸：src/main/scala 全树剥注释/剥串后匹配出站连接构造面；');
  out('  命中只许在 src/main/scala/nebflow/net/，其余须在具名豁免清单（陈旧项也判红）。');
  out('  exit 0=通过 1=违规 2=用法/配置错误');
  return code;
}

function parseArgs(argv) {
  let root;
  let verbose = false;
  let strictEmpty = false;
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--help' || arg === '-h') return { help: true };
    else if (arg === '--verbose') verbose = true;
    else if (arg === '--strict-empty') strictEmpty = true;
    else if (arg === '--root') {
      const value = argv[++i];
      if (!value || value.startsWith('--')) { console.error('outbound-net: --root 需要一个目录参数'); process.exit(usage(2)); }
      if (!isAbsolute(value)) { console.error('outbound-net: --root 必须是绝对路径'); process.exit(usage(2)); }
      root = resolve(value);
    } else { console.error(`outbound-net: 未知参数 ${arg}`); process.exit(usage(2)); }
  }
  return { root, verbose, strictEmpty };
}

// —— 剥注释与字符串（保留换行与列位；${...} 插值是代码，原样保留）——
// 沿用 check-scala-layers.mjs 的 stripSource（含可嵌套块注释 / 三引号 / 转义）。
function blank(s) {
  let r = '';
  for (const ch of s) r += ch === '\n' ? '\n' : ' ';
  return r;
}

function pushLiteral(out, chunk) {
  // 字符串字面量整体置空，但其中的 ${...} 插值段原样保留（代码）。
  let j = 0;
  while (j < chunk.length) {
    const d = chunk.indexOf('${', j);
    if (d < 0) { out.push(blank(chunk.slice(j))); break; }
    out.push(blank(chunk.slice(j, d)));
    let depth = 1, k = d + 2; // 朴素花括号配对；未闭合则按代码保留到串尾
    while (k < chunk.length && depth > 0) {
      if (chunk[k] === '{') depth += 1;
      else if (chunk[k] === '}') depth -= 1;
      k += 1;
    }
    out.push(chunk.slice(d, k));
    j = k;
  }
}

function stripSource(text) {
  const out = [];
  const n = text.length;
  let i = 0;
  while (i < n) {
    const c = text[i];
    if (c === '\n') { out.push('\n'); i += 1; }
    else if (c === '/' && text[i + 1] === '/') {
      const j = text.indexOf('\n', i);
      const e = j < 0 ? n : j;
      out.push(blank(text.slice(i, e))); i = e;
    } else if (c === '/' && text[i + 1] === '*') {
      let depth = 1, j = i + 2; // Scala 块注释可嵌套
      while (j < n && depth) {
        if (text.startsWith('/*', j)) { depth += 1; j += 2; }
        else if (text.startsWith('*/', j)) { depth -= 1; j += 2; }
        else j += 1;
      }
      out.push(blank(text.slice(i, j))); i = j;
    } else if (text.startsWith('"""', i)) {
      // Scala 三引号字符串：终止符＝第一段 ≥3 连续引号的整段。内容本身可含 `"`，
      // 甚至以引号收尾（`"""…([^"]+)""""` 四连引号＝内容引号 + 终止符；Scala 词法
      // 按「引号段前 n−3 个属内容」吸收）。旧写法 `indexOf('"""')` 只找第一处三连，
      // 在四连收尾的串上会把第 4 个引号漏成代码 → 相位翻转 → 后半文件被当字符串
      // 吞掉 → 真实构造假绿（WebFetchTool.scala 的 metaDesc 正则串即此形态）。
      let j = i + 3;
      while (j < n) {
        if (text[j] !== '"') { j += 1; continue; }
        let run = 0;
        while (j + run < n && text[j + run] === '"') run += 1;
        if (run >= 3) { j += run; break; }
        j += run; // 内容里的孤立/成对引号：吸收后继续找终止段
      }
      pushLiteral(out, text.slice(i, j)); i = j;
    } else if (c === '"') {
      let j = i + 1;
      while (j < n) {
        if (text[j] === '\\') { j += 2; continue; }
        if (text[j] === '"') { j += 1; break; }
        j += 1;
      }
      pushLiteral(out, text.slice(i, j)); i = j;
    } else if (c === "'" && i + 2 < n && text[i + 2] === "'") {
      out.push('   '); i += 3; // 字符字面量 'x'
    } else { out.push(c); i += 1; }
  }
  return out.join('');
}

function lineStartsOf(src) {
  const starts = [0];
  for (let i = 0; i < src.length; i++) if (src[i] === '\n') starts.push(i + 1);
  return starts;
}

function lineOf(starts, idx) { // 二分：idx 所在行（1 基）
  let lo = 0, hi = starts.length - 1;
  while (lo < hi) {
    const mid = (lo + hi + 1) >> 1;
    if (starts[mid] <= idx) lo = mid; else hi = mid - 1;
  }
  return lo + 1;
}

function walkScala(dir, out) {
  for (const e of readdirSync(dir, { withFileTypes: true })) {
    const p = join(dir, e.name);
    if (e.isDirectory()) walkScala(p, out);
    else if (e.name.endsWith('.scala')) out.push(p);
  }
  return out;
}

// —— 豁免清单装载与校验（配置错误 exit 2） ——
function loadExemptions(exemptPath) {
  if (!existsSync(exemptPath)) {
    console.error(`outbound-net CONFIG ERROR: 豁免清单缺席：${exemptPath}`);
    process.exit(2);
  }
  let raw;
  try {
    raw = JSON.parse(readFileSync(exemptPath, 'utf8'));
  } catch (err) {
    console.error(`outbound-net CONFIG ERROR: 豁免清单不是合法 JSON: ${err.message}`);
    process.exit(2);
  }
  if (!Array.isArray(raw.entries)) {
    console.error('outbound-net CONFIG ERROR: 豁免清单缺 entries 数组。');
    process.exit(2);
  }
  const map = new Map();
  for (const ent of raw.entries) {
    const bad = !ent || typeof ent.path !== 'string' || !ent.path
      || typeof ent.reason !== 'string' || !ent.reason
      || typeof ent.phase !== 'string' || !VALID_PHASES.has(ent.phase);
    if (bad) {
      console.error(`outbound-net CONFIG ERROR: 豁免项缺 path/reason/合法 phase(1|2|3)：${JSON.stringify(ent)}`);
      process.exit(2);
    }
    const path = ent.path.split('\\').join('/');
    if (!path.startsWith('src/main/scala/') || !path.endsWith('.scala')) {
      console.error(`outbound-net CONFIG ERROR: 豁免项 path 必须是 src/main/scala/ 下的 .scala：${ent.path}`);
      process.exit(2);
    }
    if (path.startsWith(LAYER_PREFIX)) {
      console.error(`outbound-net CONFIG ERROR: nebflow/net/ 本体不需豁免（闸放行区）：${path}`);
      process.exit(2);
    }
    if (map.has(path)) {
      console.error(`outbound-net CONFIG ERROR: 豁免项重复：${path}`);
      process.exit(2);
    }
    map.set(path, { phase: ent.phase, reason: ent.reason });
  }
  return map;
}

const args = parseArgs(process.argv.slice(2));
if (args.help) process.exit(usage(0));

const ROOT = args.root ?? fileURLToPath(new URL('..', import.meta.url));
const SRC = join(ROOT, 'src', 'main', 'scala');
const EXEMPT_PATH = join(ROOT, 'scripts', 'check-outbound-net.exemptions.json');
if (!existsSync(SRC)) {
  console.error(`outbound-net CONFIG ERROR: 源树缺席：${SRC}（--root 指错了？）`);
  process.exit(2);
}
const exempt = loadExemptions(EXEMPT_PATH);

// —— 扫描 ——
const files = walkScala(SRC, []).sort();
const hits = []; // { rel, line, form }
let scanned = 0;
for (const f of files) {
  const rel = relative(ROOT, f).split(sep).join('/');
  scanned += 1;
  const stripped = stripSource(readFileSync(f, 'utf8'));
  const starts = lineStartsOf(stripped);
  for (const { name, re } of PATTERNS) {
    re.lastIndex = 0;
    let m;
    while ((m = re.exec(stripped)) !== null) {
      hits.push({ rel, line: lineOf(starts, m.index), form: name });
    }
  }
  for (const { alias, target } of collectImportAliases(stripped)) {
    const are = target.memberRe(alias);
    let m;
    while ((m = are.exec(stripped)) !== null) {
      // 跳过 import 行自身，只报构造调用点
      const lineIdx = lineOf(starts, m.index) - 1;
      const lineText = stripped.slice(starts[lineIdx], stripped.indexOf('\n', starts[lineIdx]) < 0 ? stripped.length : stripped.indexOf('\n', starts[lineIdx]));
      if (/^\s*import\b/.test(lineText)) continue;
      hits.push({ rel, line: lineIdx + 1, form: target.form });
    }
  }
}

const relOf = (h) => h.rel;
const inLayer = (rel) => rel.startsWith(LAYER_PREFIX);

// —— 判决 ——
const layerHits = hits.filter((h) => inLayer(relOf(h)));
const violations = hits.filter((h) => !inLayer(relOf(h)) && !exempt.has(relOf(h)));

// 棘轮另一半：清单项对应文件已零命中（迁移完成或已删除）⇒ 陈旧项 ⇒ 红。
const hitCountByPath = new Map();
for (const h of hits) hitCountByPath.set(h.rel, (hitCountByPath.get(h.rel) ?? 0) + 1);
const stale = [...exempt.entries()]
  .filter(([path]) => (hitCountByPath.get(path) ?? 0) === 0)
  .map(([path, ent]) => ({ path, ...ent }));

console.log(`outbound-net: ${scanned} scala file(s) scanned, ${hits.length} outbound construction hit(s) ` +
  `(${layerHits.length} in nebflow/net/, ${hits.length - layerHits.length - violations.length} exempted, ${violations.length} unexempted).`);
if (args.verbose) {
  console.log('hits (--verbose):');
  for (const h of [...hits].sort((a, b) => (a.rel + a.line).localeCompare(b.rel + b.line))) {
    console.log(`  ${h.rel}:${h.line}　${h.form}${inLayer(h.rel) ? '　[layer]' : ''}`);
  }
}

  const strictEmptyViolation = args.strictEmpty && exempt.size > 0;
  if (violations.length === 0 && stale.length === 0 && !strictEmptyViolation) {
    console.log(`PASS: 出站连接构造面全部取道 nebflow/net/ 或在具名豁免清单内（${exempt.size} 项豁免，清单无陈旧项）。`);
    process.exit(0);
  }

  console.error('outbound-net GATE FAILURES:');
  if (strictEmptyViolation) {
    console.error(`  豁免清单非空（${exempt.size} 项）—— 阶段 4 起禁止新增任何豁免，entries 必须恒为空 []。`);
  }
for (const v of violations.sort((a, b) => (a.rel + a.line).localeCompare(b.rel + b.line))) {
  console.error(`  ${v.rel}:${v.line}　${v.form} —— 闸外出站构造：迁进 nebflow/net/，或按清零时点入豁免清单`);
}
for (const s of stale) {
  console.error(`  陈旧豁免项 ${s.path}（phase ${s.phase}）— ${s.reason}`);
  console.error(`    该文件已零命中（已迁进 nebflow/net/ 或已删除）：从清单删除本条（棘轮只减不增）。`);
}
process.exit(1);
