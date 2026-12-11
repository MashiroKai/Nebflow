#!/usr/bin/env node
// check-ui-kit.mjs — 统一 UI 组件库、下拉生命周期、主按钮规范与连续悬浮按钮胶囊组静态审计门禁
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(__dirname, '..');
const WEB = path.join(ROOT, 'src', 'main', 'resources', 'web');

const read = (rel) => fs.readFileSync(path.join(ROOT, rel), 'utf8');
const exists = (rel) => fs.existsSync(path.join(ROOT, rel));

const errors = [];
const warnings = [];

function assert(cond, msg) {
  if (!cond) errors.push(msg);
}

// ── 1. UI Kit 核心资产与入口 ─────────────────────────────────────────────────
assert(exists('src/main/resources/web/css/ui-kit.css'), '缺少 src/main/resources/web/css/ui-kit.css');
assert(exists('src/main/resources/web/js/uiKit.js'), '缺少 src/main/resources/web/js/uiKit.js');
assert(exists('design-language/references/frontend/ui-kit-spec.md'), '缺少 design-language/references/frontend/ui-kit-spec.md');

const indexHtml = read('src/main/resources/web/index.html');
assert(indexHtml.includes('href="css/ui-kit.css"'), 'index.html 未引入 css/ui-kit.css');

const uiKitJs = exists('src/main/resources/web/js/uiKit.js') ? read('src/main/resources/web/js/uiKit.js') : '';
for (const fn of ['createUiPanel', 'createUiButton', 'createUiPillGroup', 'createUiSelect', 'trackUiPopover', 'createUiSegmentedBar', 'bindUiSegmentedBar', 'setUiSegmentedValue']) {
  assert(uiKitJs.includes(fn), `js/uiKit.js 缺少导出 ${fn}`);
}
assert(
  uiKitJs.includes('must specify an icon') && uiKitJs.includes('must be icon-only'),
  'js/uiKit.js 必须对悬浮按钮/胶囊组强制校验纯图标（无 icon 或含可见文字时抛错）',
);

const uiKitCss = exists('src/main/resources/web/css/ui-kit.css') ? read('src/main/resources/web/css/ui-kit.css') : '';
assert(!/backdrop-filter\s*:/i.test(uiKitCss), 'css/ui-kit.css 禁止直写 backdrop-filter（材质必须单源在 css/glass.css）');
assert(/\.ui-btn-primary[\s\S]*?rgb\(var\(--sapphire\)\)/.test(uiKitCss), 'css/ui-kit.css .ui-btn-primary 必须使用 rgb(var(--sapphire))');
assert(!/--btn-ink-bg/.test(uiKitCss), 'css/ui-kit.css 禁止使用 --btn-ink-bg（白底黑字主按钮）');
assert(/\.ui-pill-btn,[\s\S]*?padding:\s*0;/.test(uiKitCss), 'css/ui-kit.css .ui-pill-btn 必须为纯图标零水平内距 (padding: 0)');
assert(/\.ui-pill-group\s*>\s*\.ui-btn-primary[\s\S]*?padding:\s*0;/.test(uiKitCss), 'css/ui-kit.css .ui-pill-group > .ui-btn-primary 必须为纯图标零水平内距 (padding: 0)');

