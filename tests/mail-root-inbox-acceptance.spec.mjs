// mail-root-inbox-acceptance.spec.mjs — Mail 根收件串显修复批（裁定 A 2026-12-01）
// 真实宿主验收（instance-backed）。编排器 = D:/stand-tmp/stand-mail-mirror-fix/run-acceptance.mjs
// （隔离 home（仓内 fixture provisioner）+ 本机 mock LLM + DiskDist（build/web-dist 显式放置）
//   + 仓内 Playwright + 私有 Chromium；实例不联外网、端口自选高端口、按 PID 拆除）。
//
// env（编排器注入；缺席 ⇒ 全 skip，自足收集面零影响）：
//   BASE_URL / TOKEN   隔离实例地址与本 home 测试 token
//   PHASE              default | mirror-on | ncb
//   PROBE_TEXT         探针 Mail 正文（唯一串；转录零污染断言的探针）
//   HOME_DIR           隔离 home（磁盘读数面：<sid>.ui.json / <sid>.json）
//   QA_SHOTS           截图输出目录
//
// 断言面（裁定 A）：
//   default    R1 root 窗恰 1 条 MAIL 注入行、全量（正文在场、可展开）；
//              R2 两个子代理窗各 0 条该行；R3 两个子代理转录（<sid>.json）不含探针正文；
//              R4 root 转录含探针正文（投递正发生＝正控）；R5 磁盘形态（root 行无镜像键；
//              子代理 ui 流零行）；截图 S1。
//   mirror-on  A1 两个子代理窗各 1 条带 .mirror-badge「根收件镜像」的完整行（正文在场、
//              点开即全文——不折叠）；A2 磁盘：子代理行带 mirror=root-inbox +
//              mirrorOf=<root sid>，root 行无镜像键；截图 S2。
//   ncb        负控 B：只跑「子代理窗 0 行」断言，后端缺省回退为开的 jar 上期望红
//              （红由编排器按 playwright exit code 判定并留原文）。

import { test, expect } from '@playwright/test';
import { mkdirSync, readdirSync, readFileSync, statSync, existsSync } from 'node:fs';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { establishSession } from './helpers/session-rail.mjs';

const REPO = dirname(dirname(fileURLToPath(import.meta.url)));
const BASE = process.env.BASE_URL ?? '';
const TOKEN = process.env.TOKEN ?? '';
const PHASE = process.env.PHASE ?? 'default';
const PROBE = process.env.PROBE_TEXT ?? '';
const HOME = process.env.HOME_DIR ?? '';
const SHOT_DIR = process.env.QA_SHOTS ?? join(REPO, '.nebflow', 'evidence', 'mail-mirror-accept');

const instanceBacked = !!(BASE && TOKEN && PROBE && HOME);

async function api(path, method = 'GET', body) {
  const res = await fetch(`${BASE}/api${path}`, {
    method,
    headers: { 'content-type': 'application/json', authorization: `Bearer ${TOKEN}` },
    body: body ? JSON.stringify(body) : undefined,
  });
  if (!res.ok) throw new Error(`${method} ${path} → ${res.status}: ${(await res.text()).slice(0, 200)}`);
  return res.json();
}

// ── 磁盘读数面（隔离 home 之内；只读）────────────────────────────────
function walkHome(dir, depth, out) {
  if (depth > 6) return;
  for (const name of readdirSync(dir)) {
    const p = join(dir, name);
    const st = statSync(p);
    if (st.isDirectory()) walkHome(p, depth + 1, out);
    else out.push(p);
  }
}
function homeFiles() {
  const out = [];
  walkHome(HOME, 0, out);
  return out;
}
function fileFor(sid, suffix) {
  const hit = homeFiles().find((f) => f.endsWith(`${sid}${suffix}`));
  return hit ?? null;
}
function readUiRows(sid) {
  const f = fileFor(sid, '.ui.json');
  if (!f) return [];
  return JSON.parse(readFileSync(f, 'utf8'));
}
function readTranscript(sid) {
  const f = fileFor(sid, '.json');
  return f ? readFileSync(f, 'utf8') : '';
}

