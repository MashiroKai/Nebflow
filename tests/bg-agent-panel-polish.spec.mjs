#!/usr/bin/env node
// bg-agent-panel-polish.spec.mjs — 后台智能体面板（列表 + 详情流）双端设计规范与底部贯穿无遮挡 E2E 回归
//
// 覆盖：
//   - 桌面端 (1440x900) 与 手机端 (390x844)，亮色与暗色主题（4 象限）
//   - 列表视图 (#bg-dropdown)：桌面实底不透明 (--ds-surface, backdropFilter: none)、手机全屏页面导航、零横向溢出
//   - 详情视图 (.bgagent-overlay)：桌面实底不透明 + 单行毛玻璃标题胶囊、手机全屏 + 顶底悬浮穿底滚动
//   - 底部贯穿 + 滚底完整可见：末条消息 boundingBox.y + height <= #bgagent-bottom-bar top，
//     自动吸底（首开 + 新消息到达）与手动滚底均无遮挡，scrollWidth <= clientWidth
//   - 输出 8 张实拍截图至 D:/stand/stand/.stand/tmp/bg-agent-panel-polish-20261209/evidence/

import { mkdirSync } from 'node:fs';
import { join } from 'node:path';
import { loadPlaywright, launchBrowser, createSession, settle } from '../scripts/lib/visual-harness.mjs';

const EVIDENCE_DIR = process.env.BG_POLISH_EVIDENCE_DIR
  || 'D:/stand/stand/.stand/tmp/bg-agent-panel-polish-20261209/evidence';
mkdirSync(EVIDENCE_DIR, { recursive: true });

const CLOCK = 1793940000000;
const SID = 'delegate-Polish-1';
const ROOT_SID = 'polish-root';

const historyRows = (tools) => [
  {
    type: 'ai',
    text: '正在对齐后台智能体面板设计规范并验证底部贯穿与末条消息完整可见性。',
    timestamp: CLOCK - 300e3,
  },
  ...Array.from({ length: tools }, (_, i) => ({
    type: 'tool',
    label: `读取(D:\\stand\\stand\\.stand\\worktrees\\bg-agent-panel-polish-20261209\\src\\main\\resources\\web\\js\\bgAgentPopup.js#${i + 1})`,
    summary: `读取完成 · 第 ${i + 1} 段  DESKTOP-SPE3UDA`,
    timestamp: CLOCK - 280e3 + i * 10e3,
  })),
  {
    type: 'ai',
    text: '最后一条验证消息：包含状态汇总与确认输出，滚到底部时必须完整露出在底部悬浮状态胶囊上方。',
    timestamp: CLOCK - 10e3,
  },
];

function assert(cond, msg) {
  if (!cond) throw new Error(msg);
}

function isOpaqueCssBg(bg) {
  if (!bg || bg === 'transparent') return false;
  const rgba = bg.match(/^rgba\(\s*\d+\s*,\s*\d+\s*,\s*\d+\s*,\s*([\d.]+)\s*\)$/);
  if (rgba) return parseFloat(rgba[1]) >= 0.99;
  return bg.startsWith('rgb(');
}

