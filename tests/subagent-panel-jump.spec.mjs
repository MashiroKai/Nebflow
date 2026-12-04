import { test, expect } from '@playwright/test';
import { readFileSync, mkdirSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const web = join(dirname(fileURLToPath(import.meta.url)), '..', 'src/main/resources/web');
const root = 'panel-jump-root';
const sid = 'delegate-panel-jump';
const mime = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.json': 'application/json', '.svg': 'image/svg+xml', '.woff2': 'font/woff2' };
const shots = process.env.PANEL_JUMP_EVIDENCE || 'D:/stand/stand/.stand/tmp/subagent-panel-jump-20261204/evidence';
const baseCapture = process.env.PANEL_JUMP_BASELINE === '1';
const isMobile = process.env.PANEL_JUMP_MOBILE === '1';

async function boot(page) {
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
  });
  await page.route('**/*', route => {
    const u = new URL(route.request().url());
    let p = decodeURIComponent(u.pathname);
    if (p === '/') p = '/index.html';
    if (p.startsWith('/api/')) return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    const f = normalize(join(web, p));
    if (!f.startsWith(web)) return route.fulfill({ status: 403 });
    try { return route.fulfill({ status: 200, contentType: mime[extname(f)] || 'application/octet-stream', body: readFileSync(f) }); }
    catch { return route.fulfill({ status: 404, body: 'nf' }); }
  });
  await page.routeWebSocket(/\/ws/, ws => {
    const config = () => ws.send(JSON.stringify({ type: 'configData', config: '{}', configured: true, onboarding: 'done' }));
    const sessions = () => ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: root, name: 'root', agentName: 'Nebula' }], folders: [], activeId: root }));
    config();
    sessions();
    ws.onMessage(raw => {
      const m = JSON.parse(raw);
      if (m.type === 'getConfig') config();
      if (m.type === 'getSessions' || m.type === 'listSessions') sessions();
      if (m.type === 'getHistory') ws.send(JSON.stringify({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0, total: 0 }));
    });
  });
  await page.goto('http://localhost:1/');
  await page.waitForFunction(async id => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === id && s.ws?.readyState === 1;
  }, root);
  await page.evaluate(async id => {
    const s = (await import('/js/state.js')).default;
    s.ws.onmessage({ data: JSON.stringify({ type: 'agentStart', agentId: id, nodeSessionId: id, rootSessionId: 'panel-jump-root', sessionId: 'panel-jump-root', name: 'Coder', taskDescription: '全程中文：生成 AI 科普报告素材' }) });
  }, sid);
  await page.evaluate(async id => (await import('/js/bgAgentPopup.js')).openStepPopup(id, 'Coder', '全程中文：生成 AI 科普报告素材'), sid);
  await expect(page.locator('.flow-agent-chat:visible')).toBeVisible();
  await page.locator('#bgagent-footer .fa-manage').waitFor({ state: 'attached' });
  await page.waitForTimeout(300);
  await page.evaluate(async id => {
    const m = await import('/js/chatView.js');
    window.__panelView = m.chatViews['bgagent-' + id];
  }, sid);
}

async function inject(page, type, extra = {}) {
  const frame = { type, agentId: sid, nodeSessionId: sid, rootSessionId: root, sessionId: sid, name: 'AI科普报告素材', ...extra };
  await page.evaluate(async payload => {
    const s = (await import('/js/state.js')).default;
    s.ws.onmessage({ data: JSON.stringify(payload) });
  }, frame);
}

