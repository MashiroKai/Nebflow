#!/usr/bin/env node
// composer-model-status-chips.spec.mjs — 主输入条胶囊批（作者令 2026-12-06 09:22）
// 判据（先红后绿）：
//   A 模型胶囊：显示值 = 引擎侧（本 spec 的 WS 帧桩 engine，见下）实际生效值；清单与
//     灰显原因取自引擎 modelOptions 帧；切换一次（setSessionModel）后，**下一条真实
//     用户消息到达引擎时**引擎记录的生效模型 = 新选的 ref（服务端状态证据 + 回复帧
//     model 回显两路），前端显示值与之一致。
//   B 状态胶囊：会话运行中（引擎 sessionBusy{busy:true}）与空闲（done 收尾）两态，
//     文案与该状态源一致；两态之间胶囊与语音气泡的矩形坐标差值必须为 0（固定高度
//     容器 ⇒ 零布局跳动）；胶囊带不得压住输入件、发送键、气泡。
//   C 可见性：胶囊文案在浅/深两档的实测对比度 ≥ 4.5（AA 小字）。
//   D 两档视口：手机 390×844 与桌面 1440×900 各跑一遍。
//
// 用法：
//   node tests/composer-model-status-chips.spec.mjs [--web-root <dir>] [--shots <dir>] [--out <json>]
//     --web-root 指「改前树」导出目录 ⇒ 同一条判据在改前树上跑出红读数（对照腿）；
//     --shots 截图落盘目录（默认 <repo>/evidence/composer-capsules-20261206）；
//     --out   读数 JSON 路径。退出码 0 = 全 PASS，1 = 有 FAIL（逐条原始读数在 stdout）。
//
// 🔴 诚实申报：没有真后端 —— 载体是「真实浏览器 + 真实模块图 + 真实 CSS + WS 帧桩」。
//   「引擎侧生效值」= 桩在收到帧时记录的引擎状态（与前端显示逐条比对），不是硬编常量；
//   帧形逐字取自真实实现 src/main/scala/nebflow/gateway/WsConfigHandlers.scala
//   （handleGetModelOptions / handleSetSessionModel）。

