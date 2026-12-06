#!/usr/bin/env node
// agent-chat-jitter.spec.mjs — 后台智能体对话面板跳动取证与回归闸
//
// 判据（桌面 1440×900 + 手机 390×844 × 深浅两档）：
//   J1 用户上滑停在历史位置时，触发 durableTasks/historyPage 刷新与实时流/工具事件：
//      - 已有消息 DOM 节点引用不变（elBefore === elAfter && isConnected）；
//      - 用户已展开的 Markdown/工具卡展开态不丢失；
//      - 当前可视锚点元素 rect.top 位移 ≤ 1px，scrollTop 位移 ≤ 1px（绝不被拉回底部）。
//   J2 用户贴底时，实时流式追加 + 工具调用 + 刷新：
//      - 连续 rAF 采样 scrollTop 无反向回弹（maxBounceUpPx ≤ 2px）；
//      - 结束时贴底（|scrollHeight - scrollTop - clientHeight| ≤ 1.5px）。
//   J3 虚拟列表上滑浏览历史时，reconcile / 实测高度回填期间可视锚点位移 ≤ 1px。
//
// 用法：node tests/agent-chat-jitter.spec.mjs [--shots-dir <dir>]

import { mkdirSync, writeFileSync } from 'node:fs';
import { join, normalize } from 'node:path';
import { ROOT, loadPlaywright, launchBrowser, createSession, settle, setWebRoot } from '../scripts/lib/visual-harness.mjs';

const WEB = process.env.NEBFLOW_WEB_ROOT
  ? normalize(process.env.NEBFLOW_WEB_ROOT)
  : join(ROOT, 'src/main/resources/web');
setWebRoot(WEB);

const argv = process.argv.slice(2);
const shotsIdx = argv.indexOf('--shots-dir');
const SHOTS = shotsIdx >= 0
  ? argv[shotsIdx + 1]
  : join(ROOT, '.stand', 'tmp', 'agent-chat-jitter-20261206', 'evidence');
mkdirSync(SHOTS, { recursive: true });

const CLOCK = 1793940000000;
const SID = 'delegate-JitterProbe-1';
const ROOT_SID = 'jitter-probe-root';

function buildHistory(count = 24) {
  const rows = [
    {
      type: 'user',
      injected: true,
      source: 'delegate',
      text: '请检查后台智能体对话面板的滚动与增量更新行为，定位所有跳动源并给出实测数据。',
      timestamp: CLOCK - 500e3,
    },
  ];
  for (let i = 0; i < count; i++) {
    if (i % 3 === 0) {
      rows.push({
        type: 'ai',
        text: `第 ${i + 1} 轮分析结论：` + '这是一段超过截断阈值的详细说明文本，用于验证用户点击继续展开后刷新历史不会丢失展开状态。'.repeat(4),
        timestamp: CLOCK - 480e3 + i * 10e3,
      });
    } else {
      rows.push({
        type: 'tool',
        label: `Read(src/main/resources/web/js/bgAgentPopup.js)`,
        summary: `已读取第 ${i + 1} 批片段 · DESKTOP-SPE3UDA`,
        timestamp: CLOCK - 480e3 + i * 10e3,
      });
    }
  }
  return rows;
}

