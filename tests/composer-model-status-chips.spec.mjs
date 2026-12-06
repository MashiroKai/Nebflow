#!/usr/bin/env node
// composer-model-status-chips.spec.mjs — 主输入条胶囊批判据
// （作者令 2026-12-06 09:22；设计修订同日 14:58：模型胶囊移到发送键下方、只写模型名、
//  两级选择 provider→model、思考强度彩虹拖动条、列表文字极简）。
//
// 判据（先红后绿）：
//   A 模型胶囊：显示值 = 引擎侧**实际生效**值，且**只含模型名**（不含 provider 段）；
//     清单来自引擎 modelOptions 帧；**两级选择**（先服务商、再模型）存在且可用；
//     列表项文本 ≤ 申报上限（32 字符）且无 description 长句；切换一次后**下一条真实
//     用户消息到达引擎时**引擎记录的生效模型 = 新选的 ref（服务端状态 + 回复帧回显）。
//   T 思考强度拖动条：位置来自引擎 serverConfig 回执值；拖动后 WS `setThinking` 携带
//     对应 effort（引擎侧生效值随之变化），且该值在下一条请求到达时仍在效（引擎请求
//     时读数）；彩虹渐变每档对底 ≥3:1（浅/深两档）。
//   B 状态胶囊：会话运行中（sessionBusy{busy:true}）与空闲（done 收尾）两态文案与该
//     状态源一致；两态之间胶囊与语音气泡矩形差 = 0；不得压住输入件/发送键/气泡。
//   P 位次：模型胶囊落在**发送键下方**（右缘对齐、纵向在发送键之下）——修订 ①。
//   C 对比度：胶囊文案浅/深两档 ≥4.5（AA 小字）。
//   D 视口：手机 390×844 与桌面 1440×900 各一遍，浅/深两档。
//
// 用法：
//   node tests/composer-model-status-chips.spec.mjs [--web-root <dir>] [--shots <dir>] [--out <json>]
//     --web-root 指「改前树」导出目录 ⇒ 同一判据在改前树上跑出红读数（对照腿）；
//     --shots 截图落盘目录；--out 读数 JSON。退出码 0 = 全 PASS，1 = 有 FAIL。
//
// 🔴 诚实申报：没有真后端 —— 载体是「真实浏览器 + 真实模块图 + 真实 CSS + WS 帧桩」。
//   「引擎侧生效值」= 桩在收到帧时记录的引擎状态（与前端显示逐条比对），不是硬编常量；
//   帧形逐字取自真实实现：modelOptions/setSessionModel 见
//   src/main/scala/nebflow/gateway/WsConfigHandlers.scala:436-520，setThinking 见
//   同文件 :86-137（全局层），回执 serverConfig.thinking 见 js/main.js:3211-3214。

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

/** 列表项可见文本申报上限（字符数）——作者 2026-12-06 14:58 ⑤「文字简约」。 */
const ITEM_TEXT_MAX = 32;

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
  thinking: /** @type {{enabled?: boolean, effort?: string}|null} */ (null),
  thinkingSets: /** @type {any[]} */ ([]),
  thinkingAtRequest: /** @type {string[]} */ ([]),
  thinkingBudgetAtRequest: /** @type {number[]} */ ([]),
  contents: /** @type {string[]} */ ([]),
  replyDelay: 900,
};

function engineLabel(ref) {
  const hit = (engine.lastOptions?.models || []).find(m => m.ref === ref);
  return hit ? hit.label : '';
}
const modelName = ref => String(ref || '').includes('/') ? String(ref).slice(String(ref).indexOf('/') + 1) : String(ref || '');

