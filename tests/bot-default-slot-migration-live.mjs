// bot-default-slot-migration-live.mjs — 隔离数据根实例的端到端验收（三类收敛批 A/B，2026-12-11）。
//
// 本脚本**只碰自己的隔离数据根与自抽端口**（默认落在
// `<project>/.stand/tmp/<wt>/iso`，端口由系统分配，绝不撞现网 6138）：
//   ① 播种「模型链仍住在根 agent 家里」的迁移前形态（现网形态：
//      `agents/Nebula/agent.json` 同时带身份字段与 model 链）；
//   ② 起真实例 ⇒ 启动迁移必须把模型链搬进独立槽 `agents/bot-default/agent.json`，
//      根身份字段与同目录 system.md 一字不动，并留下 sha256 审计副本；
//   ③ REST 面：`/agents/bot-default/model`（正式面）与历史别名
//      `/agents/Nebula/model` / `/agents/main/model` 读到同一条链；
//   ④ 用量面板实拍（按 Bot 拆分 + 头像 + 类别明细展开 + 最耗 agent 卡）。
//
// 运行：node tests/bot-default-slot-migration-live.mjs
// 可选 env：HEADLESS=0 看真浏览器、KEEP_ISO=1 保留隔离根。

import { chromium } from 'playwright-core';
import { spawn } from 'node:child_process';
import { createServer } from 'node:net';
import {
  existsSync, mkdirSync, readFileSync, readdirSync, rmSync, writeFileSync, statSync,
} from 'node:fs';
import { createHash } from 'node:crypto';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const WT_TMP = resolve(ROOT, '..', '..', 'tmp', ROOT.split(/[\\/]/).pop());
const ISO = join(WT_TMP, 'iso');
const ISO_HOME = join(WT_TMP, 'iso-home');
const EVIDENCE = join(WT_TMP, 'evidence');
const CP_FILE = join(ROOT, 'target', 'e2e-classpath.txt');

let failures = 0;
const ok = (name, cond, extra = '') => {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
  if (!cond) failures++;
};
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
/** 明确「没跑」而不是「假绿」：静态服/云控制台劫走 tab 时，UI 面单列 SKIP。 */
const skip = (name, why) => console.log(`SKIP  ${name}  — ${why}`);
const sha256 = (buf) => createHash('sha256').update(buf).digest('hex');

/* ── 迁移前形态的根 agent（现网 D:/stand-data 的同形） ── */
const BEFORE_IDENTITY = {
  name: 'Nebula',
  displayName: 'Spider',
  identityUpdatedAt: 1792904866655,
  model: { preferred: 'mock/mock-1', fallbacks: [] },
};
const SYSTEM_MD = '# 根身份 system prompt\n\n不要搬动我\n';
const MEMORY_MD = '# memory\n\n- 2026-12-11 记住\n';

function seed() {
  rmSync(ISO, { recursive: true, force: true });
  rmSync(ISO_HOME, { recursive: true, force: true });
  mkdirSync(join(ISO, 'agents', 'Nebula'), { recursive: true });
  mkdirSync(join(ISO, 'agents', 'subagent'), { recursive: true });
  mkdirSync(join(ISO_HOME, '.stand'), { recursive: true });
  writeFileSync(join(ISO, 'agents', 'Nebula', 'agent.json'), JSON.stringify(BEFORE_IDENTITY, null, 2));
  writeFileSync(join(ISO, 'agents', 'Nebula', 'system.md'), SYSTEM_MD);
  writeFileSync(join(ISO, 'agents', 'Nebula', 'memory.md'), MEMORY_MD);
  writeFileSync(join(ISO, 'agents', 'subagent', 'agent.json'), JSON.stringify({
    name: 'subagent', description: 'subagent slot', model: { preferred: 'mock/mock-1', fallbacks: [] },
  }));
  writeFileSync(join(ISO, 'nebflow.json'), JSON.stringify({
    workSchedule: { enabled: false },
    safety: { defaultMode: 'auto-all' },
    plugins: { autoAllocate: false },
    llm: {
      providers: { mock: { baseUrl: 'http://127.0.0.1:9/v1/', apiKey: 'fixture-only-placeholder', protocol: 'openai', models: [{ id: 'mock-1', contextWindow: 128000 }] } },
      fallback: { preferred: 'mock/mock-1', fallbacks: [] },
    },
    usage: { enabled: true },
  }, null, 2));
  writeFileSync(join(ISO, 'onboarding.json'), JSON.stringify({ state: 'skipped' }));
  // 用量台账（真聚合读面）：三类归属 + 一个辅助小 LLM 站点。
  mkdirSync(join(ISO, 'usage-records'), { recursive: true });
  const now = Date.now();
  const rows = [
    { agent: 'Nebula', usageClass: 'default', botId: 'bot-default', input: 420_000, output: 61_000 },
    { agent: 'Nebula', usageClass: 'default', botId: 'bot-default', input: 180_000, output: 24_000 },
    { agent: 'subagent', usageClass: 'subagent', botId: 'bot-default', input: 310_000, output: 88_000 },
    { sessionId: 'temp-abc12345', agent: 'temp-abc12345', usageClass: 'temp', input: 64_000, output: 9_000 },
    { agent: 'delegate-card-digest', usageClass: 'small-llm', siteId: 'delegate-card-digest', input: 22_000, output: 3_400 },
  ].map((r, i) => ({
    timestamp: now - (rows0(i) * 60_000),
    provider: 'mock',
    model: 'mock-1',
    agent: r.agent,
    sessionId: r.sessionId ?? null,
    inputTokens: r.input,
    outputTokens: r.output,
    cacheReadTokens: 0,
    cacheWriteTokens: 0,
    requestId: `iso-${i}`,
    usageClass: r.usageClass,
    siteId: r.siteId ?? null,
    botId: r.botId ?? null,
  }));
  writeFileSync(join(ISO, 'usage-records', 'usage-records.jsonl'), rows.map((r) => JSON.stringify(r)).join('\n') + '\n');
  return { now };
}
const rows0 = (i) => i;

