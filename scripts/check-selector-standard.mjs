#!/usr/bin/env node
// check-selector-standard.mjs — 全站选择器三类风格统一标准门禁（多选 / 单级 / 多级 + 实底不透明）
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { join, resolve, relative } from 'node:path';

function parseRootArg(argv) {
  for (let i = 0; i < argv.length; i += 1) {
    if (argv[i] === '--root' && argv[i + 1]) return resolve(argv[i + 1]);
    if (argv[i].startsWith('--root=')) return resolve(argv[i].slice('--root='.length));
  }
  return resolve(import.meta.dirname, '..');
}

const ROOT = parseRootArg(process.argv.slice(2));
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
const read = (rel) => readFileSync(resolve(ROOT, rel), 'utf8');
const exists = (rel) => existsSync(resolve(ROOT, rel));

const errors = [];
const check = (cond, msg) => {
  if (!cond) errors.push(msg);
};

const stripComments = (src, isHtml = false) => (isHtml
  ? src.replace(/<!--[\s\S]*?-->/g, '')
  : src.replace(/\/\*[\s\S]*?\*\//g, '').replace(/\/\/.*$/gm, ''));

function walkWeb(dir, out = []) {
  if (!existsSync(dir)) return out;
  for (const name of readdirSync(dir)) {
    if (name === 'vendor') continue;
    const full = join(dir, name);
    if (statSync(full).isDirectory()) walkWeb(full, out);
    else if (name.endsWith('.js') || name.endsWith('.html') || name.endsWith('.css')) out.push(full);
  }
  return out;
}

// ── 1. 规范文档与索引登记 ──────────────────────────────────────────────────────
const specRel = 'design-language/references/frontend/selector-standard-spec.md';
check(exists(specRel), `SS1 缺少全站选择器统一标准规范 ${specRel}`);
if (exists(specRel)) {
  const spec = read(specRel);
  check(/status:\s*active/.test(spec), `SS1 ${specRel} 必须声明 status: active`);
  check(
    spec.includes('createStandSelect') && spec.includes('.stand-select-menu') && spec.includes('.composer-model-menu'),
    `SS1 ${specRel} 必须明确三类选择器唯一标准与类名`,
  );
}
if (exists('design-language/README.md')) {
  const readme = read('design-language/README.md');
  check(
    readme.includes('selector-standard-spec.md') && readme.includes('check-selector-standard.mjs'),
    'SS1 design-language/README.md 必须登记 selector-standard-spec.md 与 check-selector-standard.mjs',
  );
}
if (exists('design-language/references/frontend/ui-kit-spec.md')) {
  const uiKitSpec = read('design-language/references/frontend/ui-kit-spec.md');
  check(
    uiKitSpec.includes('selector-standard-spec.md'),
    'SS1 design-language/references/frontend/ui-kit-spec.md 必须引用 selector-standard-spec.md',
  );
}

// ── 2. 亮/暗双主题实底不透明规则（.stand-select-menu + .composer-model-menu）────
const glassPath = 'src/main/resources/web/css/glass.css';
if (exists(glassPath)) {
  const glassCss = stripComments(read(glassPath));
  const menuBlockMatch = glassCss.match(/\.stand-select-menu\s*,\s*\.composer-model-menu\s*\{([^}]*)\}/);
  check(!!menuBlockMatch, 'SS2 css/glass.css 必须将 .stand-select-menu 与 .composer-model-menu 登记在同一实底块');
  if (menuBlockMatch) {
    const body = menuBlockMatch[1];
    check(
      /background:\s*var\(--ds-surface\)/.test(body) && /backdrop-filter:\s*none/.test(body),
      'SS2 .stand-select-menu, .composer-model-menu 必须声明实底不透明 background: var(--ds-surface) 与 backdrop-filter: none（禁止半透明 --glass-bg 透底）',
    );
    check(
      !/var\(--glass-bg\)|var\(--nf-glass-input-bg\)|var\(--nf-glass-input-filter\)/.test(body),
      'SS2 .stand-select-menu, .composer-model-menu 不得使用半透明毛玻璃背景或 backdrop-filter',
    );
  }
}

// ── 3. 多选标准：禁止在弹出层/下拉内自造 checkbox 多选风格 ──────────────────────
const FORBIDDEN_MULTI_PATTERNS = [
  [/data-project-checkbox|\bplugins-project-chip\b/, '禁止残留私有 checkbox 项目多选芯片（统一使用 createStandSelect({ multiple: true })）'],
  [/\b(?:filter-popover|project-filter-popover|multi-select-menu|checkbox-dropdown|checkbox-popover)\b/, '禁止自造私有复选弹出层类名（统一使用 createStandSelect({ multiple: true })）'],
  [/<input[^>]*type\s*=\s*['"]checkbox['"][^>]*>[\s\S]{0,160}(?:stand-select-menu|composer-model-menu|nf-select-menu)/i, '标准选择菜单内禁止嵌入原生 checkbox'],
  [/(?:stand-select-menu|composer-model-menu|nf-select-menu)[\s\S]{0,160}type\s*=\s*['"]checkbox['"]/i, '标准选择菜单内禁止嵌入原生 checkbox'],
];

// ── 4. 单级 & 多级标准：禁止自造杂牌下拉弹层与触发器箭头 ────────────────────────
const FORBIDDEN_SINGLE_PATTERNS = [
  [/project-open-menu[^'"]*\bsearch-filter-menu\b/, '搜索筛选单级选择器不得借壳 .project-open-menu（统一使用 .stand-select-menu）'],
  [/className\s*=\s*['"]cal-pill-listbox['"]/, '日历年月单级选择器必须使用 stand-select-menu cal-pill-listbox + createStandMenuRow'],
  [/class\s*=\s*['"][^'"]*\bcal-pill\b[^'"]*['"][^>]*>[^<]*[▾▼]/, '单级选择触发胶囊（.cal-pill）禁止渲染下拉箭头 ▾/▼'],
  [/\.stand-select-trigger[^}]*content:\s*['"][▾▼]/, '.stand-select-trigger 禁止通过伪元素渲染下拉箭头'],
];

for (const file of walkWeb(WEB)) {
  const rel = relative(WEB, file).replace(/\\/g, '/');
  if (rel === 'js/dropdown.js') continue;
  const raw = readFileSync(file, 'utf8');
  const src = stripComments(raw, file.endsWith('.html'));

  if (file.endsWith('.js') || file.endsWith('.html')) {
    for (const [re, reason] of FORBIDDEN_MULTI_PATTERNS) {
      if (re.test(src)) check(false, `SS3 ${rel}: ${reason}`);
    }
    for (const [re, reason] of FORBIDDEN_SINGLE_PATTERNS) {
      if (re.test(src)) check(false, `SS4 ${rel}: ${reason}`);
    }
    if (/(?:stand-select-trigger|nf-select-trigger|composer-model|composer-think)/.test(src)
      && /(?:createStandCaret|stand-select-caret)/.test(src)) {
      check(false, `SS4 ${rel}: 选择器触发器禁止使用 createStandCaret / stand-select-caret`);
    }
  }
}

if (errors.length) {
  for (const e of errors) console.error('FAIL selector-standard:', e);
  process.exitCode = 1;
} else {
  console.log('PASS selector-standard: 三类选择器标准规范在册、.stand-select-menu/.composer-model-menu 实底不透明、无自造 checkbox 多选/杂牌单选弹层');
}
