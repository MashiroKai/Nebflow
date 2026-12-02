#!/usr/bin/env node
// tests/bgagent-session-lag.spec.mjs — bg-session-lag 性能与行为验证
// 支持 --mode baseline（只采集基线读数与修前截图）与 --mode verify（全量硬指标断言 + 行为验证 + 修后截图/录像）。

import { mkdirSync, writeFileSync, renameSync, existsSync, rmSync } from 'node:fs';
import { join, isAbsolute } from 'node:path';
import { ROOT, loadPlaywright, launchBrowser, createSession, settle, setWebRoot } from '../scripts/lib/visual-harness.mjs';

const argv = process.argv.slice(2);
const valOf = (f, d = null) => { const i = argv.indexOf(f); return i >= 0 && argv[i + 1] ? argv[i + 1] : d; };
const hasFlag = (f) => argv.includes(f);
const WEB_ROOT = valOf('--web-root', 'src/main/resources/web');
const MODE = valOf('--mode', 'verify'); // baseline | verify
const OUT = valOf('--out', 'D:/stand-tmp/stand-bg-session-lag');
const RECORD_VIDEO = hasFlag('--video');

setWebRoot(isAbsolute(WEB_ROOT) ? WEB_ROOT : join(ROOT, WEB_ROOT));
mkdirSync(OUT, { recursive: true });

const SID_A = 'delegate-nebflow-audit001';
const SID_B = 'delegate-nebflow-audit002';
const ROOT_SID = 'visual-root';
const CLOCK = 1793940000000;

function makeBigLog(lines, prefix) {
  const arr = [];
  for (let i = 1; i <= lines; i++) {
    arr.push(`[2026-12-02 21:${String(i % 60).padStart(2, '0')}:00.123] ${prefix} line=${i} status=OK detail=checking-segment-${i}-payload-hash-${(i * 7919).toString(16)}`);
  }
  return arr.join('\n');
}

function makeBigMarkdown(idx) {
  const paras = [
    `### 分析轮次 #${idx}\n\n这是一个包含较多细节的助手回复，用于验证长 Markdown 渲染与折叠上限。`,
    '```js\nfunction processBatch(items) {\n  return items.filter(Boolean).map((x, i) => ({ id: i, value: x.trim() }));\n}\n```',
  ];
  for (let p = 0; p < 18; p++) {
    paras.push(`- 检查项 ${idx}.${p + 1}：验证队列状态、缓存一致性、DOM 节点回收与滚动位置锚定是否保持稳定（段落索引=${p}，校验码=${(idx * 31 + p).toString(16)}）。`);
  }
  return paras.join('\n\n');
}

function build370Messages(sidPrefix = 'audit') {
  const msgs = [];
  msgs.push({
    type: 'user',
    injected: true,
    source: 'delegate',
    eventType: 'dispatch',
    sender: 'Nebula',
    header: 'DELEGATE · NEBFLOW · TASK',
    timestamp: CLOCK,
    text: `[workspace] D:/stand/stand (${sidPrefix})\n请排查并修复后台会话点击卡顿问题，包含 370 条历史消息与大工具输出夹具。`,
    attachments: [],
  });
  let ts = CLOCK + 1000;
  for (let i = 1; i < 370; i++) {
    ts += 1500;
    const mod = i % 5;
    if (mod === 1) {
      msgs.push({
        type: 'thinking',
        timestamp: ts,
        text: `思考步骤 #${i}：检查历史消息分页、虚拟滚动窗口边界、大工具输出折叠以及主线程长任务分布。`.repeat(3),
      });
    } else if (mod === 2) {
      msgs.push({
        type: 'tool',
        name: 'Bash',
        label: `Bash(check-logs-${i}.sh)`,
        status: 'done',
        timestamp: ts,
        input: JSON.stringify({ command: `cat logs/run-${i}.log | tail -n 250` }),
        content: makeBigLog(250, `RUN-${i}`),
      });
    } else if (mod === 3) {
      msgs.push({
        type: 'tool',
        name: 'Read',
        label: `Read(src/module_${i}.js)`,
        status: 'done',
        timestamp: ts,
        input: JSON.stringify({ file_path: `D:/stand/stand/src/module_${i}.js` }),
        content: makeBigLog(180, `CODE-${i}`),
      });
    } else if (mod === 4) {
      msgs.push({
        type: 'ai',
        timestamp: ts,
        text: i >= 355 ? makeBigMarkdown(i) : `第 ${i} 步已完成：确认模块 ${i} 状态正常，无阻塞错误。\n\n\`\`\`json\n{"step": ${i}, "ok": true}\n\`\`\``,
      });
    } else {
      msgs.push({
        type: 'ai',
        timestamp: ts,
        text: `小结 #${i}：已处理批次 ${Math.floor(i / 5)}，继续下一步检查。`,
      });
    }
  }
  return msgs;
}

