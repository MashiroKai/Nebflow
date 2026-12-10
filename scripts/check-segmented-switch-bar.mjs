#!/usr/bin/env node
// check-segmented-switch-bar.mjs — 标准横向分段切换条静态门禁
// 守卫 segmented-switch-bar-spec.md：
// 1. 规范正文、css/ui-kit.css（.ui-seg-bar / .ui-seg-tab）、js/uiKit.js（createUiSegmentedBar 等）单源完整；
// 2. 已迁移业务模块必须使用标准组件或标准类，不得回退私造平行切换条；
// 3. 已退役的平行分段样式（.spm-tabs/.bot-create-avatar-tabs/.ud-sranges/.ud-hdims/.cq-tabs/.cq-ev-tabs）
//    不得在业务 CSS 中回潮定义。
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const DEFAULT_ROOT = path.resolve(__dirname, '..');

/**
 * @param {string} [root]
 * @returns {{ ok: boolean, violations: string[], checkedCount: number }}
 */
export function runSegmentedSwitchBarAudit(root = DEFAULT_ROOT) {
  const violations = [];
  let checkedCount = 0;

  const read = (rel) => {
    const p = path.join(root, rel);
    checkedCount += 1;
    return fs.existsSync(p) ? fs.readFileSync(p, 'utf8') : null;
  };

  const spec = read('design-language/references/frontend/segmented-switch-bar-spec.md');
  if (!spec) violations.push('缺少规范文档 design-language/references/frontend/segmented-switch-bar-spec.md');

  const uiKitCss = read('src/main/resources/web/css/ui-kit.css');
  if (!uiKitCss) {
    violations.push('缺少 src/main/resources/web/css/ui-kit.css');
  } else {
    for (const token of ['.ui-seg-bar', '.ui-seg-bar--inline', '.ui-seg-bar--compact', '.ui-seg-tab', '--ctl-neutral-bg', '--ctl-primary-bg', 'overflow-wrap: anywhere']) {
      if (!uiKitCss.includes(token)) violations.push(`css/ui-kit.css 缺少标准分段切换条定义: ${token}`);
    }
  }

  const uiKitJs = read('src/main/resources/web/js/uiKit.js');
  if (!uiKitJs) {
    violations.push('缺少 src/main/resources/web/js/uiKit.js');
  } else {
    for (const fn of ['createUiSegmentedBar', 'bindUiSegmentedBar', 'setUiSegmentedValue']) {
      if (!uiKitJs.includes(`export function ${fn}`)) violations.push(`js/uiKit.js 缺少导出 ${fn}`);
    }
  }

  // 已迁移 JS 模块必须接入标准组件
  const jsMigrations = [
    ['src/main/resources/web/js/sidebar/providerPanel.js', ['createUiSegmentedBar', 'bindUiSegmentedBar']],
    ['src/main/resources/web/js/userMemoryEntry.js', ['createUiSegmentedBar', 'setUiSegmentedValue']],
    ['src/main/resources/web/js/botMode.js', ['createUiSegmentedBar', 'setUiSegmentedValue']],
    ['src/main/resources/web/js/usageDashboard.js', ['createUiSegmentedBar']],
    ['src/main/resources/web/js/changeQueuePanel.js', ['bindUiSegmentedBar', 'ui-seg-bar', 'ui-seg-tab']],
  ];
  for (const [rel, required] of jsMigrations) {
    const src = read(rel);
    if (!src) {
      violations.push(`缺少已迁移模块 ${rel}`);
      continue;
    }
    for (const sym of required) {
      if (!src.includes(sym)) violations.push(`${rel} 未接入标准分段切换条 (${sym})`);
    }
  }

  // 已退役私造样式不得回潮
  const retiredCssRules = [
    ['src/main/resources/web/css/botMode.css', [/^\.spm-tabs\s*\{/m, /^\.spm-tab\s*\{/m, /^\.bot-create-avatar-tabs\s*\{/m, /^\.bot-create-avatar-tab\s*\{/m]],
    ['src/main/resources/web/css/usage.css', [/^\.ud-sranges\s*\{/m, /^\.ud-srange\s*\{/m, /^\.ud-hdims\s*\{/m, /^\.ud-hdim\s*\{/m, /^\.ud-colormode,\s*\.ud-drill-dims\s*\{/m]],
    ['src/main/resources/web/css/changeQueuePanel.css', [/^\.cq-tabs\s*\{/m, /^\.cq-ev-tabs\s*\{/m]],
  ];
  for (const [rel, patterns] of retiredCssRules) {
    const css = read(rel);
    if (!css) continue;
    for (const re of patterns) {
      if (re.test(css)) violations.push(`${rel} 禁止回潮已退役的平行分段样式 (${re.source})`);
    }
  }

  return { ok: violations.length === 0, violations, checkedCount };
}

if (path.resolve(process.argv[1] || '') === fileURLToPath(import.meta.url)) {
  const res = runSegmentedSwitchBarAudit(DEFAULT_ROOT);
  if (!res.ok) {
    console.error(`[check-segmented-switch-bar] FAIL (${res.violations.length} violations):`);
    for (const v of res.violations) console.error(`  - ${v}`);
    process.exitCode = 1;
  } else {
    console.log(`[check-segmented-switch-bar] OK (${res.checkedCount} files checked, 0 violations)`);
  }
}