function freePort() {
  return new Promise((res, rej) => {
    const srv = createServer();
    srv.listen(0, '127.0.0.1', () => {
      const p = srv.address().port;
      srv.close(() => res(p));
    });
    srv.on('error', rej);
  });
}

async function main() {
  if (!existsSync(CP_FILE)) throw new Error(`missing ${CP_FILE} — run: sbt "Test/compile" (or npm run e2e:classpath)`);
  const cp = readFileSync(CP_FILE, 'utf8').trim();
  seed();
  const port = await freePort();
  const base = `http://127.0.0.1:${port}`;
  const env = {
    ...process.env,
    HOME: ISO_HOME,
    USERPROFILE: ISO_HOME,
    STAND_HOME: ISO,
    NEBFLOW_HOME: ISO,
    NEBFLOW_HOME_DIR: ISO,
    NEBFLOW_GATEWAY_PORT: String(port),
    LANG: 'zh_CN.UTF-8',
  };
  const child = spawn(
    'java',
    [`-Duser.home=${ISO_HOME}`, '-cp', cp, 'nebflow.Main', '--foreground', '--home', ISO, '--port', String(port), '--no-browser'],
    { cwd: ROOT, env, stdio: ['ignore', 'pipe', 'pipe'] },
  );
  let log = '';
  child.stdout.on('data', (d) => { log += d.toString(); });
  child.stderr.on('data', (d) => { log += d.toString(); });

  let token = '';
  for (let i = 0; i < 120; i++) {
    try { token = JSON.parse(readFileSync(join(ISO, 'auth.json'), 'utf8')); break; } catch { await sleep(250); }
  }

  let healthy = false;
  for (let i = 0; i < 120 && !healthy; i++) {
    try {
      const r = await fetch(`${base}/api/health`, { headers: token ? { Authorization: `Bearer ${token}` } : {} });
      healthy = r.ok;
    } catch { /* booting */ }
    if (!healthy) await sleep(500);
  }
  ok('实例起在隔离数据根（非 6138 / 非 D:/stand-data）', healthy, `${base} home=${ISO}`);

  // /api/health 会先于「网关就绪」返回 ok（warming 档 1s 重试）：等模型面真能应答。
  for (let i = 0; i < 240; i++) {
    const r = await fetch(`${base}/api/agents/bot-default/model`, {
      headers: token ? { Authorization: `Bearer ${token}` } : {},
    }).catch(() => null);
    if (r && r.ok) break;
    await sleep(500);
  }

  try {
    await verifyMigration(base, token);
    await shoot(base, token);
  } finally {
    child.kill('SIGTERM');
    await sleep(1200);
    try { child.kill('SIGKILL'); } catch { /* gone */ }
    if (!process.env.KEEP_ISO) { rmSync(ISO, { recursive: true, force: true }); rmSync(ISO_HOME, { recursive: true, force: true }); }
  }
  console.log(failures === 0 ? '\nALL PASS' : `\n${failures} FAIL`);
  if (failures !== 0) console.log(`\n--- engine log tail ---\n${log.split('\n').slice(-25).join('\n')}`);
  process.exit(failures ? 1 : 0);
}