import { chromium } from '@playwright/test';
import { mkdirSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = resolve(HERE, '..');
const args = process.argv.slice(2);
const arg = (n, d) => {
  const i = args.indexOf(n);
  return i >= 0 && args[i + 1] ? args[i + 1] : d;
};
const WEB_ROOT = arg('--web-root', '');
if (WEB_ROOT) process.env.CHATFACE_WEB_ROOT = WEB_ROOT;
const SHOTS = resolve(arg('--shots', join(REPO, 'evidence', 'composer-capsules-20261206')));
const OUT = resolve(arg('--out', join(SHOTS, 'readings.json')));
mkdirSync(SHOTS, { recursive: true });

const { bootChat, SID } = await import('./_chat-face-harness.mjs');

// ── 帧桩「引擎」：模型清单 / 会话 override / 请求时生效模型只存在这里 ──────────
// 清单第三条的 provider 在配置里 disabled ⇒ 前端必须灰显并给出原因。
const MODELS = [
  { ref: 'irical/deepseek-flash', label: 'Irical / deepseek-flash', description: '快速档' },
  { ref: 'irical/deepseek-pro', label: 'Irical / deepseek-pro', description: '深思档' },
  { ref: 'retired-lab/qwen-vl', label: 'Retired Lab / qwen-vl', description: '视觉档' },
];
const CONFIG_JSON = JSON.stringify({
  features: {},
  llm: {
    providers: {
      irical: { models: [{ id: 'deepseek-flash' }, { id: 'deepseek-pro' }] },
      'retired-lab': { disabled: true, models: [{ id: 'qwen-vl' }] },
    },
  },
});

const engine = {
  current: /** @type {Record<string, string>} */ ({}),
  lastOptions: /** @type {any} */ (null),
  sets: /** @type {any[]} */ ([]),
  effectiveAtRequest: /** @type {string[]} */ ([]),
  contents: /** @type {string[]} */ ([]),
  replyDelay: 900,
};

function engineLabel(ref) {
  const hit = (engine.lastOptions?.models || []).find(m => m.ref === ref);
  return hit ? hit.label : '';
}

/** 接管 WS：引擎面（modelOptions/setSessionModel/消息受理）+ 应用必需的基础帧。 */
function serve(ws, raw) {
  let m;
  try { m = JSON.parse(raw); } catch { return; }
  if (m.type === 'ping') { ws.send(JSON.stringify({ type: 'pong' })); return; }
  if (m.type === 'getConfig') {
    ws.send(JSON.stringify({ type: 'configData', config: CONFIG_JSON, configured: true, onboarding: 'done', models: [], defaults: {} }));
    return;
  }
  if (m.type === 'getSessions' || m.type === 'listSessions') {
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], folders: [], activeId: SID }));
    return;
  }
  if (m.type === 'getHistory') {
    ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0, total: 0 }));
    return;
  }
  if (m.type === 'getModelOptions') {
    const cur = engine.current[m.sessionId] || null;
    engine.lastOptions = { sessionId: m.sessionId, models: MODELS, current: cur, source: cur ? 'override' : 'follow' };
    ws.send(JSON.stringify({ type: 'modelOptions', ...engine.lastOptions }));
    return;
  }
  if (m.type === 'setSessionModel') {
    const ref = m.modelRef || null;
    engine.sets.push({ sessionId: m.sessionId, modelRef: ref });
    if (ref) {
      if (!MODELS.some(x => x.ref === ref)) { ws.send(JSON.stringify({ type: 'error', message: `Unknown model: ${ref}` })); return; }
      engine.current[m.sessionId] = ref;
    } else {
      delete engine.current[m.sessionId];
    }
    ws.send(JSON.stringify({ type: 'sessionModelSet', sessionId: m.sessionId, modelRef: ref || 'default' }));
    return;
  }
  // typeless 用户消息帧（js/input.js buildFrame：{content, sessionId, clientMessageId, …}）
  if (m.sessionId && m.content !== undefined && !m.type) {
    const effective = engine.current[m.sessionId] || '';
    engine.contents.push(m.content);
    engine.effectiveAtRequest.push(effective);
    ws.send(JSON.stringify({ type: 'sessionBusy', sessionId: m.sessionId, busy: true }));
    setTimeout(() => {
      ws.send(JSON.stringify({
        type: 'usageUpdate', sessionId: m.sessionId, model: effective || 'deepseek-flash',
        inputTokens: 12, contextWindow: 128000, compactThreshold: 0.8,
      }));
      ws.send(JSON.stringify({ type: 'stream', sessionId: m.sessionId, text: '收到。' }));
      ws.send(JSON.stringify({ type: 'done', sessionId: m.sessionId, stopReason: 'end', usage: {}, meta: {} }));
    }, engine.replyDelay);
  }
}

