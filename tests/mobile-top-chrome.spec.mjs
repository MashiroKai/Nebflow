#!/usr/bin/env node
// mobile-top-chrome.spec.mjs — 手机端顶部悬浮件全量运行时几何闸（mobile-chrome-spec.md §3）。
//
// 判据（真实 Chromium，390×844 / 360×780 / 430×932 × dark / light + 桌面对照）：
//   G1 左返回/关闭圆钮：48×48px、border-radius: 50%/999px、box-shadow !== none（统一 --btn-shadow）、backdrop-filter !== none、
//      top === 16、left === 16（含 safe-area）、无打开自动焦点环、与标题胶囊零重叠。
//   G2 居中标题胶囊：height >= 48px、border-radius: 999px、top === 16、居中且不越界、
//      不出现 text-overflow: ellipsis + nowrap 截断、不含省略号、scrollWidth/scrollHeight <= client + 1。
//      （身份头名字胶囊 .mh-idhead-name 同样禁省略号、禁越界、禁溢出、零重叠。）
//   G3 右侧动作槽/动作钮：top === 16、right === 16（rightGap ~ 16）、不越界、无焦点环、与胶囊零重叠。
//   G4 Dock 根页（messages / contacts / workbench）免检顶栏：不得误挂 .mobile-back-btn / .mobile-panel-capsule。
//   G5 桌面零改动：1280×800 无 body.mobile-layer，桌面按钮与弹窗保持原形态。
//
// 用法：node tests/mobile-top-chrome.spec.mjs [--subset=me,lightbox,...] [--shots-dir=<dir>]
// 退出码：0 = 绿；1 = 红；2 = 环境跳过（CI 下算红）。
import { mkdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { loadPlaywright, launchBrowser, createSession } from '../scripts/lib/visual-harness.mjs';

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

/**
 * 逐级推页：每一级等上一级真正 `.live` 再推下一级（门禁修稳 #4022）。
 *
 * 原形态 `setTimeout(() => nav.pushPage(x), 80)` = 「赌 80ms 够用」：整档尾端负载高时
 * 上一级还没上屏就推下一级，导航控制器丢帧/排队，随后 10s 的 waitForSelector 必然超时
 * （mobile-top-chrome 旧红 12 项的主形态）。这里把「何时可以推下一级」变成可观测条件
 * ——`live` 由 navController 在目标页成为栈顶时挂上（navController.js:2422-2423）。
 */
const pushPages = async (page, ...ids) => {
  for (const id of ids) {
    await page.evaluate(async (p) => {
      const nav = await import('/js/mobile/navController.js');
      nav.pushPage(p);
    }, id);
    await page.waitForSelector(`.mobile-page[data-page="${id}"].live`, { timeout: 10000 });
  }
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
  '/api/neblink/status': { body: { loggedIn: true, device: { id: 'd1', name: 'DESKTOP-SPE3UDA', platform: 'windows', displayName: '本机', email: 'kaimashiro@qq.com' }, peers: [{ id: 'd2', deviceId: 'd2', name: 'MacBook-Pro', platform: 'macos', online: true }] } },
  '/api/projects': { body: { projects: [{ name: 'Kai BP', workspace: 'D:\\projects\\kai-bp', agentFile: '', createdAt: 1793940000000, description: 'BP' }], unmounted: [] } },
  '/api/canvas-favorites': { body: { list: [] } },
  '/api/plugins': { body: { plugins: [{ name: 'stand-dev', version: '1.0.0', enabled: true, description: 'dev' }] } },
  '/api/usage': { body: { summary: { totalTokens: 100, totalCost: 0 }, byModel: [] } },
  '/api/reminders': { body: { reminders: [] } },
  '/api/daemons': { body: { daemons: [{ id: 'daily-sync', name: 'daily-sync', schedule: '0 * * * *', enabled: true, status: 'idle' }] } },
  '/api/daemons/daily-sync/config-panel': { body: { title: '每日同步 · 配置', fields: [{ key: 'interval', label: '间隔', type: 'string' }], values: { interval: '1h' } } },
  '/api/background': { body: { tasks: [] } },
  '/api/todos': { body: { items: [{ id: 't1', title: '待办项', done: false, priority: 'high', createdAt: 1793940000000 }] } },
  '/api/friends': {
    body: {
      friends: [{ userId: 'f1', name: 'Alice', remark: '测试备注', bio: '测试简介', status: 'online' }],
      groups: [{ groupId: 'g1', name: '测试群聊LongGroupNameWrappingCheck', members: [{ userId: 'f1', name: 'Alice' }], ownerId: 'me' }],
    },
  },
  '/api/groups': {
    body: [{ groupId: 'g1', title: '测试群聊LongGroupNameWrappingCheck', name: '测试群聊LongGroupNameWrappingCheck', memberCount: 2, myRole: 'owner', updatedAt: 1793940000000 }],
  },
  '/api/conversations': {
    body: [
      { conversationId: 'conv-f1', kind: 'friend', friend: { userId: 'f1', name: 'Alice', remark: '测试备注', status: 'online' } },
      { conversationId: 'grp:g1', kind: 'group', groupId: 'g1', title: '测试群聊LongGroupNameWrappingCheck', name: '测试群聊LongGroupNameWrappingCheck', memberCount: 2, myRole: 'owner' },
    ],
  },
  '/api/groups/invites': { body: { incoming: [] } },
  '/api/groups/g1/members': { body: { members: [{ userId: 'f1', name: 'Alice', role: 'member' }], selfUserId: 'me' } },
  '/api/friends/messages': { body: { messages: [] } },
  '/api/profile/sync-status': { body: { friendBio: 'synced' } },
  '/api/secrets': { body: { secrets: [{ name: 'github-token', purpose: 'CI', updatedAt: 1793940000000 }] } },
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
    forbidden: spec.forbidden ? vis(spec.forbidden) : null,
    notif: spec.notif ? vis(spec.notif) : null,
  };
};

