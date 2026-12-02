#!/usr/bin/env node
// mobile-top-chrome.spec.mjs — 手机端顶部悬浮件运行时几何闸（mobile-chrome-spec.md §3）。
//
// 判据（真实 Chromium，390×844 / 360×780 / 430×932 × dark / light + 桌面对照）：
//   G1 左返回/关闭圆钮：48×48px、border-radius: 50%、box-shadow: none、backdrop-filter !== none、
//      top === 16、left === 16（含 safe-area）、与标题胶囊零重叠。
//   G2 居中标题胶囊：height >= 48px、border-radius: 999px、top === 16、居中且不越界、
//      不出现 text-overflow: ellipsis + nowrap 截断、scrollWidth/scrollHeight <= client + 1。
//   G3 右侧动作槽/动作钮：top === 16、right === 16（rightGap ~ 16）、不越界、与标题胶囊零重叠。
//   G4 桌面零改动：1280×800 无 body.mobile-layer，桌面按钮与弹窗保持原形态。
//
// 用法：node tests/mobile-top-chrome.spec.mjs [--subset=me,lightbox,group-create,...] [--shots-dir=<dir>]
// 退出码：0 = 绿；1 = 红；2 = 环境跳过（CI 下算红）。
import { mkdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { loadPlaywright, launchBrowser, createSession, settle } from '../scripts/lib/visual-harness.mjs';

const args = process.argv.slice(2);
const subsetArg = (args.find((a) => a.startsWith('--subset=')) || '').slice(9);
const SUBSET = subsetArg ? new Set(subsetArg.split(',').map((s) => s.trim()).filter(Boolean)) : null;
const SHOTS_DIR = (args.find((a) => a.startsWith('--shots-dir=')) || '').slice(12) || null;
if (SHOTS_DIR) mkdirSync(SHOTS_DIR, { recursive: true });

const isCI = () => Boolean(process.env.CI || process.env.GITLAB_CI || process.env.GITHUB_ACTIONS);
const skip = (msg) => {
  if (isCI()) { console.error(`mobile-top-chrome: FAIL (CI): ${msg}`); process.exit(1); }
  console.error(`mobile-top-chrome: SKIP: ${msg}`);
  process.exit(2);
};

let mod;
try { ({ mod } = loadPlaywright()); } catch (e) { skip(e.message); }
let browser;
try { ({ browser } = await launchBrowser(mod)); } catch (e) { skip(e.message); }

const VIEWPORTS = [
  { width: 390, height: 844, tag: '390' },
  { width: 360, height: 780, tag: '360' },
  { width: 430, height: 932, tag: '430' },
];
const THEMES = ['dark', 'light'];

const API_STUBS = {
  '/api/nf-authcheck': { status: 204 },
  '/api/neblink/status': { body: { loggedIn: true, device: { id: 'd1', name: 'DESKTOP-SPE3UDA', platform: 'windows', displayName: '本机', email: 'kaimashiro@qq.com' }, peers: [] } },
  '/api/projects': { body: { projects: [{ name: 'Kai BP', workspace: 'D:\\projects\\kai-bp', agentFile: '', createdAt: 1793940000000, description: 'BP' }], unmounted: [] } },
  '/api/canvas-favorites': { body: { list: [] } },
  '/api/plugins': { body: { plugins: [{ name: 'stand-dev', version: '1.0.0', enabled: true, description: 'dev' }] } },
  '/api/usage': { body: { summary: { totalTokens: 100, totalCost: 0 }, byModel: [] } },
  '/api/reminders': { body: { reminders: [] } },
  '/api/daemons': { body: { daemons: [] } },
  '/api/background': { body: { tasks: [] } },
  '/api/todos': { body: { items: [{ id: 't1', title: '待办项', done: false, priority: 'high', createdAt: 1793940000000 }] } },
  '/api/friends': { body: { friends: [{ userId: 'f1', name: 'Alice', remark: '测试备注', bio: '测试简介', status: 'online' }], groups: [] } },
  '/api/profile/sync-status': { body: { friendBio: 'synced' } },
};

const overlap = (a, b) => {
  if (!a || !b) return false;
  return !(a.right <= b.left + 0.5 || b.right <= a.left + 0.5 || a.bottom <= b.top + 0.5 || b.bottom <= a.top + 0.5);
};

const MEASURE_CHROME = (spec) => {
  const vw = window.innerWidth;
  const vis = (sel) => {
    if (!sel) return null;
    for (const el of document.querySelectorAll(sel)) {
      const cs = getComputedStyle(el);
      if (cs.display === 'none' || cs.visibility === 'hidden' || parseFloat(cs.opacity) === 0) continue;
      const r = el.getBoundingClientRect();
      if (r.width <= 0 || r.height <= 0) continue;
      return {
        cls: String(el.className || el.id || '').trim(),
        w: +r.width.toFixed(1),
        h: +r.height.toFixed(1),
        top: +r.top.toFixed(1),
        left: +r.left.toFixed(1),
        right: +r.right.toFixed(1),
        bottom: +r.bottom.toFixed(1),
        rightGap: +(vw - r.right).toFixed(1),
        radius: cs.borderRadius,
        shadow: cs.boxShadow,
        blur: cs.backdropFilter,
        whiteSpace: cs.whiteSpace,
        textOverflow: cs.textOverflow,
        sw: el.scrollWidth,
        cw: el.clientWidth,
        sh: el.scrollHeight,
        ch: el.clientHeight,
        focusVisible: el.matches(':focus-visible'),
        outlineW: parseFloat(cs.outlineWidth) || 0,
        outlineStyle: cs.outlineStyle,
        text: (el.textContent || '').trim(),
      };
    }
    return null;
  };
  return {
    vw,
    left: spec.left ? vis(spec.left) : null,
    capsule: spec.capsule ? vis(spec.capsule) : null,
    right: spec.right ? vis(spec.right) : null,
    headerBand: spec.band ? vis(spec.band) : null,
    forbidden: spec.forbidden ? vis(spec.forbidden) : null,
  };
};

const SCENARIOS = [
  {
    id: 'me',
    left: '.mobile-page[data-page="me"].live .mobile-back-btn',
    capsule: '.mobile-page[data-page="me"].live .mobile-panel-capsule',
    right: '.mobile-page[data-page="me"].live .mobile-panel-actions',
    band: '.mobile-page[data-page="me"].live .mobile-page-header',
    open: async (page) => {
      await page.evaluate(async () => {
        const nav = await import('/js/mobile/navController.js');
        nav.dockTo('workbench');
        nav.pushPage('me');
      });
      await page.waitForSelector('.mobile-page[data-page="me"].live', { timeout: 10000 });
    },
  },
  {
    id: 'favorites',
    left: '#canvas-fav-page .mobile-back-btn',
    capsule: '#canvas-fav-page .mobile-panel-capsule',
    right: '#canvas-fav-page .mobile-panel-actions',
    band: '#canvas-fav-page .mobile-page-header',
    forbidden: '.cfp-bar, .cfp-back',
    open: async (page) => {
      await page.evaluate(async () => {
        const { openFavoritesPage } = await import('/js/canvasFavoritesPage.js');
        openFavoritesPage();
      });
      await page.waitForSelector('#canvas-fav-page', { timeout: 10000 });
    },
  },
  {
    id: 'settings',
    left: '.mobile-page[data-page="settings"].live .mobile-back-btn',
    capsule: '.mobile-page[data-page="settings"].live .mobile-panel-capsule',
    right: '.mobile-page[data-page="settings"].live .mobile-panel-actions',
    band: '.mobile-page[data-page="settings"].live .mobile-page-header',
    open: async (page) => {
      await page.evaluate(async () => {
        const nav = await import('/js/mobile/navController.js');
        nav.dockTo('workbench');
        nav.pushPage('settings');
      });
      await page.waitForSelector('.mobile-page[data-page="settings"].live', { timeout: 10000 });
    },
  },
  {
    id: 'search',
    left: '.mobile-page[data-page="search"].live .mobile-back-btn',
    capsule: '.mobile-page[data-page="search"].live .mobile-panel-capsule',
    right: '.mobile-page[data-page="search"].live .mobile-panel-actions',
    open: async (page) => {
      await page.evaluate(async () => {
        const nav = await import('/js/mobile/navController.js');
        nav.pushPage('search');
      });
      await page.waitForSelector('.mobile-page[data-page="search"].live', { timeout: 10000 });
    },
  },
  {
    id: 'profile',
    left: '.mobile-page[data-page="profile"].live .mobile-back-btn',
    capsule: '.mobile-page[data-page="profile"].live .mobile-panel-capsule',
    right: '.mobile-page[data-page="profile"].live .mobile-panel-actions',
    open: async (page) => {
      await page.evaluate(async () => {
        const nav = await import('/js/mobile/navController.js');
        nav.pushPage('profile');
      });
      await page.waitForSelector('.mobile-page[data-page="profile"].live', { timeout: 10000 });
    },
  },
  {
    id: 'lightbox',
    left: '.nf-lightbox .nf-lightbox-close',
    right: '.nf-lightbox .nf-lightbox-fav',
    rightIsFab: true,
    open: async (page) => {
      await page.evaluate(async () => {
        const { openLightbox } = await import('/js/lightbox.js');
        const svg = 'data:image/svg+xml;utf8,' + encodeURIComponent('<svg xmlns="http://www.w3.org/2000/svg" width="300" height="300"><rect width="300" height="300" fill="#334"/></svg>');
        openLightbox(svg, 'sample.png', '/workspace/sample.png');
      });
      await page.waitForSelector('.nf-lightbox', { timeout: 10000 });
    },
  },
  {
    id: 'group-create',
    left: '#fm-group-create-overlay .mobile-back-btn',
    capsule: '#fm-group-create-overlay .mobile-panel-capsule',
    right: '#fm-group-create-overlay .mobile-panel-actions',
    forbidden: '#fm-group-create-overlay .fm-pick-header',
    open: async (page) => {
      await page.evaluate(async () => {
        const { openCreateGroupDialog } = await import('/js/friendGroups.js');
        openCreateGroupDialog();
      });
      await page.waitForSelector('#fm-group-create-overlay', { timeout: 10000 });
    },
  },
  {
    id: 'bgagent-popup',
    left: '.bgagent-overlay .mfs-back',
    capsule: '.bgagent-overlay .mobile-panel-capsule',
    right: '.bgagent-overlay .bgagent-more',
    open: async (page) => {
      await page.evaluate(async () => {
        const { openStepPopup } = await import('/js/bgAgentPopup.js');
        openStepPopup('bg1', 'Worker-Alpha-Long-Title-Wrapping-Check', 'Task');
      });
      await page.waitForSelector('.bgagent-overlay', { timeout: 10000 });
    },
  },
  {
    id: 'profile-modal',
    left: '.pf-modal-overlay .mfs-back, .cfg-modal-overlay .mfs-back',
    capsule: '.cfg-modal-overlay .mobile-panel-capsule',
    forbidden: '.cfg-modal-overlay .cfg-modal-title',
    open: async (page) => {
      await page.evaluate(async () => {
        const { openFriendProfile } = await import('/js/profileFace.js');
        await openFriendProfile({ userId: 'f1', name: 'Alice', remark: '备注', bio: '简介' });
      });
      await page.waitForSelector('.pf-modal', { timeout: 10000 });
    },
  },
  {
    id: 'settings-profile',
    left: '#settings-profile-overlay .mfs-back',
    capsule: '#settings-profile-overlay .mobile-panel-capsule',
    forbidden: '#settings-profile-overlay .cfg-modal-title',
    open: async (page) => {
      await page.evaluate(async () => {
        const { openProfileFace } = await import('/js/settingsIdentity.js');
        openProfileFace();
      });
      await page.waitForSelector('#settings-profile-overlay', { timeout: 10000 });
    },
  },
  {
    id: 'canvas-doc',
    left: '.mf-cv-toolbar .mf-cv-close',
    capsule: '.mf-strip-chip.on',
    right: '.mf-cv-toolbar .mf-cv-stack',
    open: async (page) => {
      await page.evaluate(async () => {
        window.dispatchEvent(new CustomEvent('workspace-open-item', {
          detail: { id: 'file:/tmp/wireframe-desktop.html', itemType: 'html', title: 'wireframe-desktop-very-long-filename.html', content: '<!DOCTYPE html><html><body><h1>Hello</h1></body></html>', pinned: true, absPath: '/tmp/wireframe-desktop.html', size: 50 },
        }));
        const nav = await import('/js/mobile/navController.js');
        nav.dockTo('canvas');
      });
      await page.waitForSelector('.mobile-page[data-page="canvas"].live .mf-strip-chip.on', { timeout: 10000 });
    },
  },
  {
    id: 'canvas-stack',
    capsule: '.mf-stack-head .mobile-panel-capsule',
    right: '.mf-stack-head .mf-stack-x',
    open: async (page) => {
      await page.evaluate(async () => {
        window.dispatchEvent(new CustomEvent('workspace-open-item', {
          detail: { id: 'file:/tmp/a.md', itemType: 'markdown', title: 'a.md', content: '# A', pinned: true, absPath: '/tmp/a.md', size: 3 },
        }));
        window.dispatchEvent(new CustomEvent('workspace-open-item', {
          detail: { id: 'file:/tmp/b.md', itemType: 'markdown', title: 'b.md', content: '# B', pinned: true, absPath: '/tmp/b.md', size: 3 },
        }));
        const nav = await import('/js/mobile/navController.js');
        nav.dockTo('canvas');
        setTimeout(() => document.querySelector('.mf-cv-stack')?.click(), 150);
      });
      await page.waitForSelector('.mf-stack-view:not([hidden])', { timeout: 10000 });
    },
  },
  {
    id: 'tasks',
    left: '.mobile-page[data-page="tasks"].live .mobile-back-btn',
    right: '.mobile-page[data-page="tasks"].live .ta-pill',
    open: async (page) => {
      await page.evaluate(async () => {
        const nav = await import('/js/mobile/navController.js');
        nav.pushPage('tasks');
      });
      await page.waitForSelector('.mobile-page[data-page="tasks"].live .ta-pill', { timeout: 10000 });
    },
  },
  {
    id: 'chat',
    left: '#mobile-fab-layer .mh-chrome-btn[data-chrome="tasks"]',
    right: '#mobile-fab-layer .mh-chrome-btn[data-chrome="search"]',
    open: async (page) => {
      await page.evaluate(async () => {
        const nav = await import('/js/mobile/navController.js');
        nav.dockTo('chat');
      });
      await page.waitForSelector('#mobile-fab-layer .mh-chrome-btn[data-chrome="tasks"]', { timeout: 10000 });
    },
  },
];

const targetScenarios = SUBSET ? SCENARIOS.filter((s) => SUBSET.has(s.id)) : SCENARIOS;
const failures = [];
const readings = [];

try {
  for (const theme of THEMES) {
    for (const vp of VIEWPORTS) {
      for (const sc of targetScenarios) {
        const session = await createSession(browser, {
          width: vp.width, height: vp.height, hasTouch: true, isMobile: true, colorScheme: theme, apiStubs: API_STUBS,
        });
        try {
          await session.boot({ config: { llm: { providers: {} }, features: { friends: true } }, sessionId: 'top-chrome', messages: [] });
          await sc.open(session.page);
          await settle(session.page, 200);
          const m = await session.page.evaluate(MEASURE_CHROME, {
            left: sc.left || null, capsule: sc.capsule || null, right: sc.right || null, band: sc.band || null, forbidden: sc.forbidden || null,
          });
          readings.push({ id: sc.id, vp: vp.tag, theme, ...m });
          if (SHOTS_DIR && vp.tag === '390' && theme === 'dark') {
            await session.page.screenshot({
              path: join(SHOTS_DIR, `${sc.id}__390_dark.png`),
              clip: { x: 0, y: 0, width: vp.width, height: 150 },
              animations: 'disabled',
            });
          }

          const tag = `[${sc.id} ${vp.tag} ${theme}]`;
          if (m.forbidden) {
            failures.push(`${tag} 发现已退役私有顶栏: ${m.forbidden.cls}`);
          }
          if (sc.left) {
            if (!m.left) failures.push(`${tag} 缺失左按钮 (${sc.left})`);
            else {
              if (Math.abs(m.left.w - 48) > 1 || Math.abs(m.left.h - 48) > 1) failures.push(`${tag} 左按钮尺寸 ${m.left.w}x${m.left.h} !== 48x48`);
              if (m.left.radius !== '50%' && m.left.radius !== '999px') failures.push(`${tag} 左按钮圆角 ${m.left.radius} 非圆形`);
              if (m.left.shadow !== 'none') failures.push(`${tag} 左按钮带多余阴影 ${m.left.shadow}`);
              if (!m.left.blur || m.left.blur === 'none') failures.push(`${tag} 左按钮无毛玻璃`);
              if (m.left.focusVisible || (m.left.outlineStyle !== 'none' && m.left.outlineW > 0)) {
                failures.push(`${tag} 左按钮打开时不得自动出现焦点环 (focusVisible=${m.left.focusVisible}, outline=${m.left.outlineW}px ${m.left.outlineStyle})`);
              }
              if (Math.abs(m.left.top - 16) > 1 || Math.abs(m.left.left - 16) > 1) failures.push(`${tag} 左按钮位置 top=${m.left.top} left=${m.left.left} !== 16`);
            }
          }
          if (sc.capsule) {
            if (!m.capsule) failures.push(`${tag} 缺失标题胶囊 (${sc.capsule})`);
            else {
              if (m.capsule.h < 47) failures.push(`${tag} 胶囊高度 ${m.capsule.h} < 48`);
              if (m.capsule.radius !== '999px') failures.push(`${tag} 胶囊圆角 ${m.capsule.radius} !== 999px`);
              if (Math.abs(m.capsule.top - 16) > 2) failures.push(`${tag} 胶囊 top=${m.capsule.top} !== 16`);
              if (m.capsule.left < 0 || m.capsule.right > m.vw) failures.push(`${tag} 胶囊越界 left=${m.capsule.left} right=${m.capsule.right} vw=${m.vw}`);
              if (m.capsule.textOverflow === 'ellipsis' && m.capsule.whiteSpace === 'nowrap') failures.push(`${tag} 胶囊仍用 ellipsis+nowrap 截断`);
              if (m.capsule.text.includes('…') || m.capsule.text.includes('...')) failures.push(`${tag} 胶囊文本不得含省略号: "${m.capsule.text}"`);
              if (sc.id === 'canvas-doc' && !m.capsule.text.includes('wireframe-desktop-very-long-filename.html')) {
                failures.push(`${tag} Canvas 文档页胶囊未完整显示长文件名: "${m.capsule.text}"`);
              }
              if (m.capsule.sw > m.capsule.cw + 1 || m.capsule.sh > m.capsule.ch + 1) failures.push(`${tag} 胶囊内容溢出 sw=${m.capsule.sw}/cw=${m.capsule.cw} sh=${m.capsule.sh}/ch=${m.capsule.ch}`);
              if (overlap(m.left, m.capsule)) failures.push(`${tag} 左按钮与胶囊重叠`);
            }
          }
          if (sc.right && m.right) {
            if (Math.abs(m.right.top - 16) > 2 || Math.abs(m.right.rightGap - 16) > 2) {
              failures.push(`${tag} 右动作槽位置 top=${m.right.top} rightGap=${m.right.rightGap} !== 16`);
            }
            if (m.right.focusVisible || (m.right.outlineStyle !== 'none' && m.right.outlineW > 0)) {
              failures.push(`${tag} 右动作钮打开时不得自动出现焦点环 (focusVisible=${m.right.focusVisible}, outline=${m.right.outlineW}px ${m.right.outlineStyle})`);
            }
            if (overlap(m.capsule, m.right)) failures.push(`${tag} 胶囊与右动作槽重叠`);
          }
        } catch (err) {
          failures.push(`[${sc.id} ${vp.tag} ${theme}] 执行失败: ${String(err.message).split('\n')[0]}`);
        } finally {
          await session.close();
        }
      }
    }
  }

  // G4: 桌面端零改动对照（1280x800）
  {
    const session = await createSession(browser, { width: 1280, height: 800, hasTouch: false, isMobile: false, colorScheme: 'dark', apiStubs: API_STUBS });
    try {
      await session.boot({ config: { llm: { providers: {} }, features: { friends: true } }, sessionId: 'top-chrome-desktop', messages: [] });
      const isMobile = await session.page.evaluate(() => document.body.classList.contains('mobile-layer'));
      if (isMobile) failures.push('[desktop 1280] body 不应有 mobile-layer 类');
      await session.page.evaluate(async () => {
        const { openLightbox } = await import('/js/lightbox.js');
        const svg = 'data:image/svg+xml;utf8,' + encodeURIComponent('<svg xmlns="http://www.w3.org/2000/svg" width="300" height="300"><rect width="300" height="300" fill="#334"/></svg>');
        openLightbox(svg, 'sample.png', '/workspace/sample.png');
      });
      await session.page.waitForSelector('.nf-lightbox', { timeout: 10000 });
      const lbDesktop = await session.page.evaluate(() => {
        const btn = document.querySelector('.nf-lightbox-close');
        const r = btn.getBoundingClientRect();
        return { w: +r.width.toFixed(1), h: +r.height.toFixed(1) };
      });
      if (Math.abs(lbDesktop.w - 30) > 1 || Math.abs(lbDesktop.h - 30) > 1) {
        failures.push(`[desktop 1280] lightbox 关闭钮桌面应保持 30x30，实测 ${lbDesktop.w}x${lbDesktop.h}`);
      }
    } finally {
      await session.close();
    }
  }
} finally {
  await browser.close();
}

if (SHOTS_DIR) {
  writeFileSync(join(SHOTS_DIR, 'runtime-readings.json'), JSON.stringify({ readings, failures }, null, 2), 'utf8');
}

if (failures.length) {
  console.error(`mobile-top-chrome.spec: ${failures.length} failure(s):`);
  for (const f of failures) console.error('  ' + f);
  process.exit(1);
}
console.log(`mobile-top-chrome.spec: PASS — ${targetScenarios.length} scenarios × ${VIEWPORTS.length} viewports × ${THEMES.length} themes + desktop parity`);