/** 接管 WS：引擎面（模型/思考强度/消息受理）+ 应用必需的基础帧。 */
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
  if (m.type === 'setThinking') {
    // 引擎全局思考层（WsConfigHandlers.scala:86-137）：落配置 + 广播 serverConfig 回执。
    engine.thinkingSets.push(m.thinking || null);
    engine.thinking = m.thinking || null;
    ws.send(JSON.stringify({ type: 'serverConfig', thinking: engine.thinking }));
    return;
  }
  // typeless 用户消息帧（js/input.js buildFrame：{content, sessionId, clientMessageId, …}）
  if (m.sessionId && m.content !== undefined && !m.type) {
    const effective = engine.current[m.sessionId] || '';
    engine.contents.push(m.content);
    engine.effectiveAtRequest.push(effective);
    engine.thinkingAtRequest.push((engine.thinking && engine.thinking.effort) || '');
    engine.thinkingBudgetAtRequest.push(Number((engine.thinking && engine.thinking.budgetTokens) || 0));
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

// ── 页内读数 ───────────────────────────────────────────────────────────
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
  think: (() => {
    const el = document.getElementById('composer-think-slider');
    return el ? { value: /** @type {HTMLInputElement} */ (el).value, level: el.dataset.level || '', label: el.getAttribute('aria-valuetext') || '' } : null;
  })(),
  hook: typeof window.__composerCapsules === 'function' ? window.__composerCapsules() : null,
  menu: (() => {
    const el = document.getElementById('composer-model-menu');
    if (!el) return null;
    return {
      hidden: el.hidden,
      level: el.querySelector('.composer-model-back') ? 'models' : 'providers',
      rows: [...el.querySelectorAll('.composer-model-item')].map(r => ({
        ref: r.dataset.ref || '', text: (r.textContent || '').trim(), disabled: r.disabled === true,
      })),
      hasDesc: !!el.querySelector('.composer-model-item-desc'),
    };
  })(),
  rects: (() => {
    const r = sel => {
      const el = document.querySelector(sel);
      if (!el) return null;
      const b = el.getBoundingClientRect();
      return { x: +b.left.toFixed(2), y: +b.top.toFixed(2), w: +b.width.toFixed(2), h: +b.height.toFixed(2), right: +b.right.toFixed(2), bottom: +b.bottom.toFixed(2) };
    };
    return { chip: r('#composer-status-chip'), model: r('#composer-model-chip'), think: r('#composer-think-slider'), orb: r('#voice-btn'), input: r('#input'), send: r('#send-btn'), bar: r('#input-bar') };
  })(),
  contrast: (() => {
    const parse = s => {
      const m = String(s || '').match(/rgba?\(([^)]+)\)/);
      if (!m) return null;
      const p = m[1].split(/[\s,/]+/).filter(Boolean).map(Number);
      return { r: p[0], g: p[1], b: p[2], a: p.length > 3 ? p[3] : 1 };
    };
    const hex = h => {
      const t = String(h || '').trim().replace('#', '');
      const n = t.length === 3 ? t.split('').map(c => c + c).join('') : t;
      if (n.length !== 6) return null;
      return { r: parseInt(n.slice(0, 2), 16), g: parseInt(n.slice(2, 4), 16), b: parseInt(n.slice(4, 6), 16), a: 1 };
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
    const over = (top, below) => ({ r: top.r * top.a + below.r * (1 - top.a), g: top.g * top.a + below.g * (1 - top.a), b: top.b * top.a + below.b * (1 - top.a), a: 1 });
    const lum = c => {
      const f = v => { const s = v / 255; return s <= 0.03928 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4); };
      return 0.2126 * f(c.r) + 0.7152 * f(c.g) + 0.0722 * f(c.b);
    };
    const ratio = (a, b) => { const x = lum(a), y = lum(b); return +((Math.max(x, y) + 0.05) / (Math.min(x, y) + 0.05)).toFixed(2); };
    const backdrop = el => {
      const dark = matchMedia('(prefers-color-scheme: dark)').matches || document.documentElement.dataset.theme === 'dark';
      let bg = dark ? { r: 18, g: 18, b: 20, a: 1 } : { r: 250, g: 250, b: 252, a: 1 };
      const layers = bgChain(el);
      for (let i = layers.length - 1; i >= 0; i--) bg = over(layers[i], bg);
      return bg;
    };
    const measure = sel => {
      const el = document.querySelector(sel);
      if (!el) return null;
      const fg = parse(getComputedStyle(el).color);
      if (!fg) return null;
      const bg = backdrop(el);
      return { fg: `rgb(${Math.round(fg.r)},${Math.round(fg.g)},${Math.round(fg.b)})`, bg: `rgb(${Math.round(bg.r)},${Math.round(bg.g)},${Math.round(bg.b)})`, ratio: ratio(fg, bg) };
    };
    // 彩虹档位可读性：渐变 token 的每个色标 vs 输入条底（图形对比 AA ≥3:1）。
    const rainbow = (() => {
      const raw = getComputedStyle(document.documentElement).getPropertyValue('--nf-think-rainbow');
      const stops = [...String(raw).matchAll(/#[0-9a-fA-F]{3,8}/g)].map(m => hex(m[0])).filter(Boolean);
      const bar = document.getElementById('input-bar');
      if (!stops.length || !bar) return null;
      const bg = backdrop(bar);
      return { count: stops.length, min: Math.min(...stops.map(c => ratio(c, bg))), stops: stops.map(c => `rgb(${c.r},${c.g},${c.b})`) };
    })();
    return { status: measure('#composer-status-text'), model: measure('#composer-model-chip'), rainbow };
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
  // 每个视口都是**独立引擎会话**：桩的引擎态必须清空，否则上一视口写入的
  // sessionModelOverrides / 思考档位会串味到本视口的首屏读数（A1/T1 假红）。
  delete engine.current[SID];
  engine.thinking = { enabled: true, effort: 'low' };
  engine.sets.length = 0;
  engine.thinkingSets.length = 0;
  engine.effectiveAtRequest.length = 0;
  engine.thinkingAtRequest.length = 0;
  engine.thinkingBudgetAtRequest.length = 0;
  engine.contents.length = 0;
  const ctx = await browser.newContext({ viewport: { width, height }, colorScheme: scheme, hasTouch: width < 700 });
  const page = await ctx.newPage();
  let ws = null;
  await bootChat(page, { onWsRoute: r => { ws = r; } });
  ws.onMessage(raw => serve(ws, raw));
  // 配置面（provider disabled ⇒ 停用标记）+ 引擎侧思考层回执（serverConfig.thinking）。
  ws.send(JSON.stringify({ type: 'configData', config: CONFIG_JSON, configured: true, onboarding: 'done', models: [], defaults: {} }));
  ws.send(JSON.stringify({ type: 'serverConfig', thinking: { enabled: true, effort: 'low' } }));
  engine.thinking = { enabled: true, effort: 'low' };

  const mounted = await waitFor(page, () => !!document.getElementById('composer-model-chip'), 15000, 'capsule mount').then(() => true).catch(() => false);
  await page.waitForTimeout(1200);

  const boot = await page.evaluate(READ);
  rec(`[${tag}] A1 首屏模型胶囊=跟随配置（只模型名/无 provider）`,
    !!boot.chip && boot.chip.source === 'follow' && !/\//.test(boot.chip.text) && !/irical|retired-lab/.test(boot.chip.text),
    { chip: boot.chip });
  rec(`[${tag}] T1 拖动条位置=引擎侧思考层回执值（low→档位1）`,
    !!boot.think && boot.think.value === '1' && boot.think.level === 'low' && boot.hook?.think?.effort === 'low',
    { slider: boot.think, hook: boot.hook?.think });
  rec(`[${tag}] B1 空闲态文案=状态源 idle`, !!boot.status && boot.status.state === 'idle' && boot.status.text === '空闲', { status: boot.status });
  rec(`[${tag}] C1 状态胶囊对比度≥4.5`, !!boot.contrast?.status && boot.contrast.status.ratio >= 4.5, boot.contrast?.status);
  rec(`[${tag}] C2 模型胶囊对比度≥4.5`, !!boot.contrast?.model && boot.contrast.model.ratio >= 4.5, boot.contrast?.model);
  rec(`[${tag}] C3 彩虹渐变每档对底≥3:1（浅/深同判）`,
    !!boot.contrast?.rainbow && boot.contrast.rainbow.count === 5 && boot.contrast.rainbow.min >= 3,
    boot.contrast?.rainbow);
  rec(`[${tag}] P1 模型胶囊位于发送键下方（右缘对齐且纵向在发送键之下）`,
    !!boot.rects?.model && !!boot.rects?.send
      && Math.abs(boot.rects.model.right - boot.rects.send.right) <= 6
      && boot.rects.model.y >= boot.rects.send.bottom - 0.5,
    { model: boot.rects?.model, send: boot.rects?.send });

  if (!mounted) {
    for (const n of ['A2 一级=服务商列表', 'A3 二级=该服务商模型（文本≤32/无长句）', 'A4 切换落到引擎 override',
      'A5 显示值=引擎生效值的模型名', 'T2 拖动写引擎 setThinking', 'T3 引擎回执改变滑块位置',
      'B2 运行中文案', 'B3 收尾回空闲', 'B4 状态切换胶囊不位移', 'B5 状态切换气泡不位移',
      'B6 胶囊带不压输入件/发送键/气泡', 'A6 后续请求落在新模型', 'A7 回复后显示值=引擎生效值',
      'T4 请求时思考档位在效']) {
      rec(`[${tag}] ${n}`, false, { reason: '胶囊未装配（改前树）' });
    }
    await ctx.close();
    return;
  }

  // ① 一级：服务商（provider 只在这里出现）
  await page.click('#composer-model-chip');
  await waitFor(page, () => { const m = document.getElementById('composer-model-menu'); return !!m && !m.hidden; }, 6000, 'menu open');
  await page.waitForTimeout(300);
  const lvl1 = await page.evaluate(READ);
  const providers = [...new Set((engine.lastOptions?.models || []).map(m => String(m.ref).split('/')[0]))];
  rec(`[${tag}] A2 一级=服务商列表（跟随配置 + ${providers.length} 家）`,
    lvl1.menu?.level === 'providers' && (lvl1.menu?.rows?.length || 0) === providers.length + 1
      && providers.every(p => (lvl1.menu?.rows || []).some(r => r.ref === p)),
    { menu: lvl1.menu, providers });
  await page.screenshot({ path: join(SHOTS, `${tag}-menu-l1.png`), animations: 'disabled' });

  // ② 二级：该服务商下的模型（只模型名 + 极短标记；无长句）
  await page.evaluate(pid => {
    const row = [...document.querySelectorAll('#composer-model-menu .composer-model-item')].find(r => r.dataset.ref === pid);
    if (row) /** @type {HTMLElement} */ (row).click();
  }, 'irical');
  await page.waitForTimeout(250);
  const lvl2 = await page.evaluate(READ);
  const rows2 = lvl2.menu?.rows || [];
  const maxLen = Math.max(0, ...rows2.map(r => r.text.length));
  rec(`[${tag}] A3 二级=该服务商模型（${rows2.length} 项 · 文本≤${ITEM_TEXT_MAX} · 无 provider/长句）`,
    lvl2.menu?.level === 'models' && rows2.length === 2 && maxLen <= ITEM_TEXT_MAX
      && lvl2.menu?.hasDesc === false && rows2.every(r => !r.text.includes('irical') && !r.text.includes('/')),
    { menu: lvl2.menu, maxLen });
  await page.screenshot({ path: join(SHOTS, `${tag}-menu-l2.png`), animations: 'disabled' });

  // ③ 选模型 ⇒ 引擎 override
  const target = 'irical/deepseek-pro';
  await page.evaluate(ref => {
    const row = [...document.querySelectorAll('#composer-model-menu .composer-model-item')].find(r => r.dataset.ref === ref);
    if (row) /** @type {HTMLElement} */ (row).click();
  }, target);
  // 等**引擎回执驱动的显示态**落定（dataset.modelSource 从 follow 变 session-override），
  // 不靠固定 sleep：首屏 JS 冷启动时 700ms 不足会假红（真机读数 1 次）。
  await waitFor(page, () => (document.getElementById('composer-model-chip')?.dataset?.modelSource || '') === 'session-override', 8000, 'chip=override').catch(() => {});
  const afterSet = await page.evaluate(READ);
  rec(`[${tag}] A4 切换落到引擎会话 override`, (engine.current[SID] || '') === target, { engineCurrent: engine.current[SID] || '', sets: engine.sets });
  rec(`[${tag}] A5 显示值=引擎生效值的模型名`, afterSet.chip?.text === modelName(target) && !afterSet.chip.text.includes('/'),
    { chipText: afterSet.chip?.text, expected: modelName(target), engineLabel: engineLabel(target) });

  // ④ 拖动条：拖到最高档 ⇒ 引擎收到 setThinking{effort:max}；回执改位置
  await page.evaluate(() => {
    const el = document.getElementById('composer-think-slider');
    if (!el) return; // 改前树没有拖动条：留空读数，由 T1/T2/T3 判红（不让整轮抛异常）
    el.value = '4';
    el.dispatchEvent(new Event('input', { bubbles: true }));
    el.dispatchEvent(new Event('change', { bubbles: true }));
  });
  // 等引擎回执落进前端读面（state.thinkingMode ⇒ 钩子 effort=max），再把 DOM 值**故意改错**，
  // 看它是否被回执驱动的 render 改回来 —— 位置只能来自引擎回执，不可能是拖拽自答。
  await waitFor(page, () => {
    if (!document.getElementById('composer-think-slider')) return true; // 改前树：无条可等
    return (window.__composerCapsules?.().think?.effort || '') === 'max';
  }, 8000, 'thinking receipt=frontend state').catch(() => {});
  const receiptLanded = await page.evaluate(() => (window.__composerCapsules?.().think || null));
  await page.evaluate(() => { const el = document.getElementById('composer-think-slider'); if (el) el.value = '0'; });
  const tampered = await page.evaluate(() => document.getElementById('composer-think-slider')?.value ?? '');
  await waitFor(page, () => (document.getElementById('composer-think-slider')?.value || '') === '4', 5000, 'slider restored from receipt').catch(() => {});
  const afterThink = await page.evaluate(READ);
  rec(`[${tag}] T2 拖动写引擎 setThinking（引擎侧生效值）`,
    (engine.thinking && engine.thinking.effort) === 'max' && (engine.thinkingSets.at(-1) || {}).effort === 'max',
    { engineThinking: engine.thinking, sets: engine.thinkingSets });
  rec(`[${tag}] T3 位置来自引擎回执（非本地自答：篡改 DOM 后被回执改回）`,
    afterThink.think?.level === 'max' && afterThink.think?.value === '4' && afterThink.hook?.think?.effort === 'max'
      && tampered === '0' && (receiptLanded?.effort || '') === 'max',
    { slider: afterThink.think, hook: afterThink.hook?.think, tamperedTo: tampered, receiptLanded });

  // ⑤ 真发一条消息：引擎在收到帧时记录的生效模型 + 思考档位
  await page.fill('#input', '胶囊批验证');
  await page.keyboard.press('Enter');
  await waitFor(page, () => (document.getElementById('composer-status-chip')?.dataset.state || '') === 'working', 8000, 'working state');
  const working = await page.evaluate(READ);
  rec(`[${tag}] B2 运行中文案=状态源 working`, working.status?.state === 'working' && working.status?.text === '工作中',
    { status: working.status, hook: working.hook?.status });
  await page.screenshot({ path: join(SHOTS, `${tag}-working.png`), animations: 'disabled' });

  await waitFor(page, () => (document.getElementById('composer-status-chip')?.dataset.state || '') === 'idle', 10000, 'idle state');
  const idle2 = await page.evaluate(READ);
  rec(`[${tag}] B3 收尾回到空闲`, idle2.status?.state === 'idle' && idle2.status?.text === '空闲', { status: idle2.status });
  await page.screenshot({ path: join(SHOTS, `${tag}-idle.png`), animations: 'disabled' });

  const d = (a, b) => (a && b ? { dx: +(b.x - a.x).toFixed(2), dy: +(b.y - a.y).toFixed(2), dw: +(b.w - a.w).toFixed(2), dh: +(b.h - a.h).toFixed(2) } : null);
  const zero = o => !!o && Math.abs(o.dx) <= 0 && Math.abs(o.dy) <= 0 && Math.abs(o.dw) <= 0 && Math.abs(o.dh) <= 0;
  const chipD = d(working.rects?.chip, idle2.rects?.chip);
  const orbD = d(working.rects?.orb, idle2.rects?.orb);
  rec(`[${tag}] B4 状态切换胶囊不位移`, zero(chipD), { delta: chipD, working: working.rects?.chip, idle: idle2.rects?.chip });
  rec(`[${tag}] B5 状态切换气泡不位移`, zero(orbD), { delta: orbD });

  const overlap = await page.evaluate(() => {
    const r = sel => { const el = document.querySelector(sel); if (!el) return null; const b = el.getBoundingClientRect(); return { l: b.left, t: b.top, r: b.right, b: b.bottom }; };
    const parts = ['#composer-status-chip', '#composer-think-slider', '#composer-model-chip'].map(r).filter(Boolean);
    const band = parts.length ? { l: Math.min(...parts.map(p => p.l)), t: Math.min(...parts.map(p => p.t)), r: Math.max(...parts.map(p => p.r)), b: Math.max(...parts.map(p => p.b)) } : null;
    const hit = (a, b) => !!a && !!b && a.l < b.r - 0.5 && b.l < a.r - 0.5 && a.t < b.b - 0.5 && b.t < a.b - 0.5;
    return { band, inputHit: hit(band, r('#input')), sendHit: hit(band, r('#send-btn')), orbHit: hit(band, r('#voice-btn')) };
  });
  rec(`[${tag}] B6 胶囊带不压输入件/发送键/气泡`, !!overlap.band && !overlap.inputHit && !overlap.sendHit && !overlap.orbHit, overlap);

  const eff = engine.effectiveAtRequest[engine.effectiveAtRequest.length - 1];
  const effThink = engine.thinkingAtRequest[engine.thinkingAtRequest.length - 1];
  const effBudget = engine.thinkingBudgetAtRequest[engine.thinkingBudgetAtRequest.length - 1];
  rec(`[${tag}] A6 后续请求落在新模型（引擎请求时记录）`, eff === target, { effectiveAtRequest: engine.effectiveAtRequest, expected: target });
  rec(`[${tag}] A7 回复后显示值仍=引擎生效值`, idle2.chip?.text === modelName(target), { chipText: idle2.chip?.text, expected: modelName(target) });
  rec(`[${tag}] T4 请求时思考档位在效（引擎请求时读数：档位 + 预算 token）`,
    effThink === 'max' && effBudget === 65536,
    { thinkingAtRequest: engine.thinkingAtRequest, budgetAtRequest: engine.thinkingBudgetAtRequest, expected: 'max / 65536' });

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
writeFileSync(OUT, JSON.stringify({ webRoot: process.env.CHATFACE_WEB_ROOT || '(repo)', itemTextMax: ITEM_TEXT_MAX, shots: SHOTS, pass, fail, results }, null, 2));
console.log(`\n== 合计 ${pass} PASS / ${fail} FAIL ==（读数已写入 ${OUT}）`);
process.exit(fail === 0 ? 0 : 1);
