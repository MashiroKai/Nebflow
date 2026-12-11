#!/usr/bin/env node
/**
 * scripts/check-no-hover-radius-morph.mjs
 *
 * 禁止 hover 时由圆变方（hover 态不得改写控件 border-radius 轮廓）。
 * 背景：2026-12-11 实拍报障——Canvas 通知胶囊（.cnx-pill.nf-glass）常态为 999px 圆角胶囊，
 * hover 后因 .nf-glass:hover { border-radius: var(--ds-radius-chip) } 突变成 6px 小圆角方框；
 * 同源清扫共清除全站 17 个 CSS 文件中 40 处 :hover 内 border-radius 声明。
 *
 * 门禁规则：
 *   NHR1  src/main/resources/web/css/**\/*.css 中任何包含 `:hover` 的选择器块内，
 *         禁止声明 `border-radius` 或 `border-*-radius`（保持 hover 态与常态几何轮廓一致）。
 *   NHR2  src/main/resources/web/js/**\/*.js（排除 vendor/）中禁止在 hover/mouseenter/mouseover
 *         事件回调内写入 `style.borderRadius`。
 *
 * 用法：node scripts/check-no-hover-radius-morph.mjs [--root <dir>] [--json]
 */

import { readdirSync, readFileSync, existsSync } from 'node:fs';
import { join, relative, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const args = process.argv.slice(2);
let root = resolve(HERE, '..');
let jsonMode = false;
for (let i = 0; i < args.length; i++) {
  if (args[i] === '--root' && args[i + 1]) root = resolve(args[++i]);
  else if (args[i] === '--json') jsonMode = true;
}

function walkFiles(dir, ext, skipDirs = new Set()) {
  const out = [];
  if (!existsSync(dir)) return out;
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const full = join(dir, entry.name);
    if (entry.isDirectory()) {
      if (skipDirs.has(entry.name)) continue;
      out.push(...walkFiles(full, ext, skipDirs));
    } else if (entry.name.endsWith(ext)) {
      out.push(full);
    }
  }
  return out;
}

function stripCssCommentsPreserveLines(txt) {
  let clean = '';
  let inComment = false;
  for (let i = 0; i < txt.length; i++) {
    if (!inComment && txt[i] === '/' && txt[i + 1] === '*') {
      inComment = true;
      clean += '  ';
      i++;
      continue;
    }
    if (inComment && txt[i] === '*' && txt[i + 1] === '/') {
      inComment = false;
      clean += '  ';
      i++;
      continue;
    }
    if (inComment) {
      clean += txt[i] === '\n' ? '\n' : ' ';
    } else {
      clean += txt[i];
    }
  }
  return clean;
}

const cssDir = join(root, 'src', 'main', 'resources', 'web', 'css');
const jsDir = join(root, 'src', 'main', 'resources', 'web', 'js');

const cssFiles = walkFiles(cssDir, '.css');
const jsFiles = walkFiles(jsDir, '.js', new Set(['vendor']));

const violations = [];
const RADIUS_PROP_RE = /\bborder-(?:[a-z-]+-)?radius\s*:/i;

for (const file of cssFiles) {
  const rel = relative(root, file).replace(/\\/g, '/');
  const txt = readFileSync(file, 'utf8');
  const clean = stripCssCommentsPreserveLines(txt);
  const re = /([^{}@;][^{}]*?)\{([^{}]*)\}/g;
  let m;
  while ((m = re.exec(clean)) !== null) {
    const sel = m[1];
    const body = m[2];
    if (!sel.includes(':hover')) continue;
    if (!RADIUS_PROP_RE.test(body)) continue;
    const bodyOffset = m.index + m[1].length;
    const bodyLines = body.split('\n');
    const bodyStartLine = clean.slice(0, bodyOffset).split('\n').length;
    for (let idx = 0; idx < bodyLines.length; idx++) {
      if (RADIUS_PROP_RE.test(bodyLines[idx])) {
        violations.push({
          rule: 'NHR1',
          file: rel,
          line: bodyStartLine + idx,
          selector: sel.trim().replace(/\s+/g, ' '),
          detail: bodyLines[idx].trim(),
        });
      }
    }
  }
}

const JS_HOVER_RADIUS_RE = /(?:mouseenter|mouseover|pointerenter|onmouseenter)\b[\s\S]{0,240}\.style\.borderRadius\b/g;
for (const file of jsFiles) {
  const rel = relative(root, file).replace(/\\/g, '/');
  const txt = readFileSync(file, 'utf8');
  let m;
  while ((m = JS_HOVER_RADIUS_RE.exec(txt)) !== null) {
    const line = txt.slice(0, m.index).split('\n').length;
    violations.push({
      rule: 'NHR2',
      file: rel,
      line,
      selector: 'JS hover handler',
      detail: 'inline style.borderRadius inside hover/mouseenter handler',
    });
  }
}

if (jsonMode) {
  console.log(JSON.stringify({
    ok: violations.length === 0,
    cssFiles: cssFiles.length,
    jsFiles: jsFiles.length,
    violations,
  }, null, 2));
} else if (violations.length === 0) {
  console.log(`[check-no-hover-radius-morph] PASS (${cssFiles.length} css, ${jsFiles.length} js, 0 violations)`);
} else {
  console.error(`[check-no-hover-radius-morph] FAIL (${violations.length} violation(s)):`);
  for (const v of violations) {
    console.error(`  ${v.rule}: ${v.file}:${v.line} [${v.selector}] -> ${v.detail}`);
  }
}

process.exit(violations.length === 0 ? 0 : 1);
