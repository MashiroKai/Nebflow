// ime-token-complete.spec.mjs — 中文 IME 组字期 @/# 补全修复 E2E 验收（tokenComplete 引擎批）
//
// 覆盖三腿 + 键盘红线：
//   A  组字期实时预览：dataset.imeComposing === '1' 下 @st（selectionStart=1, selectionEnd=3）
//      正确过滤出 stand / studio-lab（不出现无关项目 alpha）；# 待办同路径。
//   B1 组字期鼠标拾取（blur 回退模拟）：blur 时 preedit 回退为 "@" ⇒ 仍精确插入 "@stand "。
//   B2 组字期鼠标拾取（blur 提交模拟）：blur 时 preedit 提交为 "@斯坦" ⇒ 仍精确插入 "@stand "。
//   C  提交后诚实空态：组字提交为无匹配中文 "@斯坦" ⇒ 展示 .mention-empty「无匹配」，不残留旧列表。
//   K  键盘面红线：组字期 ArrowDown / Enter / Escape 一律不 preventDefault、不导航/不插入/不关闭。
//
// 隔离：自包含静态 route + WS mock，零端口、不碰 :6138。
// Run: node tests/ime-token-complete.spec.mjs

import { chromium } from 'playwright';
import { readFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = join(HERE, '..', 'src', 'main', 'resources', 'web');
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.json': 'application/json',
  '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
};

const PROJECTS = [
  { name: 'stand', workspace: 'D:\\stand\\stand', createdAt: 300 },
  { name: 'alpha', workspace: 'D:\\alpha', createdAt: 200 },
  { name: 'studio-lab', workspace: 'D:\\studio-lab', createdAt: 100 },
];

const BOTS = [
  { id: 'bot-stand', name: 'stand', intro: 'Stand Bot', avatar: { color: '#10b981', pattern: [] }, updatedAt: 300 },
  { id: 'bot-alpha', name: 'alpha', intro: 'Alpha Bot', avatar: { color: '#6366f1', pattern: [] }, updatedAt: 200 },
  { id: 'bot-studio', name: 'studio-lab', intro: 'Studio Bot', avatar: { color: '#f59e0b', pattern: [] }, updatedAt: 100 },
];

