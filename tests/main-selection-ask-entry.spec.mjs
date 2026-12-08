#!/usr/bin/env node
// main-selection-ask-entry.spec.mjs — 主会话「多选气泡 = Canvas ask 按钮」+「点开 = 同一个
// 输入框」的 DOM 级闸（ask-entry-unify 批，2026-11-26）。
//
// 作者令逐字（2026-11-26 19:10）：「主会话输入框，我多选的时候会出现 ask，但是这个 ask
// 气泡，我要跟 canvas 的 ask 按钮一样。然后点击之后，出现一样的输入框，让我可以问问题。」
//
// 判据（对未修源码直跑应报红 —— 改前气泡是自建药丸、点开没有输入条）：
//   T1 同一 class 家族 / 同一 DOM 结构 / 逐值同外观
//      · 共享类集 == {canvas-button, ask-fab-base}（不是「看起来像」）
//      · 站点类互斥：canvas 颗挂 ask-fab，主会话颗挂 selection-ask-btn 且**不挂** ask-fab
//        （.ask-fab 是页面级单点类名，既有 spec 靠 querySelector('.ask-fab') 取 canvas 那颗）
//      · 子节点序列（tag+class）与两枚 svg 全部属性逐值相同 + 未读点在场
//      · 计算样式逐值同源（尺寸/圆/底/字/描边/投影/玻璃过滤/图标档）——深浅两档各一组
//   T2 点开 = 同一个 dialog 外壳与同一个输入行
//      · root 类含 ask-dock（与 canvas 档同一根类）
//      · .ask-colwrap > .ask-col、拖柄 .ds-resize-handle 同构
//      · 输入行 = 同一方法面渲染（class 串与子节点序列与 canvas 档逐值相同）
//      · 输入行**可见**（改前 display:none）且可聚焦
//   T3 键入问句 + Enter ⇒ 发出的 {type:'ask'} 帧含问句 + 选中消息上下文围栏
//      （<selection count="N"> + 逐条 <quote n=i from=…> + 正文片段）；面板里摘要行可见
//   T4 Esc 关闭且**不清选区**（关后按钮回到当前选区）；点遮罩同样关闭
//   T5 手机 390：文档无横向溢出、气泡与面板都在视口内、气泡不压主输入条、输入框可聚焦
//   T6 零 pageerror
//
// 隔离：自包含（本机静态服务 + routeWebSocket mock），不碰宿主端口/进程/主检出。
// Run: node tests/main-selection-ask-entry.spec.mjs [--engine webkit]
import { chromium, webkit } from 'playwright';
import { readFileSync, mkdirSync } from 'node:fs';
import { createServer } from 'node:http';
import { createHash } from 'node:crypto';
import { dirname, extname, join, normalize, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB = resolve(process.env.SELASK_WEB || join(HERE, '..', 'src', 'main', 'resources', 'web'));
const ENGINE_ARG = (process.argv[2] || '').includes('webkit') ? 'webkit' : 'chromium';
const PORT = Number(process.env.PORT || 8412);
const BASE = `http://127.0.0.1:${PORT}`;
const FILE = '入口统一夹具.md';
const ABS = '/tmp/ask-entry-unify-fixture/' + FILE;
const sidOf = (p) => 'ask-' + createHash('sha256').update(p, 'utf8').digest('hex').slice(0, 8);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// 证据落项目 .stand/tmp/<wt>/evidence（工作树外；工件规则）。
const PROJECT = WEB.includes('/.stand/worktrees/') ? WEB.split('/.stand/worktrees/')[0] : resolve(HERE, '..');
const EVIDENCE = process.env.SELASK_EVIDENCE
  || join(PROJECT, '.stand', 'tmp', WEB.includes('/.stand/worktrees/') ? WEB.split('/.stand/worktrees/')[1].split('/')[0] : 'main', 'evidence');
const LAYOUT = join(EVIDENCE, 'layout');
mkdirSync(LAYOUT, { recursive: true });
mkdirSync(EVIDENCE, { recursive: true });

const MIME = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png',
  '.woff2': 'font/woff2', '.woff': 'font/woff', '.ttf': 'font/ttf',
};
const server = createServer((req, res) => {
  const url = new URL(req.url, BASE);
  let p = decodeURIComponent(url.pathname);
  if (p === '/') p = '/index.html';
  const file = normalize(join(WEB, p));
  if (!file.startsWith(normalize(WEB))) { res.writeHead(403); res.end(); return; }
  try {
    const b = readFileSync(file);
    res.writeHead(200, { 'Content-Type': MIME[extname(file)] || 'application/octet-stream' });
    res.end(b);
  } catch { res.writeHead(404); res.end('not found'); }
});
await new Promise((r) => server.listen(PORT, '127.0.0.1', r));

let pass = 0, fail = 0; const failures = [];
function ok(engine, name, cond, detail = '') {
  const line = `${cond ? 'PASS' : 'FAIL'}  [${engine}]  ${name}${detail ? '  — ' + detail : ''}`;
  console.log(line);
  if (cond) pass++; else { fail++; failures.push(line); }
}

// ── DOM 读数（自包含，可 eval 序列化）────────────────────────────────────────
const ENTRY = () => {
  const svgDesc = (s) => ({
    cls: String(s.getAttribute('class') || ''),
    viewBox: s.getAttribute('viewBox'),
    strokeWidth: s.getAttribute('stroke-width'),
    css: { w: getComputedStyle(s).width, h: getComputedStyle(s).height },
    shapes: [...s.querySelectorAll('path,rect,line,circle,polyline')].map((n) => ({
      tag: n.tagName.toLowerCase(),
      attrs: Object.fromEntries([...n.attributes].map((a) => [a.name, a.value])),
    })),
  });
  const desc = (el) => {
    if (!el) return null;
    const cs = getComputedStyle(el);
    return {
      tag: el.tagName.toLowerCase(),
      type: el.getAttribute('type'),
      classes: [...el.classList],
      children: [...el.children].map((n) => `${n.tagName.toLowerCase()}|${String(n.getAttribute('class') || '')}`),
      svgs: [...el.querySelectorAll('svg')].map(svgDesc),
      hasDot: !!el.querySelector('.ask-sess-dot'),
      aria: el.getAttribute('aria-label'),
      title: el.getAttribute('title'),
      css: {
        width: cs.width, height: cs.height, borderRadius: cs.borderTopLeftRadius,
        padding: cs.padding, background: cs.backgroundColor, color: cs.color,
        borderWidth: cs.borderTopWidth, borderStyle: cs.borderTopStyle, borderColor: cs.borderTopColor,
        boxShadow: cs.boxShadow, display: cs.display,
        backdrop: cs.backdropFilter || cs.webkitBackdropFilter || '',
      },
    };
  };
  const btn = document.querySelector('.selection-ask-btn');
  const root = getComputedStyle(document.documentElement);
  return {
    fab: desc(document.querySelector('.ask-fab')),
    btn: desc(btn),
    side: btn ? btn.dataset.askSide || null : null,
    spanCount: btn ? btn.dataset.spanCount || null : null,
    visible: !!btn && !btn.hidden && btn.getBoundingClientRect().width > 0,
    // 环境事实：玻璃降级档是否在场（无模糊引擎时 html 挂 no-backdrop，浮件一律落
    // 不透明 --color-surface）。这不是外观差异，是同一条降级规则在两侧生效与否。
    env: {
      html: document.documentElement.className,
      noBackdrop: document.documentElement.classList.contains('no-backdrop'),
      backdropSupport: !!(window.CSS && CSS.supports && CSS.supports('backdrop-filter', 'blur(2px)')),
      glassInputBg: root.getPropertyValue('--nf-glass-input-bg').trim(),
      colorSurface: root.getPropertyValue('--color-surface').trim(),
    },
  };
};

