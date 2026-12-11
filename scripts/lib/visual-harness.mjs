// visual-harness.mjs — 视觉基线采集的共享装置（零端口、零进程、零新依赖）。
//
// 路线不是新发明的：本仓 30 个截图脚本各自复制过同一份配方，这里把它收成一份，
// 样板取自 scripts/shot-header-name.cjs:102-146（自包含打桩）与
// scripts/verify-preset-empty-state.cjs:115-172（配置帧 + 真实入口点击）：
//
//   1. page.route('**/*') 从磁盘服务 src/main/resources/web —— 不起服务、不开端口
//      （因此天然不碰宿主实例 6138，也不需要 --port/--home）
//   2. addInitScript 注入 MockWS：window.__wsMock 承接帧，走真实 ws.js 分发路径
//      （不直写 DOM —— 否则基线测的是打桩而不是产品）
//   3. 帧序列 sessionList → configData → historyPage 是产品初始化契约
//   4. 拍摄前 settle：document.fonts.ready + 双 rAF + animations:'disabled'
//
// 为什么坚持零端口：视觉基线要的是「同一输入 → 同一像素」。真实后端实例带着
// 会话状态、时钟、随机 id，是像素稳定性的最大污染源；打桩路线把它整层拿掉。

import { createRequire } from 'node:module';
import { readFileSync } from 'node:fs';
import { extname, isAbsolute, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);

export const ROOT = fileURLToPath(new URL('../..', import.meta.url));

// ── 验证对象可切换（B0-3 / G3）──────────────────────────────────────────────
// 改造前这里是 `export const WEB = join(ROOT,'src','main','resources','web')`：
// 装置**只喂源树**，而运行实例吃的是 jar 内 `web-dist`（`StaticRoutes.scala:24-113`
// 的 BundledDist）。两棵树不是同一份字节，"验过的"因此不等于"跑过的"。
//
// 现在根可覆盖，三条口径并存：
//   ① 显式 setWebRoot(p)            —— CLI `--web-root <dir>`（脚本内、可随时改）
//   ② 环境变量 NEBFLOW_WEB_ROOT     —— 模块加载时生效（跨进程一句话切换）
//   ③ 缺省 src/main/resources/web   —— 与改造前逐字节相同（既有调用零改动）
// 相对路径一律按仓库根解析（`build/web-dist` 这种写法在 CI 与本机都成立）。
// 403 白名单（越界拒绝）跟随同一个根 —— 换根不会把静态取数的边界留在旧根上。
/** @param {string|null|undefined} spec @returns {string} */
function resolveWebRoot(spec) {
  if (!spec) return join(ROOT, 'src', 'main', 'resources', 'web');
  return normalize(isAbsolute(spec) ? spec : join(ROOT, spec));
}
/** @type {string} */
let webRootDir = resolveWebRoot(process.env.NEBFLOW_WEB_ROOT);

/** 当前被服务的静态根（绝对路径）。 @returns {string} */
export function webRoot() { return webRootDir; }

/**
 * 切换被服务的静态根（CLI 用）。@param {string} spec 绝对路径或仓内相对路径
 * @returns {string} 生效后的绝对路径
 */
export function setWebRoot(spec) { webRootDir = resolveWebRoot(spec); return webRootDir; }

const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.mjs': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.jpg': 'image/jpeg', '.gif': 'image/gif',
  '.ico': 'image/x-icon', '.json': 'application/json', '.webmanifest': 'application/manifest+json',
  '.woff': 'font/woff', '.woff2': 'font/woff2', '.ttf': 'font/ttf', '.otf': 'font/otf',
  '.map': 'application/json', '.wasm': 'application/wasm', '.mp4': 'video/mp4', '.pdf': 'application/pdf',
};

/**
 * 解析 playwright。解析顺序（本地与 CI 共用同一脚本）：
 *   1. NEBFLOW_PW_PATH        显式路径（CI/非常规安装）
 *   2. 'playwright'           常规安装（CI：npm install --no-save @playwright/test 附带）
 *   3. 'playwright-core'      只装核心包的环境（不带浏览器，需配 executablePath）
 * 全失败则抛错并给出可执行修复建议 —— 绝不静默降级到「无浏览器跑空」。
 */
export function loadPlaywright() {
  const tried = [];
  const cands = [];
  if (process.env.NEBFLOW_PW_PATH) cands.push(process.env.NEBFLOW_PW_PATH);
  cands.push('playwright', 'playwright-core');
  for (const c of cands) {
    try {
      return { mod: require(c), from: c };
    } catch (e) {
      tried.push(`${c} (${String(e.message).split('\n')[0]})`);
    }
  }
  throw new Error(
    'visual-baseline: playwright not resolvable.\n  tried:\n    ' + tried.join('\n    ') + '\n' +
    '  fix: npm install (devDeps) 或 NEBFLOW_PW_PATH=<path to playwright|playwright-core>\n' +
    '  本仓不把 playwright 列入 devDependencies（见 package.json），由运行环境自带。'
  );
}

