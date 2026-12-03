#!/usr/bin/env node
// fav-persist-sync.spec.mjs — 收藏持久化、失败提示回滚、WS 多端即时同步与手机星标对比度验收。
import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { join } from 'node:path';
import { ROOT, loadPlaywright, launchBrowser, createSession, settle } from '../scripts/lib/visual-harness.mjs';

const PRIMARY = ROOT.split(/[\\/]\.stand[\\/]worktrees[\\/]/)[0];
const SHOT_DIR = process.env.FAV_SYNC_SHOT_DIR || join(PRIMARY, '.stand', 'tmp', 'fav-persist-sync', 'evidence', 'screenshots');
mkdirSync(SHOT_DIR, { recursive: true });

const T0 = 1764576000000;
const popPayload = (items) => '___POP_JSON___' + JSON.stringify({ fileRefs: { failed: 0, ok: items.length }, warnings: [], items });

const F_ONE = { kind: 'file', path: 'D:\\favsync\\one.md', name: 'one.md', ext: 'md', size: 512 };
const F_TWO = { kind: 'file', path: 'D:\\favsync\\two.png', name: 'two.png', ext: 'png', size: 1024 };
const MESSAGES = [
  { type: 'tool', label: 'Pop(one.md)', summary: '已交付 one.md', content: popPayload([F_ONE]), timestamp: T0 + 1000 },
  { type: 'tool', label: 'Pop(two.png)', summary: '已交付 two.png', content: popPayload([F_TWO]), timestamp: T0 + 2000 },
];

const PNG_1PX = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII=', 'base64');

const results = [];
const check = (name, ok, detail = '') => {
  results.push({ name, ok: !!ok, detail });
  console.log(`${ok ? 'PASS' : 'FAIL'} ${name}${ok ? '' : ` — ${detail}`}`);
};

async function wireMedia(page) {
  await page.route('**/api/nf-ticket', (route) => {
    const body = JSON.parse(route.request().postData() || '{}');
    const tickets = {};
    for (const p of body.paths || []) tickets[p] = { t: `tok${p.length}`, exp: Date.now() + 1800000, size: 1 };
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ tickets }) });
  });
  await page.route(/\/api\/nf-file/, (route) => {
    const p = new URL(route.request().url()).searchParams.get('path') || '';
    if (/\.png$/i.test(p)) return route.fulfill({ status: 200, contentType: 'image/png', body: PNG_1PX });
    return route.fulfill({ status: 200, contentType: 'application/octet-stream', body: Buffer.from('demo-bytes') });
  });
}

async function wireFavoritesApi(page, state) {
  await page.route('**/api/canvas-favorites/mutate', async (route) => {
    const body = JSON.parse(route.request().postData() || '{}');
    state.mutates.push(body);
    if (state.failNextMutate) {
      state.failNextMutate = false;
      return route.fulfill({ status: 500, contentType: 'application/json', body: JSON.stringify({ error: 'simulated write failure' }) });
    }
    const op = body.op;
    const entry = body.entry || {};
    if (op === 'add' && entry.path) {
      state.list = [entry, ...state.list.filter((e) => e.path !== entry.path)];
      state.version += 1;
    } else if (op === 'remove' && entry.path) {
      state.list = state.list.filter((e) => e.path !== entry.path);
      state.version += 1;
    }
    return route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ ok: true, count: state.list.length, version: state.version, list: state.list }),
    });
  });

  await page.route('**/api/canvas-favorites', async (route) => {
    const req = route.request();
    if (req.method() === 'GET') {
      state.gets += 1;
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ list: state.list, version: state.version }),
      });
    }
    if (req.method() === 'PUT') {
      const body = JSON.parse(req.postData() || '{}');
      state.puts.push(body);
      if (body.expectedVersion !== undefined && body.expectedVersion !== state.version) {
        return route.fulfill({
          status: 409,
          contentType: 'application/json',
          body: JSON.stringify({ error: 'version_conflict', list: state.list, version: state.version }),
        });
      }
      if (body.ifEmpty && state.list.length > 0) {
        return route.fulfill({
          status: 409,
          contentType: 'application/json',
          body: JSON.stringify({ error: 'not_empty', list: state.list, version: state.version }),
        });
      }
      state.list = Array.isArray(body.list) ? body.list : [];
      state.version += 1;
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ ok: true, count: state.list.length, version: state.version }),
      });
    }
    return route.fulfill({ status: 405, body: '' });
  });
}