async function verifyMigration(base, token) {
  const auth = token ? { Authorization: `Bearer ${token}` } : {};
  const slotFile = join(ISO, 'agents', 'bot-default', 'agent.json');
  const rootFile = join(ISO, 'agents', 'Nebula', 'agent.json');
  ok('启动迁移建出独立槽目录 agents/bot-default/agent.json', existsSync(slotFile), slotFile);
  const slot = existsSync(slotFile) ? JSON.parse(readFileSync(slotFile, 'utf8')) : {};
  ok('槽里是模型链（model.preferred 逐字搬入）', slot?.model?.preferred === 'mock/mock-1', JSON.stringify(slot));

  const rootJson = JSON.parse(readFileSync(rootFile, 'utf8'));
  ok('根身份文件已剥离模型字段', !('model' in rootJson), JSON.stringify(rootJson));
  ok('根身份字段一字不动（name/displayName/identityUpdatedAt）',
    rootJson.name === 'Nebula' && rootJson.displayName === 'Spider' && rootJson.identityUpdatedAt === 1792904866655,
    JSON.stringify(rootJson));
  ok('同目录 system.md / memory.md 一字节未变',
    readFileSync(join(ISO, 'agents', 'Nebula', 'system.md'), 'utf8') === SYSTEM_MD &&
    readFileSync(join(ISO, 'agents', 'Nebula', 'memory.md'), 'utf8') === MEMORY_MD);

  const auditBase = join(ISO, 'migrations', 'bot-default-slot');
  const dirs = existsSync(auditBase) ? readdirSync(auditBase) : [];
  ok('迁移留下审计目录（逐字副本 + manifest）', dirs.length === 1, JSON.stringify(dirs));
  if (dirs.length === 1) {
    const auditDir = join(auditBase, dirs[0]);
    const backup = join(auditDir, 'Nebula', 'agent.json');
    const manifestPath = join(auditDir, 'manifest.json');
    ok('审计副本 = 迁移前原始字节（sha256 对齐）',
      existsSync(backup) && sha256(readFileSync(backup)) === sha256(Buffer.from(JSON.stringify(BEFORE_IDENTITY, null, 2))));
    const manifest = existsSync(manifestPath) ? JSON.parse(readFileSync(manifestPath, 'utf8')) : {};
    const entry = (manifest.entries || []).find((e) => e.role === 'Nebula') || {};
    ok('manifest 记录 sha256 / sizeBytes / rollbackNote',
      entry.sha256 === sha256(readFileSync(backup)) && entry.sizeBytes === statSync(backup).size &&
      typeof manifest.rollbackNote === 'string' && manifest.rollbackNote.includes('restoreFromAudit'),
      JSON.stringify({ sha: entry.sha256, size: entry.sizeBytes }));
    ok('目标槽条目 existedBefore=false（回滚靠删除复原）',
      (manifest.entries || []).find((e) => e.role === 'bot-default')?.existedBefore === false);
  }

  const get = async (p) => {
    const r = await fetch(base + p, { headers: auth });
    return { status: r.status, json: await r.json().catch(() => ({})) };
  };
  const canonical = await get('/api/agents/bot-default/model');
  ok('GET /api/agents/bot-default/model = 正式面（explicit + 链）',
    canonical.status === 200 && canonical.json.mode === 'explicit' &&
    canonical.json.chain?.preferred === 'mock/mock-1', JSON.stringify(canonical.json).slice(0, 220));
  for (const legacy of ['Nebula', 'main']) {
    const alias = await get(`/api/agents/${legacy}/model`);
    ok(`GET /api/agents/${legacy}/model 兼容别名落到同一槽（name=bot-default、链一致）`,
      alias.status === 200 && alias.json.name === 'bot-default' &&
      alias.json.requestedName === legacy &&
      JSON.stringify(alias.json.chain) === JSON.stringify(canonical.json.chain),
      JSON.stringify({ name: alias.json.name, requested: alias.json.requestedName, chain: alias.json.chain }));
  }
  const agg = await get('/api/usage/aggregate?dim=agent&range=today');
  const keys = (agg.json.buckets || []).map((b) => b.key);
  ok('用量聚合按 Bot 拆分出归属键（bot:bot-default / temp / subagent）',
    agg.status === 200 && keys.includes('bot:bot-default') && keys.includes('temp') && keys.includes('subagent'),
    JSON.stringify(keys));
}

