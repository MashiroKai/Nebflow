#!/usr/bin/env node
// tests/bgagent-open-jank-reconnect.spec.mjs — Regression & perf verification for opening long bg-agent sessions

import { mkdirSync, writeFileSync } from 'node:fs';
import { join, isAbsolute, resolve } from 'node:path';
import { ROOT, loadPlaywright, launchBrowser, createSession, settle, setWebRoot } from '../scripts/lib/visual-harness.mjs';

const argv = process.argv.slice(2);
const valOf = (f, d = null) => { const i = argv.indexOf(f); return i >= 0 && argv[i + 1] ? argv[i + 1] : d; };
const WEB_ROOT = valOf('--web-root', 'src/main/resources/web');
const DEFAULT_OUT = ROOT.replace(/\\/g, '/').includes('/.stand/worktrees/')
  ? resolve(ROOT, '../../tmp/bg-agent-session-open-jank-reconnect-20261210/evidence')
  : join(ROOT, '.stand/tmp/bg-agent-session-open-jank-reconnect-20261210/evidence');
const OUT = valOf('--out', DEFAULT_OUT);

setWebRoot(isAbsolute(WEB_ROOT) ? WEB_ROOT : join(ROOT, WEB_ROOT));
mkdirSync(OUT, { recursive: true });

const SID_HEAVY = 'delegate-nebflow-heavy01';
const ROOT_SID = 'visual-root';
const CLOCK = 1796980000000;

function make55KbLog(seed) {
  const lines = [];
  const line = `[2026-12-10 18:10:00.123] [worker-${seed}] INFO checking-segment payload-digest=abcdef0123456789abcdef0123456789 status=OK detail=verified-chunk-boundary\n`;
  const count = Math.ceil((55 * 1024) / line.length);
  for (let i = 0; i < count; i++) lines.push(`#${i} ${line}`);
  return lines.join('');
}

function makeLongMarkdown(idx) {
  const blocks = [
    `### 阶段分析报告 #${idx}\n\n已完成后台智能体会话全链路排查，包含长日志输出、Markdown 渲染分片与虚拟滚动窗口验证。`,
    '```js\nexport function sliceHistoryTail(items, maxRows) {\n  return items.slice(Math.max(0, items.length - maxRows));\n}\n```',
  ];
  for (let p = 0; p < 16; p++) {
    blocks.push(`- 校验条目 ${idx}.${p + 1}：主线程长任务受控、WS 心跳零误判、分页窗口稳定（checksum=${(idx * 97 + p).toString(16)}）。`);
  }
  return blocks.join('\n\n');
}

function buildHeavy220Messages() {
  const msgs = [
    {
      type: 'user',
      injected: true,
      source: 'delegate',
      eventType: 'dispatch',
      sender: 'Nebula',
      header: 'DELEGATE · STAND · TASK',
      timestamp: CLOCK,
      text: '[workspace] D:/stand/stand\n请排查并根治「点进后台智能体会话页面卡顿甚至触发 WS 重连」问题（220+ 条消息、多条 55KB+ 工具输出夹具）。',
      attachments: [],
    },
  ];
  let ts = CLOCK + 1000;
  for (let i = 1; i < 220; i++) {
    ts += 1200;
    const mod = i % 5;
    if (mod === 1) {
      msgs.push({
        type: 'thinking',
        timestamp: ts,
        text: `推理步骤 #${i}：核对 historyPage 分页字节上界、工具卡片折叠预计算与虚拟列表窗口高度。`.repeat(4),
      });
    } else if (mod === 2) {
      msgs.push({
        type: 'tool',
        name: 'Bash',
        label: `Bash(audit-chunk-${i}.sh)`,
        status: 'done',
        timestamp: ts,
        input: JSON.stringify({ command: `cat logs/worker-${i}.log` }),
        // Include multiple 55KB+ tool outputs in the tail and throughout history
        content: i >= 195 || i % 25 === 2 ? make55KbLog(i) : `run-${i} ok (${i} items)`,
      });
    } else if (mod === 3) {
      msgs.push({
        type: 'tool',
        name: 'Read',
        label: `Read(src/main/resources/web/js/bgAgentPopup.js)`,
        status: 'done',
        timestamp: ts,
        input: JSON.stringify({ file_path: 'D:/stand/stand/src/main/resources/web/js/bgAgentPopup.js' }),
        content: i >= 200 ? make55KbLog(i + 1000) : `read-${i} lines=120 ok`,
      });
    } else if (mod === 4) {
      msgs.push({
        type: 'ai',
        timestamp: ts,
        text: i >= 204 ? makeLongMarkdown(i) : `第 ${i} 步已完成：确认模块状态正常。\n\n\`\`\`json\n{"step": ${i}, "ok": true}\n\`\`\``,
      });
    } else {
      msgs.push({
        type: 'ai',
        timestamp: ts,
        text: `阶段小结 #${i}：已完成当前批次检查。`,
      });
    }
  }
  return msgs;
}