const glassCss = read('src/main/resources/web/css/glass.css');
for (const cls of ['.ui-fab', '.ui-btn-glass', '.ui-close-btn', '.ui-pill-group', '.stand-fab-group.is-pill']) {
  assert(glassCss.includes(cls), `css/glass.css 缺少毛玻璃登记 ${cls}`);
}
assert(
  /body:not\(\.mobile-layer\)\s*:is\([\s\S]*?\.ui-panel[\s\S]*?#settings-modal[\s\S]*?\.flow-agent-modal[\s\S]*?\)\s*\{[^}]*background:\s*var\(--ds-surface\)[^}]*backdrop-filter:\s*none/s.test(glassCss),
  'css/glass.css 必须包含电脑端 (body:not(.mobile-layer)) 面板主体实底不透明规则 (var(--ds-surface) + backdrop-filter: none)',
);
assert(
  /#modal-box,[\s\S]*?\.wsp-panel\s*\{[^}]*background:\s*var\(--ds-surface\)[^}]*backdrop-filter:\s*none/s.test(glassCss),
  'css/glass.css 共享弹窗 (#modal-box ... .wsp-panel) 必须使用实底 var(--ds-surface) 且禁用 backdrop-filter',
);
assert(/\.ui-close-btn\s*\{[^}]*order:\s*-1/s.test(uiKitCss), 'css/ui-kit.css .ui-close-btn 必须设置 order: -1 以固定在窗口左上角');
const mobileLayerCss = read('src/main/resources/web/css/mobileLayer.css');
assert(/body\.mobile-layer\s+\.ui-close-btn\s*\{\s*display:\s*none;\s*\}/.test(mobileLayerCss), 'css/mobileLayer.css 必须隐藏桌面端 .ui-close-btn（手机端保持既有返回键规范）');

// ── 2. 下拉选框双 Bug 回归 + 无箭头极简胶囊 + 分级选择门禁 ──────────────────
const standSelectJs = read('src/main/resources/web/js/components/standSelect.js');
const standSelectCss = read('src/main/resources/web/css/standSelect.css');
const dropdownJs = read('src/main/resources/web/js/dropdown.js');

assert(standSelectJs.includes('export function trackPopoverPosition'), 'standSelect.js 缺少 trackPopoverPosition');
assert(standSelectJs.includes("addEventListener('scroll'") && standSelectJs.includes('capture: true'), 'standSelect.js 必须在 capture 阶段监听 scroll');
assert(standSelectJs.includes('requestAnimationFrame('), 'standSelect.js 必须使用 requestAnimationFrame 节流重定位');
assert(standSelectJs.includes('ResizeObserver'), 'standSelect.js 必须使用 ResizeObserver 监听尺寸变化');
assert(standSelectJs.includes('onEscape:'), 'standSelect.js pushLayer 必须传入 onEscape');
assert(!standSelectJs.includes('suppressReopen'), 'standSelect.js 不得残留 suppressReopen 导致点击触发器无法关闭');
assert(!/createStandCaret|stand-select-caret|chevron-down|▾|▼/.test(standSelectJs), 'standSelect.js 禁止使用下拉箭头/chevron');
assert(standSelectJs.includes('stand-select-back') && standSelectJs.includes('stand-select-group-item'), 'standSelect.js 必须原生支持分级选择（stand-select-group-item / stand-select-back）');
assert(!/\.stand-select-caret\b/.test(standSelectCss), 'css/standSelect.css 禁止声明 .stand-select-caret 箭头样式');

assert(dropdownJs.includes('trackPopoverPosition'), 'dropdown.js 必须复用 trackPopoverPosition');
assert(dropdownJs.includes('onEscape:'), 'dropdown.js pushLayer 必须传入 onEscape');
assert(!dropdownJs.includes('suppressReopen'), 'dropdown.js 不得残留 suppressReopen 导致点击触发器无法关闭');
assert(!/createStandCaret|stand-select-caret|chevron-down|▾|▼/.test(dropdownJs), 'dropdown.js 禁止在触发器中渲染下拉箭头/chevron');

// ── 3. Bot 资料卡合规门禁 ────────────────────────────────────────────────────
const botModeJs = read('src/main/resources/web/js/botMode.js');
const botModeCss = read('src/main/resources/web/css/botMode.css');

const profileStart = botModeJs.indexOf('export function openBotProfileModal');
let profileEnd = botModeJs.indexOf('const LS_BOT_LIST_KEY', profileStart);
if (profileEnd < 0 && profileStart >= 0) {
  profileEnd = botModeJs.indexOf('\nexport ', profileStart + 1);
  if (profileEnd < 0) profileEnd = botModeJs.length;
}
const profileSlice = profileStart >= 0 && profileEnd > profileStart ? botModeJs.slice(profileStart, profileEnd) : '';

assert(profileSlice.includes('createUiPillGroup('), 'botMode.js openBotProfileModal 桌面端必须使用 createUiPillGroup 包裹操作按钮');
assert(profileSlice.includes('createUiButton('), 'botMode.js openBotProfileModal 必须使用 createUiButton');
assert(
  profileSlice.includes("icon: 'x'") && profileSlice.includes("icon: 'check'"),
  'botMode.js openBotProfileModal 桌面端悬浮胶囊必须全部使用纯图标（x / check），禁止文字按钮',
);
assert(!profileSlice.includes('openEditBotModal'), 'botMode.js openBotProfileModal 不得再跳转已删除的编辑 Bot 次级面板');
assert(!profileSlice.includes('bot-btn-primary') && !profileSlice.includes('bot-btn-secondary'), 'botMode.js openBotProfileModal 不得再使用旧版 bot-btn-primary/secondary');
assert(profileSlice.includes('modelPicker.destroy()') && profileSlice.includes('projectsPicker.destroy()') && profileSlice.includes('pluginsPicker.destroy()'), 'botMode.js openBotProfileModal close() 必须销毁所有 picker');
assert(profileSlice.includes('ui-pill-btn-primary'), 'botMode.js openBotProfileModal 手机端保存按钮必须使用 ui-pill-btn-primary');

assert(!/\.bot-btn-primary\s*\{[^}]*--btn-ink-bg/s.test(botModeCss), 'css/botMode.css .bot-btn-primary 禁止使用 --btn-ink-bg（白底黑字）');
assert(/\.bot-btn-primary\s*\{[^}]*rgb\(var\(--sapphire\)\)/s.test(botModeCss), 'css/botMode.css .bot-btn-primary 必须使用 rgb(var(--sapphire))');

// ── 4. 连续悬浮/顶栏图标按钮胶囊组审计 ──────────────────────────────────────
// 4a. 胶囊组内部子按钮不得自带独立边框
assert(/\.ui-pill-btn,\s*\.ui-pill-group > \.ui-btn\s*\{[^}]*border:\s*0/s.test(uiKitCss), 'css/ui-kit.css .ui-pill-btn 必须设置 border: 0（禁止独立边框）');
assert(/\.stand-fab-pill-btn\s*\{[^}]*border:\s*0/s.test(glassCss), 'css/glass.css .stand-fab-pill-btn 必须设置 border: 0');

// 4b. 扫描 mountCornerFabs 调用：2+ 按钮的角落自动合入 .stand-fab-group.is-pill；禁止手工拼装多颗 .g2-fab 相邻兄弟
const jsFiles = [];
function walk(dir) {
  for (const ent of fs.readdirSync(dir, { withFileTypes: true })) {
    if (ent.name === 'vendor') continue;
    const full = path.join(dir, ent.name);
    if (ent.isDirectory()) walk(full);
    else if (ent.name.endsWith('.js')) jsFiles.push(full);
  }
}
walk(path.join(WEB, 'js'));

const LEGACY_ADJACENT_FLOAT_ALLOWLIST = new Set([
  'src/main/resources/web/js/viewers/shared.js', // .canvas-source-toggle + .canvas-ref-select + .canvas-find-toggle（待迁移）
]);

for (const file of jsFiles) {
  const rel = path.relative(ROOT, file).replace(/\\/g, '/');
  const src = fs.readFileSync(file, 'utf8');
  // 检查手工创建多个同级 g2-fab / ui-btn-glass 而未用 pill group
  const g2Matches = src.match(/className\s*=\s*['"][^'"]*\bg2-fab\b/g) || [];
  if (g2Matches.length >= 3 && !src.includes('mountCornerFabs') && !src.includes('createUiPillGroup') && !src.includes('stand-fab-group')) {
    if (LEGACY_ADJACENT_FLOAT_ALLOWLIST.has(rel)) {
      warnings.push(`[LEGACY-PILL] ${rel}: 存在 ${g2Matches.length} 处独立 .g2-fab 悬浮钮，待合并为 .ui-pill-group / .stand-fab-group.is-pill`);
    } else {
      errors.push(`[PILL-GROUP] ${rel}: 检测到 ${g2Matches.length} 处独立 .g2-fab 悬浮钮，未包裹在 .ui-pill-group / .stand-fab-group.is-pill 中`);
    }
  }
}

// 4c. 扫描 index.html 顶栏右侧相邻图标钮
const headerRightMatch = indexHtml.match(/<div class="header-right">([\s\S]*?)<\/div>\s*<\/header>/);
if (headerRightMatch) {
  const block = headerRightMatch[1];
  const bareBtns = (block.match(/class="[^"]*\bicon-btn\b/g) || []).length;
  if (bareBtns >= 2) {
    warnings.push(`[LEGACY-PILL] src/main/resources/web/index.html (.header-right): 存在 ${bareBtns} 个独立 .icon-btn 顶栏按钮，待后续收拢进统一毛玻璃胶囊组`);
  }
}

// 4d. 电脑端窗口/弹窗关闭钮统一审计（禁止头部残留 .ds-close-btn / .panel-btn 关闭钮）
const DESKTOP_WINDOW_CLOSE_TARGETS = [
  ['src/main/resources/web/index.html', /<button[^>]*id="(settings-modal-close|social-modal-close|secrets-modal-close|daemon-close-btn|todo-close-btn|vmo-exit|modal-close|delete-close|conflict-close|memory-modal-close|rules-modal-close)"[^>]*>/g, 11],
];
for (const [rel, re, expected] of DESKTOP_WINDOW_CLOSE_TARGETS) {
  const src = read(rel);
  const hits = new Set([...src.matchAll(re)].filter((m) => /\bui-close-btn\b/.test(m[0])).map((m) => m[1]));
  assert(hits.size === expected, `${rel} 存在未统一为 .ui-close-btn 的桌面端窗口关闭按钮（已合规 ${hits.size}/${expected}）`);
}
const FORBIDDEN_HEADER_CLOSE_RE = /class="[^"]*\b(settings-modal-close|social-modal-close|secrets-modal-close|search-modal-close|daemon-close-btn|todo-close-btn|usage-close|mp-close|fm-modal-close|bgt-close|fleet-close|flow-viewer-close|flow-agent-close|fm-panel-close|fm-detail-close|document-term-close|delegate-archive-drawer-close|settings-profile-close|daemon-config-close)\b[^"]*\b(ds-close-btn|panel-btn)\b/;
for (const file of jsFiles) {
  const rel = path.relative(ROOT, file).replace(/\\/g, '/');
  const src = fs.readFileSync(file, 'utf8');
  if (FORBIDDEN_HEADER_CLOSE_RE.test(src)) {
    errors.push(`[CLOSE-BTN] ${rel}: 检测到窗口/弹窗关闭按钮仍使用旧版 .ds-close-btn / .panel-btn，必须统一为 .ui-close-btn.nf-glass`);
  }
}
if (FORBIDDEN_HEADER_CLOSE_RE.test(indexHtml)) {
  errors.push('[CLOSE-BTN] src/main/resources/web/index.html: 检测到窗口/弹窗关闭按钮仍使用旧版 .ds-close-btn / .panel-btn');
}

// ── 5. 输出全站面板合规盘点表 ────────────────────────────────────────────────
const inventory = [
  ['Bot 资料卡 (桌面 + 手机)', 'src/main/resources/web/js/botMode.js', 'COMPLIANT', 'ui-panel-fab-bar + createUiPillGroup + ui-btn-primary + createStandSelect'],
  ['Bot 顶栏胶囊 (桌面 + 手机)', 'index.html / js/mobile/chatChrome.js', 'COMPLIANT', '.bot-topbar-pill 统一毛玻璃胶囊包裹 3 颗图标钮'],
  ['角落多钮工厂 (mountCornerFabs)', 'src/main/resources/web/js/mobile/panelHeader.js', 'COMPLIANT', '2-3 颗自动合入 .stand-fab-group.is-pill'],
  ['画布左下角悬浮钮群', 'src/main/resources/web/js/viewers/shared.js', 'LEGACY', '3 颗独立 48px 圆钮，待合并为 .ui-pill-group'],
  ['桌面主顶栏右侧按钮群', 'src/main/resources/web/index.html (.header-right)', 'LEGACY', '多个独立 .icon-btn，待收拢为统一毛玻璃胶囊'],
  ['传统模态底栏 (settings/memory/rules/cfg)', 'js/modal.js / js/modelPanel.js 等', 'LEGACY', '待逐批迁入 createUiPanel + createUiPillGroup + ui-btn-primary'],
];

console.log('=== UI Kit 合规盘点表 ===');
for (const [name, loc, status, note] of inventory) {
  console.log(`  [${status}] ${name} (${loc}) — ${note}`);
}

if (warnings.length) {
  console.log('\n=== 遗留待迁移告警 (Legacy Inventory) ===');
  for (const w of warnings) console.log('  WARN:', w);
}

if (errors.length) {
  console.error('\n=== UI Kit 门禁阻断错误 (FAIL) ===');
  for (const e of errors) console.error('  FAIL:', e);
  process.exit(1);
}

console.log('\n[check-ui-kit] PASS (0 violations)');