const KNOWN_CHROME = [
  process.env.NEBFLOW_CHROME_PATH,
  'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe',
  'C:/Program Files/Microsoft/Edge/Application/msedge.exe',
  'C:/Program Files/Google/Chrome/Application/chrome.exe',
  'C:/Program Files (x86)/Google/Chrome/Application/chrome.exe',
  '/usr/bin/google-chrome',
  '/usr/bin/chromium',
  '/usr/bin/chromium-browser',
  '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
  '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge',
].filter(Boolean);

/**
 * 起浏览器。返回 { browser, label }，label 进基准图目录名（跨机不可比的根因就是它）。
 * 顺序：显式 executablePath → playwright 自带 chromium → 系统 Edge/Chrome。
 */
export async function launchBrowser(pw, opts = {}) {
  const chromium = (pw.playwright || pw).chromium;
  const attempts = [];
  if (opts.executablePath) attempts.push({ tag: 'explicit', arg: { executablePath: opts.executablePath } });
  attempts.push({ tag: 'bundled', arg: {} });
  for (const p of KNOWN_CHROME) attempts.push({ tag: p.split(/[\\/]/).pop(), arg: { executablePath: p } });

  const errors = [];
  for (const a of attempts) {
    try {
      const browser = await chromium.launch({ headless: true, ...a.arg });
      const v = browser.version();
      const tag = a.tag === 'bundled' ? 'chromium' : a.tag.replace(/\.exe$/i, '');
      return { browser, label: `${tag}-${v.split('.')[0]}`, version: v, source: a.tag };
    } catch (e) {
      errors.push(`${a.tag}: ${String(e.message).split('\n')[0]}`);
    }
  }
  throw new Error('visual-baseline: no usable browser.\n  ' + errors.join('\n  '));
}

/**
 * 建页 + 装打桩。返回 { page, frame, pushConfig, boot, close }。
 * @param {object} opts { width, height, colorScheme, locale, apiStubs, time, clock }
 *   `clock`（B0-1 / G1）：传入固定 epoch ms ⇒ 页面内 `Date.now()` 与被冻结的
 *   `new Date()` 恒返回该值。用途是把「随墙上时钟生长的文本」（后台任务 uptime）
 *   钉死 —— 那条文本的**字符数**会改变整块下拉的布局宽度，遮罩只遮像素、遮不住
 *   布局，所以只有钉时钟才是真修法。不传 ⇒ 不安装，全部行为逐字节不变。
 */
