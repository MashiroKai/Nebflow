#!/usr/bin/env node
// check-fab-unify.mjs — 悬浮按钮（FAB）单一真源与防复发静态门禁
// 1. 禁止任何非 glass.css 文件对悬浮按钮覆写 box-shadow: none / backdrop-filter: none / background: transparent|none
// 2. 禁止悬浮按钮或悬浮容器使用过低 z-index（< 10），防止列表项文字穿透/压盖按钮
// 3. 禁止 JS 新建 *-fab 按钮脱离 .g2-fab / .stand-fab / .ui-close-btn / glass.css 登记族
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(__dirname, '..');
const WEB = path.join(ROOT, 'src', 'main', 'resources', 'web');
const CSS_DIR = path.join(WEB, 'css');
const JS_DIR = path.join(WEB, 'js');

const FAB_SELECTOR_RE = /(?:^|[\s,>+~])(\.(?:g2-fab|stand-fab|ui-fab|ui-fab-primary|ui-close-btn|todo-create-fab|auto-task-fab|auto-task-close|ta-fab|ta-home-create-fab|tfl-fab-add|reminder-fab-add|plugins-add-fab|proj-create-fab|proj-flowmap-fab|delegate-archive-fab|fm-fab|scroll-new-pill|canvas-source-toggle|canvas-ref-select|canvas-find-toggle|canvas-refback-btn|nf-pptx-slides-fab|nf-office-toolbox-fab|ask-fab|ask-fab-base|mobile-back-btn|tfl-topmenu-btn|mh-chrome-btn|cfp-search-btn|bgagent-more|bgagent-info-fab|bgagent-stop-fab)|#deck-fab|\.mh-search-bar\.g2-fab|\.v2-log-dialog\s+\.v2-ico-btn)(?![a-zA-Z0-9_-])/;

const LOW_Z_SELECTOR_RE = /(?:^|[\s,>+~])(\.(?:mh-search-dock:not\(\.has-query\)|reminder-fab-add|tfl-fab-add|mobile-back-btn|tfl-topmenu-btn|ta-fab-wrap|ta-home-create-fab|todo-create-fab|auto-task-fab|cc-corner|proj-create-fab|proj-flowmap-fab|fm-fab|delegate-archive-fab|plugins-add-fab|scroll-new-pill|canvas-source-toggle|canvas-ref-select|canvas-find-toggle|canvas-refback-btn|nf-pptx-slides-fab|nf-office-toolbox-fab|bgagent-stop-fab|mh-chrome-btn)|#deck-fab)(?![a-zA-Z0-9_-])/;

// 胶囊组内子键 / 列表行内键（非独立悬浮圆钮）允许无独立投影/透明底
const INLINE_PILL_EXEMPT_RE = /(\.ui-pill-btn|\.ui-pill-group\s*>|\.action-pill-group\s*>|\.stand-fab-pill-btn|\.header-actions-pill|\.ds-btn-row__item|\.bot-fab-menu-item|\.mh-search-dock:not\(\.has-query\)\s*$)/;

function stripCommentsAndDegradeBlocks(css) {
  let out = css.replace(/\/\*[\s\S]*?\*\//g, '');
  // 剥离 @supports not (...) { ... } 降级块
  out = out.replace(/@supports\s+not\s*\([^)]*(?:\([^)]*\)[^)]*)*\)\s*\{[\s\S]*?\n\}/g, '');
  return out;
}

const errors = [];

