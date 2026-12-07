#!/usr/bin/env node
// check-mobile-top-chrome.mjs — 手机端顶部悬浮件单源登记闸（mobile-chrome-spec.md §3）。
//
// 判据（单源正文 = design-language/references/frontend/mobile-chrome-spec.md §3.2）：
//   R1 全量登记：代码里所有手机页面（navController.js PAGES + SETTINGS_SUB）与所有
//      mobileSheetBack 消费模块、以及顶栏自建锚点模块，必须在 §3.2 登记表中具名登记；
//      漏登记 = 红。
//   R2 共享族与令牌在场：登记表引用的共享类（.mobile-page-header / .mobile-back-btn /
//      .mobile-panel-capsule / .mobile-panel-actions / .g2-fab / .nf-glass）与核心令牌
//      （--mchrome-top / --band-d / --band-icon / --ds-radius-pill）必须在 CSS 中存在。
//   R3 单源与禁形（--strict-migration 模式下强制拦截未统一的旧形态）：
//      - 禁止 .mobile-page-header 在 mobileLayer.css 中使用实底横条（position: relative + background）；
//      - 禁止 .bgagent-mobile-title 使用 nowrap + ellipsis 截断；
//      - lightbox 关闭/收藏钮必须接入 .g2-fab；
//      - friendGroups.js 建群弹窗必须接入共享标题胶囊 .mobile-panel-capsule。
//
// 用法：node scripts/check-mobile-top-chrome.mjs [--json] [--root=<dir>] [--strict-migration]
// 退出码：0 = 绿；1 = 红；2 = 环境错误。
import { readFileSync, readdirSync, existsSync } from 'node:fs';
import { join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { resolveDesignSpec, specMissingMessage } from './lib/design-spec-source.mjs';

const ROOT_OVERRIDE = (process.argv.slice(2).find((a) => a.startsWith('--root=')) || '').slice(7);
const ROOT = ROOT_OVERRIDE ? resolve(ROOT_OVERRIDE) : fileURLToPath(new URL('..', import.meta.url));
const JSON_OUT = process.argv.includes('--json');
const STRICT_MIGRATION = process.argv.includes('--strict-migration');

const SPEC_FILE = resolveDesignSpec('references/frontend/mobile-chrome-spec.md', process.argv.slice(2));
if (!SPEC_FILE) {
  console.error(`mobile-top-chrome: ${specMissingMessage('references/frontend/mobile-chrome-spec.md')}`);
  process.exit(2);
}

const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
const JS_DIR = join(WEB, 'js');
const CSS_DIR = join(WEB, 'css');

const stripComments = (src) => src
  .replace(/\/\*[\s\S]*?\*\//g, (m) => m.replace(/[^\n]/g, ' '))
  .replace(/(^|[^:])\/\/[^\n]*/g, (m, p1) => p1 + ' '.repeat(m.length - p1.length));

function walkFiles(dir, ext) {
  if (!existsSync(dir)) return [];
  return readdirSync(dir, { withFileTypes: true }).flatMap((e) => {
    const p = join(dir, e.name);
    if (e.isDirectory()) return walkFiles(p, ext);
    return e.name.endsWith(ext) ? [p] : [];
  });
}

function parseRegistry(specText) {
  const secMatch = specText.match(/### 3\.2[\s\S]*?\n([\s\S]*?)(?:\n### |\n## |$)/);
  if (!secMatch) return [];
  const rows = [];
  for (const line of secMatch[1].split('\n')) {
    const trimmed = line.trim();
    if (!trimmed.startsWith('|')) continue;
    const cols = trimmed.split('|').slice(1, -1).map((c) => c.trim());
    if (cols.length < 5) continue;
    if (/^[-:\s]+$/.test(cols[0]) || cols[0] === '编号') continue;
    rows.push({
      no: cols[0],
      panel: cols[1],
      family: cols[2],
      anchor: cols[3],
      rule: cols[4],
      raw: trimmed,
    });
  }
  return rows;
}

function main() {
  const problems = [];
  const specText = readFileSync(SPEC_FILE, 'utf8');
  const registry = parseRegistry(specText);
  if (registry.length === 0) {
    problems.push('R1 mobile-chrome-spec.md §3.2 登记表为空或格式不可解析');
  }
  const registryBlob = registry.map((r) => r.raw).join('\n');

  // R1a: navController.js PAGES + settingsSub.js SETTINGS_SUB 必须全量登记
  const navPath = join(JS_DIR, 'mobile', 'navController.js');
  const subPath = join(JS_DIR, 'mobile', 'settingsSub.js');
  if (existsSync(navPath)) {
    const navSrc = stripComments(readFileSync(navPath, 'utf8'));
    const pagesBlock = navSrc.match(/export const PAGES = \[([\s\S]*?)\];/);
    if (pagesBlock) {
      const ids = [...pagesBlock[1].matchAll(/\{\s*id:\s*'([^']+)'/g)].map((m) => m[1]);
      for (const id of ids) {
        if (!registryBlob.includes(`\`${id}\``) && !registryBlob.includes(`(${id})`)) {
          problems.push(`R1 手机页面 '${id}' (navController.js PAGES) 未在 §3.2 登记表中登记`);
        }
      }
    }
  }
  if (existsSync(subPath)) {
    const subSrc = stripComments(readFileSync(subPath, 'utf8'));
    const subIds = [...subSrc.matchAll(/\{\s*id:\s*'([^']+)'/g)].map((m) => m[1]);
    for (const id of subIds) {
      if (!registryBlob.includes(`\`${id}\``)) {
        problems.push(`R1 设置子页 '${id}' (settingsSub.js) 未在 §3.2 登记表中登记`);
      }
    }
  }

  // R1b: 所有调用 mobileSheetBack 的模块必须在 §3.2 中登记
  const jsFiles = walkFiles(JS_DIR, '.js');
  const sheetUsers = [];
  for (const f of jsFiles) {
    const rel = relative(JS_DIR, f).split('\\').join('/');
    if (rel === 'mobile/popSheet.js') continue;
    const src = stripComments(readFileSync(f, 'utf8'));
    if (/\bmobileSheetBack\s*\(/.test(src)) {
      sheetUsers.push(rel);
    }
  }
  if (sheetUsers.length > 0 && !registryBlob.includes('mobileSheetBack')) {
    problems.push(`R1 popSheet/mobileSheetBack 弹层族未在 §3.2 登记`);
  }
  for (const rel of sheetUsers) {
    if (!registryBlob.includes(rel)) {
      problems.push(`R1 mobileSheetBack 消费模块 '${rel}' 未在 §3.2 登记表中具名登记`);
    }
  }
  const requiredAnchors = [
    'canvasFavoritesPage.js',
    'sessionHead.js',
    'chatChrome.js',
    'todoAppleFace.js',
    'todoFace.js',
    'lightbox.js',
    'bgAgentMobileChrome.js',
    'settingsIdentity.js',
    'profileFace.js',
    'friendGroups.js',
    'gitVizView.js',
    'notificationBanner.js',
  ];
  for (const mod of requiredAnchors) {
    if (!registryBlob.includes(mod)) {
      problems.push(`R1 关键顶栏模块 '${mod}' 未在 §3.2 登记表中登记`);
    }
  }

  // R2: 共享类与核心令牌在 CSS 中存在
  const cssFiles = walkFiles(CSS_DIR, '.css');
  const allCss = cssFiles.map((f) => stripComments(readFileSync(f, 'utf8'))).join('\n');
  const requiredClasses = [
    '.mobile-page-header',
    '.mobile-back-btn',
    '.mobile-panel-capsule',
    '.mobile-panel-actions',
    '.mobile-subpage',
    '.mobile-subpage-scroll',
    '.mobile-subpage-seg',
    '.stand-fab-group.is-pill',
    '.g2-fab',
    '.nf-glass',
  ];
  for (const cls of requiredClasses) {
    if (!allCss.includes(cls)) {
      problems.push(`R2 共享类 ${cls} 在 CSS 中缺失`);
    }
  }
  const requiredTokens = ['--mchrome-top:', '--mchrome-clear-seg:', '--band-d:', '--band-icon:', '--ds-radius-pill:'];
  for (const tok of requiredTokens) {
    if (!allCss.includes(tok)) {
      problems.push(`R2 核心令牌 ${tok} 在 CSS 中缺失`);
    }
  }

  // R4: §4 统一次级面板、通顶无截断与二级切换悬浮胶囊检查
  const panelHeaderPath = join(JS_DIR, 'mobile', 'panelHeader.js');
  if (existsSync(panelHeaderPath)) {
    const phSrc = stripComments(readFileSync(panelHeaderPath, 'utf8'));
    if (!/export\s+function\s+mountCornerFabs\b/.test(phSrc)) {
      problems.push('R4 js/mobile/panelHeader.js 缺失 mountCornerFabs 四角悬浮挂载器');
    }
  }
  const favCssPath = join(CSS_DIR, 'canvasFavorites.css');
  if (existsSync(favCssPath)) {
    const favCss = stripComments(readFileSync(favCssPath, 'utf8'));
    if (!/body\.mobile-layer\s+#canvas-fav-page\s+\.cfp-tabs\s*\{[^}]*position:\s*absolute/s.test(favCss)) {
      problems.push('R4 css/canvasFavorites.css 手机端 .cfp-tabs 未设为 position: absolute 悬浮胶囊（会截断下方列表）');
    }
    if (!/body\.mobile-layer\s+#canvas-fav-page\s+\.cfp-body\s*\{[^}]*padding-top:[^}]*--mchrome-clear-seg/s.test(favCss)) {
      problems.push('R4 css/canvasFavorites.css 手机端 .cfp-body 未使用 --mchrome-clear-seg 留出通顶滚动净空');
    }
  }
  const todoV2Path = join(CSS_DIR, 'todo-v2.css');
  if (existsSync(todoV2Path)) {
    const tv2Css = stripComments(readFileSync(todoV2Path, 'utf8'));
    if (!/body\.mobile-layer\s+\.v2-auto-shell\.is-mobile\s+\.v2-seg-wrap\s*\{[^}]*position:\s*absolute/s.test(tv2Css)) {
      problems.push('R4 css/todo-v2.css 手机端 .v2-seg-wrap 未设为 position: absolute 悬浮胶囊');
    }
    if (!/body\.mobile-layer\s+\.v2-auto-shell\.is-mobile\s+\.v2-auto-scroll\s*\{[^}]*padding-top:[^}]*--mchrome-clear-seg/s.test(tv2Css)) {
      problems.push('R4 css/todo-v2.css 手机端 .v2-auto-scroll 未使用 --mchrome-clear-seg 留出通顶滚动净空');
    }
  }
  const botModePath = join(JS_DIR, 'botMode.js');
  if (existsSync(botModePath)) {
    const bmSrc = stripComments(readFileSync(botModePath, 'utf8'));
    if (!/\bmobile-subpage\b/.test(bmSrc) || !/\bmountCornerFabs\b/.test(bmSrc)) {
      problems.push('R4 js/botMode.js 手机端 Bot 资料/编辑弹窗未接入 .mobile-subpage 与 mountCornerFabs');
    }
  }

  // R3: 迁移完成态检查
  const mobileLayerPath = join(CSS_DIR, 'mobileLayer.css');
  const mobileLayerCss = existsSync(mobileLayerPath) ? stripComments(readFileSync(mobileLayerPath, 'utf8')) : '';
  if (STRICT_MIGRATION) {
    if (/\[data-page="settings"\]\s*>\s*\.mobile-page-header\s*\{[^}]*position:\s*relative/s.test(mobileLayerCss)) {
      problems.push('R3 [data-page="settings"] > .mobile-page-header 仍为 position: relative 实底横条，未统一为零高悬浮带');
    }
    if (/\.bgagent-mobile-title\s*\{[^}]*text-overflow:\s*ellipsis/s.test(mobileLayerCss)) {
      problems.push('R3 .bgagent-mobile-title 仍声明 text-overflow: ellipsis');
    }
    if (/:is\(\.mh-idhead-name,\s*\.mh-idhead\s*>\s*#session-name\)\s*\{[^}]*text-overflow:\s*ellipsis/s.test(mobileLayerCss)) {
      problems.push('R3 .mh-idhead-name 仍声明 text-overflow: ellipsis');
    }
    const lbPath = join(JS_DIR, 'lightbox.js');
    if (existsSync(lbPath)) {
      const lbSrc = stripComments(readFileSync(lbPath, 'utf8'));
      if (!/\bg2-fab\b/.test(lbSrc)) {
        problems.push('R3 js/lightbox.js 的 .nf-lightbox-close 未接入共享 .g2-fab 族');
      }
    }
    const fgPath = join(JS_DIR, 'friendGroups.js');
    if (existsSync(fgPath)) {
      const fgSrc = stripComments(readFileSync(fgPath, 'utf8'));
      if (/fm-pick-header/.test(fgSrc) && !/\bbuildPanelPageHeader\b/.test(fgSrc)) {
        problems.push('R3 js/friendGroups.js 建群弹窗仍使用私有 .fm-pick-header，未接入共享标题胶囊');
      }
    }
  }

  if (JSON_OUT) {
    console.log(JSON.stringify({ registryCount: registry.length, sheetUsers, problems }, null, 2));
  }
  if (problems.length) {
    console.error(`mobile-top-chrome: ${problems.length} violation(s):`);
    for (const p of problems) console.error(`  ${p}`);
    process.exit(1);
  }
  console.log(`mobile-top-chrome: PASS — §3.2 登记 ${registry.length} 项，全量覆盖 ${sheetUsers.length} 个 popSheet 模块`);
}

main();