export async function createSession(browser, opts = {}) {
  const width = opts.width ?? 1440;
  const height = opts.height ?? 900;
  const colorScheme = opts.colorScheme ?? 'dark';
  // deviceScaleFactor 恒为 1：跨机比对的唯一机会就在「同样的 CSS 像素」，
  // DPR 变化会让所有取整/描边落到不同物理像素上（全仓只有
  // scripts/verify-unified-panel.cjs:136 用过 DSF=2，那是人眼评审用途）。
  const page = await browser.newPage({
    viewport: { width, height },
    hasTouch: opts.hasTouch ?? false,
    isMobile: opts.isMobile ?? false,
    ...(opts.userAgent ? { userAgent: opts.userAgent } : {}),
    deviceScaleFactor: 1,
    colorScheme,
    locale: opts.locale ?? 'zh-CN',
    timezoneId: 'Asia/Shanghai',
    // 减动效是默认的确定性开关；用例要验「动效确实在跑」时显式传 'no-preference'。
    reducedMotion: opts.reducedMotion ?? 'reduce',
    // 录屏透传（mobile-no-truncate 闸 2026-11-30）：修前/修后 .webm 对照用。
    // 传 { dir, size } 时 newPage 隐式 context 会落盘视频；page.close() 后经
    // page.video().path() 取回，调用方自行改名归档。
    ...(opts.recordVideo ? { recordVideo: opts.recordVideo } : {}),
    // prefers-reduced-motion: reduce 是给产品侧的确定性开关的一半（另一半是
    // 截图期的 animations:'disabled'）；产品目前不读它，但留给后续批。
  });

  // 错误面分两档：pageErrors = 真 JS 异常（基线采集必须为 0）；
  // netErrors = 打桩未覆盖的端点 404（预期噪声，只做记录，不让基线因此变红）。
  const errors = [];
  const netErrors = [];
  page.on('pageerror', (e) => {
    const msg = String(e && e.message ? e.message : e);
    const stack = String(e && e.stack ? e.stack : '');
    // monaco 的 blob/web-worker 在 route 打桩下取不到 worker 模块
    // （vendor/monaco/vs/base/worker/workerMain.js 内部 fetch 404）——真实服务端
    // 不存在该问题，且不影响渲染像素（语言基础高亮走主线程）。归 netErrors，
    // 精确按栈帧归因，不做「全部吞掉」。
    if (/vendor\/monaco\/vs\/base\/worker\/workerMain\.js/.test(stack)) { netErrors.push(msg); return; }
    errors.push(msg);
  });
  page.on('console', (m) => {
    if (m.type() !== 'error') return;
    const text = m.text();
    // 「Failed to load resource」是网络层噪声（打桩对未覆盖端点一律 404），
    // 不是产品 JS 异常 —— 归到 netErrors，不计入 pageErrors。
    if (/Failed to load resource|net::ERR_|An unknown error occurred when fetching the script/.test(text)) {
      netErrors.push(text);
      return;
    }
    errors.push(`console: ${text}`);
  });

  await page.addInitScript((cfg) => {
    try {
      localStorage.setItem('nebflow_token', 'visual-baseline-token');
      localStorage.setItem('nebflow_locale', cfg.locale);
    } catch { /* ignore */ }
    // 假时钟（B0-1）：必须在产品脚本之前装，否则第一帧已经拿到真时间。
    // performance.now() 保持真值 —— 动效/节流靠它，钉死会把减动效也一起冻住。
    if (cfg.clock) {
      const fixed = cfg.clock;
      const RealDate = Date;
      class FakeDate extends RealDate {
        constructor(...args) {
          // @ts-expect-error — 透传 Date 的多形态签名
          if (args.length === 0) super(fixed); else super(...args);
        }
        static now() { return fixed; }
      }
      /** @type {any} */ (window).Date = FakeDate;
    }
    // 文件树固定夹具：真实实例总能答 listDir，打桩不答就会永远停在
    // 「加载中…」（explorer.js:881-940 的有界等待只管超时，不管内容）。
    // 答上它，侧栏才是产品的常态而不是打桩的破绽。
    const EXPLORER_ENTRIES = cfg.explorerEntries || [
      { name: 'docs', type: 'dir' },
      { name: 'src', type: 'dir' },
      { name: 'README.md', type: 'file', size: 2048, mtime: 1757000000000 },
      { name: 'CONTRIBUTING.md', type: 'file', size: 1024, mtime: 1757000000000 },
    ];
    class MockWS {
      static CONNECTING = 0; static OPEN = 1; static CLOSING = 2; static CLOSED = 3;
      constructor(u) {
        this.url = u;
        this.readyState = MockWS.CONNECTING;
        window.__wsMock = this;
        window.__wsSent = [];
      }
      send(data) {
        let f = null;
        try { f = JSON.parse(data); } catch { /* ignore */ }
        if (f) window.__wsSent.push(f);
        // listDir 是唯一「不答就画不出来」的只读帧，固定应答保侧栏常态。
        if (cfg.autoRespond && f && f.type === 'listDir') {
          const reply = { type: 'dirListing', path: f.path, resolvedPath: f.path, entries: EXPLORER_ENTRIES };
          setTimeout(() => { try { this.onmessage && this.onmessage({ data: JSON.stringify(reply) }); } catch { /* ignore */ } }, 0);
        }
      }
      close() { this.readyState = MockWS.CLOSED; }
      onopen = null; onmessage = null; onclose = null; onerror = null;
    }
    Object.defineProperty(window, 'WebSocket', { value: MockWS });
  }, { locale: opts.locale ?? 'zh-CN', autoRespond: opts.autoRespond !== false, clock: opts.clock ?? 0, explorerEntries: opts.explorerEntries ?? null });

  const stubs = opts.apiStubs || {};
  const favState = { list: [], version: 0 };
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    // 桩匹配：最长前缀命中（'/api/agents' 能覆盖 '/api/agents/X/avatar/meta'）
    let stubKey = null;
    for (const k of Object.keys(stubs)) if (p === k || p.startsWith(k + '/') || p.startsWith(k + '?')) {
      if (!stubKey || k.length > stubKey.length) stubKey = k;
    }
    const stub = stubKey ? stubs[stubKey] : null;
    if (stub) {
      const status = stub.status ?? 200;
      // 无 body 的桩 = 只回状态码（204 之类），别硬塞 JSON 空对象
      if (stub.body === undefined) return route.fulfill({ status, body: '' });
      return route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(stub.body) });
    }
    if (p === '/api/canvas-favorites') {
      const req = route.request();
      if (req.method() === 'PUT') {
        const body = JSON.parse(req.postData() || '{}');
        if (Array.isArray(body.list) && !(body.ifEmpty && favState.list.length > 0)) {
          favState.list = body.list;
          favState.version += 1;
        }
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ ok: true, count: favState.list.length, version: favState.version, list: favState.list }) });
      }
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ list: favState.list, version: favState.version }) });
    }
    if (p === '/api/canvas-favorites/mutate') {
      const body = JSON.parse(route.request().postData() || '{}');
      const op = body.op;
      const entry = body.entry || {};
      if (op === 'add' && entry.path) {
        const prev = favState.list.find((e) => e.path === entry.path);
        const merged = prev ? { ...prev, ...entry, savedAt: prev.savedAt ?? entry.savedAt } : entry;
        favState.list = [merged, ...favState.list.filter((e) => e.path !== entry.path)];
        favState.version += 1;
      } else if (op === 'remove' && entry.path) {
        favState.list = favState.list.filter((e) => e.path !== entry.path);
        favState.version += 1;
      }
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ ok: true, count: favState.list.length, version: favState.version, list: favState.list }) });
    }
    if (p.startsWith('/api/')) {
      return route.fulfill({ status: 404, contentType: 'application/json', body: '{"error":"not found"}' });
    }
    // 静态根跟随 webRoot()（B0-3）：403 白名单与取数用**同一个**根，换根时
    // 边界随之移动 —— 否则 build/web-dist 模式下所有资源都会被判越界。
    const rootDir = normalize(webRootDir);
    const file = normalize(join(rootDir, p));
    if (!file.startsWith(rootDir)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });

  // 注入一条服务端帧 —— 走真实 ws.js 分发（产品路径），不直写 DOM。
  const frame = (f) => page.evaluate((fr) => window.__wsMock.onmessage({ data: JSON.stringify(fr) }), f);

  const boot = async (base = {}) => {
    await page.goto(opts.baseURL || 'http://localhost:1/', { waitUntil: 'domcontentloaded' });
    await page.waitForFunction(() => window.__wsMock, null, { timeout: 20000 });
    await page.evaluate(() => {
      window.__wsMock.readyState = 1;
      window.__wsMock.onopen && window.__wsMock.onopen();
    });
    await page.waitForTimeout(250);
    const sid = base.sessionId ?? 'visual-root';
    await frame({
      type: 'sessionList', sessionId: sid, activeId: sid, folders: [],
      sessions: base.sessions ?? [{ id: sid, name: 'Nebula', agentName: 'Nebula' }],
    });
    await frame({
      type: 'configData',
      config: typeof base.config === 'string' ? base.config : JSON.stringify(base.config ?? { llm: { providers: {} }, features: { friends: false } }),
      configured: true, onboarding: 'done',
    });
    await frame({ type: 'historyPage', sessionId: sid, messages: base.messages ?? [], hasMore: false, offset: 0 });
    await settle(page);
    return sid;
  };

  return { page, frame, boot, errors, netErrors, close: () => page.close() };
}

