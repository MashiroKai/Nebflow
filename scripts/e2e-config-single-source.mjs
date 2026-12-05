#!/usr/bin/env node
// e2e-config-single-source.mjs — 配置单源 / 脚本化改模型的**隔离实例**验收腿
// （一个独立 home + 独立端口，默认 8799，绝不碰在役实例）。
//
// ── 判据时效（2026-12-05 重写；原版按 2026-11-05 裁定①–⑤ 写死，之后两条裁定
//    改了口径，脚本没有跟，于是 7 条红里有 6 条是「断言过时」而不是实现缺陷）──
//   · 2026-11-10 41a571281：旧名 `nebflow.json` 改为**只读就地兼容**——引擎永不
//     改名/复制/删除旧文件，`stand.json` 是唯一写目标，读面日志是
//     `[config-compat] … reading legacy … in place`（不是 `[config-migration]`，
//     也没有 `.bak`）。判据：src/main/scala/nebflow/shared/paths.scala:543-590
//     （"The engine NEVER renames, copies, or otherwise touches the legacy file"）
//     + src/test/scala/nebflow/shared/ConfigSingleSourceSpec.scala:31-40（A1）。
//     ⇒ 原 ①b（`.bak` 存在）/①c（旧名消失）/①e（`[config-migration]` 行）已过时。
//   · 2026-11-06 20:36 作者令「不再支持模型fallback」：`llm.fallback.fallbacks`
//     退役为死数据，链深恒 1。判据：src/main/scala/nebflow/shared/FallbackChain.scala:11-14,44-48
//     （`refs` = preferred only）+ registry.scala:497-506（生效候选 = preferred 单根）
//     + ConfigSingleSourceSpec.scala:157-176（B1/B2：退役 fallbacks 不回流、零告警）。
//     ⇒ 原 ②b/②d（候选第 2 位 = 退役 fallbacks）/③e（加回即进候选）已过时；
//        正确的读数是「改 preferred ⇒ 生效候选首项随之改变（热生效）」。
//
// ── 覆盖矩阵（行号与批报告的矩阵一致）──────────────────────────────────────
//   ① 旧配置迁移：stand.json 成为写目标、旧文件逐字节不动、无 .bak、`[config-compat]`
//      一次性读面日志、迁移值逐一相等（裁定①）。
//   ② 链小节：`llm.fallback` 可见；读面 chain = preferred 单根；改 preferred 经
//      PATCH /api/config 落盘 **且运行期热生效**（裁定②，零重启）。
//   ③ provider 增删：删掉 ⇒ 候选集消失；删掉 preferred 的持有者 ⇒ 链小节被 prune
//      （整节移除）；加回 + 设 preferred ⇒ 立刻成为生效候选（裁定③）。
//   ③c2 观察项：退役 `fallbacks` 里的死引用无人 prune/校验（低危实现卫生缺口，
//      不是功能缺陷——引擎面零消费；本行只记录，不计 FAIL）。
//   ④ 面板时段：只有一处 provider 级编辑面；收集值形状 = wire `{from,to}`；payload
//      的 model 条目不再携带 `unavailableWindows`；值经配置写面落到 `stand.json`。
//   ④i 密钥：面板提交的 `***` 不得覆盖盘上真值；GET /api/config 回读仍是 `***`。
//   ⑤ 文案：无括号式解释、无请求预告，解释收进 `?` 悬停提示。
//   ⑥ 回滚：每次写前快照（backups/stand.json.<ts>）；stand.json 损坏 ⇒ 启动从最新
//      合法快照恢复（ConfigSnapshot.scala:11,48-131 + GatewayMain.scala:588-600）。
//
// 密钥纪律：本脚本只用**假** apiKey（`fake-key-a/b/c`），从不读取、打印或写入真实
// 密钥；宿主 home 只读一次（不复用其配置）。
//
// 用法：
//   node scripts/e2e-config-single-source.mjs
//   NF_CFG_JAR=<abs jar>            # 显式指定被测包（矩阵读数必须能归因到包）
//   NF_CFG_HOME=<abs dir>           # 隔离 home（默认 tmp 下新目录）
//   NF_CFG_PORT=8799                # 隔离端口
//   NF_CFG_EVIDENCE=<abs dir>       # 证据目录
// 退出码：0 = 全部 PASS；1 = 有 FAIL（③c2 观察项不影响退出码）。
//
// ④⑤ 浏览器腿为什么必须拦 `/api/neblink/status`：隔离 home 的读数
// `enrollIsolated:false` ⇒ officialSite.js:31-48 的判据「只认显式 false」成立 ⇒
// 页面同窗跳官网个人主页，动态 import 的基址随之变成 https://mystand.space/，
// 本机出网受限时必失败（原版 267 行的 ERROR 就是这个）。测试桩把该键改成 true，
// 正是模块注释自己写的「隔离实例不缺键/为 true ⇒ 不跳」的语义；模块 URL 也从
// Node 侧算绝对地址传入，不再依赖文档基址。

