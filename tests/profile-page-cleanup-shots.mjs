#!/usr/bin/env node
// profile-page-cleanup-shots.mjs — 手机个人主页清理后的实拍（profile-page-cleanup 批，作者令 2026-11-21）。
//
// 零实例、零生产数据、零受保护端口：web 根 = 本地文件直读，REST/WS 全部 Playwright 路由桩，
// 页面只 goto `http://localhost:1/`（不会有监听）。官网出口的落地页是桩（真站零接触）。
//
// 产出（默认 <worktree>/.stand/tmp/profile-page-cleanup/{delivery,evidence}，即
// <project>/.stand/tmp/<wt>/ 的统一入口；可用 PPC_OUT / PPC_EVIDENCE 覆盖）：
//   delivery/after-mobile-390x844.png   清理后手机个人主页（整屏）
//   evidence/readings.json              逐字段读数 + 判据结果
//   evidence/frames/*.png               动效关键帧
//   evidence/profile-page-cleanup.gif   动效：页面滚动浏览（清理后）
//
// Run: node tests/profile-page-cleanup-shots.mjs

import { chromium } from '@playwright/test';
import { execFileSync } from 'node:child_process';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
// 产物落在主检出的 .stand/tmp/<wt>/（worktree 之外，git-ignored，7 天 TTL）。
const PROJECT = '/Users/kaiyu/Claude code/Stand';
const OUT = process.env.PPC_OUT || join(PROJECT, '.stand', 'tmp', 'profile-page-cleanup', 'delivery');
const EVID = process.env.PPC_EVIDENCE || join(PROJECT, '.stand', 'tmp', 'profile-page-cleanup', 'evidence');
const FRAMES = join(EVID, 'frames');
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
};
const HOME_URL = /^https:\/\/mystand\.space(\/|$|\?)/;
const HOME_STUB = '<!doctype html><meta charset="utf-8"><title>mystand.space</title><body>destination stand-in</body>';

// 读数夹具 = 本机 2026-11-19 的真实 status 形态（githubLogin / displayName / email），
// 用户名经自证探针（relation_status==='self'）。
const SELF = {
  id: 'dev-self', name: 'Mashiros-MacBook-Pro-iso-a659864a', platform: 'macos',
  displayName: 'Mashiro', email: 'kaimashiro@qq.com', avatarUrl: '', githubLogin: 'Mashiro',
};

const checks = [];
const check = (ok, name, detail = '') => checks.push({ ok: !!ok, name, detail });

async function session(browser) {
  const context = await browser.newContext({ viewport: { width: 390, height: 844 }, hasTouch: true, colorScheme: 'light' });
  const page = await context.newPage();
  const consoleErrors = [];
  page.on('console', (m) => { if (m.type() === 'error') consoleErrors.push(m.text()); });
  page.on('pageerror', (e) => consoleErrors.push(`pageerror: ${e.message}`));
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('neblink_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    Object.defineProperty(navigator.serviceWorker, 'register', { value: () => Promise.resolve(), configurable: true });
    window.__openCalls = [];
    window.open = (...a) => { window.__openCalls.push(a); return null; };
  });
  await page.route('**/*', (route) => {
    const raw = route.request().url();
    if (HOME_URL.test(raw)) return route.fulfill({ status: 200, contentType: 'text/html', body: HOME_STUB });
    const url = new URL(raw);
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p === '/agents/Nebula/agent.json') return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    if (p.startsWith('/api/')) {
      if (p === '/api/sessions') {
        return route.fulfill({ status: 200, contentType: 'application/json',
          body: JSON.stringify({ sessions: [{ id: 'ppc', name: 'root', agentName: 'Nebula' }], activeId: 'ppc' }) });
      }
      if (p === '/api/neblink/status') {
        return route.fulfill({ status: 200, contentType: 'application/json',
          body: JSON.stringify({ loggedIn: true, device: SELF, peers: [] }) });
      }
      if (p === '/api/users/search') {
        return route.fulfill({ status: 200, contentType: 'application/json',
          body: JSON.stringify({ found: true, user: { userId: 'u-self', username: 'Mashiro', display_name: 'Mashiro', avatar: null }, relation_status: 'self' }) });
      }
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const file = normalize(join(WEB, p));
    if (!file.startsWith(normalize(WEB))) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });
  await context.route(HOME_URL, (route) => route.fulfill({ status: 200, contentType: 'text/html', body: HOME_STUB }));
  await page.routeWebSocket(/\/ws/, (ws) => {
    const cfg = () => ws.send(JSON.stringify({ type: 'configData', config: '{"features":{"friends":true}}', configured: true, onboarding: 'done' }));
    const ses = () => ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 'ppc', name: 'root', agentName: 'Nebula' }], folders: [], activeId: 'ppc' }));
    cfg(); ses();
    ws.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'getConfig') cfg();
      else if (m.type === 'getSessions' || m.type === 'listSessions') ses();
    });
  });
  await page.goto('http://localhost:1/');
  await page.waitForFunction(() => document.body.classList.contains('mobile-layer'));
  await page.waitForTimeout(350);
  return { context, page, consoleErrors };
}