const FIXTURE_A = build370Messages('A');
const FIXTURE_B = build370Messages('B').slice(0, 120);

function slicePage(all, limit, beforeIndex, maxBytes) {
  const total = all.length;
  const rawOffset = beforeIndex == null ? Math.max(0, total - limit) : Math.max(0, beforeIndex - limit);
  const actualLimit = beforeIndex == null ? Math.min(limit, total) : Math.min(limit, beforeIndex);
  const rawSlice = all.slice(rawOffset, rawOffset + actualLimit);
  if (maxBytes && maxBytes > 0 && rawSlice.length > 1) {
    let bytes = 0;
    let keepFrom = rawSlice.length - 1;
    for (let i = rawSlice.length - 1; i >= 0; i--) {
      const sz = Buffer.byteLength(JSON.stringify(rawSlice[i]), 'utf8');
      if (i === rawSlice.length - 1 || bytes + sz <= maxBytes) {
        bytes += sz;
        keepFrom = i;
      } else {
        break;
      }
    }
    const finalOffset = rawOffset + keepFrom;
    return {
      messages: rawSlice.slice(keepFrom),
      total,
      offset: finalOffset,
      hasMore: finalOffset > 0,
    };
  }
  return {
    messages: rawSlice,
    total,
    offset: rawOffset,
    hasMore: rawOffset > 0,
  };
}