// ── WS 捕获 + 会话激活（askuser-refresh 同款骨架）──────────────────────
function attachWsCapture(page) {
  page.addInitScript(() => {
    const Orig = window.WebSocket;
    window.__nfFrames = { in: [], out: [] };
    function Wrapped(...args) {
      const ws = new Orig(...args);
      window.__nf_ws = ws;
      window.__nf_ws_ready = new Promise((res) => ws.addEventListener('open', () => res(), { once: true }));
      ws.addEventListener('message', (e) => {
        try { window.__nfFrames.in.push(JSON.parse(e.data)); } catch { /* binary */ }
      });
      const origSend = ws.send.bind(ws);
      ws.send = (data) => {
        try { window.__nfFrames.out.push(JSON.parse(data)); } catch { /* not json */ }
        origSend(data);
      };
      return ws;
    }
    Wrapped.prototype = Orig.prototype;
    Wrapped.CONNECTING = 0; Wrapped.OPEN = 1; Wrapped.CLOSING = 2; Wrapped.CLOSED = 3;
    window.WebSocket = Wrapped;
  });
}

async function chatReady(page, sid) {
  await page.waitForFunction(() => !!window.__nf_ws_ready, null, { timeout: 20000 });
  await page.waitForFunction(
    (s) => (window.__nfFrames?.in ?? []).some((f) => f.type === 'historyPage' && f.sessionId === s),
    sid,
    { timeout: 20000 },
  );
}

async function activateSession(page, sid) {
  await page.evaluate(async (s) => {
    await window.__nf_ws_ready;
    window.__nf_ws.send(JSON.stringify({ type: 'switchSession', sessionId: s }));
  }, sid);
  await page.reload({ waitUntil: 'domcontentloaded' });
  await chatReady(page, sid);
}

/** 点注入行标签展开正文：真实 DOM click（scrollIntoView 后派发）。虚拟化/折叠区
 *  里的行没有 Playwright actionability 的可见盒，locator.click 会永久重试
 *  （2026-12-01 13:52 实证 335 次「element is not visible」）；断言面＝点击后
 *  .injected-content 的 computed display（引擎展开 handler 的真实效果）。 */
async function expandInjectedRow(page, scopeSel, probe) {
  return page.evaluate(({ scopeSel, probe }) => {
    const scope = document.querySelector(scopeSel) || document;
    const rows = [...scope.querySelectorAll('.bubble.injected')].filter((b) => (b.textContent || '').includes(probe));
    const label = rows[0]?.querySelector('.injected-source-label');
    if (!label) return { clicked: false, expanded: false };
    label.scrollIntoView({ block: 'center' });
    label.click();
    return new Promise((resolve) => setTimeout(() => {
      const c = rows[0]?.querySelector('.injected-content');
      resolve({ clicked: true, expanded: c ? getComputedStyle(c).display !== 'none' : false });
    }, 400));
  }, { scopeSel, probe });
}

function assertInstanceBacked(t) {
  t.skip(!instanceBacked, 'instance-backed：需 BASE_URL/TOKEN/PROBE_TEXT/HOME_DIR（run-acceptance.mjs 编排）');
}

let rootSid = '';
let delegateSids = [];
// setup 一次性冻结（worker 内）：beforeAll 若被重跑（超时重启 worker 等），沿用首轮
// 全局量，绝不再建第二轮会话——第二轮 root 的探针邮件会让「恰 1」计数假红。
// 跨 worker 的第二轮（retry9 实证 15:01:43 二轮 root 出现在 R2 期间）由断言面的
// 「全量枚举＋轮间邮件天然隔离」容错（见 R2/R3 注记）。
const setupState = { done: false, rootSid: '', delegateSids: [] };

/** 盘上 delegate-nebflow-<hash> 转录集（相对计数面）。 */
function delegateTranscriptSids() {
  const delegates = homeFiles()
    .filter((f) => {
      const base = f.split(/[\\/]/).pop();
      return base.startsWith('delegate-nebflow-') && base.endsWith('.json') && !base.endsWith('.ui.json');
    })
    .map((f) => f.split(/[\\/]/).pop().replace(/\.json$/, ''));
  return [...new Set(delegates)];
}