const pageCaps = (id) => ({
  id,
  left: `.mobile-page[data-page="${id}"].live .mobile-back-btn`,
  capsule: `.mobile-page[data-page="${id}"].live .mobile-panel-capsule`,
  right: `.mobile-page[data-page="${id}"].live .mobile-panel-actions`,
  band: `.mobile-page[data-page="${id}"].live .mobile-page-header`,
  open: async (page) => {
    await page.evaluate(async (pid) => {
      const nav = await import('/js/mobile/navController.js');
      nav.dockTo('workbench');
      nav.pushPage(pid);
    }, id);
    await page.waitForSelector(`.mobile-page[data-page="${id}"].live`, { timeout: 10000 });
  },
});

const dockRootNoHead = (id) => ({
  id,
  forbidden: `.mobile-page[data-page="${id}"].live .mobile-back-btn, .mobile-page[data-page="${id}"].live .mobile-panel-capsule`,
  open: async (page) => {
    await page.evaluate(async (pid) => {
      const nav = await import('/js/mobile/navController.js');
      nav.dockTo(pid);
    }, id);
    await page.waitForSelector(`.mobile-page[data-page="${id}"].live`, { timeout: 10000 });
  },
});

const SCENARIOS = [
  // ── 1. 基准 & 工作台各详情页 ──
  pageCaps('me'),
  pageCaps('projects'),
  pageCaps('plugins'),
  pageCaps('usage'),
  pageCaps('reminder'),
  // 自动任务批 5f861d9de（daemon 卡片并入自动任务面板）：心跳页**不再有标题胶囊**，
  // 页头只剩共享带（.mobile-page-header.ds-chrome-band）+ 返回键。所以本场景不再套
  // pageCaps：「无胶囊」在这里是**显式豁免**（forbidden 断言），页头带与左钮照旧按
  // 几何钉死——不是把判据悄悄放宽成「等到什么都算过」。
  {
    id: 'daemon',
    left: '.mobile-page[data-page="daemon"].live .mobile-back-btn',
    band: '.mobile-page[data-page="daemon"].live .mobile-page-header',
    forbidden: '.mobile-page[data-page="daemon"].live .mobile-panel-capsule',
    open: async (page) => {
      await page.evaluate(async () => {
        const nav = await import('/js/mobile/navController.js');
        nav.dockTo('workbench');
        nav.pushPage('daemon');
      });
      await page.waitForSelector('.mobile-page[data-page="daemon"].live', { timeout: 10000 });
    },
  },
  pageCaps('background'),
  pageCaps('settings'),
  {
    id: 'settings-stt',
    left: '.mobile-page[data-page="settings-stt"].live .mobile-back-btn',
    capsule: '.mobile-page[data-page="settings-stt"].live .mobile-panel-capsule',
    right: '.mobile-page[data-page="settings-stt"].live .mobile-panel-actions',
    open: async (page) => {
      await page.evaluate(async () => {
        const nav = await import('/js/mobile/navController.js');
        nav.dockTo('workbench');
      });
      await pushPages(page, 'settings', 'settings-stt');
    },
  },
  {
    id: 'settings-ttl',
    left: '.mobile-page[data-page="settings-ttl"].live .mobile-back-btn',
    capsule: '.mobile-page[data-page="settings-ttl"].live .mobile-panel-capsule',
    right: '.mobile-page[data-page="settings-ttl"].live .mobile-panel-actions',
    open: async (page) => {
      await page.evaluate(async () => {
        const nav = await import('/js/mobile/navController.js');
        nav.dockTo('workbench');
      });
      await pushPages(page, 'settings', 'settings-ttl');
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
      // 顶栏悬浮批量（作者 2026-12-05 08:25 / 11:54）：搜索从「与顶栏同一行、顶栏整条
      // opacity 0 + pointer-events none 让位」改成「顶栏右槽开关 + 自占第二行的展开体」，
      // 旧 `:has(.mh-search-dock:not(.mh-search-collapsed)) .mobile-page-header{opacity:0}`
      // 规则已被本批删除。所以断言随之反转：**展开态顶栏必须保持可见可点**（作者原话
      // 「遮挡到返回按钮和收藏胶囊」），展开体不得与顶栏相交，滚动也不自动收起
      //（收起只由开关钮/Esc 触发，且收起即清查询）。
      // 起始态 = 收起：零高 + visibility hidden（不可点、不进 tab 序）。
      await page.waitForFunction(
        () => {
          const row = document.querySelector('#canvas-fav-page .cfp-search-row');
          if (!row || row.classList.contains('is-open')) return false;
          return row.getBoundingClientRect().height === 0 && getComputedStyle(row).visibility === 'hidden';
        },
        null,
        { timeout: 10000 },
      );
      await page.click('#canvas-fav-page .cfp-search-btn');
      await page.waitForFunction(
        () => {
          const row = document.querySelector('#canvas-fav-page .cfp-search-row');
          return !!row && row.classList.contains('is-open') && row.getBoundingClientRect().height > 10;
        },
        null,
        { timeout: 10000 },
      );
      const expanded = await page.evaluate(() => {
        const hdr = document.querySelector('#canvas-fav-page .mobile-page-header');
        const row = document.querySelector('#canvas-fav-page .cfp-search-row');
        const btn = document.querySelector('#canvas-fav-page .cfp-search-btn');
        const hitOf = (sel) => {
          const el = document.querySelector(sel);
          if (!el) return null;
          const r = el.getBoundingClientRect();
          if (r.width <= 0 || r.height <= 0) return false;
          const hit = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);
          return !!hit && (hit === el || el.contains(hit));
        };
        // 页名胶囊是**非交互**的标题件（自身零指针），所以「没被搜索行压住」按
        // 几何 + 该点命中的不是搜索行来判，不要求命中它自己。
        const capsuleCovered = (() => {
          const el = document.querySelector('#canvas-fav-page .mobile-panel-capsule');
          if (!el) return null;
          const r = el.getBoundingClientRect();
          if (r.width <= 0 || r.height <= 0) return 'zero-size';
          const hit = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);
          const row = document.querySelector('#canvas-fav-page .cfp-search-row');
          if (hit && row && (hit === row || row.contains(hit))) return 'covered-by-search-row';
          return false;
        })();
        const hs = hdr ? getComputedStyle(hdr) : null;
        const hr = hdr?.getBoundingClientRect();
        const rr = row?.getBoundingClientRect();
        return {
          hdrOpacity: hs?.opacity,
          // 顶栏带本身是「零指针容器」（指针在内部悬浮件上），所以可交互性按
          // 返回键 / 页名胶囊的真实命中来验——那正是作者报障的那两件。
          backHit: hitOf('#canvas-fav-page .mobile-back-btn'),
          capsuleCovered,
          btnExpanded: btn?.getAttribute('aria-expanded'),
          hdrBottom: hr ? +hr.bottom.toFixed(1) : null,
          rowTop: rr ? +rr.top.toFixed(1) : null,
        };
      });
      if (expanded.hdrOpacity !== '1') {
        throw new Error(`展开态顶栏必须保持不透明（新契约），实测 opacity=${expanded.hdrOpacity}`);
      }
      if (!expanded.backHit || expanded.capsuleCovered) {
        throw new Error(`展开态返回键必须可命中、页名胶囊不得被搜索行压住（作者报障点），实测 back=${expanded.backHit} capsule=${expanded.capsuleCovered}`);
      }
      if (expanded.btnExpanded !== 'true') {
        throw new Error(`展开后开关钮 aria-expanded 应为 true，实测 ${expanded.btnExpanded}`);
      }
      if (expanded.hdrBottom === null || expanded.rowTop === null || expanded.rowTop < expanded.hdrBottom - 1) {
        throw new Error(`展开体必须自占第二行、不与顶栏相交，实测 顶栏bottom=${expanded.hdrBottom} 行top=${expanded.rowTop}`);
      }
      await page.evaluate(() => {
        document.querySelector('#canvas-fav-page .cfp-search-input')?.blur();
        const list = document.querySelector('#canvas-fav-page .cfp-list');
        const spacer = document.createElement('div');
        spacer.style.height = '1400px';
        list.appendChild(spacer);
        const body = document.querySelector('#canvas-fav-page .cfp-body');
        body.scrollTop = 40;
        body.dispatchEvent(new Event('scroll', { bubbles: false }));
      });
      await page.waitForFunction(() => {
        const row = document.querySelector('#canvas-fav-page .cfp-search-row');
        const hdr = document.querySelector('#canvas-fav-page .mobile-page-header');
        return !!row?.classList.contains('is-open') && !!hdr && parseFloat(getComputedStyle(hdr).opacity) > 0.99;
      }, null, { timeout: 5000 });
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

  // ── 2. 社交与设备各面（聊天根 / Dock 根 / 好友会话 / 群聊会话 / 设备会话 / 建群 / 资料 / Dropbox）──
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
  dockRootNoHead('messages'),
  dockRootNoHead('contacts'),
  dockRootNoHead('workbench'),
  {
    id: 'conversation-friend',
    left: '.mobile-page[data-page="conversation"].live .mobile-back-btn',
    capsule: '.mobile-page[data-page="conversation"].live .mh-idhead-name',
    capsuleMode: 'idhead',
    right: '.mobile-page[data-page="conversation"].live .mh-chrome-btn[data-chrome="search"]',
    open: async (page) => {
      await page.evaluate(async () => {
        const nav = await import('/js/mobile/navController.js');
        nav.dockTo('messages');
        const { openChatWithFriend } = await import('/js/messages.js');
        await openChatWithFriend({ userId: 'f1', name: 'Alice', remark: '测试备注', status: 'online' });
      });
      await page.waitForSelector('.mobile-page[data-page="conversation"].live .mh-sess-head', { timeout: 10000 });
    },
  },
  {
    id: 'conversation-group',
    left: '.mobile-page[data-page="conversation"].live .mobile-back-btn',
    capsule: '.mobile-page[data-page="conversation"].live .mh-idhead-name',
    capsuleMode: 'idhead',
    right: '.mobile-page[data-page="conversation"].live .mh-sess-more',
    open: async (page) => {
      await page.evaluate(async () => {
        const nav = await import('/js/mobile/navController.js');
        nav.dockTo('messages');
        const { initMessages, openConversation, conversationSnapshot } = await import('/js/messages.js');
        initMessages();
        // 条件等待群会话落库：原形态用固定 250ms 赌 /api/friends 往返；会话还没进
        // `conversations` 时 openConversation 会**静默 return**，随后 10s 选择器等不到东西
        // （门禁修稳 #4022）。
        const until = async (pred, ms = 10000) => {
          const end = Date.now() + ms;
          while (Date.now() < end) { if (pred()) return true; await new Promise((r) => setTimeout(r, 25)); }
          return false;
        };
        if (!(await until(() => conversationSnapshot().some((c) => c.conversationId === 'grp:g1'))))
          throw new Error('group conversation grp:g1 never appeared');
        await openConversation('grp:g1');
      });
      await page.waitForSelector('.mobile-page[data-page="conversation"].live .mh-sess-head', { timeout: 10000 });
    },
  },
  {
    id: 'conversation-device',
    left: '.mobile-page[data-page="conversation"].live .mobile-back-btn',
    capsule: '.mobile-page[data-page="conversation"].live .mh-idhead-name',
    capsuleMode: 'idhead',
    right: '.mobile-page[data-page="conversation"].live .mh-sess-more',
    open: async (page) => {
      await page.evaluate(async () => {
        const nav = await import('/js/mobile/navController.js');
        nav.dockTo('messages');
        const { openDeviceChat } = await import('/js/messages.js');
        openDeviceChat({ deviceId: 'd2', deviceName: 'MacBook-Pro', name: 'MacBook-Pro', platform: 'macos', online: true });
      });
      await page.waitForSelector('.mobile-page[data-page="conversation"].live .mh-sess-head', { timeout: 10000 });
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
    id: 'group-profile-modal',
    left: '.pf-modal-overlay .mfs-back, .cfg-modal-overlay .mfs-back',
    capsule: '.cfg-modal-overlay .mobile-panel-capsule',
    forbidden: '.cfg-modal-overlay .cfg-modal-title',
    open: async (page) => {
      await page.evaluate(async () => {
        const { openGroupProfile } = await import('/js/profileFace.js');
        await openGroupProfile({ groupId: 'g1', name: '测试群聊LongGroupNameWrappingCheck', members: [{ userId: 'f1', name: 'Alice' }] });
      });
      await page.waitForSelector('.pf-modal', { timeout: 10000 });
    },
  },
  {
    id: 'dropbox-modal',
    left: '#dropbox-overlay .mfs-back',
    capsule: '#dropbox-overlay .mobile-panel-capsule',
    forbidden: '#dropbox-overlay .cfg-modal-title, #dropbox-overlay .dropbox-close',
    open: async (page) => {
      await page.evaluate(async () => {
        const { openDropbox } = await import('/js/dropbox.js');
        openDropbox({ deviceId: 'd2', deviceName: 'MacBook-Pro', name: 'MacBook-Pro', platform: 'macos' });
      });
      await page.waitForSelector('.dropbox-modal', { timeout: 10000 });
    },
  },

  // ── 3. 待办 / Canvas / 大图 ──
  {
    id: 'tasks',
    left: '.mobile-page[data-page="tasks"].live .mobile-back-btn',
    open: async (page) => {
      // 自动任务批 5f861d9de：待办面内容锚点 = Apple 待办面 `.ta-cluster`，
      // `.v2-shell` 只剩自动任务面板用（todoV2Panel.js:421），不再出现在本页。
      // 另外先 dock 再推：dockTo(workbench) 未落定就 pushPage 会让本页推不上去
      // （实测 800ms 后仍无 .live），这里把它变成显式的「先等根页 live」。
      await page.evaluate(async () => {
        const nav = await import('/js/mobile/navController.js');
        nav.dockTo('workbench');
      });
      await page.waitForSelector('.mobile-page[data-page="workbench"].live', { timeout: 10000 });
      await pushPages(page, 'tasks');
      // state:'attached' 而不是默认的 visible：`.ta-cluster` 是浮在页头上的零尺寸
      // 容器（实测 rect 0×0、top=16，可见性落在子件上），等它「可见」等于等一个
      // 永远不满足的条件；这里要的是面已挂载（随后由左钮/几何断言接管）。
      await page.waitForSelector('.mobile-page[data-page="tasks"].live .ta-cluster', { state: 'attached', timeout: 10000 });
    },
  },
  {
    id: 'todo-apple-list',
    left: '.mobile-page[data-page="todo-apple-list"].live .mobile-back-btn',
    open: async (page) => {
      await pushPages(page, 'tasks', 'todo-apple-list');
    },
  },
  {
    id: 'todo-apple-item',
    left: '.mobile-page[data-page="todo-apple-item"].live .mobile-back-btn',
    right: '.mobile-page[data-page="todo-apple-item"].live .ta-save',
    open: async (page) => {
      await pushPages(page, 'tasks', 'todo-apple-item');
      await page.waitForSelector('.mobile-page[data-page="todo-apple-item"].live .ta-save', { timeout: 10000 });
    },
  },
  {
    id: 'todo-quick-decision',
    left: '.mobile-page[data-page="todo-quick-decision"].live .mobile-back-btn',
    open: async (page) => {
      // 自动任务批 5f861d9de 同源：先让根页 workbench 真的 live，再逐级推；
      // pushPages 自带「上一级 .live 才推下一级」，末级内容锚点 = 快速决策面
      // `.ta-qd`（`.v2-shell` 已只属自动任务面板）。
      await page.evaluate(async () => {
        const nav = await import('/js/mobile/navController.js');
        nav.dockTo('workbench');
      });
      await page.waitForSelector('.mobile-page[data-page="workbench"].live', { timeout: 10000 });
      await pushPages(page, 'tasks', 'todo-quick-decision');
      await page.waitForSelector('.mobile-page[data-page="todo-quick-decision"].live .ta-qd', { timeout: 10000 });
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
        // 条件等待堆栈按钮出现再点（原形态 setTimeout 150ms 赌工具栏已渲染；
        // 按钮未上屏时 `?.click()` 静默什么都不做 ⇒ 后面 10s 选择器超时）。
        const until = async (pred, ms = 10000) => {
          const end = Date.now() + ms;
          while (Date.now() < end) { if (pred()) return true; await new Promise((r) => setTimeout(r, 25)); }
          return false;
        };
        const btn = await until(() => document.querySelector('.mf-cv-stack'));
        if (!btn) throw new Error('.mf-cv-stack never rendered');
        document.querySelector('.mf-cv-stack').click();
      });
      await page.waitForSelector('.mf-stack-view:not([hidden])', { timeout: 10000 });
    },
  },
  {
    id: 'lightbox',
    left: '.nf-lightbox .nf-lightbox-close',
    right: '.nf-lightbox .nf-lightbox-fav',
    open: async (page) => {
      await page.evaluate(async () => {
        const { openLightbox } = await import('/js/lightbox.js');
        const svg = 'data:image/svg+xml;utf8,' + encodeURIComponent('<svg xmlns="http://www.w3.org/2000/svg" width="300" height="300"><rect width="300" height="300" fill="#334"/></svg>');
        openLightbox(svg, 'sample.png', '/workspace/sample.png');
      });
      await page.waitForSelector('.nf-lightbox', { timeout: 10000 });
    },
  },

  // ── 4. 全部 popSheet / mobileSheetBack 弹层与通知胶囊 ──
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
    id: 'flow-agent-popup',
    left: '.flow-agent-overlay:not(.bgagent-overlay) .mfs-back',
    capsule: '.flow-agent-overlay:not(.bgagent-overlay) .mobile-panel-capsule',
    forbidden: '.flow-agent-overlay:not(.bgagent-overlay) .flow-agent-header',
    open: async (page) => {
      await page.evaluate(async () => {
        const { openStepPopup } = await import('/js/flowAgentPopup.js');
        openStepPopup('fa1', 'FlowAgent-Long-Title-Check', 'SubAgent');
      });
      await page.waitForSelector('.flow-agent-overlay:not(.bgagent-overlay)', { timeout: 10000 });
    },
  },
  {
    id: 'bg-task-output',
    left: '.bgt-overlay .mfs-back',
    capsule: '.bgt-overlay .mobile-panel-capsule',
    forbidden: '.bgt-overlay .bgt-close, .bgt-overlay .bgt-title-wrap',
    open: async (page) => {
      await page.evaluate(async () => {
        const { openBgTaskOutput } = await import('/js/bgTaskOutputPopup.js');
        openBgTaskOutput({ taskId: 't1', description: '后台任务输出长标题测试：构建并校验产物完整性', status: 'running', output: 'hello\n' }, 'top-chrome');
      });
      await page.waitForSelector('.bgt-overlay', { timeout: 10000 });
    },
  },
  {
    id: 'daemon-config',
    left: '#daemon-config-overlay .mfs-back',
    capsule: '#daemon-config-overlay .mobile-panel-capsule',
    forbidden: '#daemon-config-overlay .daemon-config-header',
    open: async (page) => {
      await page.evaluate(async () => {
        const { openDaemonConfig } = await import('/js/daemonPanel.js');
        await openDaemonConfig('daily-sync');
      });
      await page.waitForSelector('#daemon-config-overlay.open', { timeout: 10000 });
    },
  },
  {
    id: 'model-panel',
    left: '#model-panel-overlay .mfs-back',
    capsule: '#model-panel-overlay .mobile-panel-capsule',
    forbidden: '#model-panel-overlay .mp-title, #model-panel-overlay .mp-close',
    open: async (page) => {
      await page.evaluate(async () => {
        const { openModelPanel } = await import('/js/modelPanel.js');
        openModelPanel();
      });
      await page.waitForSelector('#model-panel-overlay', { timeout: 10000 });
    },
  },
  {
    id: 'secrets-panel',
    left: '#secrets-overlay .mfs-back',
    capsule: '#secrets-overlay .mobile-panel-capsule',
    forbidden: '#secrets-overlay .secrets-modal-header',
    open: async (page) => {
      await page.evaluate(async () => {
        const { openSecretsPanel } = await import('/js/secretsPanel.js');
        openSecretsPanel();
      });
      await page.waitForSelector('#secrets-overlay.on', { timeout: 10000 });
    },
  },
  {
    id: 'provider-modal',
    left: '#cfg-modal .mfs-back',
    capsule: '#cfg-modal .mobile-panel-capsule',
    forbidden: '#cfg-modal .cfg-modal-title',
    open: async (page) => {
      await page.evaluate(async () => {
        const { showProviderForm } = await import('/js/sidebar/providersUi.js');
        showProviderForm({
          title: '添加服务商',
          fields: [{ name: 'name', label: '名称', type: 'text', value: '' }],
          onCancel: () => {},
          onConfirm: () => {},
        });
      });
      await page.waitForSelector('#cfg-modal', { timeout: 10000 });
    },
  },
  {
    id: 'rules-overlay',
    left: '#rules-overlay .mfs-back',
    capsule: '#rules-overlay .mobile-panel-capsule',
    forbidden: '#rules-overlay #rules-modal-title',
    open: async (page) => {
      await page.evaluate(async () => {
        const { initRulesModal, openRulesEditor } = await import('/js/sidebar/pathRules.js');
        initRulesModal();
        openRulesEditor('f1', 'Stand');
      });
      await page.waitForSelector('#rules-overlay.on', { timeout: 10000 });
    },
  },
  {
    id: 'workspace-picker',
    left: '.wsp-overlay .mfs-back',
    capsule: '.wsp-overlay .mobile-panel-capsule',
    forbidden: '.wsp-overlay .wsp-title',
    open: async (page) => {
      await page.evaluate(async () => {
        const { openPicker } = await import('/js/workspacePicker.js');
        openPicker({ title: '选择工作区目录', onPick: () => {}, onCancel: () => {} });
      });
      await page.waitForSelector('.wsp-overlay', { timeout: 10000 });
    },
  },
  {
    id: 'projects-create',
    left: '.proj-create-overlay .mfs-back',
    capsule: '.proj-create-overlay .mobile-panel-capsule',
    forbidden: '.proj-create-overlay .wsp-title',
    open: async (page) => {
      await page.evaluate(async () => {
        const nav = await import('/js/mobile/navController.js');
        nav.dockTo('workbench');
        nav.pushPage('projects');
      });
      await page.waitForSelector('.mobile-page[data-page="projects"].live .proj-create-fab', { timeout: 10000 });
      await page.click('.mobile-page[data-page="projects"].live .proj-create-fab');
      await page.waitForSelector('.proj-create-panel', { timeout: 10000 });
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
    id: 'context-menu',
    left: '.fm-context-menu .mfs-back',
    open: async (page) => {
      await page.evaluate(async () => {
        const { showPopupMenu } = await import('/js/contextMenu.js');
        showPopupMenu(100, 100, [{ label: '复制', onClick: () => {} }, { label: '删除', onClick: () => {} }]);
      });
      await page.waitForSelector('.fm-context-menu', { timeout: 10000 });
    },
  },
  {
    id: 'notification-banner',
    notif: '#notification-banner .notif-item',
    open: async (page) => {
      await page.evaluate(async () => {
        const { addNotification } = await import('/js/notificationBanner.js');
        addNotification({ id: 'n1', kind: 'task', title: '通知标题测试', body: '内容' });
      });
      await page.waitForSelector('#notification-banner .notif-item', { timeout: 10000 });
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
          // 量几何前等「所有过渡/动画收尾 + 双帧」，不固定睡 200ms：固定时长既是随机红源
          // （慢机上读到中间态），在 234 次机械重复里又是 ~47s 纯睡。无限动画（spinner）
          // 用 1.5s 上限兜底，绝不把测量卡死。
          await session.page.evaluate(
            () =>
              new Promise((resolve) => {
                const settleFrames = () => requestAnimationFrame(() => requestAnimationFrame(resolve));
                const running = document.getAnimations().filter((a) => a.playState === 'running');
                if (!running.length) return settleFrames();
                const cap = setTimeout(settleFrames, 1500);
                Promise.all(running.map((a) => a.finished.catch(() => {}))).then(() => {
                  clearTimeout(cap);
                  settleFrames();
                });
              }),
          );
          const m = await session.page.evaluate(MEASURE_CHROME, {
            left: sc.left || null, capsule: sc.capsule || null, right: sc.right || null, forbidden: sc.forbidden || null, notif: sc.notif || null,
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
            failures.push(`${tag} 发现禁止/已退役元素: ${m.forbidden.cls}`);
          }
          if (sc.left) {
            if (!m.left) failures.push(`${tag} 缺失左按钮 (${sc.left})`);
            else {
              if (Math.abs(m.left.w - 48) > 1 || Math.abs(m.left.h - 48) > 1) failures.push(`${tag} 左按钮尺寸 ${m.left.w}x${m.left.h} !== 48x48`);
              if (m.left.radius !== '50%' && m.left.radius !== '999px') failures.push(`${tag} 左按钮圆角 ${m.left.radius} 非圆形`);
              if (!m.left.shadow || m.left.shadow === 'none') failures.push(`${tag} 左按钮缺失统一阴影 (--btn-shadow)`);
              if (!m.left.blur || m.left.blur === 'none') failures.push(`${tag} 左按钮无毛玻璃`);
              if (m.left.focusVisible || (m.left.outlineStyle !== 'none' && m.left.outlineW > 0)) {
                failures.push(`${tag} 左按钮打开时不得自动出现焦点环 (focusVisible=${m.left.focusVisible}, outline=${m.left.outlineW}px ${m.left.outlineStyle})`);
              }
              if (Math.abs(m.left.top - 16) > 1 || Math.abs(m.left.left - 16) > 1) failures.push(`${tag} 左按钮位置 top=${m.left.top} left=${m.left.left} !== 16`);
            }
          }
          if (sc.band) {
            // 页头带的存在性（自动任务批 5f861d9de 把心跳页并进自动任务面板后，
            // 该页只剩共享带 + 返回键）。**零高带不算缺失**：共享壳的 `.mobile-page-header`
            // 是零高不占流的带（实测 rect 390×0），所以不走 vis() 的尺寸判据，改用
            // 「在 DOM 里 + 计算样式可见 + 带共享类 ds-chrome-band + 横向满宽」。
            const band = await session.page.evaluate((sel) => {
              const el = document.querySelector(sel);
              if (!el) return { ok: false, why: 'not-found' };
              const cs = getComputedStyle(el);
              if (cs.display === 'none' || cs.visibility === 'hidden' || parseFloat(cs.opacity) === 0) {
                return { ok: false, why: `invisible display=${cs.display} visibility=${cs.visibility} opacity=${cs.opacity}` };
              }
              if (!el.classList.contains('ds-chrome-band')) return { ok: false, why: `class=${String(el.className)}` };
              const r = el.getBoundingClientRect();
              return { ok: true, w: +r.width.toFixed(1), vw: window.innerWidth };
            }, sc.band);
            if (!band.ok) failures.push(`${tag} 页头带不合格 (${sc.band}): ${band.why}`);
            else if (Math.abs(band.w - band.vw) > 1) failures.push(`${tag} 页头带未横跨整宽 w=${band.w} vw=${band.vw}`);
          }
          if (sc.capsule) {
            if (!m.capsule) failures.push(`${tag} 缺失标题胶囊 (${sc.capsule})`);
            else {
              if (sc.capsuleMode !== 'idhead') {
                if (m.capsule.h < 47) failures.push(`${tag} 胶囊高度 ${m.capsule.h} < 48`);
                if (Math.abs(m.capsule.top - 16) > 2) failures.push(`${tag} 胶囊 top=${m.capsule.top} !== 16`);
              }
              if (m.capsule.radius !== '999px') failures.push(`${tag} 胶囊圆角 ${m.capsule.radius} !== 999px`);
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
          if (sc.notif) {
            if (!m.notif) failures.push(`${tag} 缺失通知胶囊 (${sc.notif})`);
            else {
              if (!m.notif.blur || m.notif.blur === 'none') failures.push(`${tag} 通知胶囊无毛玻璃`);
              if (m.notif.left < 0 || m.notif.right > m.vw) failures.push(`${tag} 通知胶囊越界`);
            }
          }
        } catch (err) {
          failures.push(`[${sc.id} ${vp.tag} ${theme}] 执行失败: ${String(err.message).split('\n')[0]}`);
        } finally {
          await session.close();
        }
      }
    }
  }

  // G5: 桌面端零改动对照（1280x800）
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