async function setupSessionAndMeasure(browser, vpCfg) {
  const isMobile = vpCfg.name === 'mobile';
  const sessionOpts = {
    width: vpCfg.width,
    height: vpCfg.height,
    hasTouch: isMobile,
    isMobile,
    colorScheme: 'dark',
    clock: CLOCK + 420_000,
    apiStubs: {
      [`/api/delegates/${SID_A}`]: {
        body: {
          record: {
            id: SID_A, executor: 'claude', project: 'stand', taskId: '99',
            parentSessionId: ROOT_SID, title: '卡顿排查与虚拟滚动验证', createdAt: CLOCK,
            name: 'bg-audit-01', plugins: ['stand-dev'], reportDetail: '',
          },
          live: { status: 'running' }, verdict: null, task: null, childrenCount: 0,
        },
      },
      [`/api/delegates/${SID_B}`]: {
        body: {
          record: {
            id: SID_B, executor: 'claude', project: 'stand', taskId: '100',
            parentSessionId: ROOT_SID, title: '对比会话 B', createdAt: CLOCK,
            name: 'bg-audit-02', plugins: [], reportDetail: '',
          },
          live: { status: 'done' }, verdict: { verdict: 'completed', reason: 'done' }, task: null, childrenCount: 0,
        },
      },
      '/api/agents/bg-audit-01/model': { body: { current: 'Irical/DeepSeek-V4.1-Flash-1017', preferred: 'Irical/DeepSeek-V4.1-Flash-1017' } },
      '/api/agents/bg-audit-02/model': { body: { current: 'Irical/DeepSeek-V4.1-Flash-1017', preferred: 'Irical/DeepSeek-V4.1-Flash-1017' } },
    },
  };

  const wantVideo = RECORD_VIDEO && !isMobile && MODE === 'verify';
  if (wantVideo) {
    sessionOpts.recordVideo = { dir: OUT, size: { width: vpCfg.width, height: vpCfg.height } };
  }

  const s = await createSession(browser, sessionOpts);
  const page = s.page;
  const pageErrors = [];
  page.on('pageerror', (e) => pageErrors.push(String(e)));

  // Enable 4x CPU throttling on mobile
  const cdp = await page.context().newCDPSession(page);
  if (isMobile) {
    await cdp.send('Emulation.setCPUThrottlingRate', { rate: 4 });
  }

  await s.boot({
    sessions: [{ id: ROOT_SID, name: 'Nebula', status: 'idle', updatedAt: CLOCK }],
    activeSessionId: ROOT_SID,
    messages: [{ type: 'user', text: 'root session', timestamp: CLOCK }],
  });
  await s.frame({
    type: 'modelOptions',
    models: ['Irical/DeepSeek-V4.1-Flash-1017'],
  });
  await s.frame({
    type: 'sessionBgAgents',
    sessionId: ROOT_SID,
    agents: [
      { id: SID_A, name: 'bg-audit-01', task: '卡顿排查与虚拟滚动验证', status: 'Processing', startedAt: CLOCK },
      { id: SID_B, name: 'bg-audit-02', task: '对比会话 B', status: 'Done', startedAt: CLOCK },
    ],
  });
  await settle(page, 150);

  // Install LongTask PerformanceObserver + MockWS history responder in page
  await page.evaluate(() => {
    window.__longTasks = [];
    if (typeof PerformanceObserver !== 'undefined') {
      try {
        const obs = new PerformanceObserver((list) => {
          for (const entry of list.getEntries()) {
            window.__longTasks.push({ duration: entry.duration, startTime: entry.startTime, name: entry.name });
          }
        });
        obs.observe({ entryTypes: ['longtask'] });
      } catch (_) {}
    }
    window.__histHandled = 0;
  });

  // Wire host-side WS responder for getHistory
  const wsFrames = [];
  await page.exposeFunction('__hostHandleGetHistory', (frame) => {
    const all = frame.sessionId === SID_B ? FIXTURE_B : FIXTURE_A;
    const limit = Number(frame.limit) > 0 ? Number(frame.limit) : 50;
    const beforeIndex = frame.beforeIndex != null ? Number(frame.beforeIndex) : null;
    const maxBytes = frame.maxBytes != null ? Number(frame.maxBytes) : null;
    const res = slicePage(all, limit, beforeIndex, maxBytes);
    const payload = JSON.stringify({
      type: 'historyPage',
      sessionId: frame.sessionId,
      messages: res.messages,
      total: res.total,
      offset: res.offset,
      hasMore: res.hasMore,
    });
    const bytes = Buffer.byteLength(payload, 'utf8');
    wsFrames.push({
      sessionId: frame.sessionId,
      limit,
      beforeIndex,
      maxBytes,
      returned: res.messages.length,
      offset: res.offset,
      hasMore: res.hasMore,
      bytes,
    });
    return payload;
  });

  await page.evaluate(() => {
    setInterval(async () => {
      const sent = window.__wsSent || [];
      while (window.__histHandled < sent.length) {
        const f = sent[window.__histHandled++];
        if (f && f.type === 'getHistory') {
          const payload = await window.__hostHandleGetHistory(f);
          window.__wsMock.onmessage({ data: payload });
        }
      }
    }, 15);
  });

  // Measure open popup
  const t0 = Date.now();
  if (process.env.DIAG_LT === '1') {
    page.on('console', (m) => { if (m.text().startsWith('DIAG')) console.log(`[${vpCfg.name}] ${m.text()}`); });
    await page.evaluate(() => {
      const origRaf = window.requestAnimationFrame;
      window.requestAnimationFrame = (cb) => origRaf((ts) => {
        const s = performance.now();
        cb(ts);
        const dt = performance.now() - s;
        if (dt > 20) console.log('DIAG_RAF', s.toFixed(1), dt.toFixed(1), cb.toString().slice(0, 140).replace(/\n/g, ' '));
      });
      const origST = window.setTimeout;
      window.setTimeout = (cb, ms, ...args) => origST(() => {
        const s = performance.now();
        if (typeof cb === 'function') cb(...args);
        const dt = performance.now() - s;
        if (dt > 20) console.log('DIAG_ST', s.toFixed(1), ms, dt.toFixed(1), cb.toString().slice(0, 140).replace(/\n/g, ' '));
      }, ms);
    });
  }
  await page.evaluate(async ([sid]) => {
    window.__longTasks = [];
    const m = await import('/js/bgAgentPopup.js');
    m.openStepPopup(sid, 'bg-audit-01', '卡顿排查与虚拟滚动验证');
  }, [SID_A]);

  // Wait until popup is visible and history frames settle
  await page.waitForSelector('.bgagent-overlay .flow-agent-chat .row', { timeout: 15000 });
  // Wait for any backfill or deferred markdown to settle
  let stableWait = 0;
  let lastCount = -1;
  while (stableWait < 6) {
    await page.waitForTimeout(80);
    const cur = wsFrames.length;
    if (cur === lastCount) stableWait++;
    else { lastCount = cur; stableWait = 0; }
  }
  await settle(page, 250);
  const ttiMs = Date.now() - t0;

  const initialMetrics = await page.evaluate(() => {
    const chat = document.querySelector('.bgagent-overlay .flow-agent-chat');
    const chatNodes = chat ? chat.querySelectorAll('*').length : 0;
    const totalNodes = document.querySelectorAll('*').length;
    const rows = chat ? chat.querySelectorAll('.row').length : 0;
    const loadMoreBtn = chat ? chat.querySelector('.bgagent-load-more-btn') : null;
    const historyBar = chat ? chat.querySelector('.bgagent-history-bar') : null;
    const mdExpandBtns = chat ? chat.querySelectorAll('.bgagent-md-expand-btn').length : 0;
    return {
      chatNodes,
      totalNodes,
      rows,
      scrollHeight: chat ? chat.scrollHeight : 0,
      scrollTop: chat ? chat.scrollTop : 0,
      clientHeight: chat ? chat.clientHeight : 0,
      hasLoadMoreBtn: !!loadMoreBtn,
      historyBarText: historyBar ? historyBar.textContent.trim() : '',
      mdExpandBtns,
      longTasks: window.__longTasks.slice(),
    };
  });

  const initialFrames = wsFrames.filter((f) => f.sessionId === SID_A);
  const initialBytes = initialFrames.reduce((acc, f) => acc + f.bytes, 0);

  // Screenshot (zero dev annotations)
  await page.addStyleTag({ content: '.flow-agent-overlay .fa-status-dot{animation:none !important}' });
  const shotPath = join(OUT, `${MODE === 'baseline' ? 'before' : 'after'}-${vpCfg.name}.png`);
  await page.screenshot({ path: shotPath, animations: 'disabled', caret: 'hide', scale: 'css' });

  let interactionMetrics = null;
  if (MODE === 'verify') {
    if (wantVideo) await page.waitForTimeout(2400);
    // 1. Test scroll & click "load older messages"
    const framesBeforeLoadMore = wsFrames.length;
    const clickedLoadMore = await page.evaluate(() => {
      const chat = document.querySelector('.bgagent-overlay .flow-agent-chat');
      if (!chat) return false;
      chat.scrollTop = 0;
      const btn = chat.querySelector('.bgagent-load-more-btn');
      if (btn) { btn.click(); return true; }
      return false;
    });
    await page.waitForTimeout(wantVideo ? 2600 : 350);
    await settle(page, 150);
    const newFramesOnLoadMore = wsFrames.length - framesBeforeLoadMore;
    const afterLoadMore = await page.evaluate(() => {
      const chat = document.querySelector('.bgagent-overlay .flow-agent-chat');
      return {
        chatNodes: chat ? chat.querySelectorAll('*').length : 0,
        rows: chat ? chat.querySelectorAll('.row').length : 0,
        historyBarText: chat?.querySelector('.bgagent-history-bar')?.textContent.trim() || '',
      };
    });

    // 2. Test long tool card expand + "继续展开"
    const toolExpandResult = await page.evaluate(async (slow) => {
      const chat = document.querySelector('.bgagent-overlay .flow-agent-chat');
      const cards = Array.from(chat.querySelectorAll('.tool-card'));
      const bigCard = cards.find((c) => Number(c.dataset.nfToolFoldTotal || 0) >= 150);
      if (!bigCard) return { found: false };
      bigCard.scrollIntoView({ block: 'center' });
      bigCard.click();
      await new Promise((r) => setTimeout(r, slow ? 2200 : 60));
      const body = bigCard.querySelector('.body');
      const moreBtn = body ? body.querySelector('.ds-tool-expand-more') : null;
      const linesBefore = body ? body.textContent.split('\n').length : 0;
      let linesAfter = linesBefore;
      if (moreBtn) {
        moreBtn.click();
        await new Promise((r) => setTimeout(r, slow ? 2200 : 60));
        linesAfter = body.textContent.split('\n').length;
      }
      return { found: true, hasMoreBtn: !!moreBtn, linesBefore, linesAfter };
    }, wantVideo);

    // 3. Test long Markdown expand + "继续展开"
    const mdExpandResult = await page.evaluate(async (slow) => {
      const chat = document.querySelector('.bgagent-overlay .flow-agent-chat');
      // Scroll back to bottom where big markdown rows are
      chat.scrollTop = chat.scrollHeight;
      await new Promise((r) => setTimeout(r, slow ? 1800 : 120));
      const btn = chat.querySelector('.bgagent-md-expand-btn');
      if (!btn) return { found: false };
      const bubble = btn.closest('.row')?.querySelector('.bubble.ai') || btn.closest('.bubble') || btn.parentElement;
      const lenBefore = bubble ? bubble.textContent.length : 0;
      btn.click();
      await new Promise((r) => setTimeout(r, slow ? 2200 : 60));
      const lenAfter = bubble ? bubble.textContent.length : 0;
      return { found: true, lenBefore, lenAfter };
    }, wantVideo);

    // 4. Test switching to session B and back to A
    await page.evaluate(async ([sidB]) => {
      const m = await import('/js/bgAgentPopup.js');
      m.openStepPopup(sidB, 'bg-audit-02', '对比会话 B');
    }, [SID_B]);
    await page.waitForTimeout(wantVideo ? 2600 : 350);
    await settle(page, 120);
    const switchB = await page.evaluate(() => {
      const chat = document.querySelector('.bgagent-overlay .flow-agent-chat');
      return {
        rows: chat ? chat.querySelectorAll('.row').length : 0,
        chatNodes: chat ? chat.querySelectorAll('*').length : 0,
      };
    });

    await page.evaluate(async ([sidA]) => {
      const m = await import('/js/bgAgentPopup.js');
      m.openStepPopup(sidA, 'bg-audit-01', '卡顿排查与虚拟滚动验证');
    }, [SID_A]);
    await page.waitForTimeout(wantVideo ? 3000 : 350);
    await settle(page, 120);
    const switchBackA = await page.evaluate(() => {
      const chat = document.querySelector('.bgagent-overlay .flow-agent-chat');
      return {
        rows: chat ? chat.querySelectorAll('.row').length : 0,
        chatNodes: chat ? chat.querySelectorAll('*').length : 0,
      };
    });

    interactionMetrics = {
      clickedLoadMore,
      newFramesOnLoadMore,
      afterLoadMore,
      toolExpandResult,
      mdExpandResult,
      switchB,
      switchBackA,
    };
  }

  const videoHandle = wantVideo ? page.video() : null;
  await s.close();
  let videoPath = null;
  if (videoHandle) {
    try {
      const rawPath = await videoHandle.path();
      if (rawPath && existsSync(rawPath)) {
        const targetPath = join(OUT, 'after-desktop.webm');
        if (existsSync(targetPath)) rmSync(targetPath, { force: true });
        renameSync(rawPath, targetPath);
        videoPath = targetPath;
      }
    } catch (_) {}
  }
  return {
    viewport: vpCfg.name,
    width: vpCfg.width,
    height: vpCfg.height,
    cpuThrottling: isMobile ? 4 : 1,
    ttiMs,
    wsRequestCount: initialFrames.length,
    wsBytes: initialBytes,
    chatNodes: initialMetrics.chatNodes,
    totalNodes: initialMetrics.totalNodes,
    renderedRows: initialMetrics.rows,
    longTaskCount: initialMetrics.longTasks.length,
    longTasks: initialMetrics.longTasks,
    hasLoadMoreBtn: initialMetrics.hasLoadMoreBtn,
    historyBarText: initialMetrics.historyBarText,
    shotPath,
    videoPath,
    pageErrors,
    interactionMetrics,
  };
}