function buildStreamSteps() {
  const steps = [];
  // 1. Continuous thinking deltas (60 small chunks)
  const thinkText = '正在交叉核验多份资料来源并梳理技术脉络：首先需要确认模型参数规模、推理延迟与内存占用的实测口径，然后对比不同架构在长上下文场景下的表现。'.repeat(3);
  for (let i = 0; i < thinkText.length; i += 8) {
    steps.push({ type: 'agentThinking', delta: thinkText.slice(i, i + 8) });
  }
  // 2. Interleaved tool calls (with expand/collapse toggle mid-stream) + markdown text deltas
  const mdChunks = [
    '## 一、核心指标对比\n\n',
    '以下是实测整理的关键发现：\n',
    '- **首字延迟**：平均降低 `38%`，在长提示词下表现稳定\n',
    '- **吞吐量**：并发 16 路时达到 `1,420 tok/s`\n',
    '- **内存峰值**：启用分页注意力后下降 `24%`\n\n',
    '```python\ndef measure_latency(samples):\n    sorted_s = sorted(samples)\n    p95 = sorted_s[int(len(sorted_s) * 0.95)]\n    return {"p95": p95, "avg": sum(samples) / len(samples)}\n```\n\n',
    '| 方案 | P50 (ms) | P95 (ms) | 吞吐 (tok/s) | 状态 |\n',
    '| --- | ---: | ---: | ---: | --- |\n',
    '| 基线方案 | 142 | 310 | 890 | 已归档 |\n',
    '| 分页缓存 | 88 | 176 | 1420 | 推荐 |\n',
    '| 量化推理 | 74 | 165 | 1680 | 需校验 |\n\n',
    '> 注：以上数据均来自同一测试集重复 5 轮的中位数，详细日志已附在报告末尾。\n\n',
    '### 二、后续行动项\n',
    '1. 补充极端长文本（128k）下的显存曲线。\n',
    '2. 核对失败用例中的超时原因并重试。\n',
  ];
  const fullMd = mdChunks.join('');
  const toolLabels = [
    'NetworkSearch\n搜索 AI 科普资料与长文件名素材 ' + 'source-url-'.repeat(4),
    'Bash\npython scripts/build_report.py --source research-notes',
    'Edit\nreports/ai-science/very-long-source-file-name-and-citation-list.md',
    'Write\nreports/ai-science/final-report-with-references.md',
  ];

  // Tool 0 start + end(error)
  steps.push({ type: 'agentToolStart', label: toolLabels[0] });
  steps.push({ type: 'agentToolEnd', label: toolLabels[0], summary: '失败：来源超时', content: '✗ 失败\n' + '详细错误与保留输出 '.repeat(10), isError: true });
  // Tool 1 start, while pending stream some text deltas, then toggle tool card, then end(success)
  steps.push({ type: 'agentToolStart', label: toolLabels[1] });
  for (let i = 0; i < 120; i += 6) {
    steps.push({ type: 'agentTextDelta', delta: fullMd.slice(i, i + 6) });
    if (i === 48) steps.push({ type: '__toggleTool' });
  }
  steps.push({ type: 'agentToolEnd', label: toolLabels[1], summary: '成功：脚本执行完成', content: '✓ ' + 'very-long-source-file-name-and-citation-'.repeat(3) + 'report.md\n' + '成功输出 '.repeat(8), isError: false });
  steps.push({ type: '__toggleTool' });

  // Stream remaining markdown (code block, table, list) in small 6-char deltas + more tool calls
  for (let i = 120; i < fullMd.length; i += 6) {
    steps.push({ type: 'agentTextDelta', delta: fullMd.slice(i, i + 6) });
    if (i === 240) steps.push({ type: 'agentToolStart', label: toolLabels[2] });
    if (i === 300) steps.push({ type: 'agentToolEnd', label: toolLabels[2], summary: '成功：已更新引用', content: '✓ 已更新 12 处引用', isError: false });
    if (i === 360) steps.push({ type: 'agentToolStart', label: toolLabels[3] });
    if (i === 420) steps.push({ type: 'agentToolEnd', label: toolLabels[3], summary: '成功：已写入报告', content: '✓ reports/ai-science/final-report-with-references.md', isError: false });
  }
  steps.push({ type: 'agentDone', result: '完成：报告已生成' });
  return steps;
}

async function setupObserverAndGeometry(page) {
  await page.evaluate(() => {
    window.__popupShifts = [];
    new PerformanceObserver(list => {
      const modal = document.querySelector('.flow-agent-modal');
      for (const e of list.getEntries()) {
        if (e.hadRecentInput) continue;
        const sources = (e.sources || []).map(s => ({
          node: s.node ? (s.node.className || s.node.id || s.node.tagName) : 'unknown',
          insidePopup: !!(s.node && modal && modal.contains(s.node)),
          prev: s.previousRect,
          next: s.currentRect,
        }));
        const popupSources = sources.filter(s => s.insidePopup);
        if (popupSources.length > 0) {
          window.__popupShifts.push({ value: e.value, sources: popupSources });
        }
      }
    }).observe({ type: 'layout-shift', buffered: false });
  });
}