const FIXTURE = buildHeavy220Messages();

function slicePageWithWsCap(all, limit, beforeIndex, maxBytes) {
  const total = all.length;
  const rawOffset = beforeIndex == null ? Math.max(0, total - limit) : Math.max(0, beforeIndex - limit);
  const actualLimit = beforeIndex == null ? Math.min(limit, total) : Math.min(limit, beforeIndex);
  let slice = all.slice(rawOffset, rawOffset + actualLimit);
  let finalOffset = rawOffset;
  if (maxBytes && maxBytes > 0 && slice.length > 0) {
    let bytes = 0;
    let keepFrom = slice.length - 1;
    for (let i = slice.length - 1; i >= 0; i--) {
      const sz = Buffer.byteLength(JSON.stringify(slice[i]), 'utf8');
      if (i === slice.length - 1 || bytes + sz <= maxBytes) {
        bytes += sz;
        keepFrom = i;
      } else {
        break;
      }
    }
    finalOffset = rawOffset + keepFrom;
    slice = slice.slice(keepFrom);
    // Simulate backend compactOversizedMessageJson when single message > maxBytes
    slice = slice.map((m) => {
      if (m.content && Buffer.byteLength(m.content, 'utf8') > maxBytes) {
        return { ...m, content: m.content.slice(0, Math.floor(maxBytes * 0.75)) + '\n… [truncated for WebSocket frame size]' };
      }
      return m;
    });
  }
  return {
    messages: slice,
    total,
    offset: finalOffset,
    hasMore: finalOffset > 0,
  };
}