async function runDesktopFlow(browser) {
  const state = {
    list: [{ path: F_ONE.path, title: 'one.md', savedAt: T0 }],
    version: 3,
    gets: 0,
    puts: [],
    mutates: [],
    failNextMutate: false,
  };
  const sess = await createSession(browser, { width: 1280, height: 800, colorScheme: 'light' });
  const { page, frame, boot } = sess;
  await wireMedia(page);
  await wireFavoritesApi(page, state);
  await boot({ messages: MESSAGES });
  await settle(page, 250);

  // T1: 启动早同步 + 禁止空 localStorage 整表 PUT 覆盖网关真源
  check('T1a: desktop boots and calls GET /api/canvas-favorites without opening favorites page', state.gets >= 1, `gets=${state.gets}`);
  check('T1b: empty localStorage does NOT PUT overwrite gateway list', state.puts.length === 0 && state.list.length === 1, `puts=${state.puts.length}`);
  const star1On = await page.$$eval('#chat > .row.pop-artifact .duration-badge .msg-fav', (els) => els[0]?.classList.contains('is-on'));
  check('T1c: synced remote item lights up star on chat row', star1On === true, `star1On=${star1On}`);

  // T2: 单条写走 POST /api/canvas-favorites/mutate；失败时 toast 提示并回滚
  state.failNextMutate = true;
  await page.$$eval('#chat > .row.pop-artifact .duration-badge .msg-fav', (els) => els[1]?.click());
  await settle(page, 260);
  const toastText = await page.evaluate(() => Array.from(document.querySelectorAll('.nebflow-toast .nebflow-toast-msg, #canvas-notify-host .cnx-pill[data-cnx-kind^="toast-"] .cnx-pill-title')).map((el) => el.textContent || '').join(' | '));
  const star2AfterFail = await page.$$eval('#chat > .row.pop-artifact .duration-badge .msg-fav', (els) => ({
    on: els[1]?.classList.contains('is-on'),
    pressed: els[1]?.getAttribute('aria-pressed'),
  }));
  check('T2a: mutate failure shows visible toast', /收藏保存失败|Could not save favorite/i.test(toastText), `toast=${toastText}`);
  check('T2b: mutate failure rolls back star state', star2AfterFail.on === false && star2AfterFail.pressed === 'false', JSON.stringify(star2AfterFail));

  // 正常单条添加
  await page.$$eval('#chat > .row.pop-artifact .duration-badge .msg-fav', (els) => els[1]?.click());
  await settle(page, 260);
  check('T2c: normal click uses POST /api/canvas-favorites/mutate (not PUT)', state.mutates.length >= 2 && state.puts.length === 0 && state.list.length === 2, `mutates=${state.mutates.length}, puts=${state.puts.length}, len=${state.list.length}`);

  // T4: WS 广播 canvasFavoritesChanged 后，当前页无需打开收藏页即重新拉取并刷新 DOM
  const getsBeforeWs = state.gets;
  state.list = [{ path: F_ONE.path, title: 'one.md', savedAt: T0 }];
  state.version += 1;
  await frame({ type: 'canvasFavoritesChanged', version: state.version });
  await settle(page, 260);
  const star2AfterWs = await page.$$eval('#chat > .row.pop-artifact .duration-badge .msg-fav', (els) => els[1]?.classList.contains('is-on'));
  check('T4: WS canvasFavoritesChanged triggers re-fetch and updates UI', state.gets > getsBeforeWs && star2AfterWs === false, `gets=${getsBeforeWs}->${state.gets}, star2=${star2AfterWs}`);

  await sess.close();
}