async function readSnap(page) {
  return page.evaluate(() => {
    const modal = document.querySelector('.flow-agent-modal');
    const chat = document.querySelector('.flow-agent-chat');
    const mb = modal.getBoundingClientRect();
    const cb = chat.getBoundingClientRect();
    const bubbles = [...chat.querySelectorAll('.row.ai,.row.user,.row.tool,.row.thinking-row')].filter(e => {
      const r = e.getBoundingClientRect();
      return r.height > 0 && r.bottom > cb.top && r.top < cb.bottom;
    });
    const first = bubbles[0];
    const atBottom = chat.scrollHeight - chat.scrollTop - chat.clientHeight < 40;
    return {
      modalBottom: +mb.bottom.toFixed(2),
      chatTop: +cb.top.toFixed(2),
      chatBottom: +cb.bottom.toFixed(2),
      chatHeight: +cb.height.toFixed(2),
      scrollTop: +chat.scrollTop.toFixed(2),
      scrollHeight: +chat.scrollHeight.toFixed(2),
      clientHeight: +chat.clientHeight.toFixed(2),
      atBottom,
      firstTop: first ? +first.getBoundingClientRect().top.toFixed(2) : null,
      domRows: chat.querySelectorAll('.row').length,
      vItems: window.__panelView?.vlist?.items?.length ?? -1,
    };
  });
}

test('streaming stability: scrolled-up user is not hijacked or jumped', async ({ page }) => {
  mkdirSync(shots, { recursive: true });
  await page.setViewportSize(isMobile ? { width: 390, height: 844 } : { width: 1280, height: 800 });
  await boot(page);
  await inject(page, 'agentStart', { taskDescription: '全程中文：生成 AI 科普报告素材' });
  await page.waitForTimeout(200);

  // Seed 20 historical rows (> MAX_WINDOW_ROWS=14) so virtual list & scrollback are both active
  await page.evaluate(async () => {
    const view = window.__panelView;
    const { setActiveView } = await import('/js/chatView.js');
    const { restoreFromBackendHistory } = await import('/js/persistence.js');
    const hist = [];
    for (let i = 0; i < 20; i++) {
      hist.push({ type: 'ai', text: `历史段落 #${i + 1}：` + '这是一段用于测试弹窗虚拟列表与滚动稳定性的历史正文内容。'.repeat(4) });
    }
    setActiveView(view);
    try {
      restoreFromBackendHistory(hist, { scrollToBottom: false, followBottom: false });
    } finally {
      setActiveView(null);
    }
    const c = view.dom.chat;
    // Scroll to ~30% from top (clearly scrolled up, not at bottom)
    c.scrollTop = Math.max(120, Math.floor((c.scrollHeight - c.clientHeight) * 0.3));
    c.dispatchEvent(new Event('scroll'));
  });
  await page.waitForTimeout(400);
  await setupObserverAndGeometry(page);

  const steps = buildStreamSteps();
  const initial = await readSnap(page);
  let prev = initial;
  let scrollTopJumps = 0;
  let maxScrollTopJump = 0;
  let chatHeightJumps = 0;
  let maxChatHeightDelta = 0;
  const jumpSamples = [];

  for (let idx = 0; idx < steps.length; idx++) {
    const st = steps[idx];
    if (st.type === '__toggleTool') {
      await page.evaluate(() => {
        const card = document.querySelector('.flow-agent-chat .tool-card .tool-head, .flow-agent-chat .tool-card .tool-toggle');
        if (card) card.click();
      });
    } else {
      await inject(page, st.type, st);
    }
    await page.waitForTimeout(18);
    const cur = await readSnap(page);
    const dScroll = +(cur.scrollTop - prev.scrollTop).toFixed(2);
    const dChatH = +(cur.chatHeight - prev.chatHeight).toFixed(2);
    if (Math.abs(dScroll) > 2) {
      scrollTopJumps++;
      if (Math.abs(dScroll) > maxScrollTopJump) maxScrollTopJump = Math.abs(dScroll);
      if (jumpSamples.length < 15) jumpSamples.push({ step: idx + 1, type: st.type, dScroll, prevScroll: prev.scrollTop, curScroll: cur.scrollTop, prevH: prev.scrollHeight, curH: cur.scrollHeight, dChatH });
    }
    if (Math.abs(dChatH) > 1) {
      chatHeightJumps++;
      if (Math.abs(dChatH) > maxChatHeightDelta) maxChatHeightDelta = Math.abs(dChatH);
      if (jumpSamples.length < 15) jumpSamples.push({ step: idx + 1, type: st.type, dChatH, prevChatH: prev.chatHeight, curChatH: cur.chatHeight });
    }
    prev = cur;
  }

  await page.waitForTimeout(150);
  const final = await readSnap(page);
  const shifts = await page.evaluate(() => window.__popupShifts || []);
  const cls = +shifts.reduce((a, x) => a + x.value, 0).toFixed(5);
  const largeCls = shifts.filter(x => x.value > 0.01);
  const summary = {
    mode: 'scrolled-up',
    viewport: isMobile ? '390x844' : '1280x800',
    phase: baseCapture ? 'before' : 'after',
    steps: steps.length,
    initial,
    final,
    scrollTopJumps,
    maxScrollTopJump,
    chatHeightJumps,
    maxChatHeightDelta,
    cls,
    largeClsCount: largeCls.length,
    largeClsSources: largeCls.slice(0, 5),
    jumpSamples,
  };
  console.log('STREAM_SCROLLED_UP ' + JSON.stringify(summary));
  await page.screenshot({ path: `${shots}/stream-up-${summary.viewport}-${summary.phase}.png`, fullPage: false });

  expect(scrollTopJumps).toBe(0);
  expect(maxScrollTopJump).toBeLessThanOrEqual(2);
  expect(chatHeightJumps).toBe(0);
  expect(largeCls.length).toBe(0);
  expect(final.atBottom).toBe(false);
});