async function setupPopupSession(browser, { dark, view, mobile }) {
  const s = await createSession(browser, {
    width: view.width,
    height: view.height,
    colorScheme: dark ? 'dark' : 'light',
    clock: CLOCK,
    hasTouch: mobile,
    isMobile: mobile,
    apiStubs: {
      '/api/agents': { body: { current: 'Irical/deepseek-flash', preferred: 'Irical/deepseek-flash' } },
      '/api/delegates': {
        body: {
          record: {
            id: SID, title: '跳动取证任务', name: 'JitterAgent', createdAt: CLOCK - 600e3,
            executor: 'claude', project: 'stand', taskId: '1', parentSessionId: ROOT_SID, reportDetail: '',
          },
          live: { status: 'Processing' }, verdict: null, task: null, childrenCount: 0,
        },
      },
      '/api/plugins': { body: { enabled: false, entries: [] } },
    },
  });

  await s.boot({ sessionId: ROOT_SID, messages: [] });
  await s.frame({ type: 'modelOptions', models: [{ ref: 'Irical/deepseek-flash' }] });

  const initialMsgs = buildHistory(24);
  await s.page.evaluate(([sid, msgs]) => {
    window.__historyMsgs = msgs.slice();
    window.__handledGetHistory = 0;
    setInterval(() => {
      const sent = window.__wsSent || [];
      const pend = sent.filter((fr) => fr.type === 'getHistory' && fr.sessionId === sid);
      if (pend.length > window.__handledGetHistory) {
        window.__handledGetHistory = pend.length;
        const m = window.__historyMsgs;
        window.__wsMock.onmessage({
          data: JSON.stringify({
            type: 'historyPage',
            sessionId: sid,
            messages: m,
            total: m.length,
            offset: 0,
            hasMore: false,
          }),
        });
      }
    }, 30);
  }, [SID, initialMsgs]);

  await s.frame({
    type: 'activeAgents',
    agents: [{
      rootSessionId: ROOT_SID, sessionId: SID, agentId: SID, name: 'JitterAgent',
      task: '跳动取证任务', kind: 'Delegate', status: 'Processing',
      startedAt: CLOCK - 600e3, retryCount: 0,
    }],
  });

  await s.page.evaluate(async (sid) => {
    const m = await import('/js/bgAgentPopup.js');
    m.openStepPopup(sid, 'JitterAgent', '跳动取证任务');
  }, SID);

  // Wait for initial pumpHead & timers to finish
  await s.page.waitForTimeout(1800);
  await settle(s.page, 300);
  return s;
}