test.beforeAll(async () => {
  assertInstanceBacked(test);
  if (!instanceBacked) return;
  test.setTimeout(300000);
  if (setupState.done) {
    // 已在首轮成功完成（worker 内重跑）：沿用首轮全局量，不再建第二轮会话。
    rootSid = setupState.rootSid;
    delegateSids = setupState.delegateSids;
    return;
  }

  // ⓪ 基线（相对计数）：worker 超时重启会重跑本 beforeAll——上一轮的 delegate
  //    留在盘上，绝对计数会 4≠2 假红（2026-12-01 13:52 实证：两轮 root 会话各派生
  //    2 棵）。断言＝本轮恰好 +2；引擎内部伪会话 delegate-terminal-announce 不属
  //    delegate-nebflow- 形态，天然被排除。
  const baselineDelegates = delegateTranscriptSids();

  // ① 建 root 会话 + 两轮驱动（mailsnd 会向 root 发探针 Mail；standby1 旁观）。
  const meta = await api('/sessions', 'POST', { name: `mail-mirror-${PHASE}-${Date.now()}` });
  rootSid = meta.id;
  const t1 = await api(`/sessions/${rootSid}/turn`, 'POST', { content: 'spawn mail sender now', timeoutSec: 240 });
  if (t1.status !== 'completed') throw new Error(`turn1 not completed: ${JSON.stringify(t1).slice(0, 1500)}`);
  const t2 = await api(`/sessions/${rootSid}/turn`, 'POST', { content: 'spawn standby now', timeoutSec: 240 });
  if (t2.status !== 'completed') throw new Error(`turn2 not completed: ${JSON.stringify(t2).slice(0, 1500)}`);

  // ② 等探针 Mail 真投递到 root（ui 流出现探针文本）。
  const t0 = Date.now();
  for (;;) {
    const rows = readUiRows(rootSid).filter((r) => r && r.type === 'user' && typeof r.text === 'string' && r.text.includes(PROBE));
    if (rows.length >= 1) break;
    if (Date.now() - t0 > 90000) throw new Error('probe mail never reached root ui stream');
    await new Promise((r) => setTimeout(r, 1500));
  }

  // ③ 本轮恰好 +2 棵。
  delegateSids = delegateTranscriptSids().filter((s) => !baselineDelegates.includes(s)).sort();
  if (delegateSids.length !== 2) {
    throw new Error(`expected exactly 2 new delegate transcripts this round, got: ${JSON.stringify(delegateSids)} (baseline ${baselineDelegates.length})`);
  }

  // ④ 冻结 setup：worker 内重跑（超时重启）时沿用本轮全局量，绝不再建第二轮会话
  //    ——第二轮 root 的探针邮件会让「恰 1」计数假红。
  setupState.done = true;
  setupState.rootSid = rootSid;
  setupState.delegateSids = delegateSids;
});