async function runMobileFlow(browser, colorScheme) {
  const state = {
    list: [{ path: F_ONE.path, title: 'one.md', savedAt: T0 }],
    version: 5,
    gets: 0,
    puts: [],
    mutates: [],
    failNextMutate: false,
  };
  const sess = await createSession(browser, { width: 390, height: 844, colorScheme, hasTouch: true, isMobile: true });
  const { page, boot } = sess;
  await wireMedia(page);
  await wireFavoritesApi(page, state);
  await boot({ messages: MESSAGES });
  await settle(page, 300);
  await page.evaluate(() => {
    const keys = Array.from(document.querySelectorAll('#mobile-dock .dock-key, #mobile-dock button, .mobile-dock button'));
    const chatBtn = keys.find((el) => el.getAttribute('data-dock') === 'chat' || el.getAttribute('aria-label') === '对话' || el.getAttribute('aria-label') === 'Chats') || keys[2] || keys[0];
    if (chatBtn) chatBtn.click();
    const row = document.querySelector('#chat > .row.pop-artifact');
    if (row) row.scrollIntoView({ block: 'center' });
  });
  await settle(page, 300);

  check(`M1 (${colorScheme}): mobile boots and early-syncs without PUT overwrite`, state.gets >= 1 && state.puts.length === 0, `gets=${state.gets}, puts=${state.puts.length}`);

  const styles = await page.$$eval('#chat > .row.pop-artifact .duration-badge .msg-fav', (els) => els.map((el) => {
    const cs = getComputedStyle(el);
    const svg = el.querySelector('svg');
    const scs = svg ? getComputedStyle(svg) : null;
    return {
      isOn: el.classList.contains('is-on'),
      color: cs.color,
      opacity: cs.opacity,
      fill: scs ? scs.fill : '',
    };
  }));
  check(`M2 (${colorScheme}): starred vs unstarred star styles are distinct`, styles.length === 2 && styles[0].isOn && !styles[1].isOn && styles[0].color !== styles[1].color && styles[0].opacity === '1', JSON.stringify(styles));

  const shotPath = join(SHOT_DIR, `fav-mobile-390-${colorScheme}-compare.png`);
  await page.locator('#chat').screenshot({ path: shotPath, timeout: 8000 });
  check(`screenshot: mobile 390 ${colorScheme} starred vs unstarred`, true);

  // M3: 手机宿主下写失败也必须真实弹出 toast 并回滚
  state.failNextMutate = true;
  await page.$$eval('#chat > .row.pop-artifact .duration-badge .msg-fav', (els) => els[1]?.click());
  await settle(page, 260);
  const mobileToast = await page.evaluate(() => Array.from(document.querySelectorAll('.nebflow-toast .nebflow-toast-msg, #canvas-notify-host .cnx-pill[data-cnx-kind^="toast-"] .cnx-pill-title')).map((el) => ({
    text: el.textContent || '',
    visible: el.getBoundingClientRect().width > 0 && el.getBoundingClientRect().height > 0,
  })));
  const mobileStar2AfterFail = await page.$$eval('#chat > .row.pop-artifact .duration-badge .msg-fav', (els) => ({
    on: els[1]?.classList.contains('is-on'),
    pressed: els[1]?.getAttribute('aria-pressed'),
  }));
  check(`M3a (${colorScheme}): mobile mutate failure shows visible toast in DOM`, mobileToast.some((x) => /收藏保存失败|Could not save favorite/i.test(x.text) && x.visible), JSON.stringify(mobileToast));
  check(`M3b (${colorScheme}): mobile mutate failure rolls back star state`, mobileStar2AfterFail.on === false && mobileStar2AfterFail.pressed === 'false', JSON.stringify(mobileStar2AfterFail));

  await sess.close();
  return shotPath;
}

const pw = loadPlaywright().mod;
const { browser } = await launchBrowser(pw);
try {
  await runDesktopFlow(browser);
  await runMobileFlow(browser, 'light');
  await runMobileFlow(browser, 'dark');
} finally {
  await browser.close();
}

const failed = results.filter((r) => !r.ok);
console.log(`\nSummary: ${results.length - failed.length}/${results.length} passed`);
if (failed.length) process.exit(1);