test('streaming stability: at-bottom user stays anchored without layout jump', async ({ page }) => {
  mkdirSync(shots, { recursive: true });
  await page.setViewportSize(isMobile ? { width: 390, height: 844 } : { width: 1280, height: 800 });
  await boot(page);
  await inject(page, 'agentStart', { taskDescription: '全程中文：生成 AI 科普报告素材' });
  await page.waitForTimeout(300);
  await setupObserverAndGeometry(page);

  const steps = buildStreamSteps();
  const initial = await readSnap(page);
  let prev = initial;
  let chatHeightJumps = 0;
  let maxChatHeightDelta = 0;
  const jumpSamples = [];

  for (let idx = 0; idx < steps.length; idx++) {
    const st = steps[idx];
    if (st.type === '__toggleTool') {
      await page.evaluate(() => {
        const card = document.querySelector('.flow-agent-chat .tool-card .tool-head, .flow-agent-chat .tool-card .tool-toggle');
        if (card) card.click();
      });
    } else {
      await inject(page, st.type, st);
    }
    await page.waitForTimeout(18);
    const cur = await readSnap(page);
    const dChatH = +(cur.chatHeight - prev.chatHeight).toFixed(2);
    if (Math.abs(dChatH) > 1) {
      chatHeightJumps++;
      if (Math.abs(dChatH) > maxChatHeightDelta) maxChatHeightDelta = Math.abs(dChatH);
      jumpSamples.push({ step: idx + 1, type: st.type, dChatH, prevChatH: prev.chatHeight, curChatH: cur.chatHeight });
    }
    prev = cur;
  }

  await page.waitForTimeout(150);
  const final = await readSnap(page);
  const shifts = await page.evaluate(() => window.__popupShifts || []);
  const cls = +shifts.reduce((a, x) => a + x.value, 0).toFixed(5);
  const largeCls = shifts.filter(x => x.value > 0.01);
  const summary = {
    mode: 'at-bottom',
    viewport: isMobile ? '390x844' : '1280x800',
    phase: baseCapture ? 'before' : 'after',
    steps: steps.length,
    initial,
    final,
    chatHeightJumps,
    maxChatHeightDelta,
    cls,
    largeClsCount: largeCls.length,
    largeClsSources: largeCls.slice(0, 5),
    jumpSamples,
  };
  console.log('STREAM_AT_BOTTOM ' + JSON.stringify(summary));
  await page.screenshot({ path: `${shots}/stream-bottom-${summary.viewport}-${summary.phase}.png`, fullPage: false });

  expect(chatHeightJumps).toBe(0);
  expect(largeCls.length).toBe(0);
  expect(final.atBottom).toBe(true);
  const chat = page.locator('.flow-agent-chat:visible');
  await expect(chat).toContainText('P95 (ms)');
  await expect(chat).toContainText('失败');
  await expect(chat).toContainText('成功');
});