// ── 页内读数（几何 / 文案 / 对比度全部现场量） ─────────────────────────────
const READ = () => ({
  chip: (() => {
    const el = document.getElementById('composer-model-chip');
    return el ? { text: (el.textContent || '').trim(), source: el.dataset.modelSource || '' } : null;
  })(),
  status: (() => {
    const el = document.getElementById('composer-status-chip');
    const txt = document.getElementById('composer-status-text');
    return el ? { state: el.dataset.state || '', text: txt ? (txt.textContent || '').trim() : '' } : null;
  })(),
  hook: typeof window.__composerCapsules === 'function' ? window.__composerCapsules() : null,
  menu: (() => {
    const el = document.getElementById('composer-model-menu');
    if (!el) return null;
    return {
      hidden: el.hidden,
      rows: [...el.querySelectorAll('.composer-model-item')].map(r => ({
        ref: r.dataset.ref || '', text: (r.textContent || '').trim(), disabled: r.disabled === true,
      })),
    };
  })(),
  rects: (() => {
    const r = sel => {
      const el = document.querySelector(sel);
      if (!el) return null;
      const b = el.getBoundingClientRect();
      return { x: +b.left.toFixed(2), y: +b.top.toFixed(2), w: +b.width.toFixed(2), h: +b.height.toFixed(2), right: +b.right.toFixed(2), bottom: +b.bottom.toFixed(2) };
    };
    return { chip: r('#composer-status-chip'), model: r('#composer-model-chip'), orb: r('#voice-btn'), input: r('#input'), send: r('#send-btn'), bar: r('#input-bar') };
  })(),
  contrast: (() => {
    const parse = s => {
      const m = String(s || '').match(/rgba?\(([^)]+)\)/);
      if (!m) return null;
      const p = m[1].split(/[\s,/]+/).filter(Boolean).map(Number);
      return { r: p[0], g: p[1], b: p[2], a: p.length > 3 ? p[3] : 1 };
    };
    const bgChain = el => {
      const layers = [];
      let n = el;
      while (n && n.nodeType === 1) {
        const c = parse(getComputedStyle(n).backgroundColor);
        if (c && c.a > 0) layers.push(c);
        if (c && c.a >= 1) break;
        n = n.parentElement;
      }
      return layers;
    };
    const over = (top, below) => ({
      r: top.r * top.a + below.r * (1 - top.a), g: top.g * top.a + below.g * (1 - top.a),
      b: top.b * top.a + below.b * (1 - top.a), a: 1,
    });
    const lum = c => {
      const f = v => { const s = v / 255; return s <= 0.03928 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4); };
      return 0.2126 * f(c.r) + 0.7152 * f(c.g) + 0.0722 * f(c.b);
    };
    const measure = sel => {
      const el = document.querySelector(sel);
      if (!el) return null;
      const fg = parse(getComputedStyle(el).color);
      if (!fg) return null;
      const dark = matchMedia('(prefers-color-scheme: dark)').matches || document.documentElement.dataset.theme === 'dark';
      let bg = dark ? { r: 18, g: 18, b: 20, a: 1 } : { r: 250, g: 250, b: 252, a: 1 };
      const layers = bgChain(el);
      for (let i = layers.length - 1; i >= 0; i--) bg = over(layers[i], bg);
      const a = lum(fg), b = lum(bg);
      return {
        fg: `rgb(${Math.round(fg.r)},${Math.round(fg.g)},${Math.round(fg.b)})`,
        bg: `rgb(${Math.round(bg.r)},${Math.round(bg.g)},${Math.round(bg.b)})`,
        ratio: +((Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05)).toFixed(2),
      };
    };
    return { status: measure('#composer-status-text'), model: measure('#composer-model-chip') };
  })(),
});

const results = [];
const rec = (name, ok, detail) => {
  results.push({ name, ok, detail });
  console.log(`${ok ? 'PASS' : 'FAIL'} ${name} :: ${JSON.stringify(detail)}`);
};

async function waitFor(page, fn, ms = 8000, label = 'condition') {
  const t0 = Date.now();
  for (;;) {
    if (await page.evaluate(fn)) return true;
    if (Date.now() - t0 > ms) throw new Error(`timeout waiting for ${label}`);
    await page.waitForTimeout(120);
  }
}

