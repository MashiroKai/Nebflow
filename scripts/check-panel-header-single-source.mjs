#!/usr/bin/env node
// check-panel-header-single-source.mjs — 手机面板顶栏单源闸（本批 2026-11-30）。
//
// 背景（作者反馈 2026-11-30 23:02，IMG_2117）：收藏页顶栏是自建的 `.cfp-bar`
// （朴素 ‹ + 居中标题），与其它详情页的标准顶栏（悬浮胶囊：左 48 圆返回键 +
// 居中玻璃胶囊页名 + 右动作槽；作者 23:47 指定标准参照 = 个人主页）明显不一致
// ——「各页各画一套顶栏」再次发生，且没有任何检查拦得住。本闸把「顶栏只许一处
// 实现」钉成机械判据（写法参照 check-input-surface.mjs 的单源三段式）：
//
//   I1 DOM 构造单源：`mobile-page-header` / `mobile-back-btn` /
//      `mobile-panel-capsule` / `mobile-panel-actions` 四个类名的 **DOM 构造
//      字面量**（className / class 赋值）只许出现在单源模块
//      `js/mobile/panelHeader.js`（buildPanelPageHeader 工厂）；
//   I2 消费必须经工厂：收藏页（canvasFavoritesPage.js）必须 import
//      `buildPanelPageHeader` 并用它挂顶栏；页面顶栏自建件 cfp-back /
//      cfp-title / cfp-bar / cfp-actions 字面量必须退役（桌面侧栏头走
//      panel-header / panel-title 共享族，不在本条范围）；
//   I3 CSS 退役：css/canvasFavorites.css 不得再定义 .cfp-bar / .cfp-back /
//      .cfp-title / .cfp-actions 规则（删样式，不是把 CSS 抄成一样）。
//
// 已知边界：类名出现在**注释**里不算构造（扫描前剥注释）；CSS 侧样式这些类的
// 文件（mobileLayer.css / design-system.css）不受限——单源管的是「DOM 怎么长
// 出来」，不是「样式写在哪」。
//
// 用法：node scripts/check-panel-header-single-source.mjs [--json] [--root=<dir>]
// 退出码：0 = 绿；1 = 红；2 = 环境错误。
import { readFileSync, readdirSync, existsSync, statSync } from 'node:fs';
import { join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

export const ROOT = (() => {
  const override = (process.argv.slice(2).find((a) => a.startsWith('--root=')) || '').slice(7);
  return override ? resolve(override) : fileURLToPath(new URL('..', import.meta.url));
})();

const JS_DIR = join(ROOT, 'src', 'main', 'resources', 'web', 'js');
const CSS_DIR = join(ROOT, 'src', 'main', 'resources', 'web', 'css');
/** 顶栏 DOM 构造唯一落点。 */
export const SINGLE_SOURCE = 'mobile/panelHeader.js';
/** 消费方必须经工厂挂顶栏的页面模块。 */
export const CONSUMERS = ['canvasFavoritesPage.js'];
/** 页面顶栏自建件（已退役字面量）。 */
export const RETIRED_CHROME = ['cfp-back', 'cfp-title', 'cfp-bar', 'cfp-actions'];
const HEADER_CLASSES = ['mobile-page-header', 'mobile-back-btn', 'mobile-panel-capsule', 'mobile-panel-actions'];

/** 具名豁免（新增 = 作者裁定逐条登记，同 check-page-back-tokens 的 allow 纪律）：
 *  这些面复用顶栏**几何类**但不是页面壳顶栏（弹层自己的返回键）。 */
export const EXEMPT_CONSTRUCTION = {
  'mobile/popSheet.js': 'mfs-back — 弹层（sheet）返回键复用 mobile-back-btn 几何，非页面壳顶栏',
};

const stripComments = (src) => src
  .replace(/\/\*[\s\S]*?\*\//g, (m) => m.replace(/[^\n]/g, ' '))
  .replace(/^\s*\/\/.*$/gm, (m) => m.replace(/[^\n]/g, ' '));

function jsFiles(dir) {
  if (!existsSync(dir)) return [];
  return readdirSync(dir, { withFileTypes: true }).flatMap((e) => {
    const p = join(dir, e.name);
    if (e.isDirectory()) return jsFiles(p);
    return e.name.endsWith('.js') ? [p] : [];
  });
}

/** I1：返回 [{file, cls}]——单源模块之外、**赋值形态**构造顶栏类名的位置。
 *  只认 className 赋值 / classList.add / 模板串 class 属性；querySelector 等
 *  只读用法不算构造（如 modelRulesPanel.js 定位既有顶栏）。 */
export function domConstructionViolations(files) {
  const out = [];
  for (const f of files) {
    const rel = relative(JS_DIR, f).split('\\').join('/');
    if (rel === SINGLE_SOURCE) continue;
    if (EXEMPT_CONSTRUCTION[rel]) continue;
    const src = stripComments(readFileSync(f, 'utf8'));
    for (const cls of HEADER_CLASSES) {
      const constructed =
        new RegExp(`\\.className\\s*=[^;\\n]*['"\`][^'"\`]*\\b${cls}\\b`).test(src) ||
        new RegExp(`classList\\.add\\([^)\\n]*\\b${cls}\\b`).test(src) ||
        new RegExp(`class=\\\\?"[^"\\n]*\\b${cls}\\b`).test(src);
      if (constructed) out.push({ file: rel, cls });
    }
  }
  return out;
}

function main() {
  const json = process.argv.includes('--json');
  const problems = [];
  const singlePath = join(JS_DIR, ...SINGLE_SOURCE.split('/'));
  if (!existsSync(singlePath)) {
    problems.push(`I1 单源模块缺失 js/${SINGLE_SOURCE}（顶栏 DOM 构造无唯一落点）`);
  } else {
    const src = readFileSync(singlePath, 'utf8');
    if (!/export\s+function\s+buildPanelPageHeader/.test(src)) {
      problems.push(`I1 js/${SINGLE_SOURCE} 未导出 buildPanelPageHeader 工厂`);
    }
  }

  const files = jsFiles(JS_DIR);
  for (const v of domConstructionViolations(files)) {
    problems.push(`I1 js/${v.file} 在单源之外构造顶栏类名 ${v.cls}`);
  }

  const favRel = CONSUMERS[0];
  const favFile = files.find((f) => relative(JS_DIR, f).split('\\').join('/') === favRel);
  if (!favFile) {
    problems.push(`I2 消费方 js/${favRel} 缺失`);
  } else {
    const src = stripComments(readFileSync(favFile, 'utf8'));
    if (!new RegExp(`import\\s*\\{[^}]*buildPanelPageHeader[^}]*\\}\\s*from`).test(src) && !/buildPanelPageHeader\s*\(/.test(src)) {
      problems.push(`I2 js/${favRel} 未经由 buildPanelPageHeader 挂顶栏`);
    }
    for (const cls of RETIRED_CHROME) {
      if (new RegExp(`['"\`][^'"\`]*\\b${cls}\\b`).test(src)) {
        problems.push(`I2 js/${favRel} 仍在构造已退役的页面顶栏件 ${cls}`);
      }
    }
  }

  const favCss = join(CSS_DIR, 'canvasFavorites.css');
  if (existsSync(favCss) && statSync(favCss).isFile()) {
    const css = stripComments(readFileSync(favCss, 'utf8'));
    for (const m of css.matchAll(/([^{}]+)\{([^{}]*)\}/g)) {
      const sel = m[1].trim();
      for (const cls of RETIRED_CHROME) {
        if (new RegExp(`\\.${cls}\\b`).test(sel)) problems.push(`I3 css/canvasFavorites.css 仍定义已退役顶栏样式 .${cls}（选择器 ${sel.slice(0, 80)}）`);
      }
    }
  }

  if (json) { console.log(JSON.stringify({ problems }, null, 2)); }
  if (problems.length) {
    console.error(`panel-header-single-source: ${problems.length} violation(s)（顶栏 DOM 构造单源 = js/${SINGLE_SOURCE}）:`);
    for (const p of problems) console.error(`  ${p}`);
    process.exit(1);
  }
  console.log(`panel-header-single-source: PASS — 顶栏 DOM 单源 js/${SINGLE_SOURCE}，消费方经工厂挂载`);
}

if (process.argv[1] === fileURLToPath(import.meta.url)) main();