async function main() {
  const { mod: pw } = loadPlaywright();
  const { browser, label } = await launchBrowser(pw);
  console.log(`[bgagent-session-lag] mode=${MODE} browser=${label} webRoot=${WEB_ROOT}`);
  const results = [];
  for (const vp of [
    { name: 'desktop', width: 1280, height: 800 },
    { name: 'mobile', width: 390, height: 844 },
  ]) {
    const r = await setupSessionAndMeasure(browser, vp);
    results.push(r);
    console.log(
      `[${r.viewport} ${r.width}x${r.height} cpu=${r.cpuThrottling}x] ` +
      `tti=${r.ttiMs}ms wsReqs=${r.wsRequestCount} wsBytes=${r.wsBytes} ` +
      `chatNodes=${r.chatNodes} totalNodes=${r.totalNodes} rows=${r.renderedRows} ` +
      `longTasks=${r.longTaskCount} errors=${r.pageErrors.length}`
    );
  }
  await browser.close();

  const outJson = join(OUT, `${MODE}-metrics.json`);
  writeFileSync(outJson, JSON.stringify({ mode: MODE, results }, null, 2));
  console.log(`Saved metrics -> ${outJson}`);

  if (MODE === 'verify') {
    const failures = [];
    for (const r of results) {
      if (r.wsRequestCount !== 1) failures.push(`${r.viewport}: wsRequestCount=${r.wsRequestCount} !== 1`);
      if (r.wsBytes >= 300 * 1024) failures.push(`${r.viewport}: wsBytes=${r.wsBytes} >= 307200`);
      if (r.chatNodes >= 1500) failures.push(`${r.viewport}: chatNodes=${r.chatNodes} >= 1500`);
      if (r.longTaskCount > 0) failures.push(`${r.viewport}: longTaskCount=${r.longTaskCount} > 0`);
      if (r.pageErrors.length > 0) failures.push(`${r.viewport}: pageErrors=${r.pageErrors.length}`);
      if (!r.hasLoadMoreBtn) failures.push(`${r.viewport}: missing .bgagent-load-more-btn`);
      const im = r.interactionMetrics;
      if (!im || !im.clickedLoadMore || im.newFramesOnLoadMore !== 1) {
        failures.push(`${r.viewport}: loadMore did not trigger exactly 1 getHistory frame`);
      }
      if (im && im.afterLoadMore.chatNodes >= 1500) {
        failures.push(`${r.viewport}: chatNodes after loadMore=${im.afterLoadMore.chatNodes} >= 1500`);
      }
      if (im && im.switchBackA.chatNodes >= 1500) {
        failures.push(`${r.viewport}: chatNodes after switchBack=${im.switchBackA.chatNodes} >= 1500`);
      }
    }
    if (failures.length > 0) {
      console.error('FAILURES:\n  ' + failures.join('\n  '));
      process.exit(1);
    }
    console.log('ALL HARD METRICS PASSED!');
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
