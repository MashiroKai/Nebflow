#!/usr/bin/env node
// Canvas chrome emitters must use the shared visual face; no local shadows.
// Dynamic emitters outside the template scan must be registered below; see CONTRIBUTING.
import { readFileSync, readdirSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
const web = fileURLToPath(new URL('../src/main/resources/web/', import.meta.url));
const read = p => readFileSync(join(web, p), 'utf8');
const failures = [];
for (const [file, patterns] of Object.entries({
  // Manual refresh was retired in favor of automatic refresh; do not require its emitter.
  'js/viewers/shared.js': ['canvas-source-toggle', 'canvas-ref-select', 'canvas-find-toggle'],
  'js/viewers/zoom.js': ['canvas-zoom-btn'],
  'js/viewers/image.js': ['canvas-zoom-btn canvas-pan-toggle'],
  'js/viewers/largeText.js': ['lt-btn'],
  // image.js / mobi.js error/download actions migrated to canvasNotify (.cnx-act).
  'js/viewers/html.js': ['glass-control nf-frame-nav-back'],
  'js/askDock.js': ['ask-fab', 'ask-fab note-fab'],
  'js/canvas.js': ['deck-fab g2-fab', 'g2-fab canvas-button', 'canvas-pop-btn', 'canvas-refback-btn', 'deck-card-pop', 'canvas-merge-btn'],
  'js/mobile/navController.js': ['mf-cv-close g2-fab', 'mf-cv-stack g2-fab', 'mf-cv-star canvas-button'],
  // js/viewers/browserTakeover.js migrated to .ui-pill-group.nf-glass + .ui-pill-btn + .ui-btn-primary (M1).
})) {
  const src = read(file);
  for (const name of patterns) {
    const lines = src.split('\n').filter(l => /(?:className\s*=|class:)\s*['"]/.test(l) && new RegExp(`(?:^|[\\s'"])${name}(?=[\\s'"])`).test(l));
    if (!lines.length || lines.some(l => !l.includes('canvas-button'))) failures.push(`${file}: ${name} missing shared class`);
  }
}
// Reader templates are exclusively canvas chrome: scan every emitted button, including new ones.
for (const file of ['js/viewers/readerChrome.js', 'js/viewers/annotations.js', 'js/viewers/xlsx.js']) {
  for (const match of read(file).matchAll(/<button\b[^>]*>/g)) {
    if (!/class="[^"]*\bcanvas-button\b/.test(match[0])) failures.push(`${file}: button missing shared class: ${match[0].slice(0, 100)}`);
  }
}
// Closed ask/note morph seeds must not paint a second glass layer below the FAB.
const askCss = read('css/ask.css');
if (!/\.ask-dock\.closed\s+\.ask-input\s*,\s*\.note-dock\.closed\s+\.note-body\s*\{[^}]*visibility:\s*hidden\s*;/s.test(askCss)) failures.push('closed ask/note glass seeds must be hidden');
// Bottom corner FAB balance & mobile <=3 per-side pill guardrails (2026-12-11).
const viewportFabsSrc = read('js/components/viewportFabs.js');
if (!/MOBILE_MAX_BOTTOM_PER_CORNER\s*=\s*3/.test(viewportFabsSrc) || !/mobileMaxBottomPerCorner/.test(viewportFabsSrc)) {
  failures.push('js/components/viewportFabs.js: missing MOBILE_MAX_BOTTOM_PER_CORNER = 3 guardrail');
}
const mobileLayerCss = read('css/mobileLayer.css');
if (!/\.stand-fab-group--bl\s*>\s*\.stand-fab-pill-btn:nth-child\(n\+4\)/.test(mobileLayerCss)
  || !/\.stand-fab-group--br\s*>\s*\.stand-fab-pill-btn:nth-child\(n\+4\)/.test(mobileLayerCss)) {
  failures.push('css/mobileLayer.css: missing mobile bottom corner <=3 nth-child(n+4) guardrail');
}
if (/mountCornerFabs\s*\(/.test(read('js/canvasNotes.js'))) {
  failures.push('js/canvasNotes.js: must register #canvas-notes-fab into unified .stand-fab-group--br instead of separate mountCornerFabs');
}
if (!/\[data-type="pdf"\]\s+\.canvas-zoom-bar\s*\{[^}]*display:\s*flex/s.test(mobileLayerCss)) {
  failures.push('css/mobileLayer.css: mobile PDF must keep .canvas-zoom-bar visible on bottom-left for left-right balance');
}
// 引用入口图标单源（mobile-tab-quote-icon 批 2026-11-19）：该字形经 XML 解析建节点
// （quoteEntryIconNode），无 xmlns 的 <svg> 落 null 命名空间 ⇒ path 无描边、黑填充 ⇒ 图标不可见。
// 门禁：单源字形串必须显式带 SVG 命名空间（运行期真渲染断言见 tests/canvas-tab-reference.spec.mjs R13）。
{
  const quoteLogo = read('js/quoteLogo.js');
  const entry = quoteLogo.match(/export const QUOTE_ENTRY_ICON = '<svg([^']*)'/);
  if (!entry || !/\bxmlns="http:\/\/www\.w3\.org\/2000\/svg"/.test(entry[1])) failures.push('js/quoteLogo.js: QUOTE_ENTRY_ICON <svg> must declare xmlns (XML-parsed node would lose stroke/fill)');
}

/* ── G-CB3 单一 Canvas 面（canvas-button-unify 批 2026-11-18）────────────────
   作者令逐字口径：「单枚 Canvas 按钮共用既有全站按钮几何/行中线/毛玻璃实现」+
   「按钮组与手机待办右上角那组用**同一份实现**，不是外观复制」。本判据把
   「不许有第二份 Canvas 定义」变成机器判据。此前这里存在的那份第二定义是
     .canvas-button.canvas-button { border-radius: var(--ds-radius-pill);
                                     box-shadow: var(--ds-shadow-float) }
   双类把特异性抬到 (0,2,0)，压过 glass.css 圆钮族的「零投影」裁定（扁平化批
   2026-11-05 逐字退役 --cv-shadow）与 .ds-btn 的圆角档 --ds-radius-input。
   三支：
     G-CB3a `.canvas-button` = 纯身份钩子（同 .ask-send/.ask-stop 先例）⇒ 全仓
             任何以 `.canvas-button` 结尾的整选择器都不得携带声明（几何或材质）。
     G-CB3b Canvas 按钮组必须与手机待办组同处 glass.css 的**同一条**玻璃声明
             （一份实现、两个成员），且组容器不得在自己文件里复制组材质。
     G-CB3c 单钮投影两合法值：`none`（摘除）或 glass.css「Canvas 单钮共享面」
             那一条的 `var(--ds-shadow-float)`（回归修复：退役钩子的值自共享层
             供给，形态逐字符校验）；组容器投影只许共享 token `var(--cv-shadow)`。 */
const stripComments = s => s.replace(/\/\*[\s\S]*?\*\//g, '');
const rules = [];
for (const file of readdirSync(join(web, 'css')).filter(f => f.endsWith('.css'))) {
  const src = stripComments(read(`css/${file}`));
  for (const m of src.matchAll(/([^{}]+)\{([^{}]*)\}/g)) rules.push({ file, selector: m[1].trim(), body: m[2] });
}
// 选择器「末段复合选择器以该类收尾」判定：`.a.b` 与 `.b` 都算，`.x-b` 不算，
// `.b:hover` 不算（伪类挂在复合选择器尾，不是类本身）。
const selEndsWith = (sel, cls) => new RegExp(`(?:^|[\\s>+~])[^\\s>+~]*${cls.replace(/[.#]/g, m => '\\' + m)}$`).test(sel);
const FACE_PROPS = /(?:^|[;\s{])(?:background(?:-color|-image)?|border(?:-radius|-color|-width|-style)?|backdrop-filter|-webkit-backdrop-filter|box-shadow|width|height|min-height|padding|font-size|gap)\s*:/;
for (const r of rules) for (const sel of r.selector.split(',').map(s => s.trim())) {
  if (!selEndsWith(sel, '.canvas-button')) continue;
  if (sel.includes('.canvas-button.canvas-button')) failures.push(`G-CB3a second Canvas definition (doubled class): ${r.file} ${sel}`);
  else if (FACE_PROPS.test(r.body)) failures.push(`G-CB3a .canvas-button must stay an identity hook; ${r.file} ${sel} still declares a face`);
}
const glassSrc = stripComments(read('css/glass.css'));
const sharedGroup = [...glassSrc.matchAll(/([^{}]+)\{([^{}]*)\}/g)]
  .filter(m => /\.ta-pill\b/.test(m[1]) && /\.canvas-zoom-bar\b/.test(m[1]));
if (!sharedGroup.length) failures.push('G-CB3b canvas button group is not a member of the shared .ta-pill glass declaration');
else for (const prop of ['background', 'backdrop-filter', 'border']) {
  if (!new RegExp(`(?:^|[;\\s{])${prop}\\s*:`).test(sharedGroup[0][2])) failures.push(`G-CB3b shared group declaration lost ${prop}`);
}
for (const r of rules) {
  if (r.file === 'glass.css') continue;
  for (const sel of r.selector.split(',').map(s => s.trim())) {
    if (!selEndsWith(sel, '.canvas-zoom-bar')) continue;
    if (/(?:^|[;\s{])(?:background(?:-color)?|backdrop-filter|-webkit-backdrop-filter|border)\s*:/.test(r.body)) {
      failures.push(`G-CB3b ${r.file} ${sel} copies the group material; material belongs to the shared declaration`);
    }
  }
}
const CANVAS_SINGLE = /(?:\.canvas-button|\.canvas-source-toggle|\.canvas-ref-select|\.canvas-find-toggle|\.canvas-refresh-toggle|\.ask-fab|\.mf-cv-close|\.mf-cv-stack|\.mf-cv-star|#deck-fab|#canvas-head-close)/;
// G-CB3c（回归修复后口径，canvas-button-unify 收口 2026-11-18）：单钮投影只许
// ① none（摘除），或 ② **glass.css 那一条「Canvas 单钮共享面」**的
// var(--ds-shadow-float)（退役私有钩子的回归修复值；选择器必须整列
// `.canvas-button.族名` 复合，末段以族名收尾 ⇒ 钩子仍是身份钩子）。其它任何
// 文件/值 = 私有第二套 ⇒ 红。判据没有放宽：合法影子从「零个」变「一条具名
// 规则」，且该规则的形态被逐字符校验。
const isSharedFaceRule = (file, selector) => file === 'glass.css'
  && selector.split(',').map(s => s.trim()).every(s => /^\.canvas-button\.[a-z0-9-]+$/.test(s));
for (const r of rules) {
  const shadow = /(?:^|[;\s{])box-shadow\s*:\s*([^;]*)/.exec(r.body);
  if (!shadow) continue;
  const value = shadow[1].trim();
  if (selEndsWith(r.selector, '.canvas-zoom-bar')) {
    if (value !== 'var(--cv-shadow)') failures.push(`G-CB3c group container shadow must be the shared token: ${r.file} ${r.selector} = ${value}`);
    continue;
  }
  if (!CANVAS_SINGLE.test(r.selector)) continue;
  if (value === 'none') continue;
  // 2026-11-22 统一批：共享面投影 = 全站按钮阴影单源令牌 var(--btn-shadow)（design-system.css）。
  if (value === 'var(--btn-shadow)' && isSharedFaceRule(r.file, r.selector)) continue;
  failures.push(`G-CB3c private shadow in ${r.file}: ${r.selector} = ${value}`);
}
// G-CB3d：canvas-button 是身份钩子而非面 ⇒ 每个挂它的发射点必须同时挂一个已登记
// 族（族的几何/行中线全走 --ds-*/--cv-* 令牌）。只挂钩子 = 该钮零几何来源。
const REGISTERED_FAMILIES = [
  'canvas-source-toggle', 'canvas-ref-select', 'canvas-find-toggle', 'canvas-zoom-btn',
  'canvas-pan-toggle', 'canvas-pop-btn', 'canvas-refback-btn', 'canvas-merge-btn',
  'canvas-tab-close', 'canvas-video-btn', 'deck-fab', 'deck-card-pop', 'deck-card-x',
  'epub-nav-btn', 'epub-toc-item', 'epub-menu-btn', 'epub-anno-swatch', 'xlsx-sheet-tab',
  'g2-fab', 'ask-fab', 'note-fab', 'bot-fab-btn',
  'lt-btn', 'viewer-retry-btn', 'nf-frame-nav-back', 'glass-control', 'mf-cv-close', 'mf-cv-stack', 'mf-cv-star',
  'nf-watch-bridge', 'takeover-zoom', 'takeover-pan', 'takeover-keyboard', 'takeover-finish',
  'nf-pptx-slides-fab', 'nf-office-toolbox-fab', 'cn-notes-fab',
];
const jsFiles = [...readdirSync(join(web, 'js')).filter(f => f.endsWith('.js')).map(f => `js/${f}`),
  ...readdirSync(join(web, 'js', 'viewers')).filter(f => f.endsWith('.js')).map(f => `js/viewers/${f}`),
  ...readdirSync(join(web, 'js', 'mobile')).filter(f => f.endsWith('.js')).map(f => `js/mobile/${f}`)];
for (const file of jsFiles) {
  read(file).split('\n').forEach((line, index) => {
    if (!/class="[^"]*\bcanvas-button\b/.test(line) && !/className\s*=\s*['"][^'"]*\bcanvas-button\b/.test(line)) return;
    if (!REGISTERED_FAMILIES.some(name => new RegExp(`(?:^|[\\s'"])${name}(?=[\\s'"$<{,;)\\]]|$)`).test(line))) {
      failures.push(`${file}:${index + 1} canvas-button without a registered family face: ${line.trim().slice(0, 90)}`);
    }
  });
}
// Browser-backed registration and compositing guard on the actual mobile Canvas.
// This deliberately scans the rendered fixture, not unvisited application states.
import { loadPlaywright, createSession, settle } from './lib/visual-harness.mjs';
const { mod } = loadPlaywright();
const browser = await mod.chromium.launch({ headless: true });
try {
  const context = await browser.newContext({ viewport: { width: 375, height: 812 }, hasTouch: true });
  const { page, boot } = await createSession({ newPage: () => context.newPage() }, { width: 375, height: 812, baseURL: 'https://stand.test/' });
  await boot();
  await page.waitForSelector('body.mobile-layer');
  await page.evaluate(async () => {
    window.dispatchEvent(new CustomEvent('workspace-open-item', { detail: { id: 'file:/tmp/canvas-uniform.md', itemType: 'markdown', title: 'uniform', content: 'Canvas', pinned: true, absPath: '/tmp/canvas-uniform.md' } }));
    (await import('/js/mobile/navController.js')).dockTo('canvas');
  });
  await settle(page);
  const negative = process.env.CANVAS_BUTTON_NEGATIVE;
  if (negative) await page.evaluate(kind => {
    const search = document.querySelector('.mf-cv-host .canvas-find-toggle');
    if (kind === 'darken') { search.style.setProperty('transition', 'none', 'important'); search.style.setProperty('background', 'rgba(0,0,0,.8)', 'important'); }
    if (kind === 'unregistered') {
      const el = search.cloneNode(true); el.className = 'g2-fab unregistered-fab';
      el.style.cssText = 'position:fixed;left:100px;top:100px;z-index:9999'; document.body.append(el);
    }
    if (kind === 'layer') {
      const el = document.createElement('div'); const r = search.getBoundingClientRect();
      el.style.cssText = `position:fixed;left:${r.left}px;top:${r.top}px;width:${r.width}px;height:${r.height}px;backdrop-filter:blur(24px);background:rgba(0,0,0,.3);pointer-events:none;z-index:9`;
      document.body.append(el);
    }
  }, negative);
  const issues = await page.evaluate(() => {
    const errors = [];
    const visible = e => { const s = getComputedStyle(e); return e.getClientRects().length && s.display !== 'none' && s.visibility === 'visible' && Number(s.opacity) > 0; };
    const registry = ['canvas-find-toggle', 'canvas-source-toggle', 'canvas-ref-select', 'ask-fab', 'mf-cv-close', 'mf-cv-stack', 'mf-cv-star', 'mf-stack-x', 'mobile-back-btn', 'mh-chrome-btn', 'mh-sess-more', 'bgagent-more', 'bgagent-stop-fab', 'reminder-fab-add', 'tfl-fab-add', 'tfl-topmenu-btn', 'pf-edit-submit', 'pf-edit-cancel', 'fm-pick-back', 'fm-pick-fab', 'ta-fab', 'ta-save', 'mh-search-bar', 'deck-fab', 'bot-fab-btn', 'nf-pptx-slides-fab', 'nf-office-toolbox-fab', 'cn-notes-fab'];
    const buttons = [...document.querySelectorAll('button.g2-fab,button.canvas-find-toggle,button.canvas-source-toggle,button.canvas-ref-select,button.ask-fab,#deck-fab,#canvas-head-close')].filter(visible);
    for (const e of buttons) if (!registry.some(name => e.classList.contains(name)) && e.id !== 'canvas-head-close') errors.push(`unregistered circular button: ${e.className}`);
    const family = buttons.filter(e => e.matches('.canvas-find-toggle,.canvas-source-toggle,.canvas-ref-select,.ask-fab,.mf-cv-close,.mf-cv-star'));
    const ref = family.find(e => e.classList.contains('canvas-find-toggle'));
    if (!ref || family.length < 4) errors.push(`fixture missing canvas controls: ${family.length}`);
    if (ref) {
      const standaloneBaseline = getComputedStyle(family.find(e => e.classList.contains('mf-cv-close')) || ref).backgroundColor;
      for (const e of family) {
        if (e.closest('.stand-fab-group.is-pill')) {
          const cs = getComputedStyle(e);
          if (cs.backgroundColor !== 'rgba(0, 0, 0, 0)' && cs.backgroundColor !== 'transparent') {
            errors.push(`pill member must have transparent background: ${e.className} = ${cs.backgroundColor}`);
          }
          if (cs.borderTopWidth !== '0px') {
            errors.push(`pill member must have no inner border: ${e.className} = ${cs.borderTopWidth}`);
          }
        } else if (getComputedStyle(e).backgroundColor !== standaloneBaseline) {
          errors.push(`unequal button background: ${e.className}`);
        }
      }
      for (const grp of [...document.querySelectorAll('.stand-fab-group.is-pill')].filter(visible)) {
        if (getComputedStyle(grp).backgroundColor !== standaloneBaseline) {
          errors.push(`unequal pill group background: ${grp.className}`);
        }
      }
      // Enforce: same-side >1 button must combine into pill, <=3 per side, zero .mf-dots overlap.
      const vw = window.innerWidth;
      const midX = vw / 2;
      const bottomBtns = [...document.querySelectorAll('.canvas-source-toggle,.canvas-ref-select,.canvas-find-toggle,.ask-fab,.cn-notes-fab')].filter(visible);
      const blBtns = bottomBtns.filter(e => (e.getBoundingClientRect().left + e.getBoundingClientRect().width / 2) < midX);
      const brBtns = bottomBtns.filter(e => (e.getBoundingClientRect().left + e.getBoundingClientRect().width / 2) >= midX);
      if (blBtns.length > 3) errors.push(`bottom-left exceeds <=3 cap: ${blBtns.length}`);
      if (brBtns.length > 3) errors.push(`bottom-right exceeds <=3 cap: ${brBtns.length}`);
      for (const [side, list] of [['bottom-left', blBtns], ['bottom-right', brBtns]]) {
        if (list.length > 1) {
          const groups = new Set(list.map(e => e.closest('.stand-fab-group.is-pill')));
          if (groups.has(null) || groups.size !== 1) {
            errors.push(`${side} has ${list.length} buttons not combined into a single .stand-fab-group.is-pill`);
          }
        }
      }
      const dots = document.querySelector('.mf-dots');
      if (dots && visible(dots)) {
        const dr = dots.getBoundingClientRect();
        for (const el of [...bottomBtns, ...document.querySelectorAll('.stand-fab-group--bl,.stand-fab-group--br')].filter(visible)) {
          const r = el.getBoundingClientRect();
          if (Math.min(r.right, dr.right) - Math.max(r.left, dr.left) > 0.5 && Math.min(r.bottom, dr.bottom) - Math.max(r.top, dr.top) > 0.5) {
            errors.push(`bottom corner control overlaps .mf-dots: ${el.className}`);
          }
        }
      }
      // Detect independently painted overlapping glass of roughly the same size.
      for (const e of family.filter(el => !el.closest('.stand-fab-group.is-pill'))) {
        const r = e.getBoundingClientRect();
        for (const layer of document.querySelectorAll('body *')) {
          if (layer === e || layer.contains(e) || e.contains(layer) || buttons.includes(layer) || !visible(layer)) continue;
          const s = getComputedStyle(layer); if (s.backdropFilter === 'none') continue;
          const b = layer.getBoundingClientRect(); const overlap = Math.max(0, Math.min(r.right,b.right)-Math.max(r.left,b.left))*Math.max(0,Math.min(r.bottom,b.bottom)-Math.max(r.top,b.top));
          if (overlap / (r.width*r.height) > .8 && b.width <= r.width*1.25 && b.height <= r.height*1.25) errors.push(`extra glass layer under/over ${e.className}: ${layer.className}`);
        }
      }
    }
    return errors;
  });
  failures.push(...issues);
  await context.close();

  // 底部工具条左右分组规则（fix/bu-toolbar-split）：
  // 校验桌面(1280x800)与手机(390x844)下 BU 接管态与围观态的底部工具条：
  // 工具组（左下：.takeover-zoom, .takeover-select）全部位于容器左半区；
  // 动作组（右下：.takeover-more, .takeover-finish / .nf-watch-bridge）全部位于容器右半区；
  // 两组互不重叠、顺序正确，手机端不落入 #mobile-dock 区域。
  const splitNegative = process.env.CANVAS_BUTTON_NEGATIVE === 'toolbar-split';
  for (const vp of [
    { name: 'desktop1280', width: 1280, height: 800, hasTouch: false },
    { name: 'mobile390', width: 390, height: 844, hasTouch: true },
  ]) {
    const vpCtx = await browser.newContext({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.hasTouch });
    const { page: vpPage, boot: vpBoot } = await createSession({ newPage: () => vpCtx.newPage() }, { width: vp.width, height: vp.height, baseURL: 'https://stand.test/' });
    await vpBoot();
    if (vp.hasTouch) await vpPage.waitForSelector('body.mobile-layer');
    await vpPage.evaluate(async (isMobile) => {
      const { openWorkspaceItem } = await import('/js/canvas.js');
      await openWorkspaceItem({
        id: 'browser-watch:agent-split',
        itemType: 'browser-watch',
        ticket: 'wtk-split-1',
        agentSessionId: 'agent-split',
        agentName: 'AgentSplit',
      });
      const s = (await import('/js/state.js')).default;
      s.ws.onmessage({ data: JSON.stringify({
        type: 'activeAgents',
        agents: [{ sessionId: 'agent-split', agentId: 'agent-split', agentName: 'AgentSplit', browserWatch: { available: true, session: true, takingOver: false, pendingRequest: 'req-split-1' } }],
      }) });
      if (isMobile) {
        const { dockTo } = await import('/js/mobile/navController.js');
        dockTo('canvas');
      }
    }, vp.hasTouch);
    await settle(vpPage);

    const watchIssues = await vpPage.evaluate(({ vpName, isMobile }) => {
      const errs = [];
      const vis = e => { if (!e) return false; const s = getComputedStyle(e); return e.getClientRects().length > 0 && s.display !== 'none' && s.visibility === 'visible' && Number(s.opacity) > 0; };
      const pane = document.querySelector('.canvas-tab-pane[data-type="browser-watch"]');
      if (!pane) return [`${vpName} watch: missing pane`];
      const pr = pane.getBoundingClientRect();
      const midX = pr.left + pr.width / 2;
      if (pane.querySelector('.nf-watch-bridge')) errs.push(`${vpName} watch: .nf-watch-bridge must be absent in M1 read-only mode`);
      const pills = pane.querySelector('.live-viewer-pills');
      const zoomIn = pane.querySelector('.takeover-zoom-in');
      const zoom = pane.querySelector('.takeover-zoom');
      if (!vis(pills)) errs.push(`${vpName} watch: .live-viewer-pills not visible`);
      if (!vis(zoomIn)) errs.push(`${vpName} watch: .takeover-zoom-in not visible`);
      if (!vis(zoom)) errs.push(`${vpName} watch: .takeover-zoom not visible`);
      if (vis(pills)) {
        const gr = pills.getBoundingClientRect();
        if (gr.left < midX - 1) errs.push(`${vpName} watch: .live-viewer-pills crossed midX (${Math.round(gr.left)} < ${Math.round(midX)})`);
        if (isMobile) {
          const dock = document.querySelector('#mobile-dock');
          const dr = dock ? dock.getBoundingClientRect() : null;
          if (dr && dr.height > 0 && gr.bottom > dr.top + 1) {
            errs.push(`${vpName} watch: .live-viewer-pills overlaps #mobile-dock`);
          }
        }
      }
      return errs;
    }, { vpName: vp.name, isMobile: vp.hasTouch });
    failures.push(...watchIssues);

    await vpPage.evaluate(async () => {
      const { openWorkspaceItem } = await import('/js/canvas.js');
      await openWorkspaceItem({
        id: 'browser-takeover:req-split-1',
        itemType: 'browser-takeover',
        correlationId: 'req-split-1',
        ticket: 'ttk-split-1',
      });
    });
    await settle(vpPage);

    if (splitNegative) {
      await vpPage.evaluate(() => {
        const pane = document.querySelector('.canvas-tab-pane[data-type="browser-takeover"]');
        const pills = pane?.querySelector('.live-viewer-pills');
        if (pills) { pills.style.setProperty('left', '16px', 'important'); pills.style.setProperty('right', 'auto', 'important'); }
      });
    }

    const splitIssues = await vpPage.evaluate(({ vpName, isMobile }) => {
      const errs = [];
      const vis = e => { if (!e) return false; const s = getComputedStyle(e); return e.getClientRects().length > 0 && s.display !== 'none' && s.visibility === 'visible' && Number(s.opacity) > 0; };
      const pane = document.querySelector('.canvas-tab-pane[data-type="browser-takeover"]');
      if (!pane) { errs.push(`${vpName} takeover: missing pane`); return errs; }
      const pr = pane.getBoundingClientRect();
      const midX = pr.left + pr.width / 2;
      const finish = pane.querySelector('.live-banner-human .takeover-finish');
      if (!vis(finish)) errs.push(`${vpName} takeover: .live-banner-human .takeover-finish not visible`);
      const pills = pane.querySelector('.live-viewer-pills');
      if (!vis(pills)) { errs.push(`${vpName} takeover: .live-viewer-pills not visible`); return errs; }
      const gr = pills.getBoundingClientRect();
      if (gr.left < midX - 1) errs.push(`${vpName} takeover: .live-viewer-pills crossed midX (${Math.round(gr.left)} < ${Math.round(midX)})`);
      for (const s of ['.takeover-select', '.takeover-keyboard', '.takeover-pan', '.takeover-zoom']) {
        if (!vis(pills.querySelector(s))) errs.push(`${vpName} takeover: ${s} not visible inside .live-viewer-pills`);
      }
      if (isMobile) {
        const dock = document.querySelector('#mobile-dock');
        const dr = dock ? dock.getBoundingClientRect() : null;
        if (dr && dr.height > 0 && gr.bottom > dr.top + 1) {
          errs.push(`${vpName} takeover: .live-viewer-pills overlaps #mobile-dock (${Math.round(gr.bottom)} > ${Math.round(dr.top)})`);
        }
      }
      return errs;
    }, { vpName: vp.name, isMobile: vp.hasTouch });

    failures.push(...splitIssues);

    // ── CU (cu-watch) & BU (url) Canvas 胶囊门禁 ──────────────────────────
    await vpPage.route('**/api/canvas/browser-open', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ ok: true, session: 'canvas', tabId: 'gate-tab-1', ticket: 'utk-gate-1', url: 'https://example.com' }),
      });
    });
    await vpPage.evaluate(async () => {
      const { openWorkspaceItem } = await import('/js/canvas.js');
      await openWorkspaceItem({
        id: 'cu-watch:gate',
        itemType: 'cu-watch',
        ticket: 'ctk-gate-1',
        title: 'Gate Window',
        pinned: true,
      });
    });
    await settle(vpPage);
    const cuIssues = await vpPage.evaluate(({ vpName, isMobile }) => {
      const errs = [];
      const vis = e => { if (!e) return false; const s = getComputedStyle(e); return e.getClientRects().length > 0 && s.display !== 'none' && s.visibility === 'visible' && Number(s.opacity) > 0; };
      const pane = document.querySelector('.canvas-tab-pane[data-type="cu-watch"]');
      if (!pane) return [`${vpName} cu-watch: missing pane`];
      const pr = pane.getBoundingClientRect();
      const midX = pr.left + pr.width / 2;
      if (document.querySelector('#canvas-notes-fab')) errs.push(`${vpName} cu-watch: #canvas-notes-fab leaked`);
      if (pane.querySelector('.canvas-url-bar') || pane.querySelector('.canvas-url-hint')) errs.push(`${vpName} cu-watch: legacy bar/hint present`);
      const leftPills = pane.querySelector('.live-viewer-pills-left');
      const rightPills = pane.querySelector('.live-viewer-pills');
      if (!vis(leftPills)) errs.push(`${vpName} cu-watch: .live-viewer-pills-left not visible`);
      if (!vis(rightPills)) errs.push(`${vpName} cu-watch: .live-viewer-pills not visible`);
      if (vis(leftPills) && vis(rightPills)) {
        const lr = leftPills.getBoundingClientRect();
        const rr = rightPills.getBoundingClientRect();
        if (lr.right > midX + 1) errs.push(`${vpName} cu-watch: left pills crossed midX`);
        if (rr.left < midX - 1) errs.push(`${vpName} cu-watch: right pills crossed midX`);
        if (isMobile) {
          const leftBtns = [...leftPills.querySelectorAll('.ui-pill-btn')].filter(vis);
          const rightBtns = [...rightPills.querySelectorAll('.ui-pill-btn')].filter(vis);
          if (leftBtns.length > 3) errs.push(`${vpName} cu-watch: mobile left pills > 3 (${leftBtns.length})`);
          if (rightBtns.length > 3) errs.push(`${vpName} cu-watch: mobile right pills > 3 (${rightBtns.length})`);
          const dock = document.querySelector('#mobile-dock');
          const dr = dock ? dock.getBoundingClientRect() : null;
          if (dr && dr.height > 0 && (lr.bottom > dr.top + 1 || rr.bottom > dr.top + 1)) {
            errs.push(`${vpName} cu-watch: pills overlap #mobile-dock`);
          }
          const dots = document.querySelector('.mf-dots');
          const dotsR = dots ? dots.getBoundingClientRect() : null;
          if (dotsR && dotsR.height > 0 && (lr.right > dotsR.left + 1 || dotsR.right > rr.left + 1)) {
            errs.push(`${vpName} cu-watch: pills collide with .mf-dots`);
          }
        }
      }
      return errs;
    }, { vpName: vp.name, isMobile: vp.hasTouch });
    failures.push(...cuIssues);

    await vpPage.evaluate(async () => {
      const { openWorkspaceItem } = await import('/js/canvas.js');
      await openWorkspaceItem({
        id: 'url:https://example.com',
        itemType: 'url',
        url: 'https://example.com',
        title: 'Example',
        pinned: true,
      });
    });
    await vpPage.waitForSelector('.canvas-tab-pane[data-type="url"] .live-viewer-pills', { state: 'visible', timeout: 10000 });
    await settle(vpPage);
    const urlIssues = await vpPage.evaluate(({ vpName, isMobile }) => {
      const errs = [];
      const vis = e => { if (!e) return false; const s = getComputedStyle(e); return e.getClientRects().length > 0 && s.display !== 'none' && s.visibility === 'visible' && Number(s.opacity) > 0; };
      const pane = document.querySelector('.canvas-tab-pane[data-type="url"]');
      if (!pane) return [`${vpName} url: missing pane`];
      const pr = pane.getBoundingClientRect();
      const midX = pr.left + pr.width / 2;
      if (document.querySelector('#canvas-notes-fab')) errs.push(`${vpName} url: #canvas-notes-fab leaked`);
      if (pane.querySelector('.canvas-url-bar')) errs.push(`${vpName} url: legacy .canvas-url-bar present`);
      if (pane.querySelector('.canvas-url-hint')) errs.push(`${vpName} url: legacy .canvas-url-hint present`);
      const leftPills = pane.querySelector('.live-viewer-pills-left');
      const rightPills = pane.querySelector('.live-viewer-pills');
      if (!vis(leftPills)) errs.push(`${vpName} url: .live-viewer-pills-left not visible`);
      if (!vis(rightPills)) errs.push(`${vpName} url: .live-viewer-pills not visible`);
      if (vis(leftPills) && vis(rightPills)) {
        const lr = leftPills.getBoundingClientRect();
        const rr = rightPills.getBoundingClientRect();
        if (lr.right > midX + 1) errs.push(`${vpName} url: left pills crossed midX`);
        if (rr.left < midX - 1) errs.push(`${vpName} url: right pills crossed midX`);
        if (isMobile) {
          const leftBtns = [...leftPills.querySelectorAll('.ui-pill-btn')].filter(vis);
          const rightBtns = [...rightPills.querySelectorAll('.ui-pill-btn')].filter(vis);
          if (leftBtns.length > 3) errs.push(`${vpName} url: mobile left pills > 3 (${leftBtns.length})`);
          if (rightBtns.length > 3) errs.push(`${vpName} url: mobile right pills > 3 (${rightBtns.length})`);
          const dock = document.querySelector('#mobile-dock');
          const dr = dock ? dock.getBoundingClientRect() : null;
          if (dr && dr.height > 0 && (lr.bottom > dr.top + 1 || rr.bottom > dr.top + 1)) {
            errs.push(`${vpName} url: pills overlap #mobile-dock`);
          }
          const dots = document.querySelector('.mf-dots');
          const dotsR = dots ? dots.getBoundingClientRect() : null;
          if (dotsR && dotsR.height > 0 && (lr.right > dotsR.left + 1 || dotsR.right > rr.left + 1)) {
            errs.push(`${vpName} url: pills collide with .mf-dots`);
          }
        }
      }
      return errs;
    }, { vpName: vp.name, isMobile: vp.hasTouch });
    failures.push(...urlIssues);

    await vpCtx.close();
  }
} finally { await browser.close(); }
if (failures.length) { console.error(`canvas-buttons FAIL (${failures.length} hits)\n` + failures.join('\n')); process.exitCode = 1; }
else console.log('canvas-buttons PASS: shared face, rendered registration and overlap guard');