/** 稳定化：字体就位 + 双 rAF + 一拍静置。之后才允许截图。 */
export async function settle(page, extra = 150) {
  await page.evaluate(async () => {
    if (document.fonts && document.fonts.ready) await document.fonts.ready;
    await new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r)));
  });
  await page.waitForTimeout(extra);
}

/**
 * 遮罩：把时钟/随机/图片等不可比区域涂成纯色再拍。
 * 必须「拍基准」和「拍当前」同样执行 —— 遮罩随即进入基准图像素，天然对齐。
 */
export async function applyMasks(page, selectors = []) {
  if (!selectors.length) return;
  await page.evaluate((sels) => {
    document.querySelectorAll('[data-visual-mask]').forEach((n) => n.remove());
    for (const sel of sels) {
      for (const el of document.querySelectorAll(sel)) {
        const r = el.getBoundingClientRect();
        if (!r.width || !r.height) continue;
        const d = document.createElement('div');
        d.setAttribute('data-visual-mask', '1');
        Object.assign(d.style, {
          position: 'fixed',
          left: `${r.left}px`, top: `${r.top}px`, width: `${r.width}px`, height: `${r.height}px`,
          background: '#ff00ff', zIndex: '2147483647', pointerEvents: 'none',
        });
        document.body.appendChild(d);
      }
    }
  }, selectors);
}

/** 截图 → Buffer（元素截图缺省；animations:'disabled' 冻结 CSS 动效/过渡）。 */
export async function shoot(page, { selector, fullPage = false } = {}) {
  const opt = { animations: 'disabled', caret: 'hide', scale: 'css', timeout: 15000 };
  if (selector) return page.locator(selector).first().screenshot(opt);
  return page.screenshot({ ...opt, fullPage });
}
