#!/usr/bin/env node
// tests/panel-viewport-fab-capsule.spec.mjs
// ─────────────────────────────────────────────────────────────────────────────
// 面板视角悬浮按钮（Viewport FAB）与同角位多钮自动合胶囊（Action Pill Group）E2E 回归
// 覆盖：桌面暗色 (1440×900)、桌面亮色 (1440×900)、手机端 (390×844)
// 验证：
//   1. mountCornerFabs 单钮呈标准圆形 .g2-fab，>=2 钮自动合成为 .stand-fab-group.is-pill.action-pill-group，
//      子按钮 (.stand-fab-pill-btn) 无多余独立圆形边框/背景/投影，且支持 setCorner 动态切换
//   2. Secrets 面板桌面与手机端均挂载右上刷新 + 右下新建视角悬浮按钮，零遮挡、零溢出
//   3. BgAgent 浮层右上角 .bgagent-header-actions 自动合成为 .action-pill-group 胶囊，子按钮无内圆边
//   4. 手机端 (390×844) 避让 #mobile-dock 底部导航栏与安全区，零遮挡、零横向溢出
//
// 用法：
//   node tests/panel-viewport-fab-capsule.spec.mjs [--shots <dir>] [--no-shots]
// ─────────────────────────────────────────────────────────────────────────────
import { mkdirSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { launchBrowser, loadPlaywright, createSession, settle } from '../scripts/lib/visual-harness.mjs';

const args = process.argv.slice(2);
const noShots = args.includes('--no-shots');
const shotsIdx = args.indexOf('--shots');
const shotsDir = shotsIdx >= 0 && args[shotsIdx + 1]
  ? resolve(args[shotsIdx + 1])
  : resolve('D:/stand/stand/.stand/tmp/task-4509-17d67b23/evidence');

if (!noShots) mkdirSync(shotsDir, { recursive: true });

const API_ROUTES = {
  '/api/nf-authcheck': { status: 204 },
  '/api/neblink/status': {
    body: {
      loggedIn: true,
      device: { id: 'd1', name: 'DESKTOP-SPE3UDA', platform: 'windows', displayName: '本机', email: 'kaimashiro@qq.com' },
      peers: [{ id: 'd2', deviceId: 'd2', name: 'MacBook-Pro', platform: 'macos', online: true }],
    },
  },
  '/api/friends': { body: { friends: [], incoming: [], outgoing: [] } },
  '/api/conversations': { body: [] },
  '/api/bots': { body: { bots: [] } },
  '/api/projects': { body: { projects: [], unmounted: [] } },
  '/api/secrets': {
    body: {
      secrets: [
        { name: 'openai-api-key', envVar: 'OPENAI_API_KEY', purpose: 'OpenAI API', tags: ['llm', 'prod'], updatedAt: 1796793000000 },
        { name: 'aliyun-oss', envVar: 'ALIYUN_OSS_KEY', purpose: 'OSS Storage', tags: ['storage'], updatedAt: 1796792000000 },
      ],
    },
  },
};

let passed = 0;
let failed = 0;
function check(label, cond, detail = '') {
  if (cond) {
    passed += 1;
    console.log(`  PASS  ${label}${detail ? ` — ${detail}` : ''}`);
  } else {
    failed += 1;
    console.error(`  FAIL  ${label}${detail ? ` — ${detail}` : ''}`);
  }
}

async function runScenario(browser, sc) {
  const session = await createSession(browser, {
    width: sc.viewport.width,
    height: sc.viewport.height,
    colorScheme: sc.dark ? 'dark' : 'light',
    hasTouch: sc.mobile,
    isMobile: sc.mobile,
    apiStubs: API_ROUTES,
  });
  try {
    await session.boot({
      sessionId: `fab-capsule-${sc.name}`,
      config: { llm: { providers: {} }, features: { friends: true, bots: true } },
      sessions: [{ id: `fab-capsule-${sc.name}`, name: 'Spider', agentName: 'Spider', sessionKind: 'bot', botId: 'bot-default' }],
    });
    const page = session.page;
    await settle(page, 600);

    // 1. Test mountCornerFabs single-button circle vs multi-button auto-capsule + dynamic setCorner
    const fabContract = await page.evaluate(async () => {
      const { mountCornerFabs } = await import('/js/components/viewportFabs.js');
      const host = document.createElement('div');
      host.id = 'test-fab-host';
      host.style.cssText = 'position:fixed;inset:0;pointer-events:none;z-index:9999;';
      document.body.appendChild(host);

      const handle = mountCornerFabs(host, {
        tr: [{ id: 'test-single-fab', icon: 'refresh-cw', label: 'Refresh' }],
        br: [
          { id: 'test-pill-1', icon: 'code', label: 'Source' },
          { id: 'test-pill-2', icon: 'plus', label: 'New' },
        ],
      });

      const readStyle = (el) => {
        const cs = getComputedStyle(el);
        const rect = el.getBoundingClientRect();
        return {
          width: Math.round(rect.width),
          height: Math.round(rect.height),
          borderRadius: cs.borderRadius,
          borderTopWidth: cs.borderTopWidth,
          backgroundColor: cs.backgroundColor,
          boxShadow: cs.boxShadow,
          backdropFilter: cs.backdropFilter || cs.webkitBackdropFilter || '',
          overflow: cs.overflow,
        };
      };

      const singleEl = host.querySelector('#test-single-fab');
      const single = singleEl ? {
        isCircleClass: singleEl.classList.contains('g2-fab'),
        ...readStyle(singleEl),
      } : null;

      const groupEl = host.querySelector('.stand-fab-group.is-pill.action-pill-group');
      const child1 = host.querySelector('#test-pill-1');
      const child2 = host.querySelector('#test-pill-2');
      const capsule = groupEl && child1 && child2 ? {
        group: readStyle(groupEl),
        child1: { ...readStyle(child1), hasPillBtnClass: child1.classList.contains('stand-fab-pill-btn') },
        child2: { ...readStyle(child2), hasPillBtnClass: child2.classList.contains('stand-fab-pill-btn') },
      } : null;

      // Dynamic toggle: 2 -> 1 -> 2
      handle.setCorner('br', [{ id: 'test-pill-only', icon: 'plus', label: 'New' }]);
      const afterCollapseSingle = Boolean(host.querySelector('#test-pill-only.g2-fab')) && !host.querySelector('.stand-fab-group--br');
      handle.setCorner('br', [
        { id: 'test-pill-a', icon: 'code', label: 'Source' },
        { id: 'test-pill-b', icon: 'plus', label: 'New' },
      ]);
      const afterExpandCapsule = Boolean(host.querySelector('.stand-fab-group--br.is-pill.action-pill-group'));

      handle.destroy();
      host.remove();
      return { single, capsule, afterCollapseSingle, afterExpandCapsule };
    });

    check(`${sc.name}/viewportFabs single-button circle`, Boolean(
      fabContract.single?.isCircleClass &&
      fabContract.single.width === fabContract.single.height &&
      fabContract.single.boxShadow !== 'none'
    ), JSON.stringify(fabContract.single));

    check(`${sc.name}/viewportFabs multi-button auto-capsule`, Boolean(
      fabContract.capsule &&
      fabContract.capsule.group.width > fabContract.capsule.group.height &&
      fabContract.capsule.group.overflow === 'visible' &&
      fabContract.capsule.group.boxShadow !== 'none' &&
      fabContract.capsule.child1.hasPillBtnClass &&
      fabContract.capsule.child1.borderTopWidth === '0px' &&
      fabContract.capsule.child1.backgroundColor === 'rgba(0, 0, 0, 0)' &&
      fabContract.capsule.child1.boxShadow === 'none' &&
      fabContract.capsule.child2.borderTopWidth === '0px' &&
      fabContract.capsule.child2.backgroundColor === 'rgba(0, 0, 0, 0)' &&
      fabContract.capsule.child2.boxShadow === 'none'
    ), JSON.stringify(fabContract.capsule));

    check(`${sc.name}/viewportFabs dynamic setCorner 2->1->2`,
      fabContract.afterCollapseSingle && fabContract.afterExpandCapsule);

    // 2. Test Secrets Panel (desktop + mobile viewport FABs, zero occlusion, zero overflow)
    await page.evaluate(async () => {
      const { openSecretsPanel } = await import('/js/secretsPanel.js');
      openSecretsPanel();
    });
    await settle(page, 400);

    const secretsMetrics = await page.evaluate((isMobile) => {
      const refreshId = isMobile ? 'mobile-secrets-refresh-fab' : 'secrets-refresh-fab';
      const addId = isMobile ? 'mobile-secrets-add-fab' : 'secrets-add-fab';
      const refreshEl = document.getElementById(refreshId);
      const addEl = document.getElementById(addId);
      const closeEl = isMobile
        ? document.querySelector('#secrets-overlay .mfs-back')
        : document.getElementById('secrets-modal-close');
      const dockEl = isMobile ? document.getElementById('mobile-dock') : null;
      const ovEl = document.getElementById('secrets-overlay');
      const dockVisibleAboveOverlay = dockEl && ovEl
        ? (parseInt(getComputedStyle(ovEl).zIndex || '0', 10) <= parseInt(getComputedStyle(dockEl).zIndex || '0', 10))
        : false;

      const rect = (el) => el ? el.getBoundingClientRect() : null;
      const rRefresh = rect(refreshEl);
      const rAdd = rect(addEl);
      const rClose = rect(closeEl);
      const rDock = dockVisibleAboveOverlay ? rect(dockEl) : null;

      const overlaps = (a, b) => !!(a && b && a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top);
      const hitAt = (r) => r ? document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2)?.closest('button')?.id || '' : '';

      return {
        hasRefresh: Boolean(refreshEl && rRefresh.width > 0),
        hasAdd: Boolean(addEl && rAdd.width > 0),
        refreshHit: hitAt(rRefresh),
        addHit: hitAt(rAdd),
        refreshOverlapsClose: overlaps(rRefresh, rClose),
        addOverlapsDock: overlaps(rAdd, rDock),
        addBottomInset: rAdd ? Math.round(window.innerHeight - rAdd.bottom) : 0,
        overflowX: document.documentElement.scrollWidth > window.innerWidth + 1,
      };
    }, sc.mobile);

    check(`${sc.name}/secrets-panel corner FABs mounted & hit`,
      secretsMetrics.hasRefresh && secretsMetrics.hasAdd &&
      secretsMetrics.refreshHit.includes('secrets-refresh-fab') &&
      secretsMetrics.addHit.includes('secrets-add-fab') &&
      !secretsMetrics.refreshOverlapsClose &&
      !secretsMetrics.addOverlapsDock &&
      secretsMetrics.addBottomInset >= 12 &&
      !secretsMetrics.overflowX,
      JSON.stringify(secretsMetrics));

    if (!noShots) {
      await page.screenshot({ path: join(shotsDir, `${sc.name}-secrets.png`) });
    }

    await page.evaluate(async () => {
      const { closeSecretsPanel } = await import('/js/secretsPanel.js');
      closeSecretsPanel();
    });
    await settle(page, 200);

    // 3. Test BgAgentPopup header actions merged capsule (.bgagent-header-actions.ui-pill-group.action-pill-group)
    await page.evaluate(async () => {
      const { openStepPopup } = await import('/js/bgAgentPopup.js');
      openStepPopup('bg-test-1', { title: 'Test Agent', kind: 'subagent' });
    });
    await settle(page, 400);

    const bgMetrics = await page.evaluate((isMobile) => {
      if (isMobile) {
        const backBtn = document.querySelector('#bgagent-popup-overlay .mfs-back, .flow-agent-overlay .mfs-back');
        return {
          ok: true,
          mobile: true,
          hasBack: Boolean(backBtn && backBtn.getBoundingClientRect().width > 0),
          overflowX: document.documentElement.scrollWidth > window.innerWidth + 1,
        };
      }
      const group = document.querySelector('.bgagent-header-actions');
      const info = document.getElementById('bgagent-info-fab');
      const expand = document.getElementById('bgagent-expand-fab');
      if (!group || !info || !expand) return { ok: false };
      const csGroup = getComputedStyle(group);
      const csInfo = getComputedStyle(info);
      const csExpand = getComputedStyle(expand);
      const rGroup = group.getBoundingClientRect();
      return {
        ok: true,
        mobile: false,
        hasClasses: group.classList.contains('ui-pill-group') && group.classList.contains('action-pill-group'),
        groupWidth: Math.round(rGroup.width),
        groupHeight: Math.round(rGroup.height),
        groupShadow: csGroup.boxShadow !== 'none',
        infoBorder: csInfo.borderTopWidth,
        infoBg: csInfo.backgroundColor,
        infoShadow: csInfo.boxShadow,
        expandBorder: csExpand.borderTopWidth,
        expandBg: csExpand.backgroundColor,
        expandShadow: csExpand.boxShadow,
        overflowX: document.documentElement.scrollWidth > window.innerWidth + 1,
      };
    }, sc.mobile);

    if (sc.mobile) {
      check(`${sc.name}/bgagent-popup mobile back FAB & zero overflow`,
        Boolean(bgMetrics.ok && bgMetrics.hasBack && !bgMetrics.overflowX),
        JSON.stringify(bgMetrics));
    } else {
      check(`${sc.name}/bgagent-header-actions merged capsule & borderless children`, Boolean(
        bgMetrics.ok &&
        bgMetrics.hasClasses &&
        bgMetrics.groupWidth > bgMetrics.groupHeight &&
        bgMetrics.groupShadow &&
        bgMetrics.infoBorder === '0px' &&
        bgMetrics.infoBg === 'rgba(0, 0, 0, 0)' &&
        bgMetrics.infoShadow === 'none' &&
        bgMetrics.expandBorder === '0px' &&
        bgMetrics.expandBg === 'rgba(0, 0, 0, 0)' &&
        bgMetrics.expandShadow === 'none' &&
        !bgMetrics.overflowX
      ), JSON.stringify(bgMetrics));
    }

    if (!noShots) {
      await page.screenshot({ path: join(shotsDir, `${sc.name}-bgagent.png`) });
    }
  } finally {
    await session.close();
  }
}

const pwLoader = loadPlaywright();
const { browser } = await launchBrowser(pwLoader.mod, {});
const scenarios = [
  { name: 'desktop-dark', mobile: false, dark: true, viewport: { width: 1440, height: 900 } },
  { name: 'desktop-light', mobile: false, dark: false, viewport: { width: 1440, height: 900 } },
  { name: 'mobile-light', mobile: true, dark: false, viewport: { width: 390, height: 844 } },
];

try {
  for (const sc of scenarios) {
    await runScenario(browser, sc);
  }
} finally {
  await browser.close();
}

console.log(`\npanel-viewport-fab-capsule: ${passed} PASS / ${failed} FAIL`);
if (failed > 0) process.exit(1);