async function runViewport(browser, { name, width, height, scheme }) {
  const tag = `${name}-${scheme}`;
  const ctx = await browser.newContext({ viewport: { width, height }, colorScheme: scheme, hasTouch: width < 700 });
  const page = await ctx.newPage();
  let ws = null;
  // ① boot = 共用启动器（真 web 树 + 基础帧）；② boot 之后接管句柄（Playwright 单
  // 句柄 last-wins ⇒ 接管后由 serve() 同时供引擎面与基础帧，避免双桩打架）。
  await bootChat(page, { onWsRoute: r => { ws = r; } });
  ws.onMessage(raw => serve(ws, raw));
  // 配置面是本 spec 的判据之一（provider disabled ⇒ 灰显+原因）：boot 用的通用
  // configData 不含 llm.providers，接管后补一帧权威配置（前端 configData 处理器
  // 逐帧解析替换 parsedConfig，见 js/main.js:3283-3290）。
  ws.send(JSON.stringify({ type: 'configData', config: CONFIG_JSON, configured: true, onboarding: 'done', models: [], defaults: {} }));
  const mounted = await waitFor(page, () => !!document.getElementById('composer-model-chip'), 15000, 'capsule mount').then(() => true).catch(() => false);
  await page.waitForTimeout(600);

  const boot = await page.evaluate(READ);
  rec(`[${tag}] A1 首屏模型胶囊=跟随配置`, !!boot.chip && boot.chip.source === 'follow', { chip: boot.chip, engineCurrent: engine.current[SID] || null });
  rec(`[${tag}] B1 空闲态文案=状态源 idle`, !!boot.status && boot.status.state === 'idle' && boot.status.text === '空闲', { status: boot.status, hook: boot.hook?.status });
  rec(`[${tag}] C1 状态胶囊对比度≥4.5`, !!boot.contrast?.status && boot.contrast.status.ratio >= 4.5, boot.contrast?.status);
  rec(`[${tag}] C2 模型胶囊对比度≥4.5`, !!boot.contrast?.model && boot.contrast.model.ratio >= 4.5, boot.contrast?.model);

  if (!mounted) {
    // 改前树（无胶囊）：交互与状态腿不可执行 —— 逐条记 FAIL，读数如实为「未装配」。
    for (const n of ['A2 清单来自引擎', 'A3 不可用项灰显', 'A4 切换落到引擎 override', 'A5 显示值=引擎生效值',
      'B2 运行中文案', 'B3 收尾回空闲', 'B4 状态切换胶囊不位移', 'B5 状态切换气泡不位移',
      'B6 胶囊带不压输入件/发送键/气泡', 'A6 后续请求落在新模型', 'A7 回复后显示值=引擎生效值']) {
      rec(`[${tag}] ${n}`, false, { reason: '胶囊未装配（改前树）' });
    }
    await ctx.close();
    return;
  }

  // ④ 展开清单（点击即向引擎要一次权威清单 ⇒ 桩回答后可逐字比对）
  await page.click('#composer-model-chip');
  await waitFor(page, () => { const m = document.getElementById('composer-model-menu'); return !!m && !m.hidden; }, 6000, 'menu open');
  await page.waitForTimeout(300);
  const menu = await page.evaluate(READ);
  const rows = menu.menu?.rows || [];
  const engineRefs = (engine.lastOptions?.models || []).map(m => m.ref);
  rec(`[${tag}] A2 清单来自引擎（行=清单+跟随项）`, engineRefs.length > 0 && rows.length === engineRefs.length + 1, { rows: rows.map(r => r.ref), engineRefs });
  const disabledRow = rows.find(r => r.ref === 'retired-lab/qwen-vl');
  rec(`[${tag}] A3 不可用项灰显+给原因`, !!disabledRow && disabledRow.disabled === true && /已摘除/.test(disabledRow.text), disabledRow);
  await page.screenshot({ path: join(SHOTS, `${tag}-menu.png`), animations: 'disabled' });

  // ⑤ 切换：选 deepseek-pro ⇒ 引擎收到 setSessionModel，回执后显示引擎 label
  const target = 'irical/deepseek-pro';
  await page.evaluate(ref => {
    const row = [...document.querySelectorAll('#composer-model-menu .composer-model-item')].find(r => r.dataset.ref === ref);
    if (row) row.click();
  }, target);
  await page.waitForTimeout(700);
  const afterSet = await page.evaluate(READ);
  const engineAfterSet = engine.current[SID] || '';
  rec(`[${tag}] A4 切换落到引擎会话 override`, engineAfterSet === target, { engineCurrent: engineAfterSet, sets: engine.sets });
  rec(`[${tag}] A5 显示值=引擎侧生效值`, !!afterSet.chip && afterSet.chip.text === engineLabel(engineAfterSet), { chipText: afterSet.chip?.text, engineLabel: engineLabel(engineAfterSet) });

  // ⑥ 真发一条消息：引擎在收到帧时记录的生效模型必须是新选的 ref
  await page.fill('#input', '胶囊批验证');
  await page.keyboard.press('Enter');
  await waitFor(page, () => (document.getElementById('composer-status-chip')?.dataset.state || '') === 'working', 8000, 'working state');
  const working = await page.evaluate(READ);
  rec(`[${tag}] B2 运行中文案=状态源 working`, working.status?.state === 'working' && working.status?.text === '工作中', { status: working.status, hook: working.hook?.status });
  await page.screenshot({ path: join(SHOTS, `${tag}-working.png`), animations: 'disabled' });

  // ⑦ 收尾回空闲
  await waitFor(page, () => (document.getElementById('composer-status-chip')?.dataset.state || '') === 'idle', 10000, 'idle state');
  const idle2 = await page.evaluate(READ);
  rec(`[${tag}] B3 收尾回到空闲`, idle2.status?.state === 'idle' && idle2.status?.text === '空闲', { status: idle2.status });
  await page.screenshot({ path: join(SHOTS, `${tag}-idle.png`), animations: 'disabled' });

  // ⑧ 布局零位移：运行中 vs 空闲（胶囊 / 气泡矩形差必须为 0）
  const d = (a, b) => (a && b ? { dx: +(b.x - a.x).toFixed(2), dy: +(b.y - a.y).toFixed(2), dw: +(b.w - a.w).toFixed(2), dh: +(b.h - a.h).toFixed(2) } : null);
  const zero = o => !!o && Math.abs(o.dx) <= 0 && Math.abs(o.dy) <= 0 && Math.abs(o.dw) <= 0 && Math.abs(o.dh) <= 0;
  const chipD = d(working.rects?.chip, idle2.rects?.chip);
  const orbD = d(working.rects?.orb, idle2.rects?.orb);
  rec(`[${tag}] B4 状态切换胶囊不位移`, zero(chipD), { delta: chipD, working: working.rects?.chip, idle: idle2.rects?.chip });
  rec(`[${tag}] B5 状态切换气泡不位移`, zero(orbD), { delta: orbD, working: working.rects?.orb, idle: idle2.rects?.orb });

  // ⑨ 不遮挡：胶囊带不得与输入件 / 发送键 / 气泡相交
  const overlap = await page.evaluate(() => {
    const r = sel => { const el = document.querySelector(sel); if (!el) return null; const b = el.getBoundingClientRect(); return { l: b.left, t: b.top, r: b.right, b: b.bottom }; };
    const st = r('#composer-status-chip'), md = r('#composer-model-chip');
    const band = st && md ? { l: Math.min(st.l, md.l), t: Math.min(st.t, md.t), r: Math.max(st.r, md.r), b: Math.max(st.b, md.b) } : null;
    const hit = (a, b) => !!a && !!b && a.l < b.r - 0.5 && b.l < a.r - 0.5 && a.t < b.b - 0.5 && b.t < a.b - 0.5;
    return { band, inputHit: hit(band, r('#input')), sendHit: hit(band, r('#send-btn')), orbHit: hit(band, r('#voice-btn')) };
  });
  rec(`[${tag}] B6 胶囊带不压输入件/发送键/气泡`, !!overlap.band && !overlap.inputHit && !overlap.sendHit && !overlap.orbHit, overlap);

  // ⑩ 「后续请求确实落在新模型」：引擎在消息帧到达时记录的生效模型
  const eff = engine.effectiveAtRequest[engine.effectiveAtRequest.length - 1];
  rec(`[${tag}] A6 后续请求落在新模型（引擎请求时记录）`, eff === target, { effectiveAtRequest: engine.effectiveAtRequest, contents: engine.contents, expected: target });
  rec(`[${tag}] A7 该轮回复后显示值仍=引擎生效值`, idle2.chip?.text === engineLabel(target), { chipText: idle2.chip?.text, engineLabel: engineLabel(target) });

  await ctx.close();
}

const browser = await chromium.launch();
try {
  for (const vp of [
    { name: 'mobile', width: 390, height: 844, scheme: 'light' },
    { name: 'desktop', width: 1440, height: 900, scheme: 'light' },
    { name: 'desktop', width: 1440, height: 900, scheme: 'dark' },
    { name: 'mobile', width: 390, height: 844, scheme: 'dark' },
  ]) {
    try {
      await runViewport(browser, vp);
    } catch (err) {
      rec(`[${vp.name}-${vp.scheme}] 运行异常`, false, { error: String((err && err.message) || err) });
    }
  }
} finally {
  await browser.close();
}

const pass = results.filter(r => r.ok).length;
const fail = results.length - pass;
writeFileSync(OUT, JSON.stringify({ webRoot: process.env.CHATFACE_WEB_ROOT || '(repo)', shots: SHOTS, pass, fail, results }, null, 2));
console.log(`\n== 合计 ${pass} PASS / ${fail} FAIL ==（读数已写入 ${OUT}）`);
process.exit(fail === 0 ? 0 : 1);