const SHELL = (which) => {
  const p = which === 'canvas'
    ? document.querySelector('.ask-dock:not(.selection-dock)')
    : document.querySelector('.ask-dock.selection-dock');
  if (!p) return { missing: which };
  const colwrap = p.querySelector('.ask-colwrap');
  const col = p.querySelector('.ask-col');
  const inputRow = p.querySelector('.ask-input');
  const r = p.getBoundingClientRect();
  return {
    missing: null,
    rootClass: String(p.className || ''),
    hasHandle: !!p.querySelector('.ds-resize-handle'),
    colwrapHasCol: !!(colwrap && col && col.parentElement === colwrap),
    inputRowClass: inputRow ? String(inputRow.className || '') : null,
    inputRows: inputRow ? [...inputRow.children].map((n) => `${n.tagName.toLowerCase()}|${String(n.getAttribute('class') || '')}`) : null,
    inputVisible: inputRow ? getComputedStyle(inputRow).display !== 'none' && inputRow.getBoundingClientRect().height > 0 : false,
    textareas: p.querySelectorAll('textarea').length,
    open: !p.classList.contains('closed'),
    rect: { left: Math.round(r.left), right: Math.round(r.right), top: Math.round(r.top), bottom: Math.round(r.bottom) },
  };
};

const GEOM = () => {
  const btn = document.querySelector('.selection-ask-btn');
  const bar = document.getElementById('input-bar');
  const panel = document.querySelector('.ask-dock.selection-dock');
  const br = btn && !btn.hidden ? btn.getBoundingClientRect() : null;
  const ib = bar ? bar.getBoundingClientRect() : null;
  const pr = panel && !panel.classList.contains('closed') ? panel.getBoundingClientRect() : null;
  const hit = (a, b) => !!a && !!b && !(a.right <= b.left || a.left >= b.right || a.bottom <= b.top || a.top >= b.bottom);
  const box = (r) => r && { left: Math.round(r.left), right: Math.round(r.right), top: Math.round(r.top), bottom: Math.round(r.bottom) };
  return {
    docOverflowX: document.documentElement.scrollWidth - window.innerWidth,
    vw: window.innerWidth, vh: window.innerHeight,
    btn: box(br), bar: box(ib), panel: box(pr),
    btnOverBar: hit(br, ib),
    panelInView: !!pr && pr.left >= -1 && pr.right <= window.innerWidth + 1 && pr.top >= -1 && pr.bottom <= window.innerHeight + 1,
    btnInView: !!br && br.left >= -1 && br.right <= window.innerWidth + 1,
  };
};

/** 造跨两条气泡的真 Selection（起点 = 首条文本偏移 0，终点 = 末条文本 len）。
 *  行的正文气泡可能有多枚（主会话显示档批的 `.nf-main-filtered` 空壳 +
 *  `.nf-main-original`）：取**有正文**的那一枚，不写死第一枚。 */
const SELECT_SPAN = (firstId, lastId, len) => {
  const textOf = (id) => {
    const row = document.querySelector(`#chat .row[data-msg-id="${id}"]`);
    if (!row) return null;
    const bubble = [...row.querySelectorAll('.bubble')].find((b) => String(b.textContent || '').trim());
    if (!bubble) return null;
    const w = document.createTreeWalker(bubble, NodeFilter.SHOW_TEXT);
    let n = w.nextNode();
    while (n && !n.textContent.trim()) n = w.nextNode();
    return n;
  };
  let a = textOf(firstId), b = textOf(lastId);
  if (!a || !b) return { ok: false, why: 'missing text node' };
  if (a.compareDocumentPosition(b) & Node.DOCUMENT_POSITION_PRECEDING) [a, b] = [b, a];
  const r = document.createRange();
  r.setStart(a, 0);
  r.setEnd(b, Math.min(len, b.textContent.length));
  const s = getSelection();
  s.removeAllRanges();
  s.addRange(r);
  document.dispatchEvent(new Event('selectionchange'));
  document.dispatchEvent(new MouseEvent('mouseup', { bubbles: true, cancelable: true }));
  return { ok: true, text: r.toString() };
};

async function boot(browserType, { mobile, theme }) {
  const browser = await browserType.launch();
  const viewport = mobile ? { width: 390, height: 844 } : { width: 1280, height: 800 };
  const ctx = await browser.newContext({ viewport, colorScheme: theme, hasTouch: !!mobile, deviceScaleFactor: 2, locale: 'zh-CN' });
  await ctx.addInitScript(() => {
    localStorage.setItem('nebflow_token', 't'); localStorage.setItem('neblink_token', 't');
    localStorage.setItem('nebflow_locale', 'zh-CN'); localStorage.setItem('neblink_locale', 'zh-CN');
    localStorage.setItem('stand_sw', '0');
    localStorage.setItem('nebflow_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
    localStorage.setItem('neblink_canvas_tabs', JSON.stringify({ v: 2, tabs: [] }));
    Object.defineProperty(navigator.serviceWorker, 'register', { value: () => new Promise(() => {}), configurable: true });
  });
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e.message).slice(0, 200)));
  const inbound = [];
  let ws = null;
  await ctx.route('**/api/**', (route) => {
    const p = decodeURIComponent(new URL(route.request().url()).pathname);
    if (p === '/api/sessions') return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ sessions: [{ id: 'sess-1', name: 'root', agentName: 'Nebula' }], activeId: 'sess-1' }) });
    if (p === '/api/nf-ticket') return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ tickets: {}, rejected: [] }) });
    if (p === '/api/nf-file') return route.fulfill({ status: 200, contentType: 'text/markdown; charset=utf-8', body: Buffer.from(`# ${FILE}\n\nfixture body\n`) });
    return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
  });
  await ctx.routeWebSocket(/\/ws/, (sock) => {
    ws = sock;
    const send = (o) => { try { sock.send(JSON.stringify(o)); } catch { /* 已关 */ } };
    send({ type: 'configData', config: '{}', configured: true, onboarding: 'done', models: [], defaults: {} });
    send({ type: 'sessionList', sessions: [{ id: 'sess-1', name: 'root', agentName: 'Nebula' }], folders: [], activeId: 'sess-1' });
    sock.onMessage((raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      inbound.push(m);
      if (m.type === 'ping') send({ type: 'pong' });
      else if (m.type === 'getHistory') send({ type: 'historyPage', sessionId: m.sessionId, messages: [], hasMore: false, offset: 0, total: 0 });
      else if (m.type === 'askOpen') {
        const fp = (m.file && m.file.absPath) || ABS;
        send({ type: 'askState', sessionId: sidOf(fp), sessionKey: 'ask:' + sidOf(fp).slice(4, 8), file: fp, fileName: FILE, messages: [] });
      } else if (m.type === 'selectionExplain') {
        send({ type: 'selectionExplain', requestId: m.requestId, text: '这是夹具的模拟解释（小模型腿）。' });
      } else if (m.type === 'ask') {
        send({ type: 'askTextDelta', sessionId: m.sessionId, delta: '模拟回答。' });
        send({ type: 'askDone', sessionId: m.sessionId });
      }
    });
  });
  await page.goto(BASE + '/');
  await page.waitForSelector('#activity-bar', { timeout: 20000 }).catch(() => {});
  if (mobile) await page.waitForFunction(() => document.body.classList.contains('mobile-layer'), null, { timeout: 30000 });
  await sleep(700);
  if (theme === 'light') await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'light'));
  await sleep(120);
  return { browser, ctx, page, errors, inbound, wsSend: (o) => ws && ws.send(JSON.stringify(o)) };
}