async function runViewport(browser, vpCfg) {
  const isMobile = vpCfg.name === 'mobile';
  const sessionOpts = {
    width: vpCfg.width,
    height: vpCfg.height,
    hasTouch: isMobile,
    isMobile,
    colorScheme: vpCfg.colorScheme,
    clock: CLOCK + 300_000,
    apiStubs: {
      [`/api/delegates/${SID_HEAVY}`]: {
        body: {
          record: {
            id: SID_HEAVY, executor: 'claude', project: 'stand', taskId: '2026',
            parentSessionId: ROOT_SID, title: '长会话卡顿与零重连压测', createdAt: CLOCK,
            name: 'bg-heavy-audit', plugins: ['stand-dev'], reportDetail: '',
          },
          live: { status: 'running' }, verdict: null, task: null, childrenCount: 0,
        },
      },
      '/api/agents/bg-heavy-audit/model': {
        body: { current: 'IricalGemini/gemini-4-hydrogen', preferred: 'IricalGemini/gemini-4-hydrogen' },
      },
      [`/api/subagent-tasks/${ROOT_SID}`]: {
        body: {
          tasks: [{
            taskId: SID_HEAVY,
            rootSessionId: ROOT_SID,
            agentName: 'bg-heavy-audit',
            description: '长会话卡顿与零重连压测',
            status: 'running',
            executionStatus: 'running',
            spawnedAt: CLOCK,
          }],
        },
      },
    },
  };

  const s = await createSession(browser, sessionOpts);
  const page = s.page;
  const pageErrors = [];
  page.on('pageerror', (e) => pageErrors.push(String(e)));
  page.on('console', (m) => { if (m.text().startsWith('DIAG_')) console.log(`[${vpCfg.name}] ${m.text()}`); });

  const cdp = await page.context().newCDPSession(page);
  if (isMobile) {
    await cdp.send('Emulation.setCPUThrottlingRate', { rate: 4 });
  }

  // Track WS reconnects & closes & ping/pong in page
  await page.addInitScript(() => {
    window.__wsInstanceCount = 0;
    window.__wsCloseCount = 0;
    const OrigWS = window.WebSocket;
    class TrackedWS extends OrigWS {
      constructor(u) {
        super(u);
        window.__wsInstanceCount++;
      }
      close(...args) {
        window.__wsCloseCount++;
        return super.close(...args);
      }
    }
    Object.defineProperty(window, 'WebSocket', { value: TrackedWS });
  });

  await s.boot({
    sessions: [{ id: ROOT_SID, name: 'Nebula', status: 'idle', updatedAt: CLOCK }],
    activeSessionId: ROOT_SID,
    messages: [{ type: 'user', text: '请排查后台智能体会话卡顿与重连', timestamp: CLOCK }],
  });
  await s.frame({ type: 'modelOptions', models: ['IricalGemini/gemini-4-hydrogen'] });
  await s.frame({
    type: 'agentStart',
    nodeSessionId: SID_HEAVY,
    rootSessionId: ROOT_SID,
    name: 'bg-heavy-audit',
    taskDescription: '长会话卡顿与零重连压测',
    kind: 'Delegate',
  });
  await settle(page, 120);

  const bootWsCount = await page.evaluate(() => window.__wsInstanceCount);

  await page.evaluate(() => {
    window.__longTasks = [];
    if (typeof PerformanceObserver !== 'undefined') {
      try {
        const obs = new PerformanceObserver((list) => {
          for (const entry of list.getEntries()) {
            window.__longTasks.push({ duration: entry.duration, startTime: entry.startTime });
          }
        });
        obs.observe({ entryTypes: ['longtask'] });
      } catch (_) {}
    }
    const origST = window.setTimeout;
    window.setTimeout = (cb, ms, ...args) => origST(() => {
      const s = performance.now();
      if (typeof cb === 'function') cb(...args);
      const dt = performance.now() - s;
      if (dt > 50) console.log('DIAG_ST', ms, dt.toFixed(1), String(cb).slice(0, 120).replace(/\n/g, ' '));
    }, ms);
    const origRAF = window.requestAnimationFrame;
    window.requestAnimationFrame = (cb) => origRAF((ts) => {
      const s = performance.now();
      cb(ts);
      const dt = performance.now() - s;
      if (dt > 50) console.log('DIAG_RAF', dt.toFixed(1), String(cb).slice(0, 120).replace(/\n/g, ' '));
    });
  });

  const wsGetHistoryLog = [];
  await page.exposeFunction('__hostHandleGetHistory', (frame) => {
    const limit = Number(frame.limit) > 0 ? Number(frame.limit) : 30;
    const beforeIndex = frame.beforeIndex != null ? Number(frame.beforeIndex) : null;
    const maxBytes = frame.maxBytes != null ? Number(frame.maxBytes) : 80 * 1024;
    const res = slicePageWithWsCap(FIXTURE, limit, beforeIndex, maxBytes);
    const payloadObj = {
      type: 'historyPage',
      status: 'ok',
      sessionId: frame.sessionId,
      requestId: frame.requestId,
      beforeIndex,
      messages: res.messages,
      total: res.total,
      offset: res.offset,
      hasMore: res.hasMore,
      windowVersion: 1,
      trimVersion: 0,
    };
    const payload = JSON.stringify(payloadObj);
    wsGetHistoryLog.push({
      sessionId: frame.sessionId,
      limit,
      beforeIndex,
      maxBytes,
      returned: res.messages.length,
      offset: res.offset,
      hasMore: res.hasMore,
      bytes: Buffer.byteLength(payload, 'utf8'),
    });
    return payload;
  });

  await page.evaluate(() => {
    const ws = window.__wsMock;
    const origSend = ws.send.bind(ws);
    ws.send = function (data) {
      origSend(data);
      let f = null;
      try { f = JSON.parse(data); } catch { return; }
      if (f && f.type === 'ping') {
        setTimeout(() => {
          ws.onmessage && ws.onmessage({ data: JSON.stringify({ type: 'pong', ts: f.ts || Date.now() }) });
        }, 5);
      }
      if (f && f.type === 'getHistory' && f.sessionId) {
        Promise.resolve(window.__hostHandleGetHistory(f)).then((payload) => {
          setTimeout(() => {
            ws.onmessage && ws.onmessage({ data: payload });
          }, 8);
        });
      }
    };
  });

  // Open bg-agent dropdown & click the heavy session row
  const indicator = page.locator('#bgagent-indicator, .bgagent-indicator').first();
  await indicator.waitFor({ state: 'attached', timeout: 5000 });
  const indBox = await indicator.boundingBox();
  if (!indBox || indBox.width === 0) {
    // Fallback if layout collapses indicator on a viewport: open via bgAgentPopup directly
    await page.evaluate(async ([sid]) => {
      const m = await import('/js/bgAgentPopup.js');
      m.openStepPopup(sid, 'bg-heavy-audit', '长会话卡顿与零重连压测');
    }, [SID_HEAVY]);
  } else {
    await indicator.click();
    const rowLoc = page.locator(`[data-node-session-id="${SID_HEAVY}"]`).first();
    await rowLoc.waitFor({ state: 'visible', timeout: 5000 });
    await rowLoc.click();
  }
  const tStart = Date.now();
  await page.locator('.bgagent-overlay .flow-agent-chat .row').first().waitFor({ state: 'visible', timeout: 10000 });
  const firstPaintMs = Date.now() - tStart;

  // Wait for chunked head rendering + durable tasks refresh window to settle
  await settle(page, 600);

  const metrics = await page.evaluate(() => {
    const chat = document.querySelector('.bgagent-overlay .flow-agent-chat');
    const rows = chat ? chat.querySelectorAll('.row').length : 0;
    const domNodes = chat ? chat.querySelectorAll('*').length : 0;
    const longTasks = window.__longTasks || [];
    const maxLongTaskMs = longTasks.reduce((m, x) => Math.max(m, x.duration), 0);
    return {
      rows,
      domNodes,
      longTaskCount: longTasks.length,
      maxLongTaskMs: Math.round(maxLongTaskMs * 10) / 10,
      wsReconnects: window.__wsInstanceCount - 1,
      wsCloseCount: window.__wsCloseCount,
      loadMoreVisible: !!document.querySelector('.bgagent-load-more-btn'),
    };
  });

  // Capture screenshot of the opened heavy bg-agent session
  const shotName = isMobile
    ? 'bgagent-open-mobile-390x844.png'
    : `bgagent-open-desktop-${vpCfg.colorScheme}-1440x900.png`;
  const shotPath = join(OUT, shotName);
  await page.screenshot({ path: shotPath, fullPage: false });

  // Verify load-older + close/switch on desktop-dark
  let loadMorePrependOk = true;
  let closeRestoreOk = true;
  if (vpCfg.name === 'desktop-dark') {
    const beforeLogLen = wsGetHistoryLog.length;
    const loadMoreBtn = page.locator('.bgagent-load-more-btn');
    if (await loadMoreBtn.isVisible()) {
      await loadMoreBtn.click();
      await settle(page, 350);
      loadMorePrependOk = wsGetHistoryLog.length > beforeLogLen;
    }
    const closeBtn = page.locator('#bgagent-close');
    await closeBtn.click();
    await settle(page, 200);
    closeRestoreOk = await page.evaluate(() => !document.querySelector('.bgagent-overlay'));
  }

  const afterWsCount = await page.evaluate(() => window.__wsInstanceCount);
  const wsReconnects = afterWsCount - bootWsCount;
  const wsCloseCount = await page.evaluate(() => window.__wsCloseCount);

  await s.close();

  // Hard assertions
  if (pageErrors.length > 0) throw new Error(`${vpCfg.name} pageErrors: ${pageErrors.join('; ')}`);
  if (wsReconnects !== 0 || wsCloseCount !== 0) throw new Error(`${vpCfg.name} WS reconnect=${wsReconnects} close=${wsCloseCount}`);
  if (wsGetHistoryLog.length === 0) throw new Error(`${vpCfg.name} no getHistory sent`);
  if (wsGetHistoryLog[0].maxBytes > 80 * 1024) throw new Error(`${vpCfg.name} maxBytes exceeded 80KB: ${wsGetHistoryLog[0].maxBytes}`);
  if (wsGetHistoryLog[0].limit > 30) throw new Error(`${vpCfg.name} limit exceeded 30: ${wsGetHistoryLog[0].limit}`);
  if (metrics.rows > 20) throw new Error(`${vpCfg.name} virtual list DOM rows=${metrics.rows} > 20`);
  const ltLimit = isMobile ? 450 : 250;
  if (metrics.maxLongTaskMs > ltLimit) throw new Error(`${vpCfg.name} maxLongTaskMs=${metrics.maxLongTaskMs} > ${ltLimit}`);
  if (!loadMorePrependOk || !closeRestoreOk) throw new Error(`${vpCfg.name} loadMore=${loadMorePrependOk} close=${closeRestoreOk}`);

  return {
    viewport: vpCfg.name,
    firstPaintMs,
    ...metrics,
    wsReconnects,
    wsCloseCount,
    initialGetHistoryCalls: vpCfg.name === 'desktop-dark' ? wsGetHistoryLog.length - (loadMorePrependOk ? 1 : 0) : wsGetHistoryLog.length,
    initialPayloadBytes: wsGetHistoryLog[0].bytes,
    initialReturnedMsgs: wsGetHistoryLog[0].returned,
    screenshot: shotPath,
  };
}

async function main() {
  const { mod: pw } = loadPlaywright();
  const { browser } = await launchBrowser(pw);
  try {
    const viewports = [
      { name: 'desktop-light', width: 1440, height: 900, colorScheme: 'light' },
      { name: 'desktop-dark', width: 1440, height: 900, colorScheme: 'dark' },
      { name: 'mobile', width: 390, height: 844, colorScheme: 'dark' },
    ];
    const results = [];
    for (const vp of viewports) {
      results.push(await runViewport(browser, vp));
    }
    const summaryPath = join(OUT, 'bgagent-open-perf-summary.json');
    writeFileSync(summaryPath, JSON.stringify({ results }, null, 2));
    console.log(JSON.stringify({ ok: true, results }, null, 2));
  } finally {
    await browser.close();
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