let failures = 0;
function ok(name, cond, extra = '') {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
  if (!cond) failures++;
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const browser = await chromium.launch();
try {
  const ctx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
    if (navigator.serviceWorker) {
      Object.defineProperty(navigator.serviceWorker, 'register', {
        value: () => Promise.resolve(),
        configurable: true,
      });
    }
  });
  const page = await ctx.newPage();
  const pageErrors = [];
  page.on('pageerror', (e) => pageErrors.push(e.message));

  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p === '/api/bots') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ bots: BOTS }) });
    }
    if (p === '/api/projects') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ projects: PROJECTS }) });
    }
    if (p.startsWith('/api/')) {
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

  await page.routeWebSocket(/\/ws/, (ws) => {
    ws.send(JSON.stringify({ type: 'configData', config: '{"features":{"friends":false}}', configured: true, onboarding: 'done', models: [], defaults: {} }));
    ws.send(JSON.stringify({ type: 'sessionList', sessions: [{ id: 's1', agentName: 'Nebula', title: 'T', updatedAt: Date.now() }], activeId: 's1', folders: [] }));
  });

  await page.goto('http://localhost:1/index.html');
  await page.waitForSelector('#input', { state: 'attached', timeout: 15000 });
  await sleep(600);

  // ── 腿 A：组字期实时预览（@st, selectionStart=1, selectionEnd=3）────────
  const legA = await page.evaluate(async () => {
    const input = /** @type {HTMLTextAreaElement} */ (document.querySelector('#input'));
    input.focus();
    input.dispatchEvent(new CompositionEvent('compositionstart', { bubbles: true }));
    input.value = '@st';
    input.setSelectionRange(1, 3);
    input.dispatchEvent(new Event('input', { bubbles: true }));
    await new Promise((r) => setTimeout(r, 80));
    const dd = document.querySelector('#mention-dropdown');
    const names = Array.from(document.querySelectorAll('#mention-dropdown .mention-name')).map((el) => el.textContent);
    return {
      composing: input.dataset.imeComposing,
      ddOn: !!dd?.classList.contains('on'),
      names,
    };
  });
  ok('Leg A: composing @st filters dropdown to stand/studio-lab (excludes alpha)',
    legA.composing === '1' && legA.ddOn && legA.names.includes('stand') && !legA.names.includes('alpha'),
    JSON.stringify(legA));

  // ── 键盘面红线：组字期 ArrowDown / Enter / Escape 不拦截、不动作 ─────────
  const keyRedline = await page.evaluate(async () => {
    const input = /** @type {HTMLTextAreaElement} */ (document.querySelector('#input'));
    const results = {};
    for (const key of ['ArrowDown', 'Enter', 'Escape']) {
      const ev = new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true, isComposing: true });
      input.dispatchEvent(ev);
      results[key] = ev.defaultPrevented;
    }
    const dd = document.querySelector('#mention-dropdown');
    const active = document.querySelector('#mention-dropdown .mention-item.active .mention-name')?.textContent;
    return { results, ddOn: !!dd?.classList.contains('on'), active, value: input.value };
  });
  ok('Keyboard redline: ArrowDown/Enter/Escape during composition not prevented & dropdown unchanged',
    !keyRedline.results.ArrowDown && !keyRedline.results.Enter && !keyRedline.results.Escape &&
    keyRedline.ddOn && keyRedline.active === 'stand' && keyRedline.value === '@st',
    JSON.stringify(keyRedline));

  // ── 腿 B1：组字期鼠标拾取（blur 时 IME 回退为 "@"）──────────────────────
  const legB1 = await page.evaluate(async () => {
    const input = /** @type {HTMLTextAreaElement} */ (document.querySelector('#input'));
    const onBlur = () => {
      input.removeEventListener('blur', onBlur);
      input.value = '@';
      input.setSelectionRange(1, 1);
      input.dispatchEvent(new CompositionEvent('compositionend', { bubbles: true }));
    };
    input.addEventListener('blur', onBlur);
    const firstItem = document.querySelector('#mention-dropdown .mention-item');
    firstItem.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }));
    await new Promise((r) => setTimeout(r, 30));
    const dd = document.querySelector('#mention-dropdown');
    return {
      value: input.value,
      ddOn: !!dd?.classList.contains('on'),
      focused: document.activeElement === input,
      composingAfter: input.dataset.imeComposing || null,
    };
  });
  ok('Leg B1: mouse pick during composition with blur rollback ("@") inserts "@stand "',
    legB1.value === '@stand ' && !legB1.ddOn && legB1.focused && legB1.composingAfter === null,
    JSON.stringify(legB1));

  // ── 腿 B2：组字期鼠标拾取（blur 时 IME 提交为 "@斯坦"）───────────────────
  const legB2 = await page.evaluate(async () => {
    const input = /** @type {HTMLTextAreaElement} */ (document.querySelector('#input'));
    input.focus();
    input.dispatchEvent(new CompositionEvent('compositionstart', { bubbles: true }));
    input.value = '@st';
    input.setSelectionRange(1, 3);
    input.dispatchEvent(new Event('input', { bubbles: true }));
    await new Promise((r) => setTimeout(r, 80));
    const onBlur = () => {
      input.removeEventListener('blur', onBlur);
      input.value = '@斯坦';
      input.setSelectionRange(3, 3);
      input.dispatchEvent(new CompositionEvent('compositionend', { bubbles: true }));
    };
    input.addEventListener('blur', onBlur);
    const firstItem = document.querySelector('#mention-dropdown .mention-item');
    firstItem.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }));
    await new Promise((r) => setTimeout(r, 30));
    const dd = document.querySelector('#mention-dropdown');
    return {
      value: input.value,
      ddOn: !!dd?.classList.contains('on'),
      focused: document.activeElement === input,
      composingAfter: input.dataset.imeComposing || null,
    };
  });
  ok('Leg B2: mouse pick during composition with blur commit ("@斯坦") inserts "@stand "',
    legB2.value === '@stand ' && !legB2.ddOn && legB2.focused && legB2.composingAfter === null,
    JSON.stringify(legB2));

  // ── 腿 C：提交后诚实空态（无匹配、不残留旧列表）──────────────────────────
  const legC = await page.evaluate(async () => {
    const input = /** @type {HTMLTextAreaElement} */ (document.querySelector('#input'));
    input.focus();
    input.dispatchEvent(new CompositionEvent('compositionstart', { bubbles: true }));
    input.value = '@st';
    input.setSelectionRange(1, 3);
    input.dispatchEvent(new Event('input', { bubbles: true }));
    await new Promise((r) => setTimeout(r, 80));
    const beforeNames = Array.from(document.querySelectorAll('#mention-dropdown .mention-name')).map((el) => el.textContent);
    // 模拟空格提交成无匹配中文
    input.value = '@斯坦';
    input.setSelectionRange(3, 3);
    input.dispatchEvent(new CompositionEvent('compositionend', { bubbles: true }));
    input.dispatchEvent(new Event('input', { bubbles: true }));
    await new Promise((r) => setTimeout(r, 80));
    const dd = document.querySelector('#mention-dropdown');
    const afterItems = document.querySelectorAll('#mention-dropdown .mention-item').length;
    const emptyText = document.querySelector('#mention-dropdown .mention-empty')?.textContent || null;
    return {
      beforeNames,
      ddOn: !!dd?.classList.contains('on'),
      afterItems,
      emptyText,
    };
  });
  ok('Leg C: commit non-matching Chinese "@斯坦" shows honest empty state (no stale candidates)',
    legC.beforeNames.includes('stand') && legC.ddOn && legC.afterItems === 0 && legC.emptyText === '无匹配 Bot',
    JSON.stringify(legC));

  ok('Zero page errors', pageErrors.length === 0, JSON.stringify(pageErrors));
} finally {
  await browser.close();
}

console.log(failures === 0 ? '\nALL PASS' : `\n${failures} FAILED`);
process.exit(failures === 0 ? 0 : 1);
