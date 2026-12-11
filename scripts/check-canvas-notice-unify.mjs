#!/usr/bin/env node
// check-canvas-notice-unify.mjs — Canvas 通知与错误态统一静态门禁（CN1–CN4）
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const DEFAULT_ROOT = path.resolve(__dirname, '..');

function parseRootArg(argv) {
  const eq = argv.find((a) => a.startsWith('--root='));
  if (eq) return path.resolve(eq.slice('--root='.length));
  const idx = argv.indexOf('--root');
  if (idx >= 0 && argv[idx + 1]) return path.resolve(argv[idx + 1]);
  return DEFAULT_ROOT;
}

function walkFiles(dir, extRe, out = []) {
  if (!fs.existsSync(dir)) return out;
  for (const ent of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, ent.name);
    if (ent.isDirectory()) {
      walkFiles(full, extRe, out);
    } else if (ent.isFile() && extRe.test(ent.name)) {
      out.push(full);
    }
  }
  return out;
}

function stripComments(src) {
  return src
    .replace(/\/\*[\s\S]*?\*\//g, ' ')
    .replace(/^[ \t]*\/\/[^\n]*$/gm, ' ');
}

const RAW_ERROR_TEXT_RE = /(?:innerHTML|textContent)\s*=\s*[^;\n]*(?:Cannot display|Cannot play|No file path provided|Failed to render|Spreadsheet has no sheets|读取失败：)/;
const HARDCODED_RED_RE = /color\s*:\s*(?:red\b|#d93025\b|#ef4444\b|rgb\(\s*239\s*,\s*68\s*,\s*68\s*\)|var\(--color-danger\))/i;
const VIEWER_NOTICE_CARD_EXEMPT = new Set(['src/main/resources/web/js/viewers/browserTakeover.js']);

export function runCanvasNoticeUnifyAudit(rootDir = DEFAULT_ROOT) {
  const violations = [];
  const assert = (cond, msg) => {
    if (!cond) violations.push(msg);
  };
  const relPath = (p) => path.relative(rootDir, p).replace(/\\/g, '/');
  const exists = (rel) => fs.existsSync(path.join(rootDir, rel));
  const read = (rel) => fs.readFileSync(path.join(rootDir, rel), 'utf8');

  // CN1: 单源基础设施完备
  const notifyJsRel = 'src/main/resources/web/js/canvasNotify.js';
  const notifyCssRel = 'src/main/resources/web/css/canvasNotify.css';
  const specRel = 'design-language/references/frontend/canvas-notice-spec.md';

  assert(exists(notifyJsRel), `CN1: 缺少 Canvas 通知单源脚本 ${notifyJsRel}`);
  assert(exists(notifyCssRel), `CN1: 缺少 Canvas 通知单源样式 ${notifyCssRel}`);
  assert(exists(specRel), `CN1: 缺少 Canvas 通知设计规范 ${specRel}`);

  if (exists(notifyJsRel)) {
    const src = read(notifyJsRel);
    for (const sym of [
      'publish', 'dismiss', 'dismissKind', 'hasNotice',
      'renderCanvasError', 'initCanvasNotify',
      'watchPaneNotifyEscape', 'unwatchPaneNotifyEscape',
    ]) {
      assert(src.includes(`export function ${sym}`), `CN1: ${notifyJsRel} 缺少导出 ${sym}`);
    }
  }
  if (exists(notifyCssRel)) {
    const src = read(notifyCssRel);
    for (const cls of ['.cnx-pill', '.cnx-slot-top', '.cnx-slot-bottom', '.cnx-inline-wrap']) {
      assert(src.includes(cls), `CN1: ${notifyCssRel} 缺少统一样式 ${cls}`);
    }
  }

  const webRoot = path.join(rootDir, 'src', 'main', 'resources', 'web');
  const jsFiles = walkFiles(path.join(webRoot, 'js'), /\.(js|mjs)$/);
  const cssFiles = walkFiles(path.join(webRoot, 'css'), /\.css$/);

  // CN2: 全仓 web js/css 彻底清退 .canvas-error
  for (const file of [...jsFiles, ...cssFiles]) {
    const rel = relPath(file);
    const cleaned = stripComments(fs.readFileSync(file, 'utf8'));
    if (/\bcanvas-error\b/.test(cleaned)) {
      violations.push(`CN2: ${rel} 仍残留已退役的 .canvas-error，必须改用 canvasNotify.js (renderCanvasError)`);
    }
  }

  // CN3: Canvas 查看器与渲染入口禁止绕过 canvasNotify 自造报错/裸红字/私有 notice-card
  const canvasScopedRel = new Set([
    'src/main/resources/web/js/fileViewers.js',
    'src/main/resources/web/js/progressPane.js',
    'src/main/resources/web/js/canvas.js',
    'src/main/resources/web/js/plugins.js',
  ]);

  for (const file of jsFiles) {
    const rel = relPath(file);
    const isViewer = rel.startsWith('src/main/resources/web/js/viewers/');
    if (!isViewer && !canvasScopedRel.has(rel)) continue;

    const cleaned = stripComments(fs.readFileSync(file, 'utf8'));
    if (RAW_ERROR_TEXT_RE.test(cleaned)) {
      violations.push(`CN3: ${rel} 直接向 DOM 写入裸错误文本（Cannot display/play / No file path / Failed to render / 读取失败），必须改用 renderCanvasError`);
    }
    if (HARDCODED_RED_RE.test(cleaned)) {
      violations.push(`CN3: ${rel} 存在硬编码报错红字样式，必须改用 canvasNotify.js 统一 tone="error"`);
    }
    if (isViewer && !VIEWER_NOTICE_CARD_EXEMPT.has(rel) && /\bnotice-card\b/.test(cleaned)) {
      violations.push(`CN3: ${rel} 使用私有 .notice-card，Canvas 查看器通知必须改用 publishCanvasNotice`);
    }
  }

  // CN3b: split.css / canvasNotify.css 不得残留报错红字硬编码
  for (const cssRel of ['src/main/resources/web/css/split.css', notifyCssRel]) {
    if (!exists(cssRel)) continue;
    const cleaned = stripComments(read(cssRel));
    if (/rgb\(\s*239\s*,\s*68\s*,\s*68\s*\)|#d93025\b/i.test(cleaned)) {
      violations.push(`CN3: ${cssRel} 存在硬编码报错红字色值，必须使用 design token / canvasNotify tone`);
    }
  }

  // CN4: 顶栏安全留白与语义对齐
  const pdfRel = 'src/main/resources/web/js/viewers/pdf.js';
  if (exists(pdfRel)) {
    const src = stripComments(read(pdfRel));
    if (src.includes('pdf-loading') && (!src.includes('cv-safe-pad') || !src.includes('data-cv-hint'))) {
      violations.push(`CN4: ${pdfRel} 的 .pdf-loading 必须挂 cv-safe-pad 与 data-cv-hint="loading"`);
    }
  }
  const cuRel = 'src/main/resources/web/js/viewers/cuWatch.js';
  if (exists(cuRel)) {
    const src = stripComments(read(cuRel));
    if (src.includes('takeover-viewport') && !src.includes('canvas-viewer-safe-top')) {
      violations.push(`CN4: ${cuRel} 的 .takeover-viewport 必须挂 canvas-viewer-safe-top`);
    }
  }
  const pluginsRel = 'src/main/resources/web/js/plugins.js';
  if (exists(pluginsRel)) {
    const src = stripComments(read(pluginsRel));
    if (/data-cv-hint="loading"[^`\n]*plugins\.loadFailed/.test(src)) {
      violations.push(`CN4: ${pluginsRel} 的 plugins.loadFailed 禁止伪装为 data-cv-hint="loading"，必须改用 renderCanvasError`);
    }
  }

  // CN5: fileViewers.js ViewerProtocol 协议注释声明「viewer 内禁自建通知面 + 哨兵兜底」
  const fileViewersRel = 'src/main/resources/web/js/fileViewers.js';
  if (exists(fileViewersRel)) {
    const raw = read(fileViewersRel);
    if (!raw.includes('ViewerProtocol') || !raw.includes('watchPaneNotifyEscape')) {
      violations.push(`CN5: ${fileViewersRel} 缺少 ViewerProtocol 通知路径统一与逃逸哨兵约定注释`);
    }
  }

  return {
    ok: violations.length === 0,
    violations,
    summary: {
      jsScanned: jsFiles.length,
      cssScanned: cssFiles.length,
    },
  };
}

if (process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url))) {
  const rootDir = parseRootArg(process.argv.slice(2));
  const res = runCanvasNoticeUnifyAudit(rootDir);
  if (!res.ok) {
    console.error(`[check-canvas-notice-unify] FAILED (${res.violations.length} violations):`);
    for (const v of res.violations) console.error(`  ✗ ${v}`);
    process.exit(1);
  }
  console.log(`[check-canvas-notice-unify] PASS (${res.summary.jsScanned} js, ${res.summary.cssScanned} css scanned)`);
}