async function openMobileMe(page) {
  await page.locator('#mobile-dock .dock-key[data-dock="workbench"]').click();
  await page.locator('.mobile-page[data-page="workbench"] .mf-me-entry').click();
  await page.waitForFunction(() => document.querySelector('.mobile-page[data-page="me"]')?.classList.contains('live'));
  await page.waitForTimeout(450);
}

const readings = (page) => page.evaluate(() => {
  const me = '.mobile-page[data-page="me"]';
  const fields = {};
  for (const r of document.querySelectorAll(`${me} .mf-me-field`)) {
    fields[r.querySelector('.mf-me-field-label')?.textContent?.trim() || '?'] =
      r.querySelector('.mf-me-field-value')?.textContent?.trim() || '';
  }
  const gap = document.querySelector(`${me} .mf-me-gapnote`);
  return {
    fields,
    gap: gap && !gap.hidden ? (gap.textContent || '').trim() : '',
    hintCount: document.querySelectorAll(`${me} .mf-me-hint`).length,
    googleRowCount: [...document.querySelectorAll(`${me} .mf-me-field-label`)].filter((n) => /Google/.test(n.textContent || '')).length,
    avatar: (() => { const a = document.querySelector(`${me} .mf-me-avatar-frame.huge`); return a ? { tag: a.tagName, href: a.getAttribute('href'), target: a.getAttribute('target'), rel: a.getAttribute('rel') } : null; })(),
  };
});

function ffmpeg(args) { return execFileSync('ffmpeg', ['-y', '-loglevel', 'error', ...args], { stdio: ['ignore', 'inherit', 'inherit'] }); }

async function main() {
  for (const d of [OUT, EVID, FRAMES]) mkdirSync(d, { recursive: true });
  const browser = await chromium.launch({ headless: true });
  const consoleAll = [];
  const out = {};
  try {
    const s = await session(browser);
    await openMobileMe(s.page);
    const r = await readings(s.page);
    out.after = r;

    check(r.fields['用户名'] === 'Mashiro', '用户名 = 自证探针真实值', JSON.stringify(r.fields));
    check(r.fields['GitHub 绑定'] === 'Mashiro', 'GitHub 绑定 = status.device.githubLogin', JSON.stringify(r.fields));
    check(r.googleRowCount === 1 && r.fields['Google 绑定'] === '未知', 'Google 绑定行存在且未知', String(r.googleRowCount));
    check(r.hintCount === 0, '解释性小字（编辑指引）已撤', String(r.hintCount));
    check(r.gap === '', '读到 GitHub ⇒ 无缺口句', r.gap);
    check(r.avatar && r.avatar.tag === 'A' && r.avatar.href === 'https://mystand.space', '头像官网出口仍在（未受影响）', JSON.stringify(r.avatar));

    await s.page.screenshot({ path: join(OUT, 'after-mobile-390x844.png') });
    await s.page.screenshot({ path: join(FRAMES, 'f-01.png') });

    // 动效：整页滚动浏览（清理后）
    const scroller = await s.page.evaluate(() => {
      const el = document.querySelector('.mobile-page[data-page="me"]');
      let n = el; while (n && n.scrollHeight <= n.clientHeight + 4) n = n.parentElement;
      return n ? n.className || n.tagName : '';
    });
    out.scroller = scroller;
    const max = await s.page.evaluate(() => {
      const el = document.querySelector('.mobile-page[data-page="me"]');
      let n = el; while (n && n.scrollHeight <= n.clientHeight + 4) n = n.parentElement;
      return n ? Math.max(0, n.scrollHeight - n.clientHeight) : 0;
    });
    const steps = 3;
    for (let i = 1; i <= steps; i++) {
      await s.page.evaluate((y) => {
        const el = document.querySelector('.mobile-page[data-page="me"]');
        let n = el; while (n && n.scrollHeight <= n.clientHeight + 4) n = n.parentElement;
        if (n) n.scrollTop = y;
      }, Math.round((max * i) / steps));
      await s.page.waitForTimeout(200);
      await s.page.screenshot({ path: join(FRAMES, `f-${String(i + 1).padStart(2, '0')}.png`) });
    }
    consoleAll.push(...s.consoleErrors);
    await s.context.close();

    ffmpeg(['-framerate', '1', '-i', join(FRAMES, 'f-%02d.png'),
      '-vf', 'scale=iw:ih:flags=lanczos,split[a][b];[a]palettegen[p];[b][p]paletteuse',
      '-loop', '0', join(EVID, 'profile-page-cleanup.gif')]);

    check(consoleAll.length === 0, '全程零 console error', consoleAll.join(' | '));
    writeFileSync(join(EVID, 'readings.json'), JSON.stringify({ checks, consoleAll, out }, null, 2));
    for (const c of checks) console.log(`${c.ok ? 'PASS' : 'FAIL'}  ${c.name}${c.detail ? ` :: ${c.detail}` : ''}`);
    console.log(`delivery: ${OUT}\nevidence: ${EVID}`);
  } finally {
    await browser.close();
  }
  if (checks.some((c) => !c.ok)) process.exitCode = 1;
}

main().catch((e) => { console.error(e); process.exitCode = 1; });