const waitFrame = (inbound, mark, pred, t = 5000) => new Promise((res) => {
  const timer = setTimeout(() => res(null), t);
  const poll = setInterval(() => {
    const hit = inbound.slice(mark).find(pred);
    if (hit) { clearInterval(poll); clearTimeout(timer); res(hit); }
  }, 40);
});

const same = (a, b, keys) => keys.filter((k) => String(a[k]) !== String(b[k]));

async function runLeg(engine, browserType, mobile, theme) {
  const tag = `${theme} ${mobile ? 'mobile 390×844' : 'desktop 1280×800'}`;
  const { browser, ctx, page, errors, inbound } = await boot(browserType, { mobile, theme });
  try {
    // ── canvas 侧基准：开文件卡（桌面）/ 进 canvas 页（手机），拿到 .ask-fab 与它的窗 ──
    await page.evaluate(({ name, absPath }) => {
      window.dispatchEvent(new CustomEvent('workspace-open-item', {
        detail: { id: 'file:' + absPath, itemType: 'markdown', title: name, content: `# ${name}\n\nfixture body\n`, absPath, pinned: true },
      }));
    }, { name: FILE, absPath: ABS });
    await page.waitForSelector(`.canvas-tab-pane[data-tab-id="file:${ABS}"]`, { timeout: 15000 });
    if (mobile) {
      await page.evaluate(async () => { const m = await import('/js/mobile/navController.js'); m.navigateTo('canvas'); });
      await page.waitForFunction(() => { const f = document.querySelector('.ask-fab'); return f && !f.classList.contains('gate-off'); }, null, { timeout: 15000 });
    }
    await sleep(400);
    await page.click('.ask-fab');
    await page.waitForFunction(() => { const d = document.querySelector('.ask-dock:not(.selection-dock)'); return d && !d.classList.contains('closed'); }, null, { timeout: 15000 }).catch(() => {});
    await sleep(350);
    const canvasShell = await page.evaluate(SHELL, 'canvas');
    await page.screenshot({ path: join(EVIDENCE, `canvas-${theme}-${mobile ? 'mobile' : 'desktop'}-fab-panel.png`) });
    await page.click('.ask-fab'); // 收起 canvas 窗（留给本批的窗单独在场）
    await sleep(250);

    // ── 主会话侧：两条真实行 + 跨两条的连续选区 ──
    if (mobile) {
      await page.evaluate(async () => { const m = await import('/js/mobile/navController.js'); m.navigateTo('chat'); });
      await sleep(600);
    }
    await page.evaluate(async () => {
      const chat = await import('/js/chat.js');
      chat.renderUserBubble('第一条消息正文：多选入口统一夹具', [], Date.now(), { msgId: 'sel-user-1' });
      const persist = await import('/js/persistence.js');
      persist.restoreFromBackendHistory([{ type: 'ai', text: '第二条消息正文：多选入口统一夹具' }], { scrollToBottom: false, busyTail: false });
    });
    await sleep(500);
    const aiId = await page.evaluate(() => [...document.querySelectorAll('#chat .row.ai')]
      .find((r) => r.textContent.includes('第二条消息正文'))?.dataset.msgId || null);
    const sel = await page.evaluate(
      ([a, b, n, fn]) => new Function(`return (${fn})`)()(a, b, n),
      ['sel-user-1', aiId, 20, SELECT_SPAN.toString()],
    );
    await page.waitForFunction(() => { const b = document.querySelector('.selection-ask-btn'); return !!b && !b.hidden && b.getBoundingClientRect().width > 0; }, null, { timeout: 6000 }).catch(() => {});
    await sleep(250);

    // ── T1 同一 class 家族 / 结构 / 外观 ──
    // 指针必须离场：上一段点过 canvas 入口钮，指针还悬在它上面 ⇒ 读到的是 :hover 档
    // （--glass-control-bg-hover ≈ rgba(...,0.98)），与气泡的常态档差一个态层，
    // 不是外观分叉。悬停态本身另立 T1f 逐值比。
    await page.mouse.move(2, 2);
    await sleep(450); // 等 background-color 的 180ms 过渡落定（否则读到 hover→常态的中间值）
    const entry = await page.evaluate(ENTRY);
    if (process.env.SELASK_DEBUG) {
      console.log('DEBUG', JSON.stringify(await page.evaluate(() => {
        const dump = (el) => {
          if (!el) return null;
          const cs = getComputedStyle(el);
          return {
            inline: el.getAttribute('style'), bg: cs.backgroundColor, bgImage: cs.backgroundImage,
            tokInputBg: cs.getPropertyValue('--nf-glass-input-bg').trim(),
            tokGlassBg: cs.getPropertyValue('--nf-glass-bg').trim(),
            parent: el.parentElement ? String(el.parentElement.className) : null,
            parentInline: el.parentElement ? el.parentElement.getAttribute('style') : null,
          };
        };
        return { fab: dump(document.querySelector('.ask-fab')), btn: dump(document.querySelector('.selection-ask-btn')) };
      }), null, 1));
      if (process.env.SELASK_DEBUG === '2' && ctx.newCDPSession) {
        const cdp = await ctx.newCDPSession(page);
        await cdp.send('DOM.enable'); await cdp.send('CSS.enable');
        const { root } = await cdp.send('DOM.getDocument', { depth: 0 });
        for (const sel of ['.ask-fab', '.selection-ask-btn']) {
          const { nodeId } = await cdp.send('DOM.querySelector', { nodeId: root.nodeId, selector: sel });
          const ms = await cdp.send('CSS.getMatchedStylesForNode', { nodeId });
          const hits = [];
          for (const r of ms.matchedCSSRules || []) {
            const props = (r.rule.style.cssProperties || []).filter((p) => /^background/.test(p.name) && p.value);
            if (props.length) hits.push({ origin: r.rule.origin, sel: r.rule.selectorList.text, props: props.map((p) => `${p.name}:${p.value}${p.important ? ' !imp' : ''}`) });
          }
          console.log(`MATCHED ${sel}`, JSON.stringify(hits, null, 1));
        }
      }
    }
    ok(engine, `T1 [${tag}] 多选气泡在场且选区生效`, sel.ok && entry.visible && !!aiId, JSON.stringify({ sel: sel.ok, visible: entry.visible, aiId }));
    const fabCls = entry.fab ? entry.fab.classes : [];
    const btnCls = entry.btn ? entry.btn.classes : [];
    const shared = btnCls.filter((c) => fabCls.includes(c)).sort();
    ok(engine, `T1a [${tag}] 共享 class 集 == {canvas-button, ask-fab-base}`,
      JSON.stringify(shared) === JSON.stringify(['ask-fab-base', 'canvas-button'])
      && btnCls.includes('selection-ask-btn') && !btnCls.includes('ask-fab') && fabCls.includes('ask-fab'),
      JSON.stringify({ shared, btn: btnCls, fab: fabCls }));
    ok(engine, `T1b [${tag}] 子节点序列逐项相同（tag|class，含 chat/close 双图标 + 未读点）`,
      !!entry.fab && !!entry.btn && JSON.stringify(entry.fab.children) === JSON.stringify(entry.btn.children)
      && entry.fab.hasDot && entry.btn.hasDot,
      JSON.stringify({ fab: entry.fab && entry.fab.children, btn: entry.btn && entry.btn.children }));
    ok(engine, `T1c [${tag}] 两枚 svg 逐属性相同（含 path/rect 字形与图标档）`,
      !!entry.fab && !!entry.btn && JSON.stringify(entry.fab.svgs) === JSON.stringify(entry.btn.svgs),
      JSON.stringify({ fab: entry.fab && entry.fab.svgs, btn: entry.btn && entry.btn.svgs }));
    const cssKeys = ['width', 'height', 'borderRadius', 'padding', 'background', 'color', 'borderWidth', 'borderStyle', 'borderColor', 'boxShadow', 'backdrop'];
    const fabCss = (entry.fab && entry.fab.css) || {};
    const btnCss = (entry.btn && entry.btn.css) || {};
    const cssDiff = entry.fab && entry.btn ? same(fabCss, btnCss, cssKeys) : ['missing'];
    ok(engine, `T1d [${tag}] 计算样式逐值同源（尺寸/圆/底/字/描边/投影/玻璃）`, cssDiff.length === 0,
      cssDiff.length ? JSON.stringify(cssDiff.map((k) => `${k}: fab=${fabCss[k]} btn=${btnCss[k]}`)) + ' env=' + JSON.stringify(entry.env) : JSON.stringify(btnCss));
    // 显示档单立：canvas 入口钮在手机档随「画布页是否前台」上/下岗（.gate-off），
    // 气泡却在会话页常驻 —— 这是座位门控，不是外形分叉。故：气泡必须 flex；
    // 入口钮未门控时必须同为 flex。
    const fabGated = fabCls.includes('gate-off');
    ok(engine, `T1d2 [${tag}] 显示档同源（气泡恒 flex；入口钮未门控时逐值相同）`,
      btnCss.display === 'flex' && (fabGated || fabCss.display === btnCss.display),
      JSON.stringify({ btn: btnCss.display, fab: fabCss.display, fabGated }));
    ok(engine, `T1e [${tag}] 可访问面齐备（button[type=button] + aria-label + title）+ 多选读数保留`,
      !!entry.btn && entry.btn.tag === 'button' && entry.btn.type === 'button'
      && !!entry.btn.aria && !!entry.btn.title && (entry.spanCount === null || Number(entry.spanCount) >= 2),
      JSON.stringify({ aria: entry.btn && entry.btn.aria, title: entry.btn && entry.btn.title, spanCount: entry.spanCount }));

    // ── T1f 悬停态同源（作者点名的 hover 一项）──
    if (!mobile) {
      const hoverOf = async (sel) => {
        await page.hover(sel, { timeout: 5000 }).catch(() => {});
        await sleep(240);
        return page.evaluate((s) => {
          const el = document.querySelector(s);
          if (!el) return null;
          const cs = getComputedStyle(el);
          return { bg: cs.backgroundColor, transform: cs.transform };
        }, sel);
      };
      const hFab = await hoverOf('.ask-fab');
      const hBtn = await hoverOf('.selection-ask-btn');
      ok(engine, `T1f [${tag}] 悬停态同源（抬亮底 + 1.05 抬升，同一条成员规则）`,
        !!hFab && !!hBtn && hFab.bg === hBtn.bg && hFab.transform === hBtn.transform && hBtn.transform !== 'none'
        && hBtn.bg !== btnCss.background,
        JSON.stringify({ fab: hFab, btn: hBtn, baseBg: btnCss.background }));
      await page.mouse.move(2, 2);
      await sleep(140);
    }

    // ── T5（气泡侧几何）──
    const geoSel = await page.evaluate(GEOM);
    ok(engine, `T5a [${tag}] 气泡在视口内、文档无横向溢出、不压主输入条`,
      geoSel.btnInView && geoSel.docOverflowX <= 1 && geoSel.btnOverBar === false,
      JSON.stringify(geoSel));

    // 证据：多选气泡在场（口径同 canvas 入口钮）
    await page.screenshot({ path: join(EVIDENCE, `entry-${theme}-${mobile ? 'mobile' : 'desktop'}-bubble.png`) });
    // ── T2 点开 = 同一个外壳 + 同一个输入行 ──
    // 点开前的布局基准（作者令 23:15 B：面板从消息区顶部开始 + 消息下拉 + 关窗还原）：
    // 消息区顶部 / 滚动宿主与其 scrollTop / 被引用气泡矩形 / 按钮与气泡的纵向中心差。
    const layoutBefore = await page.evaluate(() => {
      const chat = document.getElementById('chat');
      const host = (() => {
        if (!chat) return null;
        if (/(auto|scroll)/.test(getComputedStyle(chat).overflowY)) return chat;
        let n = chat.parentElement;
        while (n && n !== document.body) { const cs = getComputedStyle(n); if (/(auto|scroll)/.test(cs.overflowY)) return n; n = n.parentElement; }
        return chat;
      })();
      const cr = host ? host.getBoundingClientRect() : null;
      const btn = document.querySelector('.selection-ask-btn');
      const br = btn ? btn.getBoundingClientRect() : null;
      const row = document.querySelector('#chat .row[data-msg-id="sel-user-1"]');
      const bub = row ? [...row.querySelectorAll('.bubble')].find((b) => String(b.textContent || '').trim()) : null;
      const bb = bub ? bub.getBoundingClientRect() : null;
      return {
        chatTop: cr ? Math.round(cr.top) : null,
        chatBottom: cr ? Math.round(cr.bottom) : null,
        hostTop: host ? Math.round(host.scrollTop) : null,
        btn: br ? { left: br.left, right: br.right, top: br.top, bottom: br.bottom, cx: (br.left + br.right) / 2, cy: (br.top + br.bottom) / 2 } : null,
        bubble: bb ? { left: bb.left, right: bb.right, top: bb.top, bottom: bb.bottom, cy: (bb.top + bb.bottom) / 2 } : null,
      };
    });
    await page.locator('.selection-ask-btn').click({ timeout: 6000 }).catch(() => {});
    await page.waitForFunction(() => { const d = document.querySelector('.ask-dock.selection-dock'); return !!d && !d.classList.contains('closed'); }, null, { timeout: 8000 }).catch(() => {});
    await sleep(500);
    const selShell = await page.evaluate(SHELL, 'selection');
    ok(engine, `T2a [${tag}] 同一个 dialog 外壳（root 类含 ask-dock / colwrap>col / 拖柄同构）`,
      !selShell.missing && selShell.rootClass.split(/\s+/).includes('ask-dock')
      && selShell.hasHandle && selShell.colwrapHasCol
      && !!canvasShell && canvasShell.hasHandle && canvasShell.colwrapHasCol,
      JSON.stringify({ sel: selShell.rootClass, canvas: canvasShell && canvasShell.rootClass }));
    ok(engine, `T2b [${tag}] 输入行 = 同一方法面渲染（class 串 + 子节点序列与 canvas 档逐值相同）`,
      !!selShell.inputRowClass && selShell.inputRowClass === canvasShell.inputRowClass
      && JSON.stringify(selShell.inputRows) === JSON.stringify(canvasShell.inputRows),
      JSON.stringify({ sel: selShell.inputRows, canvas: canvasShell.inputRows }));
    ok(engine, `T2c [${tag}] 输入行可见可聚焦（改前 display:none ⇒ 无处可问）`,
      selShell.inputVisible && selShell.textareas === 1
      && (await page.evaluate(() => {
        const t = document.querySelector('.ask-dock.selection-dock textarea');
        if (!t) return false;
        t.focus();
        return document.activeElement === t;
      })),
      JSON.stringify({ visible: selShell.inputVisible, textareas: selShell.textareas }));
    const geoSelPanel = await page.evaluate(GEOM);
    ok(engine, `T5b [${tag}] 面板在视口内、无横向溢出`, geoSelPanel.panelInView && geoSelPanel.docOverflowX <= 1,
      JSON.stringify(geoSelPanel));
    // ── T5c/T5d：弹窗落在安全工作区内（避开顶栏/输入栏/底栏）且不遮盖当前选中消息 ──
    const seatNow = await page.evaluate(() => {
      const d = document.querySelector('.ask-dock.selection-dock');
      const chatEl = document.getElementById('chat');
      const chat = (() => {
        if (!chatEl) return null;
        if (/(auto|scroll)/.test(getComputedStyle(chatEl).overflowY)) return chatEl;
        let n = chatEl.parentElement;
        while (n && n !== document.body) { const cs = getComputedStyle(n); if (/(auto|scroll)/.test(cs.overflowY)) return n; n = n.parentElement; }
        return chatEl;
      })();
      const row = document.querySelector('#chat .row[data-msg-id="sel-user-1"]');
      const bub = row ? [...row.querySelectorAll('.bubble')].find((b) => String(b.textContent || '').trim()) : null;
      const pr = d ? d.getBoundingClientRect() : null;
      const cr = chat ? chat.getBoundingClientRect() : null;
      const bb = bub ? bub.getBoundingClientRect() : null;
      const push = document.querySelector('.nf-ask-push');
      const vh = window.innerHeight;
      let topSafe = 8;
      for (const sel of ['#header', '#top-overlays', '#g2-edge-fade']) {
        const el = document.querySelector(sel);
        if (!el) continue;
        const r = el.getBoundingClientRect();
        if (r.height > 0 && r.bottom > topSafe && r.top < vh * 0.4) topSafe = Math.max(topSafe, Math.round(r.bottom));
      }
      let botSafe = vh - 8;
      for (const sel of ['#input-bar', '#mobile-dock']) {
        const el = document.querySelector(sel);
        if (!el) continue;
        const r = el.getBoundingClientRect();
        if (r.height > 0 && r.top > topSafe + 80) botSafe = Math.min(botSafe, Math.round(r.top));
      }
      const bar = document.getElementById('input-bar');
      const ib = bar ? bar.getBoundingClientRect() : null;
      return {
        panelTop: pr ? pr.top : null, panelBottom: pr ? pr.bottom : null,
        chatTop: cr ? cr.top : null, chatBottom: cr ? cr.bottom : null,
        bubbleTop: bb ? bb.top : null, bubbleBottom: bb ? bb.bottom : null,
        push: !!push,
        topSafe,
        botSafe,
        barTop: ib ? ib.top : null,
      };
    });
    ok(engine, `T5c [${tag}] 弹窗落在安全工作区内（避开顶栏/输入栏/底栏，无下拉占位）`,
      seatNow.panelTop !== null && seatNow.panelBottom !== null
      && !seatNow.push
      && seatNow.panelTop >= seatNow.topSafe
      && seatNow.panelBottom <= seatNow.botSafe,
      JSON.stringify(seatNow));
    ok(engine, `T5d [${tag}] 弹窗贴近选中消息而不遮盖被引用消息`,
      seatNow.bubbleTop !== null && seatNow.panelBottom !== null
      && (seatNow.panelBottom <= seatNow.bubbleTop + 1 || seatNow.panelTop >= seatNow.bubbleBottom - 1)
      && seatNow.bubbleBottom <= (seatNow.chatBottom || seatNow.barTop || 1e9) + 1,
      JSON.stringify(seatNow));
    // 面板内容：选中消息摘要行（作者要「能看见他选的那几条消息的摘要」）
    const quoteText = await page.evaluate(() => (document.querySelector('.ask-dock.selection-dock .selection-explain-quote') || {}).textContent || '');
    ok(engine, `T2d [${tag}] 面板里看得到选中消息的摘要（含条数与逐条来源）`,
      /2/.test(quoteText) && quoteText.includes('第一条消息正文') && quoteText.includes('第二条消息正文'),
      JSON.stringify(quoteText.slice(0, 160)));

    // 证据：点开后 = 同一外壳 + 同一输入行（含选中消息摘要行）
    await page.screenshot({ path: join(EVIDENCE, `entry-${theme}-${mobile ? 'mobile' : 'desktop'}-panel.png`) });

    // ── T3 键入问句 + Enter ⇒ 帧里带上下文 ──
    // 输入行不可见时（改前档 display:none）**不许抛**：本条与 T3b 直接记 FAIL，
    // 后面的关闭腿继续跑，报告仍是完整清单而不是一句 TimeoutError。
    const mark = inbound.length;
    const canType = await page.evaluate(() => {
      const t = document.querySelector('.ask-dock.selection-dock textarea');
      return !!t && t.getBoundingClientRect().height > 0;
    });
    if (canType) {
      await page.fill('.ask-dock.selection-dock textarea', '这几条在说什么？');
      await page.press('.ask-dock.selection-dock textarea', 'Enter');
    }
    const askFrame = canType ? await waitFrame(inbound, mark, (m) => m.type === 'ask') : null;
    const q = (askFrame && askFrame.question) || '';
    ok(engine, `T3 [${tag}] ask 帧 = 问句 + 选中消息上下文围栏（含逐条标记与正文）`,
      !!askFrame && q.includes('这几条在说什么？')
      && /<selection count="\d+">/.test(q) && /<quote n="1" from="(user|ai)">/.test(q)
      && /<quote n="2" from="(user|ai)">/.test(q)
      && q.includes('第一条消息正文') && q.includes('第二条消息正文'),
      JSON.stringify(q.slice(0, 400)));
    const afterSend = await page.evaluate(() => ({
      quoteRow: !!document.querySelector('.ask-dock.selection-dock .selection-explain-quote'),
      inputCleared: (document.querySelector('.ask-dock.selection-dock textarea') || {}).value === '',
    }));
    ok(engine, `T3b [${tag}] 发出后上下文摘要行仍在、输入框已清`, afterSend.quoteRow && afterSend.inputCleared,
      JSON.stringify(afterSend));

    // ── T4 关闭语义 ──
    // 分工：本批**不**制造「选区被清」——键盘/指针一旦进了输入框与发送腿，浏览器
    // 自己的 Selection 可能已被折叠（产品既有语义，非本批引入）。故：
    //   T4a0 = 发送之后 Esc 仍能关闭（不判选区，因为此时页面上多半已无选区）；
    //   T4a  = 「打开→立刻 Esc」这条真路径上：面板关闭 + 选区保留 + 气泡回到选区。
    await page.keyboard.press('Escape');
    await sleep(400);
    const afterEscSent = await page.evaluate(() => {
      const d = document.querySelector('.ask-dock.selection-dock');
      return { closed: !!d && d.classList.contains('closed') };
    });
    ok(engine, `T4a0 [${tag}] 发送后 Esc 关闭面板`, afterEscSent.closed, JSON.stringify(afterEscSent));

    // 重建同一选区（发送腿已折叠过浏览器选区），打开 → 立刻 Esc
    await page.evaluate(
      ([a, b, n, fn]) => new Function(`return (${fn})`)()(a, b, n),
      ['sel-user-1', aiId, 20, SELECT_SPAN.toString()],
    );
    await page.waitForFunction(() => { const b = document.querySelector('.selection-ask-btn'); return !!b && !b.hidden && b.getBoundingClientRect().width > 0; }, null, { timeout: 6000 }).catch(() => {});
    await sleep(220);
    await page.locator('.selection-ask-btn').click({ timeout: 6000 }).catch(() => {});
    await page.waitForFunction(() => { const d = document.querySelector('.ask-dock.selection-dock'); return !!d && !d.classList.contains('closed'); }, null, { timeout: 8000 }).catch(() => {});
    await sleep(300);
    if (process.env.SELASK_DEBUG) {
      console.log('PRE-ESC', JSON.stringify(await page.evaluate(() => ({
        chips: document.querySelectorAll('.selection-explain-chip').length,
        selLen: String(getSelection()).length,
        quoteRow: !!document.querySelector('.ask-dock.selection-dock .selection-explain-quote'),
      }))));
    }
    await page.keyboard.press('Escape');
    await sleep(400);
    const afterEsc = await page.evaluate(() => {
      const d = document.querySelector('.ask-dock.selection-dock');
      const b = document.querySelector('.selection-ask-btn');
      return {
        closed: !!d && d.classList.contains('closed'),
        selectionKept: String(getSelection()).length > 0,
        bubbleBack: !!b && !b.hidden && b.getBoundingClientRect().width > 0,
        chips: document.querySelectorAll('.selection-explain-chip').length,
        rangeCount: getSelection() ? getSelection().rangeCount : -1,
        selText: String(getSelection()).slice(0, 40),
      };
    });
    ok(engine, `T4a [${tag}] 打开后 Esc 关闭且不清选区（关后按钮回到当前选区）`,
      afterEsc.closed && afterEsc.selectionKept && afterEsc.bubbleBack, JSON.stringify(afterEsc));
    await page.locator('.selection-ask-btn').click({ timeout: 6000 }).catch(() => {});
    await page.waitForFunction(() => { const d = document.querySelector('.ask-dock.selection-dock'); return !!d && !d.classList.contains('closed'); }, null, { timeout: 8000 }).catch(() => {});
    await sleep(300);
    // 点遮罩（会话列空白处，不在面板/按钮内）：手机档面板近乎满宽，不能拿固定
    // 边距当「外面」——按面板矩形**实测挑一个落在面板外、视口内的点**；
    // 面板占满整屏时没有外面可点（Esc 路径已由 T4a0 覆盖），记 skipped 不算失败。
    const spot = await page.evaluate(() => {
      const d = document.querySelector('.ask-dock.selection-dock');
      const chat = document.getElementById('chat').getBoundingClientRect();
      const dr = d.getBoundingClientRect();
      const cands = [
        { x: chat.left + 24, y: Math.round(dr.top - 24) },
        { x: chat.left + 24, y: Math.round(dr.bottom + 24) },
        { x: Math.round(dr.left + 24), y: Math.round(chat.top + 24) },
        { x: Math.round(dr.right + 24), y: Math.round(dr.top + 24) },
      ];
      const outside = cands.find((c) => c.y > 0 && c.y < window.innerHeight - 1 && c.x > 0 && c.x < window.innerWidth - 1
        && !(c.x >= dr.left && c.x <= dr.right && c.y >= dr.top && c.y <= dr.bottom));
      return outside ? { ...outside, skipped: null } : { x: 0, y: 0, skipped: 'panel covers viewport' };
    });
    if (spot.skipped) {
      ok(engine, `T4b [${tag}] 点遮罩关闭（手机档面板占满视口 ⇒ 无外面可点，Esc 路径已由 T4a0 覆盖）`, true, JSON.stringify(spot));
    } else {
      await page.mouse.click(spot.x, spot.y);
      await sleep(450);
      const afterBackdrop = await page.evaluate(() => {
        const d = document.querySelector('.ask-dock.selection-dock');
        return !!d && d.classList.contains('closed');
      });
      ok(engine, `T4b [${tag}] 点遮罩关闭`, afterBackdrop, JSON.stringify({ spot, closed: afterBackdrop }));
    }

    // ── T7（2026-12-08 悬浮定位重构）：入口钮靠近选中文本悬浮于消息之上 + 边界夹紧 ──
    // 三种气泡形态各测一条（短单行 / 多行 / 带图），验证按钮靠近选区且在安全区内不越界。
    const PROBE_CENTER = (id) => {
      const row = document.querySelector(`#chat .row[data-msg-id="${id}"]`);
      const bub = row ? [...row.querySelectorAll('.bubble')].find((b) => String(b.textContent || '').trim()) : null;
      const btn = document.querySelector('.selection-ask-btn');
      if (!bub || !btn || btn.hidden) return null;
      const sel = getSelection();
      const rr = sel && sel.rangeCount ? sel.getRangeAt(0).getBoundingClientRect() : bub.getBoundingClientRect();
      const br = bub.getBoundingClientRect();
      const nr = btn.getBoundingClientRect();
      const bar = document.getElementById('input-bar');
      const ib = bar ? bar.getBoundingClientRect() : null;
      const hitBar = !!ib && !(nr.right <= ib.left || nr.left >= ib.right || nr.bottom <= ib.top || nr.top >= ib.bottom);
      const nearY = Math.min(Math.abs(rr.top - nr.bottom), Math.abs(nr.top - rr.bottom));
      return {
        askPos: btn.dataset.askPos || null,
        bubble: { left: br.left, right: br.right, top: br.top, bottom: br.bottom, h: br.height },
        selRect: { left: rr.left, right: rr.right, top: rr.top, bottom: rr.bottom },
        btn: { left: nr.left, right: nr.right, top: nr.top, bottom: nr.bottom },
        nearY,
        inView: nr.left >= -1 && nr.right <= window.innerWidth + 1 && nr.top >= -1 && nr.bottom <= window.innerHeight + 1,
        hitBar,
      };
    };
    const shapes = [
      { id: 'shp-1', label: '短单行' },
      { id: 'shp-2', label: '多行' },
      { id: 'shp-3', label: '带图' },
    ];
    await page.evaluate(async () => {
      const chat = await import('/js/chat.js');
      chat.renderUserBubble('短单行：居中判定', [], Date.now(), { msgId: 'shp-1' });
      chat.renderUserBubble('多行第一行\n第二行的内容更长一些把气泡撑高\n第三行收尾', [], Date.now(), { msgId: 'shp-2' });
      const img = 'data:image/svg+xml;utf8,' + encodeURIComponent('<svg xmlns="http://www.w3.org/2000/svg" width="120" height="90"><rect width="120" height="90" fill="#3a7"/></svg>');
      chat.renderUserBubble('带图消息', [img], Date.now(), { msgId: 'shp-3' });
    });
    await sleep(600);
    const centerRes = [];
    for (const sh of shapes) {
      await page.evaluate(([id, fn]) => new Function(`return (${fn})`)()(id, id, 6), [sh.id, SELECT_SPAN.toString()]);
      await page.waitForFunction(() => { const b = document.querySelector('.selection-ask-btn'); return !!b && !b.hidden && b.getBoundingClientRect().width > 0; }, null, { timeout: 6000 }).catch(() => {});
      await sleep(220);
      const probe = await page.evaluate(PROBE_CENTER, sh.id);
      centerRes.push({ label: sh.label, ...(probe || {}) });
      ok(engine, `T7-${sh.label} [${tag}] 按钮靠近「${sh.label}」选区悬浮且在安全区内`,
        !!probe && /^overlay-/.test(String(probe.askPos || '')) && probe.nearY <= 24 && probe.inView && !probe.hitBar,
        JSON.stringify(probe));
    }
    if (!mobile) console.log('CENTER', tag, JSON.stringify(centerRes));

    // ── T8（作者令 23:15 B3）：关窗后滚动位置还原（±1px）+ 下拉占位整块撤除 ──
    const scrollSetup = await page.evaluate(async () => {
      const chat = await import('/js/chat.js');
      for (let i = 0; i < 20; i += 1) chat.renderUserBubble(`填充行 ${i}：用来把会话列撑到可滚动`, [], Date.now() + i, { msgId: `fill-${i}` });
      return true;
    });
    await sleep(700);
    const scrollBefore = await page.evaluate(() => {
      const chat = document.getElementById('chat');
      const host = (() => {
        if (!chat) return null;
        if (/(auto|scroll)/.test(getComputedStyle(chat).overflowY)) return chat;
        let n = chat.parentElement;
        while (n && n !== document.body) { const cs = getComputedStyle(n); if (/(auto|scroll)/.test(cs.overflowY)) return n; n = n.parentElement; }
        return chat;
      })();
      if (!host) return null;
      host.scrollTop = Math.max(0, host.scrollHeight - host.clientHeight - 240);
      const target = document.querySelector('#chat .row[data-msg-id="fill-8"]');
      if (!target) return null;
      target.scrollIntoView({ block: 'center' });
      return { top: Math.round(host.scrollTop), h: host.clientHeight, sh: host.scrollHeight };
    });
    await sleep(250);
    const sel2 = await page.evaluate(([a, b, n, fn]) => new Function(`return (${fn})`)()(a, b, n), ['fill-8', 'fill-8', 6, SELECT_SPAN.toString()]);
    await page.waitForFunction(() => { const b = document.querySelector('.selection-ask-btn'); return !!b && !b.hidden && b.getBoundingClientRect().width > 0; }, null, { timeout: 6000 }).catch(() => {});
    await sleep(200);
    const preOpen = await page.evaluate(() => {
      const chat = document.getElementById('chat');
      const host = (() => {
        if (!chat) return null;
        if (/(auto|scroll)/.test(getComputedStyle(chat).overflowY)) return chat;
        let n = chat.parentElement;
        while (n && n !== document.body) { const cs = getComputedStyle(n); if (/(auto|scroll)/.test(cs.overflowY)) return n; n = n.parentElement; }
        return chat;
      })();
      return host ? Math.round(host.scrollTop) : null;
    });
    await page.locator('.selection-ask-btn').click({ timeout: 6000 }).catch(() => {});
    await page.waitForFunction(() => { const d = document.querySelector('.ask-dock.selection-dock'); return !!d && !d.classList.contains('closed'); }, null, { timeout: 8000 }).catch(() => {});
    await sleep(500);
    const opened = await page.evaluate(() => {
      const push = document.querySelector('.nf-ask-push');
      const d = document.querySelector('.ask-dock.selection-dock');
      const pr = d ? d.getBoundingClientRect() : null;
      const vv = window.visualViewport;
      const vw = vv && vv.width ? vv.width : window.innerWidth;
      const vh = vv && vv.height ? vv.height : window.innerHeight;
      const vTop = vv ? vv.offsetTop : 0;
      const isMobile = document.body.classList.contains('mobile-layer') || vw <= 640;
      let topSafe = vTop + 8;
      for (const sel of ['#header', '#top-overlays', '#g2-edge-fade']) {
        const el = document.querySelector(sel);
        if (!el) continue;
        const r = el.getBoundingClientRect();
        if (r.height > 0 && r.bottom > topSafe && r.top < vTop + vh * 0.4) topSafe = Math.max(topSafe, Math.round(r.bottom));
      }
      let botSafe = vTop + vh - 8;
      for (const sel of ['#input-bar', '#mobile-dock']) {
        const el = document.querySelector(sel);
        if (!el) continue;
        const r = el.getBoundingClientRect();
        if (r.height > 0 && r.top > topSafe + 80) botSafe = Math.min(botSafe, Math.round(r.top));
      }
      const chat = document.getElementById('chat');
      const cr = chat ? chat.getBoundingClientRect() : null;
      return {
        push: !!push,
        open: !!d && !d.classList.contains('closed'),
        isMobile,
        vw: Math.round(vw),
        vh: Math.round(vh),
        topSafe,
        botSafe,
        chat: cr ? { left: Math.round(cr.left), right: Math.round(cr.right) } : null,
        panel: pr ? { left: Math.round(pr.left), right: Math.round(pr.right), top: Math.round(pr.top), bottom: Math.round(pr.bottom) } : null,
      };
    });
    ok(engine, `T8a [${tag}] 点开后无下拉占位，弹窗落在安全工作区内（避开顶栏/输入栏/底栏）`,
      scrollSetup && !!scrollBefore && sel2.ok
      && !opened.push && opened.open && !!opened.panel
      && opened.panel.top >= opened.topSafe && opened.panel.bottom <= opened.botSafe
      && opened.panel.left >= 0 && opened.panel.right <= opened.vw
      && (opened.isMobile || !opened.chat || (opened.panel.left >= opened.chat.left && opened.panel.right <= opened.chat.right)),
      JSON.stringify({ scrollBefore, opened }));
    await page.keyboard.press('Escape');
    await sleep(500);
    const restored = await page.evaluate(() => {
      const chat = document.getElementById('chat');
      const host = (() => {
        if (!chat) return null;
        if (/(auto|scroll)/.test(getComputedStyle(chat).overflowY)) return chat;
        let n = chat.parentElement;
        while (n && n !== document.body) { const cs = getComputedStyle(n); if (/(auto|scroll)/.test(cs.overflowY)) return n; n = n.parentElement; }
        return chat;
      })();
      const push = document.querySelector('.nf-ask-push');
      const d = document.querySelector('.ask-dock.selection-dock');
      return {
        top: host ? Math.round(host.scrollTop) : null,
        pushGone: !push,
        closed: !!d && d.classList.contains('closed'),
        selKept: String(getSelection()).length > 0,
      };
    });
    ok(engine, `T8b [${tag}] 关窗后滚动位置还原（±1px）+ 占位撤除 + 多选不丢`,
      restored.pushGone && restored.closed && restored.selKept
      && preOpen !== null && restored.top !== null && Math.abs(restored.top - preOpen) <= 1,
      JSON.stringify({ preOpen, restored }));

    if (mobile) {
      // T8m（作者令 23:15 B4）：手机档软键盘 弹起/不弹起 两档 —— 面板与输入行都不被键盘遮住。
      await page.evaluate(([a, b, n, fn]) => new Function(`return (${fn})`)()(a, b, n), ['fill-8', 'fill-8', 6, SELECT_SPAN.toString()]);
      await page.waitForFunction(() => { const b = document.querySelector('.selection-ask-btn'); return !!b && !b.hidden; }, null, { timeout: 6000 }).catch(() => {});
      await sleep(200);
      await page.locator('.selection-ask-btn').click({ timeout: 6000 }).catch(() => {});
      await page.waitForFunction(() => { const d = document.querySelector('.ask-dock.selection-dock'); return !!d && !d.classList.contains('closed'); }, null, { timeout: 8000 }).catch(() => {});
      await sleep(400);
      const kbDown = await page.evaluate(() => {
        const d = document.querySelector('.ask-dock.selection-dock');
        const pr = d.getBoundingClientRect();
        const ta = d.querySelector('textarea');
        const tr = ta ? ta.getBoundingClientRect() : null;
        return { vh: window.innerHeight, panel: { top: Math.round(pr.top), bottom: Math.round(pr.bottom) }, input: tr ? { top: Math.round(tr.top), bottom: Math.round(tr.bottom) } : null };
      });
      await page.screenshot({ path: join(LAYOUT, `panel-${theme}-mobile-keyboard-down.png`) });
      ok(engine, `T8m-kbdown [${tag}] 键盘未弹起：面板与输入行在视口内`,
        !!kbDown.input && kbDown.panel.bottom <= kbDown.vh + 1 && kbDown.input.bottom <= kbDown.vh + 1, JSON.stringify(kbDown));
      await page.setViewportSize({ width: 390, height: 544 });
      await sleep(700);
      const kbUp = await page.evaluate(() => {
        const d = document.querySelector('.ask-dock.selection-dock');
        const pr = d.getBoundingClientRect();
        const ta = d.querySelector('textarea');
        const tr = ta ? ta.getBoundingClientRect() : null;
        const chat = document.getElementById('chat').getBoundingClientRect();
        return { vh: window.innerHeight, chatTop: Math.round(chat.top), panel: { top: Math.round(pr.top), bottom: Math.round(pr.bottom) }, input: tr ? { top: Math.round(tr.top), bottom: Math.round(tr.bottom) } : null };
      });
      await page.screenshot({ path: join(LAYOUT, `panel-${theme}-mobile-keyboard-up.png`) });
      ok(engine, `T8m-kbup [${tag}] 键盘弹起：面板与输入行仍在可视区内（不被键盘遮住）`,
        !!kbUp.input && kbUp.panel.bottom <= kbUp.vh + 1 && kbUp.input.bottom <= kbUp.vh + 1, JSON.stringify(kbUp));
      await page.setViewportSize({ width: 390, height: 844 });
      await sleep(300);
      await page.keyboard.press('Escape');
      await sleep(300);
    }

    // 证据（作者令 23:15）：改后档布局截图（桌面：面板座位与下拉让位）
    if (!mobile) await page.screenshot({ path: join(LAYOUT, `seat-${theme}-desktop-after.png`) });

    if (!mobile) await page.screenshot({ path: join(EVIDENCE, `entry-${theme}-${mobile ? 'mobile' : 'desktop'}-entry.png`) });
    ok(engine, `T6 [${tag}] 零 pageerror`, errors.length === 0, errors.join('; '));
  } finally {
    await ctx.close(); await browser.close();
  }
}

const combos = ENGINE_ARG === 'webkit' ? [['webkit', webkit]] : [['chromium', chromium]];
const onlyTheme = process.env.SELASK_THEME || '';
const onlyMode = process.env.SELASK_MODE || ''; // desktop | mobile
for (const [engine, type] of combos) {
  for (const theme of ['dark', 'light']) {
    if (onlyTheme && onlyTheme !== theme) continue;
    for (const mobile of [false, true]) {
      if (onlyMode && onlyMode !== (mobile ? 'mobile' : 'desktop')) continue;
      console.log(`\n════ ${engine} / ${theme} / ${mobile ? 'mobile' : 'desktop'} ════`);
      await runLeg(engine, type, mobile, theme);
    }
  }
}
server.close();
console.log(fail === 0 ? `\nALL PASS (${pass})` : `\n${fail} FAILED`);
process.exit(fail === 0 ? 0 : 1);