async function runCase(browser, { tag, dark, mobile, width, height }) {
  const s = await createSession(browser, {
    width,
    height,
    colorScheme: dark ? 'dark' : 'light',
    clock: CLOCK,
    hasTouch: mobile,
    isMobile: mobile,
    apiStubs: {
      '/api/agents': { body: { current: 'Irical/gemini-4-hydrogen', preferred: 'Irical/gemini-4-hydrogen' } },
      '/api/delegates': {
        body: {
          record: {
            id: SID,
            title: '@扩展与统一投递卡',
            name: '@扩展与统一投递卡',
            createdAt: CLOCK - 3.6 * 3600e3,
            executor: 'claude',
            project: 'stand',
            taskId: '1',
            parentSessionId: ROOT_SID,
            reportDetail: '',
          },
          live: { status: 'Processing' },
          verdict: null,
          task: null,
          childrenCount: 0,
        },
      },
    },
  });

  const { page } = s;
  try {
    await s.boot({ sessionId: ROOT_SID, messages: [] });
    await s.frame({ type: 'modelOptions', models: [{ ref: 'Irical/gemini-4-hydrogen' }] });
    await page.evaluate(([sid, msgs]) => {
      window.__n = 0;
      setInterval(() => {
        const sent = window.__wsSent || [];
        const pend = sent.filter((fr) => fr.type === 'getHistory' && fr.sessionId === sid);
        if (pend.length > window.__n) {
          window.__n = pend.length;
          window.__wsMock.onmessage({
            data: JSON.stringify({
              type: 'historyPage',
              sessionId: sid,
              messages: msgs,
              total: msgs.length,
              offset: 0,
              hasMore: false,
            }),
          });
        }
      }, 40);
    }, [SID, historyRows(13)]);
    await settle(page, 150);

    await s.frame({
      type: 'activeAgents',
      agents: [{
        rootSessionId: ROOT_SID,
        sessionId: SID,
        agentId: SID,
        name: '@扩展与统一投递卡',
        task: '对齐 Stand 面板设计规范并修复底部悬浮栏遮挡末条消息',
        kind: 'Delegate',
        status: 'Processing',
        startedAt: CLOCK - 3.6 * 3600e3,
        retryCount: 0,
      }],
    });
    await settle(page, 220);

    // 1. 打开列表视图并检查设计规范
    if (mobile) {
      await page.evaluate(async () => {
        const nav = await import('/js/mobile/navController.js');
        if (typeof nav.openMobilePage === 'function') nav.openMobilePage('background');
        else document.querySelector('#bgagent-indicator')?.click();
      });
    } else {
      await page.locator('#bgagent-indicator').click();
    }
    await settle(page, 280);

    const listCheck = await page.evaluate(() => {
      const dd = document.querySelector('#bg-dropdown');
      if (!dd) return { ok: false, reason: 'missing #bg-dropdown' };
      const cs = getComputedStyle(dd);
      const rect = dd.getBoundingClientRect();
      const isMobile = document.body.classList.contains('mobile-layer');
      return {
        ok: rect.height > 0 && rect.width > 0,
        isMobile,
        bg: cs.backgroundColor,
        backdropFilter: cs.backdropFilter || cs.webkitBackdropFilter || 'none',
        scrollWidth: dd.scrollWidth,
        clientWidth: dd.clientWidth,
        docOverflowX: document.documentElement.scrollWidth - document.documentElement.clientWidth,
      };
    });
    assert(listCheck.ok, `[${tag}] list view #bg-dropdown not visible`);
    assert(listCheck.scrollWidth <= listCheck.clientWidth + 1, `[${tag}] list view horizontal overflow: ${listCheck.scrollWidth} > ${listCheck.clientWidth}`);
    assert(listCheck.docOverflowX <= 1, `[${tag}] document horizontal overflow in list view: ${listCheck.docOverflowX}`);
    if (!mobile) {
      assert(isOpaqueCssBg(listCheck.bg), `[${tag}] desktop #bg-dropdown must be opaque, got ${listCheck.bg}`);
      assert(listCheck.backdropFilter === 'none', `[${tag}] desktop #bg-dropdown backdropFilter must be none, got ${listCheck.backdropFilter}`);
    }

    const themeName = dark ? 'dark' : 'light';
    const formName = mobile ? 'mobile' : 'desktop';
    await page.screenshot({ path: join(EVIDENCE_DIR, `${formName}-list-${themeName}.png`) });

    // 2. 打开详情视图并注入长消息流
    await page.evaluate(async (sid) => {
      const row = document.querySelector('#bg-dropdown .bg-task-row');
      if (row) row.click();
      else {
        const m = await import('/js/bgAgentPopup.js');
        m.openStepPopup(sid, '@扩展与统一投递卡', '对齐 Stand 面板设计规范并修复底部悬浮栏遮挡末条消息');
      }
    }, SID);
    await page.waitForSelector('.bgagent-overlay .flow-agent-chat', { timeout: 6000 });
    await page.waitForFunction(
      () => document.querySelectorAll('.bgagent-overlay .flow-agent-chat .row').length >= 14,
      { timeout: 6000 },
    );
    await settle(page, 350);

    // 3. 验证首次打开自动吸底 + 底部贯穿 + 末条无遮挡
    const checkBottomState = async (phase) => {
      const metrics = await page.evaluate(() => {
        const overlay = document.querySelector('.bgagent-overlay');
        const modal = overlay?.querySelector('.flow-agent-modal');
        const chat = overlay?.querySelector('.flow-agent-chat');
        const bottomBar = overlay?.querySelector('#bgagent-bottom-bar');
        const titleCapsule = overlay?.querySelector('.bgagent-title-capsule');
        const rows = [...(chat?.querySelectorAll('.row') || [])].filter((r) => r.getClientRects().length > 0);
        const lastRow = rows.at(-1);
        if (!overlay || !modal || !chat || !bottomBar || !lastRow) {
          return { ok: false, reason: 'missing detail DOM elements' };
        }
        const modalCs = getComputedStyle(modal);
        const chatCs = getComputedStyle(chat);
        const modalR = modal.getBoundingClientRect();
        const chatR = chat.getBoundingClientRect();
        const barR = bottomBar.getBoundingClientRect();
        const lastR = lastRow.getBoundingClientRect();
        const titleCs = titleCapsule ? getComputedStyle(titleCapsule) : null;
        return {
          ok: true,
          modalBg: modalCs.backgroundColor,
          modalBackdrop: modalCs.backdropFilter || modalCs.webkitBackdropFilter || 'none',
          modalBox: { x: modalR.x, y: modalR.y, width: modalR.width, height: modalR.height },
          chatBox: { x: chatR.x, y: chatR.y, width: chatR.width, height: chatR.height, bottom: chatR.bottom },
          barBox: { x: barR.x, y: barR.y, width: barR.width, height: barR.height, bottom: barR.bottom },
          lastBox: { x: lastR.x, y: lastR.y, width: lastR.width, height: lastR.height, bottom: lastR.bottom },
          scrollTop: chat.scrollTop,
          scrollHeight: chat.scrollHeight,
          clientHeight: chat.clientHeight,
          scrollWidth: chat.scrollWidth,
          clientWidth: chat.clientWidth,
          overflowX: chatCs.overflowX,
          titleWhiteSpace: titleCs?.whiteSpace || null,
          reserveVar: overlay.style.getPropertyValue('--bgagent-chat-reserve'),
        };
      });
      assert(metrics.ok, `[${tag} ${phase}] ${metrics.reason}`);
      assert(
        metrics.lastBox.y + metrics.lastBox.height <= metrics.barBox.y + 0.5,
        `[${tag} ${phase}] last row occluded by bottom bar: lastBottom=${(metrics.lastBox.y + metrics.lastBox.height).toFixed(1)} > barTop=${metrics.barBox.y.toFixed(1)}`,
      );
      assert(
        Math.abs(metrics.chatBox.bottom - (metrics.modalBox.y + metrics.modalBox.height)) <= 2,
        `[${tag} ${phase}] chat container does not extend to modal bottom (underpass): chatBottom=${metrics.chatBox.bottom} vs modalBottom=${metrics.modalBox.y + metrics.modalBox.height}`,
      );
      assert(
        metrics.scrollWidth <= metrics.clientWidth + 1,
        `[${tag} ${phase}] detail chat horizontal overflow: ${metrics.scrollWidth} > ${metrics.clientWidth}`,
      );
      if (!mobile) {
        assert(isOpaqueCssBg(metrics.modalBg), `[${tag} ${phase}] desktop modal must be opaque, got ${metrics.modalBg}`);
        assert(metrics.modalBackdrop === 'none', `[${tag} ${phase}] desktop modal backdrop must be none, got ${metrics.modalBackdrop}`);
        assert(metrics.titleWhiteSpace === 'nowrap', `[${tag} ${phase}] desktop title capsule must be single-line nowrap, got ${metrics.titleWhiteSpace}`);
      } else {
        assert(Math.abs(metrics.modalBox.width - width) <= 1 && Math.abs(metrics.modalBox.height - height) <= 1, `[${tag} ${phase}] mobile modal must be fullscreen`);
      }
      return metrics;
    };

    const initialMetrics = await checkBottomState('initial');

    // 4. 验证手动上滑后再回底仍完整露出
    await page.evaluate(() => {
      const chat = document.querySelector('.bgagent-overlay .flow-agent-chat');
      if (chat) {
        chat.style.scrollBehavior = 'auto';
        chat.scrollTop = 120;
      }
    });
    await settle(page, 100);
    await page.evaluate(() => {
      const chat = document.querySelector('.bgagent-overlay .flow-agent-chat');
      if (chat) {
        chat.scrollTop = chat.scrollHeight;
      }
    });
    await settle(page, 140);
    await checkBottomState('manual-scroll-bottom');

    // 5. 验证流式新消息到达时自动吸底且无遮挡
    await s.frame({
      type: 'bgAgentStep',
      nodeSessionId: SID,
      kind: 'ai',
      text: '增量新消息：自动吸底后同样必须完整显示在底部胶囊上方，绝不被遮挡。',
      timestamp: CLOCK - 2e3,
    });
    await settle(page, 240);
    const liveMetrics = await checkBottomState('live-append');

    await page.screenshot({ path: join(EVIDENCE_DIR, `${formName}-detail-${themeName}.png`) });

    if (!mobile) {
      const iconSizes = await page.evaluate(() => {
        const infoSvg = document.querySelector('#bgagent-info-fab svg')?.getBoundingClientRect();
        const expandSvg = document.querySelector('#bgagent-expand-fab svg')?.getBoundingClientRect();
        return {
          infoW: infoSvg ? infoSvg.width : 0,
          infoH: infoSvg ? infoSvg.height : 0,
          expandW: expandSvg ? expandSvg.width : 0,
          expandH: expandSvg ? expandSvg.height : 0,
        };
      });
      assert(iconSizes.infoW >= 16 && iconSizes.infoH >= 16, `[${tag}] #bgagent-info-fab svg squished: ${JSON.stringify(iconSizes)}`);
      assert(iconSizes.expandW >= 16 && iconSizes.expandH >= 16, `[${tag}] #bgagent-expand-fab svg squished: ${JSON.stringify(iconSizes)}`);

      // 点击展开按钮 -> 展开态验证与实拍
      await page.locator('#bgagent-expand-fab').click();
      await settle(page, 320);
      const expandedMetrics = await checkBottomState('expanded');
      assert(expandedMetrics.modalBox.width > liveMetrics.modalBox.width + 200, `[${tag}] expanded modal width did not grow: ${expandedMetrics.modalBox.width} vs ${liveMetrics.modalBox.width}`);
      assert(expandedMetrics.modalBox.height > liveMetrics.modalBox.height + 50, `[${tag}] expanded modal height did not grow: ${expandedMetrics.modalBox.height} vs ${liveMetrics.modalBox.height}`);
      await page.screenshot({ path: join(EVIDENCE_DIR, `${formName}-detail-expanded-${themeName}.png`) });

      // 再次点击 -> 还原态验证
      await page.locator('#bgagent-expand-fab').click();
      await settle(page, 320);
      const restoredMetrics = await checkBottomState('restored');
      assert(Math.abs(restoredMetrics.modalBox.width - liveMetrics.modalBox.width) <= 2, `[${tag}] restored modal width mismatch: ${restoredMetrics.modalBox.width} vs ${liveMetrics.modalBox.width}`);
    }

    console.log(`PASS ${tag}`, JSON.stringify({
      listOverflowX: listCheck.scrollWidth - listCheck.clientWidth,
      initialLastBottom: +(initialMetrics.lastBox.y + initialMetrics.lastBox.height).toFixed(1),
      liveLastBottom: +(liveMetrics.lastBox.y + liveMetrics.lastBox.height).toFixed(1),
      barTop: +liveMetrics.barBox.y.toFixed(1),
      clearance: +(liveMetrics.barBox.y - (liveMetrics.lastBox.y + liveMetrics.lastBox.height)).toFixed(1),
      reserve: liveMetrics.reserveVar,
    }));
  } finally {
    await s.close();
  }
}

const pwRes = loadPlaywright();
const pw = pwRes.mod.playwright || pwRes.mod;
const { browser } = await launchBrowser(pw);
try {
  await runCase(browser, { tag: 'desktop-light', dark: false, mobile: false, width: 1440, height: 900 });
  await runCase(browser, { tag: 'desktop-dark', dark: true, mobile: false, width: 1440, height: 900 });
  await runCase(browser, { tag: 'mobile-light', dark: false, mobile: true, width: 390, height: 844 });
  await runCase(browser, { tag: 'mobile-dark', dark: true, mobile: true, width: 390, height: 844 });
  console.log('bg-agent-panel-polish: ALL GREEN');
} finally {
  await browser.close();
}
