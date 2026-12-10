#!/usr/bin/env node
// check-select-unify.mjs — 全站唯一选择框设计样式与组件单源门禁
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { join, resolve, relative } from 'node:path';

const ROOT = resolve(import.meta.dirname, '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
const read = (p) => readFileSync(resolve(ROOT, p), 'utf8');

const errors = [];
const check = (cond, msg) => { if (!cond) errors.push(msg); };

// 1. 单源组件与样式文件在场
const standSelectJsPath = 'src/main/resources/web/js/components/standSelect.js';
const standSelectCssPath = 'src/main/resources/web/css/standSelect.css';
check(existsSync(resolve(ROOT, standSelectJsPath)), `S1 缺少统一选择框组件 ${standSelectJsPath}`);
check(existsSync(resolve(ROOT, standSelectCssPath)), `S1 缺少统一选择框样式 ${standSelectCssPath}`);

if (existsSync(resolve(ROOT, standSelectJsPath))) {
  const js = read(standSelectJsPath);
  for (const fn of ['createStandSelect', 'createStandMenuRow', 'placeStandPopover', 'trackPopoverPosition']) {
    check(js.includes(`export function ${fn}`), `S1 ${standSelectJsPath} 必须导出 ${fn}`);
  }
}

const indexHtml = read('src/main/resources/web/index.html');
check(indexHtml.includes('href="css/standSelect.css"'), 'S1 index.html 必须引入 css/standSelect.css');

const glassCss = read('src/main/resources/web/css/glass.css');
check(/\.stand-select-menu[\s\S]{0,60}\.composer-model-menu/.test(glassCss) || /\.composer-model-menu[\s\S]{0,60}\.stand-select-menu/.test(glassCss),
  'S1 css/glass.css 必须将 .stand-select-menu 与 .composer-model-menu 登记在同一毛玻璃浮层块');

// 2. 禁止在业务 CSS 中私自造第二套 .stand-select-* 触发器/菜单样式
const cssDir = join(WEB, 'css');
for (const name of readdirSync(cssDir)) {
  if (!name.endsWith('.css')) continue;
  if (name === 'standSelect.css' || name === 'glass.css') continue;
  const src = readFileSync(join(cssDir, name), 'utf8');
  if (/\.stand-select-(?:trigger|menu|item)\b/.test(src)) {
    check(false, `S2 css/${name} 不得私自声明 .stand-select-* 样式（单源在 css/standSelect.css）`);
  }
}

const stripComments = (src, isHtml) => isHtml
  ? src.replace(/<!--[\s\S]*?-->/g, '')
  : src.replace(/\/\*[\s\S]*?\*\//g, '').replace(/\/\/.*$/gm, '');

// 3. dropdown.js 必须走 stand-select-trigger / stand-select-menu，不得回退到旧样式
const dropdownJs = stripComments(read('src/main/resources/web/js/dropdown.js'), false);
check(dropdownJs.includes('stand-select-trigger') && dropdownJs.includes('stand-select-menu'),
  'S3 js/dropdown.js 必须使用 stand-select-trigger 与 stand-select-menu');
check(!dropdownJs.includes('nf-field--select') && !dropdownJs.includes('fm-context-menu'),
  'S3 js/dropdown.js 不得保留旧版 nf-field--select / fm-context-menu 类名');

const mainJs = read('src/main/resources/web/js/main.js');
check((mainJs.match(/startSelectEnhancer\(\)/g) || []).length === 1,
  'S3 js/main.js 必须单点启动 startSelectEnhancer()');

// 4. Bot 弹窗插件/项目选择必须使用 createStandSelect
const botModeJs = read('src/main/resources/web/js/botMode.js');
check(botModeJs.includes('createStandSelect('), 'S4 js/botMode.js 必须使用 createStandSelect 统一选择器');

// 5. 扫描全仓 web/ 下的原生 <select> / createElement('select')（排除 vendor/）
// 所有单选 <select> 由 main.js 的 startSelectEnhancer() 自动收编为 .stand-select-trigger；
// 冻结清单外不得新增裸 <select>，且禁止出现 multiple / size>1 的未收编原生列表框。
const FROZEN_NATIVE_SELECT_FILES = new Set([
  'js/bgAgentPopup.js',
  'js/botMode.js',
  'js/chat.js',
  'js/daemonPanel.js',
  'js/fleetUpdate.js',
  'js/gitVizView.js',
  'js/llmFailureCard.js',
  'js/mcpCard.js',
  'js/modelPanel.js',
  'js/orbSettingsUI.js',
  'js/sidebar.js',
  'js/sidebar/providersUi.js',
  'js/sidebar/webSearchSettings.js',
  'js/socialPanel.js',
  'js/termSearch.js',
  'js/updateCheck.js',
  'js/usageDashboard.js',
]);

function walkWeb(dir, out = []) {
  for (const name of readdirSync(dir)) {
    if (name === 'vendor') continue;
    const full = join(dir, name);
    if (statSync(full).isDirectory()) walkWeb(full, out);
    else if (name.endsWith('.js') || name.endsWith('.html')) out.push(full);
  }
  return out;
}

const selectPattern = /<select\b|createElement\(\s*['"]select['"]\s*\)/;
const unenhancedPattern = /<select\b[^>]*\b(?:multiple|size\s*=\s*['"]?[2-9])/i;

for (const file of walkWeb(WEB)) {
  const rel = relative(WEB, file).replace(/\\/g, '/');
  if (rel === 'js/dropdown.js') continue;
  const raw = readFileSync(file, 'utf8');
  const src = stripComments(raw, file.endsWith('.html'));
  if (unenhancedPattern.test(src)) {
    check(false, `S5 ${rel} 含 multiple 或 size>1 的原生 <select>（会绕过 startSelectEnhancer，请改用 createStandSelect）`);
  }
  if (selectPattern.test(src) && !FROZEN_NATIVE_SELECT_FILES.has(rel)) {
    check(false, `S5 ${rel} 新增了未登记的原生 <select>（请直接使用 createStandSelect，或确认需走自动收编后登记）`);
  }
}

// 6. 无箭头极简胶囊 + 分级选择硬门禁（2026-12-08 作者令，对应 ui-kit-spec §1.4 & stand-dev 规范）
const standSelectJsClean = stripComments(read(standSelectJsPath), false);
const standSelectCssClean = stripComments(read(standSelectCssPath), false);
check(
  !/createStandCaret|stand-select-caret|chevron-down|▾|▼/.test(standSelectJsClean),
  `S6 ${standSelectJsPath} 禁止在统一选择框触发器中使用下拉箭头（createStandCaret / stand-select-caret / chevron / ▾ / ▼）`,
);
check(
  standSelectJsClean.includes('stand-select-back') && standSelectJsClean.includes('stand-select-group-item') && standSelectJsClean.includes('stand-select-prefix'),
  `S6 ${standSelectJsPath} 必须原生支持分级选择（stand-select-group-item / stand-select-back）与极简前缀（stand-select-prefix）`,
);
check(
  !/\.stand-select-caret\b/.test(standSelectCssClean) && /\.stand-select-trigger\s*\{[^}]*border-radius:\s*var\(--ds-radius-pill\)/s.test(standSelectCssClean),
  `S6 ${standSelectCssPath} 禁止声明 .stand-select-caret，且 .stand-select-trigger 必须使用全圆角胶囊 var(--ds-radius-pill)`,
);
check(
  !/createStandCaret|stand-select-caret|chevron-down|▾|▼/.test(dropdownJs),
  'S6 js/dropdown.js 禁止在原生 select 触发器中渲染下拉箭头（createStandCaret / stand-select-caret / chevron / ▾ / ▼）',
);

for (const file of walkWeb(WEB)) {
  if (!file.endsWith('.js')) continue;
  const rel = relative(WEB, file).replace(/\\/g, '/');
  const src = stripComments(readFileSync(file, 'utf8'), false);
  if (/(?:stand-select-trigger|nf-select-trigger)/.test(src) && /(?:createStandCaret|stand-select-caret|chevron-down|▾|▼)/.test(src)) {
    check(false, `S6 ${rel} 禁止在 select trigger 中渲染下拉箭头/chevron`);
  }
}

if (errors.length) {
  for (const e of errors) console.error('FAIL select-unify:', e);
  process.exitCode = 1;
} else {
  console.log(`PASS select-unify: 唯一选择框组件(standSelect.js/css)无箭头极简胶囊+分级选择、glass.css同源、dropdown.js统一(${FROZEN_NATIVE_SELECT_FILES.size}处自动收编)、botMode已统一、0新裸select`);
}
