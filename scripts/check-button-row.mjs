#!/usr/bin/env node
// check-button-row.mjs — 并排按钮（Apple Reminders 胶囊风格）静态 lint 闸
// 规范单源：design-language/references/frontend/button-row-spec.md
//
// 判据：
//   BR1  共享组件单源完整（spec + design-system.css + glass.css）
//   BR2  胶囊内钮（.ds-btn-row__item*）禁常态描边/分隔/字面投影
//   BR3  胶囊容器（.ds-btn-row*）圆角/间距/钮高必须走令牌
//   BR4  HTML/JS 中 ≥2 个并排 <button> 的容器必须挂 .ds-btn-row 或登记在
//        scripts/button-row-baseline.json（新代码零容忍，存量只许降不许升）
//   BR5  .ds-btn-row 内 <button> 禁内联 style 写 border/outline 绕过
//
// 用法：
//   node scripts/check-button-row.mjs            # 门禁（红/绿）
//   node scripts/check-button-row.mjs --json     # 机器读
//   BUTTON_ROW_ROOT=<dir> node scripts/check-button-row.mjs  # 负对照用

import { readFileSync, readdirSync, existsSync } from 'node:fs';
import { join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { walkRules } from './lib/button-face.mjs';

const ROOT = resolve(process.env.BUTTON_ROW_ROOT || fileURLToPath(new URL('..', import.meta.url)));
const WEB_DIR = join(ROOT, 'src', 'main', 'resources', 'web');
const CSS_DIR = join(WEB_DIR, 'css');
const JS_DIR = join(WEB_DIR, 'js');
const SPEC_PATH = join(ROOT, 'design-language', 'references', 'frontend', 'button-row-spec.md');
const BASELINE_PATH = join(ROOT, 'scripts', 'button-row-baseline.json');
const AS_JSON = process.argv.includes('--json');

function walkFiles(dir, exts) {
  if (!existsSync(dir)) return [];
  const out = [];
  for (const e of readdirSync(dir, { withFileTypes: true })) {
    const p = join(dir, e.name);
    if (e.isDirectory()) out.push(...walkFiles(p, exts));
    else if (exts.some((x) => e.name.endsWith(x))) out.push(p);
  }
  return out.sort();
}

export function scanButtonRowContainers(rootDir = ROOT) {
  const webDir = join(rootDir, 'src', 'main', 'resources', 'web');
  const files = [
    join(webDir, 'index.html'),
    ...walkFiles(join(webDir, 'js'), ['.js', '.mjs']),
  ].filter((f) => existsSync(f));

  const containers = [];
  const selfClosing = new Set([
    'input', 'img', 'br', 'hr', 'meta', 'link',
    'path', 'circle', 'rect', 'line', 'polygon', 'polyline',
  ]);
  const containerTags = new Set(['div', 'span', 'nav', 'footer', 'header', 'section', 'ul']);
  const tagRe = /<\/?([a-zA-Z][a-zA-Z0-9-]*)\b([^>]*)>/g;

  for (const f of files) {
    const txt = readFileSync(f, 'utf8');
    const rel = relative(rootDir, f).replace(/\\/g, '/');
    const stack = [];
    let m;
    tagRe.lastIndex = 0;
    while ((m = tagRe.exec(txt))) {
      const full = m[0];
      const tag = m[1].toLowerCase();
      const attrs = m[2];
      const isClose = full.startsWith('</');
      const isSelfClose = full.endsWith('/>') || selfClosing.has(tag);
      const line = txt.slice(0, m.index).split('\n').length;

      if (isClose) {
        for (let k = stack.length - 1; k >= 0; k--) {
          if (stack[k].tag === tag) {
            const popped = stack.splice(k)[0];
            if (popped.directBtns >= 2 && containerTags.has(popped.tag)) {
              const clsList = popped.cls.trim().split(/\s+/).filter(Boolean);
              const sel = clsList.length
                ? '.' + clsList.join('.')
                : (popped.id ? `#${popped.id.trim()}` : popped.tag);
              containers.push({
                key: `${rel}::${sel}`,
                file: rel,
                line: popped.line,
                selector: sel,
                classes: clsList,
                directBtns: popped.directBtns,
                hasDsBtnRow: clsList.includes('ds-btn-row'),
                inlineBorderButtons: popped.inlineBorderButtons,
              });
            }
            break;
          }
        }
      } else if (!isSelfClose) {
        if (tag === 'button' && stack.length > 0) {
          const parent = stack[stack.length - 1];
          parent.directBtns++;
          const styleMatch = attrs.match(/\bstyle=["'`]([^"'`]+)["'`]/i);
          if (styleMatch && /\b(border|outline)\b/i.test(styleMatch[1])) {
            parent.inlineBorderButtons.push({ line, style: styleMatch[1].trim() });
          }
        }
        const cls = (attrs.match(/\bclass=["'`]([^"'`]+)["'`]/) || [])[1] || '';
        const id = (attrs.match(/\bid=["'`]([^"'`]+)["'`]/) || [])[1] || '';
        stack.push({ tag, line, cls, id, directBtns: 0, inlineBorderButtons: [] });
      }
    }
  }
  return containers;
}

const failures = [];
const warnings = [];

// ── BR1: 共享组件单源完整 ───────────────────────────────────────────────────
if (!existsSync(SPEC_PATH)) {
  failures.push('BR1: 规范文件缺失 design-language/references/frontend/button-row-spec.md');
}
const dsCssPath = join(CSS_DIR, 'design-system.css');
const glassCssPath = join(CSS_DIR, 'glass.css');
const dsCss = existsSync(dsCssPath) ? readFileSync(dsCssPath, 'utf8') : '';
const glassCss = existsSync(glassCssPath) ? readFileSync(glassCssPath, 'utf8') : '';

const requiredDs = [
  '.ds-btn-row',
  '.ds-btn-row--icon',
  '.ds-btn-row__item',
  '.ds-btn-row__item--icon',
  '.ds-btn-row__item--primary',
  ':focus-visible',
  'body.mobile-layer .ds-btn-row',
];
for (const token of requiredDs) {
  if (!dsCss.includes(token)) {
    failures.push(`BR1: design-system.css 缺少共享组件片段 "${token}"`);
  }
}
if (!/\.ds-btn-row\s*\{[\s\S]*?backdrop-filter/.test(glassCss) && !/\.ds-btn-row\s*[,{][\s\S]*?var\(--nf-glass-input-filter\)/.test(glassCss)) {
  failures.push('BR1: glass.css 未将 .ds-btn-row 纳入玻璃单源配方');
}
if (!/html\.no-backdrop[\s\S]*?\.ds-btn-row/.test(glassCss)) {
  failures.push('BR1: glass.css 缺少 html.no-backdrop .ds-btn-row 降级声明');
}

// ── BR2 & BR3: CSS 规则扫描 ─────────────────────────────────────────────────
const cssFiles = walkFiles(CSS_DIR, ['.css']);
for (const f of cssFiles) {
  const rel = relative(ROOT, f).replace(/\\/g, '/');
  const src = readFileSync(f, 'utf8');
  for (const rule of walkRules(src)) {
    const sel = rule.selector;
    const isItem = /\.ds-btn-row__item\b/.test(sel) && !/\bsvg\s*$/.test(sel.trim());
    const isRow = /\.ds-btn-row\b/.test(sel) && !/\.ds-btn-row__item\b/.test(sel);
    const isFocusVisible = /:focus-visible\b/.test(sel);

    if (isItem) {
      for (const d of rule.decls) {
        if (!isFocusVisible && /^(border|border-left|border-right|border-top|border-bottom|border-width|outline)$/.test(d.prop)) {
          if (!/^(none|0|0px)$/i.test(d.value.trim())) {
            failures.push(`BR2: ${rel}:${d.line} (${sel}) 胶囊内钮不得设置常态 ${d.prop}: ${d.value}`);
          }
        }
        if (d.prop === 'box-shadow' && !/^(none|var\(--btn-shadow\))$/i.test(d.value.trim())) {
          failures.push(`BR2: ${rel}:${d.line} (${sel}) 胶囊内钮 box-shadow 只允许 none 或 var(--btn-shadow)，实际: ${d.value}`);
        }
        if ((d.prop === 'height' || d.prop === 'min-height') && !/var\(--(ds-hit-|cv-size-|band-d)/.test(d.value)) {
          failures.push(`BR3: ${rel}:${d.line} (${sel}) 钮高 ${d.prop} 必须走设计令牌，实际: ${d.value}`);
        }
      }
    }

    if (isRow) {
      for (const d of rule.decls) {
        if (d.prop === 'border-radius' && !/var\(--ds-radius-pill\)/.test(d.value)) {
          failures.push(`BR3: ${rel}:${d.line} (${sel}) 容器 border-radius 必须为 var(--ds-radius-pill)，实际: ${d.value}`);
        }
        if ((d.prop === 'gap' || d.prop === 'padding') && /\d+px/.test(d.value)) {
          failures.push(`BR3: ${rel}:${d.line} (${sel}) 容器 ${d.prop} 不得写裸 px 字面量，实际: ${d.value}`);
        }
      }
    }
  }
}

// ── BR4 & BR5: HTML/JS 扫描 + 基线台账棘轮 ────────────────────────────────────
const scanned = scanButtonRowContainers(ROOT);
const baseline = existsSync(BASELINE_PATH)
  ? JSON.parse(readFileSync(BASELINE_PATH, 'utf8'))
  : { entries: [] };
const baselineMap = new Map((baseline.entries || []).map((e) => [e.key, e]));
const seenKeys = new Set();

for (const item of scanned) {
  seenKeys.add(item.key);
  if (item.hasDsBtnRow) {
    for (const ib of item.inlineBorderButtons) {
      failures.push(`BR5: ${item.file}:${ib.line} .ds-btn-row 内按钮禁止内联 border/outline (${ib.style})`);
    }
  } else if (!baselineMap.has(item.key)) {
    failures.push(`BR4: ${item.file}:${item.line} 发现未收编的并排按钮容器 "${item.selector}"（${item.directBtns} 钮），请改用 .ds-btn-row（新代码零容忍）`);
  }
}

for (const entry of baseline.entries || []) {
  if (!seenKeys.has(entry.key)) {
    warnings.push(`存量已消除（建议缩减台账）：${entry.key}`);
  }
}

const compliantCount = scanned.filter((x) => x.hasDsBtnRow).length;
const baselinedCount = scanned.filter((x) => !x.hasDsBtnRow && baselineMap.has(x.key)).length;
const ok = failures.length === 0;

if (AS_JSON) {
  console.log(JSON.stringify({
    gate: 'button-row',
    ok,
    spec: 'design-language/references/frontend/button-row-spec.md',
    baseline: 'scripts/button-row-baseline.json',
    scannedTotal: scanned.length,
    compliantCount,
    baselinedCount,
    baselineEntries: (baseline.entries || []).length,
    failures,
    warnings,
  }, null, 2));
} else {
  for (const w of warnings) console.log(`  ↑ ${w}`);
  if (ok) {
    console.log(`✓ button-row gate passed — 扫描 ${scanned.length} 组并排按钮（已合规 .ds-btn-row=${compliantCount} · 台账存量=${baselinedCount} · 0 违规）`);
  } else {
    console.log(`✗ button-row gate FAILED — ${failures.length} 处违规：`);
    for (const f of failures) console.log(`  · ${f}`);
  }
}

if (resolve(process.argv[1] || '') === fileURLToPath(import.meta.url)) {
  process.exit(ok ? 0 : 1);
}