import { chromium } from 'playwright';
import { spawn } from 'node:child_process';
import { existsSync, mkdirSync, readFileSync, writeFileSync, readdirSync, statSync } from 'node:fs';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { fileURLToPath } from 'node:url';
import { evidenceBatch } from './lib/evidence-batch.mjs';

const REPO = fileURLToPath(new URL('..', import.meta.url));
const GATEWAY_PORT = Number(process.env.NF_CFG_PORT || 8799);
const BASE = `http://127.0.0.1:${GATEWAY_PORT}`;
const HOME = process.env.NF_CFG_HOME || join(tmpdir(), `nf-cfg-single-source-${Date.now()}`);
// Script batches live in the legacy shared namespace and are retained; the
// engine only sweeps its own process-private evidence root.
const EVID = process.env.NF_CFG_EVIDENCE || evidenceBatch('stand', 'config-single-source');
// 被测包必须显式可归因（尖端 vs 在役版本读数不许混写）：NF_CFG_JAR 优先。
const JAR = (() => {
  if (process.env.NF_CFG_JAR) return process.env.NF_CFG_JAR;
  const dir = join(REPO, 'target');
  const hits = readdirSync(dir).filter((d) => d.startsWith('scala-'));
  for (const d of hits) {
    const f = readdirSync(join(dir, d)).filter((x) => /^stand-assembly-.*\.jar$/.test(x));
    if (f.length) return join(dir, d, f[0]);
  }
  throw new Error('assembly jar not found — run `sbt assembly` first, or set NF_CFG_JAR');
})();