async function runCase(browser, { tag, dark, view, mobile }) {
  const s = await setupPopupSession(browser, { dark, view, mobile });
  const violations = [];

  // ── J1: 用户上滑停在历史位置 + 展开某条 Markdown + 触发刷新与实时事件 ──
  const j1Prep = await s.page.evaluate(() => {
    const chat = document.querySelector('.bgagent-overlay .flow-agent-chat');
    if (!chat) return { error: 'no chat container' };
    chat.style.scrollBehavior = 'auto';
    // 滚到中间偏上位置（远离底部，且 > 150 避免触发滚顶翻页）
    const targetTop = Math.max(180, Math.floor((chat.scrollHeight - chat.clientHeight) * 0.45));
    chat.scrollTop = targetTop;
    chat.dispatchEvent(new Event('scroll'));
    return {
      scrollTop: chat.scrollTop,
      scrollHeight: chat.scrollHeight,
      clientHeight: chat.clientHeight,
    };
  });
  await settle(s.page, 250);

  // 找一个当前可见的 .row.ai 并点击「继续展开」，然后选一个可见 .row 作为锚点
  const j1Anchor = await s.page.evaluate(() => {
    const chat = document.querySelector('.bgagent-overlay .flow-agent-chat');
    const cr = chat.getBoundingClientRect();
    const rows = Array.from(chat.querySelectorAll('.row')).filter((r) => {
      const rr = r.getBoundingClientRect();
      return rr.height > 0 && rr.bottom > cr.top + 10 && rr.top < cr.bottom - 10;
    });
    let expandedClicked = false;
    for (const r of rows) {
      const btn = r.querySelector('.bgagent-md-expand-btn');
      if (btn) {
        btn.click();
        expandedClicked = true;
        window.__expandedRow = r;
        window.__expandedTextBefore = r.querySelector('.bubble.ai')?.textContent || '';
        break;
      }
    }
    const anchor = rows[Math.min(1, rows.length - 1)] || rows[0] || null;
    window.__anchorEl = anchor;
    const anchorTop0 = anchor ? anchor.getBoundingClientRect().top : null;
    const scrollTop0 = chat.scrollTop;

    // 启动 rAF 连续采样
    window.__j1Samples = [];
    window.__j1Sampling = true;
    const sampleLoop = () => {
      if (!window.__j1Sampling) return;
      const a = window.__anchorEl;
      window.__j1Samples.push({
        t: performance.now(),
        scrollTop: chat.scrollTop,
        scrollHeight: chat.scrollHeight,
        anchorTop: a && a.isConnected ? a.getBoundingClientRect().top : null,
        connected: !!(a && a.isConnected),
      });
      requestAnimationFrame(sampleLoop);
    };
    requestAnimationFrame(sampleLoop);

    return {
      expandedClicked,
      anchorTop0,
      scrollTop0,
      distFromBottom: chat.scrollHeight - chat.scrollTop - chat.clientHeight,
    };
  });

  // 触发 durableTasks 刷新 + 新历史行 + 实时流/工具事件
  await s.page.evaluate(([sid, rootSid, clock]) => {
    window.__historyMsgs.push({
      type: 'tool',
      label: 'Grep(src/main/resources/web/js)',
      summary: '新增工具事件 · DESKTOP-SPE3UDA',
      timestamp: clock,
    });
    // 1. 真实 durable 任务帧（committedRevision）触发 onDurableTasksChanged -> refreshDurablePopupHistory
    window.__wsMock.onmessage({
      data: JSON.stringify({
        type: 'agentToolEnd',
        nodeSessionId: sid,
        taskId: sid,
        runId: 'run-jitter-1',
        committedRevision: 2,
        executionStatus: 'running',
      }),
    });
    // 2. 实时步骤事件
    window.__wsMock.onmessage({ data: JSON.stringify({ type: 'agentThinking', nodeSessionId: sid }) });
    window.__wsMock.onmessage({ data: JSON.stringify({ type: 'agentToolStart', nodeSessionId: sid, label: 'Bash(run checks)' }) });
    window.__wsMock.onmessage({ data: JSON.stringify({ type: 'agentTextDelta', nodeSessionId: sid, text: '正在采样实时增量输出…\n' }) });
    setTimeout(() => {
      window.__wsMock.onmessage({ data: JSON.stringify({ type: 'agentToolEnd', nodeSessionId: sid, taskId: sid, runId: 'run-jitter-1', committedRevision: 3, executionStatus: 'running' }) });
      window.__wsMock.onmessage({ data: JSON.stringify({ type: 'agentTextDelta', nodeSessionId: sid, text: '第二段增量输出。' }) });
    }, 120);
  }, [SID, ROOT_SID, CLOCK]);

  await s.page.waitForTimeout(1000);

  const j1Result = await s.page.evaluate(() => {
    window.__j1Sampling = false;
    const chat = document.querySelector('.bgagent-overlay .flow-agent-chat');
    const a = window.__anchorEl;
    const exp = window.__expandedRow;
    const samples = window.__j1Samples || [];
    const anchorTop0 = samples[0]?.anchorTop;
    const scrollTop0 = samples[0]?.scrollTop;
    let maxAnchorDelta = 0;
    let maxScrollTopDelta = 0;
    let disconnectedCount = 0;
    for (const sp of samples) {
      if (scrollTop0 !== undefined) {
        maxScrollTopDelta = Math.max(maxScrollTopDelta, Math.abs(sp.scrollTop - scrollTop0));
      }
      if (!sp.connected || sp.anchorTop === null) {
        disconnectedCount++;
        continue;
      }
      if (anchorTop0 !== null) {
        maxAnchorDelta = Math.max(maxAnchorDelta, Math.abs(sp.anchorTop - anchorTop0));
      }
    }
    const expTextAfter = exp && exp.isConnected ? (exp.querySelector('.bubble.ai')?.textContent || '') : '';
    const expandedPreserved = !!(exp && exp.isConnected && expTextAfter.length >= (window.__expandedTextBefore || '').length && expTextAfter.length > 130);
    return {
      sampleCount: samples.length,
      disconnectedCount,
      anchorConnectedAfter: !!(a && a.isConnected),
      maxAnchorDelta: +maxAnchorDelta.toFixed(2),
      maxScrollTopDelta: +maxScrollTopDelta.toFixed(2),
      finalScrollTop: +chat.scrollTop.toFixed(1),
      finalDistFromBottom: +(chat.scrollHeight - chat.scrollTop - chat.clientHeight).toFixed(1),
      expandedPreserved,
    };
  });

  if (!j1Result.anchorConnectedAfter || j1Result.disconnectedCount > 0) {
    violations.push({ rule: 'J1-dom-identity', ...j1Result });
  }
  if (j1Anchor.expandedClicked && !j1Result.expandedPreserved) {
    violations.push({ rule: 'J1-expand-lost', ...j1Result });
  }
  if (j1Result.maxAnchorDelta > 1.0) {
    violations.push({ rule: 'J1-anchor-jump', maxAnchorDelta: j1Result.maxAnchorDelta });
  }
  if (j1Result.maxScrollTopDelta > 1.0) {
    violations.push({ rule: 'J1-scrolltop-jump', maxScrollTopDelta: j1Result.maxScrollTopDelta });
  }

  // ── J2: 用户贴底时，实时流式追加 + 工具调用 + 刷新应单调贴底无回弹 ──
  await s.page.evaluate(() => {
    const chat = document.querySelector('.bgagent-overlay .flow-agent-chat');
    chat.style.scrollBehavior = 'auto';
    chat.scrollTop = chat.scrollHeight;
    chat.dispatchEvent(new Event('scroll'));
  });
  await settle(s.page, 200);

  await s.page.evaluate(() => {
    const chat = document.querySelector('.bgagent-overlay .flow-agent-chat');
    window.__j2Samples = [];
    window.__j2Sampling = true;
    const loop = () => {
      if (!window.__j2Sampling) return;
      window.__j2Samples.push({
        t: performance.now(),
        scrollTop: chat.scrollTop,
        scrollHeight: chat.scrollHeight,
        clientHeight: chat.clientHeight,
      });
      requestAnimationFrame(loop);
    };
    requestAnimationFrame(loop);
  });

  await s.page.evaluate(([sid, rootSid, clock]) => {
    window.__wsMock.onmessage({ data: JSON.stringify({ type: 'agentStart', nodeSessionId: sid, name: 'JitterAgent', taskDescription: '跳动取证任务' }) });
    window.__wsMock.onmessage({ data: JSON.stringify({ type: 'agentToolStart', nodeSessionId: sid, label: 'Edit(bgAgentPopup.js)' }) });
    window.__wsMock.onmessage({ data: JSON.stringify({ type: 'agentToolEnd', nodeSessionId: sid }) });
    for (let k = 1; k <= 5; k++) {
      setTimeout(() => {
        window.__wsMock.onmessage({
          data: JSON.stringify({
            type: 'agentTextDelta',
            nodeSessionId: sid,
            text: `流式输出第 ${k} 段：验证贴底单调跟随与无回弹。\n`,
          }),
        });
      }, k * 45);
    }
    setTimeout(() => {
      window.__historyMsgs.push({ type: 'ai', text: '流式输出完成，无回弹。', timestamp: clock + 1000 });
      window.__wsMock.onmessage({
        data: JSON.stringify({
          type: 'durableTasks',
          rootSessionId: rootSid,
          tasks: [{ taskId: sid, rootSessionId: rootSid, executionStatus: 'done', incomplete: false, spawnedAt: clock - 600e3 }],
        }),
      });
      window.__wsMock.onmessage({ data: JSON.stringify({ type: 'agentDone', nodeSessionId: sid }) });
    }, 280);
  }, [SID, ROOT_SID, CLOCK]);

  await s.page.waitForTimeout(800);

  const j2Result = await s.page.evaluate(() => {
    window.__j2Sampling = false;
    const chat = document.querySelector('.bgagent-overlay .flow-agent-chat');
    const samples = window.__j2Samples || [];
    let maxBounceUpPx = 0;
    for (let i = 1; i < samples.length; i++) {
      const prev = samples[i - 1];
      const cur = samples[i];
      // 如果 scrollHeight 没有缩水，scrollTop 不应该大幅往回跳
      if (cur.scrollHeight >= prev.scrollHeight - 1 && cur.scrollTop < prev.scrollTop - 1) {
        maxBounceUpPx = Math.max(maxBounceUpPx, prev.scrollTop - cur.scrollTop);
      }
    }
    const tail = chat.scrollHeight - chat.scrollTop - chat.clientHeight;
    return {
      sampleCount: samples.length,
      maxBounceUpPx: +maxBounceUpPx.toFixed(2),
      tail: +tail.toFixed(2),
    };
  });

  if (j2Result.maxBounceUpPx > 2.0) {
    violations.push({ rule: 'J2-bottom-bounce', maxBounceUpPx: j2Result.maxBounceUpPx });
  }
  if (Math.abs(j2Result.tail) > 1.5) {
    violations.push({ rule: 'J2-not-pinned-bottom', tail: j2Result.tail });
  }

  // ── J3: 虚拟列表上滑浏览历史时，reconcile / 高度回填不引起锚点跳动 ──
  await s.page.evaluate(() => {
    const chat = document.querySelector('.bgagent-overlay .flow-agent-chat');
    chat.style.scrollBehavior = 'auto';
    chat.scrollTop = Math.max(200, chat.scrollHeight - chat.clientHeight - 300);
    chat.dispatchEvent(new Event('scroll'));
  });
  await settle(s.page, 200);

  let j3MaxDelta = 0;
  for (let step = 0; step < 4; step++) {
    await s.page.evaluate(() => {
      const chat = document.querySelector('.bgagent-overlay .flow-agent-chat');
      chat.scrollTop = Math.max(140, chat.scrollTop - 110);
      chat.dispatchEvent(new Event('scroll'));
      const cr = chat.getBoundingClientRect();
      const rows = Array.from(chat.querySelectorAll('.row')).filter((r) => {
        const rr = r.getBoundingClientRect();
        return rr.height > 0 && rr.bottom > cr.top + 10 && rr.top < cr.bottom - 10;
      });
      const anchor = rows[Math.floor(rows.length / 2)] || rows[0] || null;
      window.__j3Anchor = anchor;
      window.__j3Top0 = anchor ? anchor.getBoundingClientRect().top : null;
    });
    await s.page.waitForTimeout(160);
    const delta = await s.page.evaluate(() => {
      const a = window.__j3Anchor;
      if (!a || !a.isConnected || window.__j3Top0 === null) return 999;
      return Math.abs(a.getBoundingClientRect().top - window.__j3Top0);
    });
    j3MaxDelta = Math.max(j3MaxDelta, delta);
  }
  j3MaxDelta = +j3MaxDelta.toFixed(2);
  if (j3MaxDelta > 1.0) {
    violations.push({ rule: 'J3-vlist-reconcile-jump', j3MaxDelta });
  }

  await s.page.screenshot({ path: join(SHOTS, `${tag}.png`), animations: 'disabled', scale: 'css' });
  await s.close();

  return {
    tag,
    vw: view.width,
    vh: view.height,
    dark,
    j1: j1Result,
    j2: j2Result,
    j3MaxDelta,
    violations,
  };
}