// ── 1. CSS 规则扫描 ───────────────────────────────────────────────────────────
const cssFiles = fs.readdirSync(CSS_DIR).filter((f) => f.endsWith('.css')).sort();
for (const file of cssFiles) {
  if (file === 'glass.css') continue;
  const raw = fs.readFileSync(path.join(CSS_DIR, file), 'utf8');
  const cleaned = stripCommentsAndDegradeBlocks(raw);
  const re = /([^{}]+)\{([^{}]*)\}/g;
  let m;
  while ((m = re.exec(cleaned))) {
    const sel = m[1].trim().replace(/\s+/g, ' ');
    const body = m[2];
    if (sel.includes('html.no-backdrop')) continue;
    if (INLINE_PILL_EXEMPT_RE.test(sel)) continue;

    if (FAB_SELECTOR_RE.test(sel)) {
      if (/box-shadow\s*:\s*none\b/i.test(body)) {
        errors.push(`[FAB-SHADOW] css/${file} (${sel}): 禁止对悬浮按钮覆写 box-shadow: none（必须保留 glass.css 的 var(--btn-shadow)）`);
      }
      if (/(?:-webkit-)?backdrop-filter\s*:\s*none\b/i.test(body)) {
        errors.push(`[FAB-GLASS] css/${file} (${sel}): 禁止对悬浮按钮覆写 backdrop-filter: none（必须保留 glass.css 毛玻璃材质）`);
      }
      if (/background(?:-color)?\s*:\s*(transparent|none)\b/i.test(body)) {
        errors.push(`[FAB-BG] css/${file} (${sel}): 禁止对悬浮按钮覆写 background: transparent/none（防止内容文字穿透）`);
      }
    }

    if (LOW_Z_SELECTOR_RE.test(sel)) {
      const zMatch = body.match(/z-index\s*:\s*(\d+)\b/i);
      if (zMatch && Number(zMatch[1]) < 10) {
        errors.push(`[FAB-ZINDEX] css/${file} (${sel}): z-index: ${zMatch[1]} 过低（必须 >= 10 或使用 var(--z-overlay, 20)，防止被 z-index: 2 的列表行文字压盖）`);
      }
    }
  }
}

// ── 2. JS 新建 *-fab 按钮合规扫描 ─────────────────────────────────────────────
const glassCss = fs.readFileSync(path.join(CSS_DIR, 'glass.css'), 'utf8');
const jsFiles = [];
(function walk(dir) {
  for (const ent of fs.readdirSync(dir, { withFileTypes: true })) {
    if (ent.name === 'vendor') continue;
    const full = path.join(dir, ent.name);
    if (ent.isDirectory()) walk(full);
    else if (ent.name.endsWith('.js')) jsFiles.push(full);
  }
})(JS_DIR);

const JS_FAB_CLASS_RE = /className\s*=\s*[`'"]([^`'"]*\b[a-z0-9-]+-fab(?=\s|[`'"])[^`'"]*)[`'"]/g;
const UNIFIED_BASE_RE = /\b(g2-fab|stand-fab|ui-close-btn|ui-fab)\b/;
const REGISTERED_STANDALONE_FABS = new Set(['fm-fab', 'ask-fab', 'deck-fab', 'tfl-fab-add']);

for (const file of jsFiles) {
  const rel = path.relative(ROOT, file).replace(/\\/g, '/');
  const src = fs.readFileSync(file, 'utf8');
  let m;
  while ((m = JS_FAB_CLASS_RE.exec(src))) {
    const clsList = m[1];
    if (UNIFIED_BASE_RE.test(clsList)) continue;
    // 允许调用 createFab({ className: '...' }) 或 createUiButton({ className: '...' }) 传入的局部修饰类
    const before = src.slice(Math.max(0, m.index - 160), m.index);
    if (/createFab\s*\(|createUiButton\s*\(/.test(before)) continue;
    const tokens = clsList.split(/\s+/);
    const hasRegistered = tokens.some((t) => REGISTERED_STANDALONE_FABS.has(t) && glassCss.includes(`.${t}`));
    if (!hasRegistered) {
      errors.push(`[FAB-CLASS] ${rel}: 发现未挂 .g2-fab / .stand-fab 的悬浮按钮 className="${clsList}"`);
    }
  }
}

if (errors.length) {
  console.error('✗ check-fab-unify FAILED:');
  for (const e of errors) console.error('  ' + e);
  process.exit(1);
}

console.log('✓ check-fab-unify PASS (0 FAB style/z-index/class violations across CSS & JS)');