let TOKEN = '';
let failures = 0;
const lines = [];
const observations = [];
function log(s) { console.log(s); lines.push(s); }
function check(name, ok, detail = '') {
  if (!ok) failures++;
  log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? `  [${detail}]` : ''}`);
}
/** 观察项：记录读数与结论，但不参与退出码（不把「无害死数据」判成功能失败）。 */
function observe(name, ok, detail = '') {
  observations.push({ name, ok, detail });
  log(`${ok ? 'OBS-Y' : 'OBS-N'}  ${name}${detail ? `  [${detail}]` : ''}`);
}

// ── 夹具：旧名配置（fake keys only）─────────────────────────────────────────
function buildLegacyHome() {
  mkdirSync(HOME, { recursive: true });
  const legacy = {
    port: GATEWAY_PORT,
    llm: {
      providers: {
        alpha: {
          baseUrl: 'http://127.0.0.1:1/v1/',
          apiKey: 'fake-key-a',
          protocol: 'openai',
          // 存量 model 级时段：必须被向上合并进 provider 级（裁定④迁移）
          models: [{ id: 'm1', contextWindow: 1000, unavailableWindows: [{ from: '01:00', to: '02:00' }] }],
        },
        beta: { baseUrl: 'http://127.0.0.1:1/v1/', apiKey: 'fake-key-b', protocol: 'openai', models: [{ id: 'm2', contextWindow: 2000 }] },
        gamma: { baseUrl: 'http://127.0.0.1:1/v1/', apiKey: 'fake-key-c', protocol: 'anthropic', models: [{ id: 'm3', contextWindow: 3000 }] },
      },
      // 链小节（顺序语义的当场证据）：首选 gamma，退役 fallbacks 里留 alpha
      fallback: { preferred: 'gamma/m3', fallbacks: ['alpha/m1'] },
    },
  };
  writeFileSync(join(HOME, 'nebflow.json'), JSON.stringify(legacy, null, 2));
  return JSON.stringify(legacy, null, 2);
}

function startGateway(tag) {
  const child = spawn(
    'java',
    ['--add-opens', 'java.base/java.lang=ALL-UNNAMED', '-jar', JAR, '--home', HOME, '--port', String(GATEWAY_PORT), '--no-browser'],
    { cwd: REPO, stdio: ['ignore', 'pipe', 'pipe'], env: { ...process.env, NF_SEED_OFF: '1' } }
  );
  return new Promise((resolve, reject) => {
    let buf = '';
    const onData = (d) => {
      buf += String(d);
      for (const l of String(d).split('\n')) if (l.trim()) lines.push(`  | ${l.trim().slice(0, 250)}`);
    };
    child.stdout.on('data', onData);
    child.stderr.on('data', onData);
    const t0 = Date.now();
    const timer = setInterval(async () => {
      if (Date.now() - t0 > 180000) { clearInterval(timer); reject(new Error(`${tag}: gateway never came up`)); return; }
      try {
        const r = await fetch(`${BASE}/health`);
        if (r.status < 500) { clearInterval(timer); resolve({ child, buf: () => buf }); }
      } catch { /* not up yet */ }
    }, 700);
  });
}

async function stopGateway(home) {
  // 用产品自身的停服命令（不向任何进程发信号）：只停本脚本自己起的隔离实例。
  await new Promise((resolve) => {
    const p = spawn('java', ['--add-opens', 'java.base/java.lang=ALL-UNNAMED', '-jar', JAR, 'stop', '--home', home], {
      cwd: REPO, stdio: 'ignore',
    });
    p.on('exit', () => resolve());
    setTimeout(() => resolve(), 20000);
  });
}

function loadToken() {
  const raw = JSON.parse(readFileSync(join(HOME, 'auth.json'), 'utf8'));
  TOKEN = typeof raw === 'string' ? raw : raw.token || raw.tokenRef || '';
}

async function api(path, method = 'GET', body) {
  const r = await fetch(`${BASE}${path}`, {
    method,
    headers: { Authorization: `Bearer ${TOKEN}`, ...(body ? { 'Content-Type': 'application/json' } : {}) },
    body: body ? JSON.stringify(body) : undefined,
  });
  const text = await r.text();
  let json = null;
  try { json = JSON.parse(text); } catch { /* non-JSON */ }
  return { status: r.status, json, text };
}

/** GET /api/config 的读面（`{config: "<json>"}`）→ 已打码的配置对象。 */
async function apiConfig() {
  const r = await api('/api/config');
  try { return { status: r.status, config: JSON.parse(JSON.parse(r.text).config) }; } catch { return { status: r.status, config: null }; }
}

const readJson = (p) => JSON.parse(readFileSync(p, 'utf8'));
const norm = (v) => JSON.parse(JSON.stringify(v));

function snapshotNames() {
  const dir = join(HOME, 'backups');
  if (!existsSync(dir)) return [];
  return readdirSync(dir).filter((f) => /^stand\.json\.\d{8}-\d{6}$/.test(f)).sort();
}

async function main() {
  mkdirSync(EVID, { recursive: true });
  const legacyBytes = buildLegacyHome();
  log(`[fixture] ${HOME} (legacy nebflow.json only, fake apiKeys)`);
  log(`[jar] ${JAR}`);

  let gw = await startGateway('boot');
  loadToken();
  const bootLog = gw.buf();
  check('① 隔离实例启动（独立 home + 独立端口，未触碰在役实例）', true, `${BASE} · ${JAR}`);

  // ── ① 旧配置迁移（判据：paths.scala:543-590 只读兼容 + 唯一写目标 stand.json）─
  const standPath = join(HOME, 'stand.json');
  const legacyPath = join(HOME, 'nebflow.json');
  const bakPath = join(HOME, 'nebflow.json.bak');
  check('①a stand.json 成为唯一真相（首次读改写即落新名）', existsSync(standPath));
  check('①b 旧文件保留原样：nebflow.json 存在、逐字节未改、无 .bak',
    existsSync(legacyPath) && readFileSync(legacyPath, 'utf8') === legacyBytes && !existsSync(bakPath),
    `legacy-ok=${readFileSync(legacyPath, 'utf8') === legacyBytes} bak=${existsSync(bakPath)}`);
  check('①c 读面一次性日志 = [config-compat]（旧名就地兼容，非 [config-migration]）',
    /\[config-compat\].*reading legacy nebflow\.json in place/.test(bootLog),
    (bootLog.split('\n').find((l) => l.includes('[config-compat]')) || 'no line').slice(0, 120));
  writeFileSync(join(EVID, '01-migration-log.txt'),
    (bootLog.split('\n').filter((l) => /\[config-(compat|migration|convergence)\]/.test(l)).join('\n') || '(none)') + '\n');
  // 旧口径的启动迁移行必须不再出现（否则会与只读兼容口径互相打脸）。
  check('①e 启动日志不再出现旧的 [config-migration] 行（口径唯一）',
    !/\[config-migration\]/.test(bootLog));

  if (existsSync(standPath)) {
    const stand = norm(readJson(standPath));
    const legacy = norm(JSON.parse(legacyBytes));
    // 判据分两段（迁移必须「逐值相等」，唯一允许的变化是裁定④的时段上移）：
    //   (a) 剥掉全部 unavailableWindows 后逐叶子相等 —— 任何别的键丢/变即红；
    //   (b) 旧文件的每一条 model 级时段都必须出现在该 provider 的 provider 级数组里
    //       —— 证明是**上移**而不是丢弃。
    const strip = (o) => JSON.parse(JSON.stringify(o, (k, v) => (k === 'unavailableWindows' ? undefined : v)));
    const flat = (o, p = '', out = {}) => {
      if (o && typeof o === 'object' && !Array.isArray(o)) {
        for (const [k, v] of Object.entries(o)) flat(v, p ? `${p}.${k}` : k, out);
      } else out[p] = o;
      return out;
    };
    const oldF = flat(strip(legacy));
    const newF = flat(strip(stand));
    const diffs = Object.keys(oldF).filter((k) => JSON.stringify(oldF[k]) !== JSON.stringify(newF[k]));
    const movedWindows = [];
    for (const [pid, p] of Object.entries(legacy.llm?.providers || {})) {
      for (const m of p.models || []) {
        for (const w of m.unavailableWindows || []) {
          const dest = (stand.llm?.providers?.[pid]?.unavailableWindows) || [];
          movedWindows.push({ pid, model: m.id, w, present: dest.some((d) => d.from === w.from && d.to === w.to) });
        }
      }
    }
    const lostWindows = movedWindows.filter((x) => !x.present);
    writeFileSync(join(EVID, '01-migration-diff.txt'),
      `legacy (nebflow.json, untouched) vs stand.json\n` +
      `value diffs (unavailableWindows stripped): ${diffs.length}\n${diffs.map((k) => `  ${k}: ${JSON.stringify(oldF[k])} → ${JSON.stringify(newF[k])}`).join('\n')}\n` +
      `model-level windows carried up to provider level: ${movedWindows.length - lostWindows.length}/${movedWindows.length}\n` +
      lostWindows.map((x) => `  LOST ${x.pid}/${x.model} ${JSON.stringify(x.w)}\n`).join(''));
    check('①d 配置值一一相等（剥掉时段后逐叶子 diff）', diffs.length === 0, `${diffs.length} diff`);
    check('④a0 旧 model 级时段全部上移到 provider 级（不丢弃）',
      movedWindows.length > 0 && lostWindows.length === 0,
      `${movedWindows.length - lostWindows.length}/${movedWindows.length}`);

    // ④ 迁移：model 级时段向上合并（不留 model 级）
    const alpha = stand.llm.providers.alpha;
    check('④a model 级不可用时段已合并到 provider 级',
      Array.isArray(alpha.unavailableWindows) && alpha.unavailableWindows.some((w) => w.from === '01:00' && w.to === '02:00'),
      JSON.stringify(alpha.unavailableWindows));
    check('④b 文件中不再残留 model 级 unavailableWindows',
      (alpha.models || []).every((m) => m.unavailableWindows === undefined));
  }

  // ── ② 链小节：读面 = preferred 单根；改 preferred 热生效 ────────────────────
  const plan0 = await api('/api/models/candidates');
  writeFileSync(join(EVID, '02-candidates-before.json'), JSON.stringify(plan0.json, null, 2));
  const chain0 = plan0.json?.chain || [];
  const cand0 = plan0.json?.candidates || [];
  check('②a stand.json 内可见 llm.fallback 小节（preferred=gamma/m3）',
    readJson(standPath).llm?.fallback?.preferred === 'gamma/m3');
  check('②b 读面 chain = preferred 单根（退役 fallbacks 不回流，判据 FallbackChain.scala:44-48）',
    plan0.json?.source === 'llm.fallback' && chain0.length === 1 && chain0[0] === 'gamma/m3',
    `source=${plan0.json?.source} chain=${chain0.join(',')}`);
  check('②b2 生效候选深度 = 1（判据 registry.scala:497-506）',
    cand0.length === 1 && cand0[0] === 'gamma/m3', cand0.join(' → '));

  // 改顺序（面板/配置写面 = PATCH /api/config，热生效，不重启）
  const patchOrder = await api('/api/config', 'PATCH', {
    llm: { fallback: { preferred: 'alpha/m1', fallbacks: ['gamma/m3'] } },
  });
  check('②c 配置写面接受链顺序改动（PATCH /api/config）', patchOrder.status === 200, `http ${patchOrder.status}`);
  const plan1 = await api('/api/models/candidates');
  writeFileSync(join(EVID, '02-candidates-after.json'), JSON.stringify(plan1.json, null, 2));
  const cand1 = plan1.json?.candidates || [];
  check('②d 改 preferred ⇒ 运行期生效候选首项随之改变（热生效，零重启）',
    cand1.length === 1 && cand1[0] === 'alpha/m1',
    `before: ${cand0.join(' → ')} | after: ${cand1.join(' → ')}`);
  check('②e 改动落在 stand.json（不是内存私货）',
    readJson(standPath).llm.fallback.preferred === 'alpha/m1');

  // ── ③ provider 增删：删 ⇒ 候选消失；删 preferred 持有者 ⇒ 链节 prune；加回 ⇒ 生效 ──
  const del = await api('/api/config', 'PATCH', { llm: { providers: { gamma: null } } });
  check('③a 删除 provider gamma（面板删除同路径）', del.status === 200, `http ${del.status}`);
  const goneCands = (await api('/api/models/candidates')).json?.candidates || [];
  writeFileSync(join(EVID, '03-candidates-after-delete.json'), JSON.stringify(goneCands));
  check('③b 删掉 ⇒ 候选集不再含 gamma（正）', !goneCands.some((c) => c.startsWith('gamma/')), goneCands.join(' → '));

  // 删掉 preferred 的持有者 ⇒ 链小节被 prune（判据裁定③「文件不再承诺打不通的候选」
  // + ConfigService.scala:604-640 pruneChainRefs；此时 preferred = alpha/m1）
  const delPref = await api('/api/config', 'PATCH', { llm: { providers: { alpha: null } } });
  const fileAfterDelete = readJson(standPath);
  const planAfterDel = (await api('/api/models/candidates')).json || {};
  writeFileSync(join(EVID, '03-candidates-after-delete-preferred.json'), JSON.stringify(planAfterDel, null, 2));
  check('③c 删掉 preferred 的持有者 ⇒ llm.fallback 整节被 prune（不留打不通的 ref）',
    delPref.status === 200 && fileAfterDelete.llm?.fallback === undefined && (planAfterDel.chain || []).length === 0,
    `http ${delPref.status} · fallback=${JSON.stringify(fileAfterDelete.llm?.fallback)} · chain=${(planAfterDel.chain || []).join(',')}`);

  // 观察项（不计 FAIL）：退役 fallbacks 数组里指向已删 provider 的死引用无人清理。
  // 判据冲突点：裁定③要求「文件不承诺打不通的候选」，但 refs() 只看 preferred，
  // 于是死引用留在盘上（引擎面零消费 = 无害，属卫生缺口）。
  const del2 = await api('/api/config', 'PATCH', { llm: { fallback: { preferred: 'beta/m2', fallbacks: ['gamma/m3'] } } });
  await api('/api/config', 'PATCH', { llm: { providers: { gamma: null } } });
  const fbAfter = readJson(standPath).llm?.fallback;
  observe('③c2 退役 fallbacks 内的死引用不被 prune（低危卫生缺口）',
    !Object.values(fbAfter || {}).flat().includes('gamma/m3'),
    `http ${del2.status} · fallback=${JSON.stringify(fbAfter)}`);

  // 加回 gamma（并复原 alpha，供 ④ 的编辑弹窗用）后设为首选 ⇒ 立刻成为生效候选（热生效）
  const add = await api('/api/config', 'PATCH', {
    llm: {
      providers: {
        alpha: { baseUrl: 'http://127.0.0.1:1/v1/', apiKey: 'fake-key-a', protocol: 'openai', models: [{ id: 'm1', contextWindow: 1000 }] },
        gamma: { baseUrl: 'http://127.0.0.1:1/v1/', apiKey: 'fake-key-c', protocol: 'anthropic', models: [{ id: 'm3', contextWindow: 3000 }] },
      },
      fallback: { preferred: 'gamma/m3' },
    },
  });
  check('③d 加回 provider gamma 并设 preferred', add.status === 200, `http ${add.status}`);
  const backCands = (await api('/api/models/candidates')).json?.candidates || [];
  writeFileSync(join(EVID, '03-candidates-after-add.json'), JSON.stringify(backCands));
  check('③e 加回 + 设 preferred ⇒ 立刻成为生效候选（零重启）',
    backCands.length === 1 && backCands[0] === 'gamma/m3', backCands.join(' → '));

  // ── ⑥a 写前快照（判据 ConfigService.scala:379-394 / ConfigSnapshot.scala:29-46）──
  // 快照文件名只有**秒**粒度（`stand.json.<yyyyMMdd-HHmmss>`），同一秒内的两次写会
  // 互相覆盖，因此这里按 mtime 判定「这次写之前确实新落了一枚快照」，不按文件名差集。
  const snapDir = join(HOME, 'backups');
  const t0 = Date.now();
  await api('/api/config', 'PATCH', { llm: { fallback: { preferred: 'gamma/m3' } } });
  const snapsAfter = snapshotNames();
  const newest = snapsAfter[snapsAfter.length - 1];
  let newestOk = false;
  let newestMtime = 0;
  if (newest) {
    try {
      readJson(join(snapDir, newest));
      newestOk = true;
      newestMtime = statSync(join(snapDir, newest)).mtimeMs;
    } catch { newestOk = false; }
  }
  check('⑥a 每次写前留合法快照（backups/stand.json.<ts> 可解析且由本次写新建）',
    newestOk && newestMtime >= t0 - 1000,
    `newest=${newest || 'none'} mtimeΔ=${newest ? Math.round((newestMtime - t0) / 100) / 10 : '-'}s files=${snapsAfter.length}`);
  // 观察项：秒粒度命名 + 7 次写只落 3 枚快照 ⇒ 同秒覆盖（无功能影响，但配额语义失真）
  observe('⑥a2 快照名秒粒度：同秒多次写互相覆盖（低危）',
    snapsAfter.length >= 5,
    `writes≈7 snapshots=${snapsAfter.length}`);

  // ── ④⑤ 面板：真实页面 + 真实模块渲染断言 ───────────────────────────────
  const browser = await chromium.launch();
  // locale=zh-CN：面板文案断言（⑤c 的「统一生效」）按作者的中文面读。
  const ctx = await browser.newContext({ viewport: { width: 1280, height: 900 }, locale: 'zh-CN' });
  // ④⑤ 腿的隔离闸（officialSite.js:31-48 只认显式 false）：隔离 home 的
  // /api/neblink/status 报 enrollIsolated:false ⇒ 页面会跳官网个人主页，之后的
  // 动态 import 就落到 https://mystand.space/（本机出网受限 ⇒ 必失败）。
  // 桩值 = 模块自己写的「隔离实例不缺键/为 true ⇒ 不跳」语义。
  let statusStubbed = false;
  await ctx.route('**/api/neblink/status*', async (route) => {
    try {
      const resp = await route.fetch();
      const body = await resp.json();
      if (body.enrollIsolated === false) { body.enrollIsolated = true; statusStubbed = true; }
      await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(body) });
    } catch { await route.continue(); }
  });
  // token 只进 localStorage（不打印、不落盘）
  await ctx.addInitScript((t) => { try { localStorage.setItem('stand_token', t); } catch { /* ignore */ } }, TOKEN);
  const page = await ctx.newPage();
  await page.goto(BASE, { waitUntil: 'domcontentloaded' });
  await page.waitForTimeout(2500);
  const stayedLocal = page.url().startsWith(BASE);
  check('④c0 控制台停在本机实例（未跳官网）', stayedLocal, `url=${page.url()}`);

  // 模块 URL 由 Node 侧算绝对地址：不再依赖文档基址（原版 267 行的失败根因）。
  const MOD = `${BASE}/js/sidebar/providersUi.js`;
  const dom = await page.evaluate(async (modUrl) => {
    const m = await import(modUrl);
    m.showProviderModal(
      'alpha',
      {
        baseUrl: 'http://127.0.0.1:1/v1/',
        apiKey: '***',
        protocol: 'openai',
        models: [{ id: 'm1', contextWindow: 1000, unavailableWindows: [{ from: '01:00', to: '02:00' }] }],
        unavailableWindows: [{ from: '01:00', to: '02:00' }],
      },
      (name, data) => { window.__saved = { name, data }; }
    );
    const overlay = document.getElementById('cfg-modal');
    const text = overlay ? overlay.innerText : '';
    return {
      providerWindowsHosts: document.querySelectorAll('[data-field="unavailableWindows"]').length,
      // 真实的「model 级编辑面」读法：时段宿主出现在模型行内即违规
      // （原版量的 [data-model-windows] 在整个 web/ 里零出现 ⇒ 恒 0，等于没断言）
      modelRowWindowsHosts: document.querySelectorAll('.cfg-model-row [data-field="unavailableWindows"]').length,
      modelRows: document.querySelectorAll('.cfg-model-row').length,
      addButtons: document.querySelectorAll('[data-window-add]').length,
      hintBadges: [...document.querySelectorAll('.cfg-hintbadge')].map((b) => b.getAttribute('title')),
      hasParenExplain: /（留空|留空 = 不限制|\(empty = unrestricted/.test(text),
      hasRequestAnnounce: /POST\s+https?:/.test(text),
      textSample: text.slice(0, 400),
    };
  }, MOD);
  check('④c 面板只有一处 provider 级「添加不可用时段」', dom.providerWindowsHosts === 1 && dom.addButtons === 1,
    `provider-hosts=${dom.providerWindowsHosts} add-buttons=${dom.addButtons}`);
  check('④d 不再有 model 级不可用时段编辑面', dom.modelRowWindowsHosts === 0,
    `model-rows=${dom.modelRows} model-row-windows-hosts=${dom.modelRowWindowsHosts}`);
  check('⑤a 页面无括号式解释（「（留空 = 不限制）」）', !dom.hasParenExplain);
  check('⑤b 页面无请求预告（「POST http…」）', !dom.hasRequestAnnounce);
  check('⑤c 解释已移入 `?` 悬停提示', dom.hintBadges.some((t) => t && t.includes('统一生效')), JSON.stringify(dom.hintBadges));
  await page.screenshot({ path: join(EVID, '04-05-provider-modal.png'), fullPage: false });

  // 驱动面板加一段时段并保存：DOM → 收集值 → 配置写面 → stand.json
  await page.evaluate(() => {
    const overlay = document.getElementById('cfg-modal');
    overlay.querySelector('[data-window-add]').click();
    const rows = overlay.querySelectorAll('[data-window-row] [data-tw-range]');
    const last = rows[rows.length - 1];
    last.dataset.start = '14:00';
    last.dataset.end = '18:00';
    document.getElementById('cfg-modal-save').click();
  });
  // onConfirm 是 async（await onSave）⇒ 等捕获点，不抢跑（原版同步读 = 竞态）
  await page.waitForFunction(() => window.__saved, null, { timeout: 5000 }).catch(() => {});
  const saved = await page.evaluate(() => window.__saved || null);
  const savedWindows = saved?.data?.unavailableWindows || [];
  check('④e 面板收集到的时段形状 = wire 契约（{from,to}）',
    savedWindows.some((w) => w.from === '01:00' && w.to === '02:00') && savedWindows.some((w) => w.from === '14:00' && w.to === '18:00'),
    JSON.stringify(savedWindows));
  check('④f 保存 payload 的 model 条目不再携带 unavailableWindows',
    (saved?.data?.models || []).every((m) => m.unavailableWindows === undefined),
    JSON.stringify(saved?.data?.models || []));

  // 值落到 stand.json：走与面板**同形**的配置写面——面板每次保存都提交
  // 「完整 provider 对象」（onSave payload），也正是 ConfigService 校验要求的形状
  // （只送子键会被 validateConfig 判 Base URL required 而 400）。这里直接用面板
  // 自己产出的 payload（`saved.data`），apiKey `***` = 保留旧值（④i 顺带取证）。
  const persist = await api('/api/config', 'PATCH', { llm: { providers: { alpha: { ...saved.data } } } });
  const fileAfterWindow = readJson(standPath);
  const alphaWindows = fileAfterWindow.llm.providers.alpha.unavailableWindows || [];
  check('④g 时段值写入 stand.json 的 provider 小节（面板 payload 形状）',
    persist.status === 200 && alphaWindows.some((w) => w.from === '14:00' && w.to === '18:00'),
    `http ${persist.status} · ${JSON.stringify(alphaWindows)}`);
  check('④h 写入后 model 小节仍无 unavailableWindows（单一落点）',
    (fileAfterWindow.llm.providers.alpha.models || []).every((m) => m.unavailableWindows === undefined));
  const apiCfg = await apiConfig();
  // 真值经凭据存储落地（盘上是 `secret:<id>` 引用），明文回读面 = /api/config/provider-keys
  // （façade 只读，owner 鉴权）。本脚本的 key 全是假值，打印安全。
  const reveal = await api('/api/config/provider-keys');
  check('④i 面板的 `***` 不覆盖真值（真值仍在凭据面 / 回读仍打码）',
    reveal.json?.providers?.alpha === 'fake-key-a' && apiCfg.config?.llm?.providers?.alpha?.apiKey === '***'
      && /^secret:/.test(String(fileAfterWindow.llm.providers.alpha.apiKey || '')),
    `reveal=${reveal.json?.providers?.alpha} api=${apiCfg.config?.llm?.providers?.alpha?.apiKey} file=${String(fileAfterWindow.llm.providers.alpha.apiKey).slice(0, 24)}`);

  await browser.close();
  writeFileSync(join(EVID, '04-status-stub.txt'), `stubbed=${statusStubbed}\n`);

  // ── ⑥b 回滚：stand.json 损坏 ⇒ 启动从最新合法快照恢复 ──────────────────────
  // 判据：ConfigSnapshot.scala:11,68-131（Corrupt ⇒ snapshots() 取最新可解析快照，
  // os.copy.over 写回 canonical 名）+ GatewayMain.scala:588-600（boot 兜底）。
  // 判据是**行为**不是日志文本：GatewayMain 的 "Restored config from latest snapshot"
  // 走 logger.info（未进 stdout/daemon.out 的可见面），故以「盘上字节回到最新快照」
  // 为硬证据，日志仅作观察。
  await stopGateway(HOME);
  const snapBeforeCorrupt = snapshotNames();
  const newestSnap = snapBeforeCorrupt[snapBeforeCorrupt.length - 1];
  const snapBytes = newestSnap ? readFileSync(join(snapDir, newestSnap), 'utf8') : null;
  writeFileSync(standPath, '{"llm":');
  const gw2 = await startGateway('restore-boot');
  const boot2 = gw2.buf();
  let restored = null;
  let restoredBytes = null;
  try { restoredBytes = readFileSync(standPath, 'utf8'); restored = JSON.parse(restoredBytes); } catch { restored = null; }
  // 运行期确实加载了恢复后的配置（比健康码更强的证据：候选链 = 恢复文件里的 preferred）
  const cand2 = (await api('/api/models/candidates')).json?.candidates || [];
  writeFileSync(join(EVID, '06-restore-log.txt'),
    `newestSnapshot=${newestSnap || 'none'}\n` +
    `byteIdenticalToSnapshot=${!!snapBytes && restoredBytes === snapBytes}\n` +
    `runtimeCandidates=${cand2.join(',')} preferred=${restored?.llm?.fallback?.preferred}\n` +
    (boot2.split('\n').filter((l) => /Restored config|snapshot|unreadable|Config load failed/i.test(l)).join('\n') || '(no restore line on stdout)') + '\n');
  check('⑥b stand.json 损坏 ⇒ 启动从最新合法快照恢复（字节 == 快照、且运行期按恢复配置取链）',
    !!restored && !!snapBytes && restoredBytes === snapBytes && cand2.length === 1 && cand2[0] === 'gamma/m3',
    `snapshot=${newestSnap} bytesEqual=${!!snapBytes && restoredBytes === snapBytes} candidates=${cand2.join(',')}`);

  writeFileSync(join(EVID, 'e2e-config-single-source.log'), lines.join('\n') + '\n');
  await stopGateway(HOME);
  log(`\n[observations] ${observations.map((o) => `${o.ok ? 'Y' : 'N'} ${o.name}`).join(' · ') || '(none)'}`);
  log(`\n[e2e] ${failures === 0 ? 'ALL PASS' : `${failures} FAIL`} — evidence: ${EVID}`);
  // Keep evidence even on success: overrides and shared legacy batches are not
  // exclusively owned by this process and must never be recursively deleted.
  process.exit(failures === 0 ? 0 : 1);
}

main().catch(async (e) => {
  console.error('E2E ERROR:', e?.stack || e);
  log(`E2E ERROR: ${e?.message || e}`);
  try { writeFileSync(join(EVID, 'e2e-config-single-source.log'), lines.join('\n') + '\n'); } catch { /* ignore */ }
  try { await stopGateway(HOME); } catch { /* ignore */ }
  process.exit(1);
});