const main = async () => {
  const pwRes = loadPlaywright();
  const pw = pwRes.mod.playwright || pwRes.mod;
  const { browser, label } = await launchBrowser(pw);
  console.log(`[agent-chat-jitter] browser=${label} web=${WEB}`);

  const matrix = [
    { tag: 'desktop-1440x900-dark', dark: true, view: { width: 1440, height: 900 }, mobile: false },
    { tag: 'desktop-1440x900-light', dark: false, view: { width: 1440, height: 900 }, mobile: false },
    { tag: 'mobile-390x844-dark', dark: true, view: { width: 390, height: 844 }, mobile: true },
    { tag: 'mobile-390x844-light', dark: false, view: { width: 390, height: 844 }, mobile: true },
  ];

  const results = [];
  let failed = 0;
  for (const cfg of matrix) {
    const res = await runCase(browser, cfg);
    results.push(res);
    const ok = res.violations.length === 0;
    if (!ok) failed++;
    console.log(`${ok ? 'PASS' : 'FAIL'} ${cfg.tag} ${JSON.stringify(res)}`);
  }

  await browser.close();
  const outPath = join(SHOTS, 'jitter-readings.json');
  writeFileSync(outPath, JSON.stringify({ web: WEB, results }, null, 2));
  console.log(`readings: ${outPath} (${matrix.length - failed}/${matrix.length} PASS, ${failed} FAIL)`);
  if (failed) process.exit(1);
};

main().catch((e) => {
  console.error(e);
  process.exit(2);
});