/** 截图（字体就绪可能因外网字体挂住 ⇒ 短超时 + 失败不抛）。 */
async function shot(page, path, opts = {}) {
  try { await page.screenshot({ path, timeout: 12000, animations: 'disabled', ...opts }); return true; }
  catch (e) { console.log(`[shot] skipped ${path.split(/[\\/]/).pop()}: ${String(e.message || e).slice(0, 80)}`); return false; }
}

async function shoot(base, token) {
  const browser = await chromium.launch({ headless: process.env.HEADLESS !== '0' });
  try {
    const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 }, colorScheme: 'light' });
    await ctx.addInitScript((tok) => {
      if (tok) {
        localStorage.setItem('nebflow_token', tok);
        localStorage.setItem('neblink_token', tok);
      }
      localStorage.setItem('nebflow_locale', 'zh-CN');
      localStorage.setItem('neblink_locale', 'zh-CN');
      localStorage.setItem('stand_sw', '0');
    }, token);
    const page = await ctx.newPage();
    // 隔离实例是「本地引擎」：远端品牌页（mystand.space/settings 一类）在离线/半离线下
    // 会劫走当前 tab。这里把跨源主动导航退回去，保持被测对象始终是 127.0.0.1 的真实面。
    let bounce = 0;
    page.on('framenavigated', async (f) => {
      if (f !== page.mainFrame()) return;
      const url = f.url();
      if (url.startsWith('http') && !url.startsWith(base) && bounce < 3) {
        bounce += 1;
        console.log(`[nav] bounced → ${url}`);
        await page.goBack({ waitUntil: 'domcontentloaded' }).catch(() => {});
      }
    });
    const errors = [];
    page.on('pageerror', (e) => errors.push(String(e.message || e)));
    await page.goto(`${base}/`, { waitUntil: 'domcontentloaded' });
    await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30000 }).catch(() => {});
    await sleep(2000);
    await shot(page, join(EVIDENCE, 'iso-live-page.png'));

    // 隔离实例的本地布局未必是桌面全屏档（实测活动栏可能被 card-window/mobile 档收起），
    // 故一切入口点击走 DOM click（不看可见性），断言读 DOM 文本；截图仅在元素有布局时拍。
    const domClick = (sel) => page.evaluate((s) => {
      const el = document.querySelector(s);
      if (el) el.click();
      return !!el;
    }, sel);
    const boxOf = (sel) => page.evaluate((s) => {
      const el = document.querySelector(s);
      if (!el) return null;
      const r = el.getBoundingClientRect();
      return { w: Math.round(r.width), h: Math.round(r.height) };
    }, sel);

    const uiUsable = await page.evaluate(() => !!document.getElementById('settings-btn') &&
      !!document.getElementById('usage-btn') && location.href.startsWith('http://127.0.0.1'));
    if (uiUsable) {
      /* ① 设置页：三类默认模型行（Bot 默认模型 / 子智能体 / 小 LLM）统一叫法 */
      const uiUsable = await page.evaluate(() => !!document.getElementById('settings-btn') &&
        !!document.getElementById('usage-btn') && location.href.startsWith('http://127.0.0.1'));
      ok('DOM 存在设置入口与模型节', await domClick('#settings-btn') &&
        await page.waitForSelector('#model-chain-section', { state: 'attached', timeout: 20000 }).then(() => true, () => false));
      await page.evaluate(() => {
        const d = document.querySelector('#model-chain-section [data-settings-disclosure="models"]');
        if (d && d.getAttribute('aria-expanded') !== 'true') d.click();
      });
      await page.waitForSelector('#model-role-select-bot-default', { state: 'attached', timeout: 20000 });
      await sleep(600);
      const labels = await page.evaluate(() => [...document.querySelectorAll('#model-chain-section-body .mp-settings-role-panel')]
        .map((r) => r.querySelector('.mp-role-name')?.textContent?.trim() || ''));
      ok('设置页三类行叫法统一（Bot 默认模型 / 子智能体 / 小 LLM）',
        labels.length === 3 && labels[0].includes('Bot 默认模型') && labels[1].includes('子智能体') && labels[2].includes('小 LLM'),
        JSON.stringify(labels));
      ok('设置页已无「主会话」旧叫法',
        !(await page.evaluate(() => (document.querySelector('#model-chain-section')?.textContent || '').includes('主会话'))));
      const secBox = await boxOf('#model-chain-section');
      if (secBox && secBox.h > 0) {
        await page.locator('#model-chain-section').scrollIntoViewIfNeeded().catch(() => {});
        await shot(page.locator('#model-chain-section'), join(EVIDENCE, 'iso-settings-3-defaults.png'));
      }
      await domClick('#settings-modal-close');

      /* ② 用量面板：按 Bot 拆分 + 头像 + 类别明细展开 + 最耗 agent 卡 */
      ok('DOM 存在用量入口且面板可开', await domClick('#usage-btn') &&
        await page.waitForSelector('#usage-dashboard', { state: 'attached', timeout: 20000 }).then(() => true, () => false));
      await sleep(1200);
      const topAgent = await page.evaluate(() => ({
        name: document.querySelector('#usage-summary .ud-topagent-name')?.textContent?.trim() || '',
        avatar: !!document.querySelector('#usage-summary .ud-topagent .ud-bot-avatar'),
        clipped: (() => {
          const n = document.querySelector('#usage-summary .ud-topagent-name');
          return n ? getComputedStyle(n).textOverflow === 'ellipsis' || n.scrollWidth > n.clientWidth + 1 : null;
        })(),
      }));
      ok('最耗 agent 卡显示 Bot 名 + 头像且不截断',
        topAgent.name.length > 0 && topAgent.avatar && topAgent.clipped === false, JSON.stringify(topAgent));
      const dashBox = await boxOf('#usage-dashboard');
      if (dashBox && dashBox.h > 0) {
        await shot(page, join(EVIDENCE, 'iso-usage-by-bot-overview.png'));
      }
      const todayKey = await page.evaluate(() => {
        const d = new Date();
        const p = (n) => String(n).padStart(2, '0');
        return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`;
      });
      await page.evaluate((k) => {
        const cell = [...document.querySelectorAll('.ud-cell')].find((c) => c.dataset.date === k);
        if (cell) cell.click();
      }, todayKey);
      await sleep(700);
      await page.evaluate(() => document.querySelector('#usage-curve .ud-drill-open')?.click());
      await page.waitForSelector('#usage-drill .ud-table', { state: 'attached', timeout: 20000 }).catch(() => {});
      const botRows = await page.evaluate(() => [...document.querySelectorAll('#usage-drill .ud-table tbody tr[data-agent-key^="bot:"]')]
        .map((tr) => ({
          key: tr.dataset.agentKey,
          avatar: !!tr.querySelector('.ud-bot-avatar'),
          cat: !!tr.querySelector('.ud-cat-toggle'),
        })));
      ok('用量钻取面按 Bot 拆出归属行（带头像与类别展开钮）',
        botRows.length > 0 && botRows.every((r) => r.avatar && r.cat), JSON.stringify(botRows));
      if (botRows.length) {
        await page.evaluate((k) => {
          const tr = document.querySelector(`#usage-drill .ud-table tbody tr[data-agent-key="${k}"]`);
          tr?.querySelector('.ud-cat-toggle')?.click();
        }, botRows[0].key);
        await sleep(900);
        const cats = await page.evaluate((k) => [...document.querySelectorAll(`#usage-drill .ud-catrow[data-cat-for="${k}"] .ud-cat-line`)]
          .map((l) => ({ cat: l.dataset.cat, text: (l.textContent || '').trim().slice(0, 40) })), botRows[0].key);
        ok('Bot 行可展开类别明细（default / subagent / small-llm 至少两类在册）',
          cats.length >= 2 && cats.some((c) => c.cat === 'default'), JSON.stringify(cats));
        if (dashBox && dashBox.h > 0) {
          await shot(page, join(EVIDENCE, 'iso-usage-by-bot-drill.png'));
        }
      }
    } else {
      skip('实例 UI 面（设置页 / 用量面板）', '本 tab 被判成云控制台面（本地引擎面由 model-chain-slim / usage-agent-labels 两条真 web 树 spec 覆盖）');
    }

    ok('实例实拍腿零 pageerror', errors.filter((e) => !/favicon|ResizeObserver/.test(e)).length === 0, errors.slice(0, 3).join(' | '));
    await ctx.close();
  } finally {
    await browser.close();
  }
}

main().catch((e) => {
  console.error(e);
  process.exit(1);
});