test.describe('Mail 根收件串显修复（裁定 A）真实宿主', () => {
  test.use({ colorScheme: 'dark' });

  test('R1 root 窗恰 1 条 MAIL 注入行、全量（正文在场、可展开）', async ({ page }) => {
    assertInstanceBacked(test);
    test.skip(PHASE === 'ncb', 'ncb 相位只跑子代理窗断言');
    mkdirSync(SHOT_DIR, { recursive: true });
    attachWsCapture(page);
    await establishSession(BASE, TOKEN, page, { waitUntil: 'domcontentloaded' });
    await activateSession(page, rootSid);

    const readout = await page.evaluate((probe) => {
      const bubbles = [...document.querySelectorAll('#chat .bubble.injected')];
      const probeRows = bubbles.filter((b) => (b.textContent || '').includes(probe));
      return {
        probeRows: probeRows.length,
        labels: probeRows.map((r) => {
          const label = r.querySelector('.injected-source-label');
          return label ? (label.textContent || '').trim() : '';
        }),
        contents: probeRows.map((r) => {
          const c = r.querySelector('.injected-content');
          return c ? { inDom: !!c, text: (c.textContent || '').includes(probe) } : { inDom: false };
        }),
      };
    }, PROBE);
    expect(readout.probeRows, 'root 窗探针注入行必须恰 1 条（0 行＝投递没到；2+ 行＝重复投递）').toBe(1);
    expect(readout.labels[0], 'root 行标签应为 MAIL 族').toContain('MAIL');
    expect(readout.contents[0]?.text, 'root 行正文（全量）在 DOM').toBe(true);

    // 可展开（全量可读）：点标签行展开正文。真实 DOM click——虚拟化/折叠区里的行
    // 没有 Playwright actionability 的可见盒（2026-12-01 13:52 实证 locator.click
    // 335 次重试「element is not visible」），断言面＝computed display。
    const expanded = await expandInjectedRow(page, '#chat', PROBE);
    expect(expanded.clicked, 'root 行标签可点（DOM click 派发）').toBe(true);
    expect(expanded.expanded, 'root 行点击后正文可见（全量）').toBe(true);

    await page.screenshot({ path: join(SHOT_DIR, 'S1-default-root-full-row.png'), fullPage: false });
  });

  test('R2/A1 两个子代理窗：default ⇒ 0 条；mirror-on ⇒ 各 1 条带「根收件镜像」标记的完整行', async ({ page }) => {
    assertInstanceBacked(test);
    mkdirSync(SHOT_DIR, { recursive: true });
    attachWsCapture(page);
    await establishSession(BASE, TOKEN, page, { waitUntil: 'domcontentloaded' });
    await activateSession(page, rootSid);

    // 黑盒路径：switchSession 直切子代理会话的聊天视图（＝「子代理窗」语义）。
    // 旧载体 #bgagent-dropdown 弹窗是已退役幽灵面（main.js 后台合并批 2026-10-23
    // ⑥ 注记：恒 display:none 不再被解隐，retry9 实证点击后恒 hidden）——已删。
    const readouts = [];
    for (const sid of delegateSids) {
      await activateSession(page, sid);
      const ro = await page.evaluate((probe) => {
        const bubbles = [...document.querySelectorAll('#chat .bubble.injected')];
        const probeRows = bubbles.filter((b) => (b.textContent || '').includes(probe));
        const badges = probeRows.flatMap((r) => [...r.querySelectorAll('.mirror-badge')]);
        const contents = probeRows.map((r) => {
          const c = r.querySelector('.injected-content');
          return c ? { inDom: !!c, display: getComputedStyle(c).display, text: (c.textContent || '').includes(probe) } : { inDom: false };
        });
        return {
          injectedTotal: bubbles.length,
          probeRows: probeRows.length,
          badgeTexts: badges.map((b) => (b.textContent || '').trim()),
          contents,
        };
      }, PROBE);
      readouts.push({ sid, ...ro });
      if (PHASE === 'default' || PHASE === 'ncb') {
        expect(ro.probeRows, `子代理窗 ${sid} 探针注入行数（缺省关必须 0）`).toBe(0);
      } else if (PHASE === 'mirror-on') {
        expect(ro.probeRows, `子代理窗 ${sid} 探针注入行数（开关开必须 1）`).toBe(1);
        expect(ro.badgeTexts.join(','), '镜像行必带「根收件镜像」次级标签').toContain('根收件镜像');
        expect(ro.contents[0]?.text, '镜像行正文在场（不折叠；裁定 A＝完整行）').toBe(true);
        // 点开即全文：镜像行展开后正文可见（同 R1 的 DOM click 形态）。
        const expanded = await expandInjectedRow(page, '#chat', PROBE);
        expect(expanded.clicked, '镜像行标签可点（DOM click 派发）').toBe(true);
        expect(expanded.expanded, '镜像行点开后正文可见').toBe(true);
        // 截图 S2：子代理窗带标记完整行（两张相位各一张）。
        if (sid === delegateSids[0]) {
          await page.screenshot({ path: join(SHOT_DIR, 'S2-mirror-on-subagent-badged-row.png'), fullPage: false });
        }
      }
    }
    // 读数落盘（报告引用）。
    const { writeFileSync } = await import('node:fs');
    writeFileSync(join(SHOT_DIR, `readouts-${PHASE}.json`), JSON.stringify({ phase: PHASE, delegateSids, readouts }, null, 2));
  });

  test('R3/R5/A2 磁盘读数：转录零污染 + ui 流形态', async () => {
    assertInstanceBacked(test);
    test.skip(PHASE === 'ncb', 'ncb 相位只跑子代理窗断言');
    // 全量枚举（拓扑免疫）：worker 超时重启可能产生第二轮 root+delegate（setupState
    // 只在 worker 内有效）；每轮邮件只投到该轮 root（retry9 盘上两 root 各恰 1 探针
    // 实证），故全量断言在各拓扑下自洽。
    const allDelegates = delegateTranscriptSids().sort();
    expect(allDelegates.length, '盘上 delegate-nebflow- 转录至少 2 棵').toBeGreaterThanOrEqual(2);

    // R3：子代理转录（模型上下文）不含探针正文。sender 豁免：mailsnd 自己的 Mail
    // 工具调用参数含探针（构造性在场，retry9 盘上实证），不算污染——以其转录含
    // 任务短语 'send probe mail now' 判定（standby/root 转录均不含该短语）。
    for (const sid of allDelegates) {
      const transcript = readTranscript(sid);
      if (transcript.includes('send probe mail now')) continue; // sender 自身工具调用参数
      expect(transcript.includes(PROBE), `子代理 ${sid} 转录不得含探针正文（模型上下文零污染）`).toBe(false);
    }

    // R4：root 转录含探针正文（投递正发生——正控）。轮询容忍投递时延。
    let rootTranscript = '';
    for (let i = 0; i < 20; i++) {
      rootTranscript = readTranscript(rootSid);
      if (rootTranscript.includes(PROBE)) break;
      await new Promise((r) => setTimeout(r, 2000));
    }
    expect(rootTranscript.includes(PROBE), 'root 转录应含探针正文（收件人模型面）').toBe(true);

    // R5 root ui 流形态。
    const rootUi = readUiRows(rootSid).filter((r) => r.type === 'user' && typeof r.text === 'string' && r.text.includes(PROBE));
    expect(rootUi.length, 'root ui 流探针行恰 1').toBe(1);
    expect(rootUi[0].mirror ?? null, 'root 自身行不得带镜像种类标记').toBeFalsy();
    expect(rootUi[0].mirrorOf ?? null, 'root 自身行不得带镜像来源标记').toBeFalsy();

    // A2 delegate ui 流：全量枚举。default ⇒ 全部 0；mirror-on ⇒ 每棵恰 1 且
    // mirror=root-inbox，其中 mirrorOf=本轮 rootSid 的棵数 ≥2（本轮两棵；
    // 跨 worker 二轮的树 mirrorOf=二轮 root，亦各恰 1——轮间隔离保证）。
    let ownRound = 0;
    for (const sid of allDelegates) {
      const rows = readUiRows(sid).filter((r) => r.type === 'user' && typeof r.text === 'string' && r.text.includes(PROBE));
      if (PHASE === 'mirror-on') {
        expect(rows.length, `子代理 ${sid} ui 流镜像行恰 1（开关开）`).toBe(1);
        expect(rows[0].mirror, '镜像行 mirror=root-inbox').toBe('root-inbox');
        if (rows[0].mirrorOf === rootSid) ownRound++;
      } else {
        expect(rows.length, `子代理 ${sid} ui 流零镜像行（缺省关）`).toBe(0);
      }
    }
    if (PHASE === 'mirror-on') {
      expect(ownRound, '镜像行 mirrorOf=发射者 root sid 的棵数（本轮 ≥2）').toBeGreaterThanOrEqual(2);
    }
  });
});
