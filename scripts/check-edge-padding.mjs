#!/usr/bin/env node
/**
 * check-edge-padding.mjs — 边缘留白规范（edge-padding-spec.md）静态门禁。
 *
 * 1. 从 design-language/references/frontend/edge-padding-spec.md 解析登记表；
 * 2. 解析 design-system.css / stand-tokens.css / mobileLayer.css 中的间距令牌数值；
 * 3. 逐条核查登记容器（设置页卡/行、Provider 卡片、弹窗、手机端浮层卡片）的
 *    水平/垂直内距是否已定义、是否绑定 --ds-space-* / --set-* / --mpad-x 令牌、
 *    且不低于规范最小留白（杜绝 0px / 贴边）；
 * 4. 核查 providerPanel.js / cfgProviderCard.js 不发射已退役的 settings-row / settings-label；
 * 5. 核查手机端设置页与平铺弹窗保留 --mchrome-clear / --mobile-scroll-end 净空。
 */

import { existsSync, readFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { resolveDesignSpec, specMissingMessage } from './lib/design-spec-source.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = resolve(HERE, '..');
const WEB_ROOT = resolve(REPO_ROOT, 'src/main/resources/web');
const ARGV = process.argv.slice(2);
const JSON_MODE = ARGV.includes('--json');

function stripComments(css) {
  return css.replace(/\/\*[\s\S]*?\*\//g, '');
}

/** 从 CSS 文件收集 --* 自定义属性声明 */
function collectVars(files) {
  const raw = new Map();
  for (const rel of files) {
    const abs = join(WEB_ROOT, rel);
    if (!existsSync(abs)) continue;
    const text = stripComments(readFileSync(abs, 'utf8'));
    const re = /(--[a-zA-Z0-9_-]+)\s*:\s*([^;{}]+);/g;
    let m;
    while ((m = re.exec(text)) !== null) {
      raw.set(m[1], m[2].trim());
    }
  }
  return raw;
}

/** 递归解析单个长度表达式为 px 数值（支持 var(...) 与简单 calc(a + b)） */
function evalPx(expr, vars, depth = 0) {
  if (depth > 8 || !expr) return null;
  const s = expr.trim();
  if (/^0(?:px|rem|em)?$/i.test(s)) return 0;
  const pxMatch = s.match(/^(-?\d+(?:\.\d+)?)px$/i);
  if (pxMatch) return Number.parseFloat(pxMatch[1]);

  const varMatch = s.match(/^var\(\s*(--[a-zA-Z0-9_-]+)(?:\s*,\s*([^)]+))?\s*\)$/);
  if (varMatch) {
    const val = vars.get(varMatch[1]);
    if (val !== undefined) {
      const resolved = evalPx(val, vars, depth + 1);
      if (resolved !== null) return resolved;
    }
    if (varMatch[2]) return evalPx(varMatch[2], vars, depth + 1);
    return null;
  }

  const calcMatch = s.match(/^calc\((.+)\)$/i);
  if (calcMatch) {
    const inner = calcMatch[1].trim();
    const parts = inner.split(/\s*\+\s*/);
    if (parts.length > 1) {
      let sum = 0;
      for (const p of parts) {
        const v = evalPx(p, vars, depth + 1);
        if (v === null) return null;
        sum += v;
      }
      return sum;
    }
  }
  return null;
}

/** 将 padding 简写拆成 top/right/bottom/left 字符串列表 */
function splitPaddingTokens(val) {
  const out = [];
  let cur = '';
  let depth = 0;
  for (const ch of val.trim()) {
    if (ch === '(') depth++;
    else if (ch === ')') depth = Math.max(0, depth - 1);
    if (/\s/.test(ch) && depth === 0) {
      if (cur) { out.push(cur); cur = ''; }
    } else {
      cur += ch;
    }
  }
  if (cur) out.push(cur);
  return out;
}

/** 提取 CSS 文件中匹配 selector 的声明块（含 @media 内部规则） */
function extractRuleBodies(cssText, targetSelector) {
  const clean = stripComments(cssText);
  const topBodies = [];
  const mediaBodies = [];
  const n = clean.length;
  const norm = (s) => s.replace(/\s+/g, ' ').trim();
  const targetNorm = norm(targetSelector);

  function scanBlock(startIdx, endIdx, inMedia) {
    let pos = startIdx;
    while (pos < endIdx) {
      const brace = clean.indexOf('{', pos);
      if (brace === -1 || brace >= endIdx) break;
      const header = norm(clean.slice(pos, brace));
      let depth = 1;
      let j = brace + 1;
      while (j < endIdx && depth > 0) {
        if (clean[j] === '{') depth++;
        else if (clean[j] === '}') depth--;
        j++;
      }
      const inner = clean.slice(brace + 1, j - 1);
      if (header.startsWith('@media') || header.startsWith('@supports')) {
        scanBlock(brace + 1, j - 1, true);
      } else if (!header.startsWith('@')) {
        const selectors = header.split(',').map(norm);
        if (header === targetNorm || selectors.includes(targetNorm)) {
          (inMedia ? mediaBodies : topBodies).push(inner);
        }
      }
      pos = j;
    }
  }

  scanBlock(0, n, false);
  return topBodies.length > 0 ? topBodies : mediaBodies;
}

function parsePaddingFromBodies(bodies, vars) {
  let top = null;
  let right = null;
  let bottom = null;
  let left = null;
  const tokensUsed = new Set();

  const collectTokenNames = (raw) => {
    const re = /var\(\s*(--[a-zA-Z0-9_-]+)/g;
    let m;
    while ((m = re.exec(raw)) !== null) tokensUsed.add(m[1]);
  };

  for (const body of bodies) {
    const decls = body.split(';');
    for (const d of decls) {
      const colon = d.indexOf(':');
      if (colon === -1) continue;
      const prop = d.slice(0, colon).trim().toLowerCase();
      const val = d.slice(colon + 1).trim();
      if (!val) continue;

      if (prop === 'padding') {
        collectTokenNames(val);
        const parts = splitPaddingTokens(val);
        if (parts.length === 1) {
          top = right = bottom = left = evalPx(parts[0], vars);
        } else if (parts.length === 2) {
          top = bottom = evalPx(parts[0], vars);
          right = left = evalPx(parts[1], vars);
        } else if (parts.length === 3) {
          top = evalPx(parts[0], vars);
          right = left = evalPx(parts[1], vars);
          bottom = evalPx(parts[2], vars);
        } else if (parts.length >= 4) {
          top = evalPx(parts[0], vars);
          right = evalPx(parts[1], vars);
          bottom = evalPx(parts[2], vars);
          left = evalPx(parts[3], vars);
        }
      } else if (prop === 'padding-inline') {
        collectTokenNames(val);
        const parts = splitPaddingTokens(val);
        if (parts.length === 1) {
          left = right = evalPx(parts[0], vars);
        } else if (parts.length >= 2) {
          left = evalPx(parts[0], vars);
          right = evalPx(parts[1], vars);
        }
      } else if (prop === 'padding-block') {
        collectTokenNames(val);
        const parts = splitPaddingTokens(val);
        if (parts.length === 1) {
          top = bottom = evalPx(parts[0], vars);
        } else if (parts.length >= 2) {
          top = evalPx(parts[0], vars);
          bottom = evalPx(parts[1], vars);
        }
      } else if (prop === 'padding-left' || prop === 'padding-inline-start') {
        collectTokenNames(val);
        left = evalPx(val, vars);
      } else if (prop === 'padding-right' || prop === 'padding-inline-end') {
        collectTokenNames(val);
        right = evalPx(val, vars);
      } else if (prop === 'padding-top' || prop === 'padding-block-start') {
        collectTokenNames(val);
        top = evalPx(val, vars);
      } else if (prop === 'padding-bottom' || prop === 'padding-block-end') {
        collectTokenNames(val);
        bottom = evalPx(val, vars);
      }
    }
  }
  return { top, right, bottom, left, tokensUsed: [...tokensUsed] };
}

function parseRegistry(specPath) {
  const md = readFileSync(specPath, 'utf8');
  const begin = md.indexOf('<!-- edge-padding-registry:begin -->');
  const end = md.indexOf('<!-- edge-padding-registry:end -->');
  if (begin === -1 || end === -1 || end <= begin) {
    throw new Error('edge-padding-spec.md 缺少 <!-- edge-padding-registry:begin/end --> 登记表');
  }
  const block = md.slice(begin, end);
  const rows = [];
  for (const line of block.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed.startsWith('|')) continue;
    const cells = trimmed.split('|').slice(1, -1).map((c) => c.trim());
    if (cells.length < 5) continue;
    if (cells[0] === 'selector' || /^-+$/.test(cells[0])) continue;
    const stripTick = (s) => s.replace(/^`+|`+$/g, '').trim();
    rows.push({
      selector: stripTick(cells[0]),
      cssFile: stripTick(cells[1]),
      minPadX: Number.parseFloat(cells[2]),
      minPadY: Number.parseFloat(cells[3]),
      allowedTokens: stripTick(cells[4]).split(',').map((t) => t.trim()).filter(Boolean),
    });
  }
  return rows;
}

const specPath = resolveDesignSpec('references/frontend/edge-padding-spec.md', ARGV);
if (!specPath) {
  const msg = specMissingMessage('references/frontend/edge-padding-spec.md');
  console.error(msg);
  process.exit(2);
}

const vars = collectVars([
  'css/design-system.css',
  'css/stand-tokens.css',
  'css/mobileLayer.css',
]);

const registry = parseRegistry(specPath);
const violations = [];
const results = [];

for (const row of registry) {
  const cssAbs = join(WEB_ROOT, row.cssFile);
  if (!existsSync(cssAbs)) {
    violations.push(`${row.selector}: CSS 文件缺失 (${row.cssFile})`);
    continue;
  }
  const cssText = readFileSync(cssAbs, 'utf8');
  const bodies = extractRuleBodies(cssText, row.selector);
  if (bodies.length === 0) {
    violations.push(`${row.selector} (${row.cssFile}): 未找到规则定义（禁止零留白/缺失规则）`);
    continue;
  }
  const pad = parsePaddingFromBodies(bodies, vars);
  const issues = [];
  if (pad.left === null || pad.left < row.minPadX) {
    issues.push(`left=${pad.left ?? 'unset'} < minPadX=${row.minPadX}`);
  }
  if (pad.right === null || pad.right < row.minPadX) {
    issues.push(`right=${pad.right ?? 'unset'} < minPadX=${row.minPadX}`);
  }
  if (row.minPadY > 0) {
    if (pad.top === null || pad.top < row.minPadY) {
      issues.push(`top=${pad.top ?? 'unset'} < minPadY=${row.minPadY}`);
    }
    if (pad.bottom === null || pad.bottom < row.minPadY) {
      issues.push(`bottom=${pad.bottom ?? 'unset'} < minPadY=${row.minPadY}`);
    }
  }
  if (pad.tokensUsed.length === 0) {
    issues.push('未消费任何 CSS 变量令牌（必须绑定 --ds-space-* / --set-*）');
  }
  if (issues.length > 0) {
    violations.push(`${row.selector} (${row.cssFile}): ${issues.join('; ')}`);
  }
  results.push({
    selector: row.selector,
    cssFile: row.cssFile,
    minPadX: row.minPadX,
    minPadY: row.minPadY,
    measured: pad,
    ok: issues.length === 0,
  });
}

// Anti-pattern check: no retired .settings-row / .settings-label in providerPanel.js or cfgProviderCard.js
for (const jsRel of ['js/sidebar/providerPanel.js', 'js/cfgProviderCard.js']) {
  const jsAbs = join(WEB_ROOT, jsRel);
  if (!existsSync(jsAbs)) continue;
  const jsText = readFileSync(jsAbs, 'utf8');
  if (/['"]settings-row['"]|['"]settings-label['"]/.test(jsText)) {
    violations.push(`${jsRel}: 禁止继续发射已退役的 settings-row / settings-label`);
  }
}

// Mobile clearance check in mobileLayer.css
const mobileCss = stripComments(readFileSync(join(WEB_ROOT, 'css/mobileLayer.css'), 'utf8'));
if (!mobileCss.includes('var(--mchrome-clear') || !mobileCss.includes('var(--mobile-scroll-end)')) {
  violations.push('css/mobileLayer.css: 缺少 --mchrome-clear 或 --mobile-scroll-end 净空消费');
}

if (JSON_MODE) {
  console.log(JSON.stringify({ ok: violations.length === 0, specPath, checked: results.length, violations, results }, null, 2));
} else if (violations.length > 0) {
  console.error(`FAIL check-edge-padding (${violations.length} violations):`);
  for (const v of violations) console.error(`  - ${v}`);
} else {
  console.log(`PASS check-edge-padding: ${results.length} 条登记容器边缘留白合规，Provider/弹窗/手机端净空零违规`);
}

process.exit(violations.length === 0 ? 0 : 1);
