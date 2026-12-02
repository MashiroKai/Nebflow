#!/usr/bin/env node
// check-icon-button-family.mjs — 「重置／恢复／删除／停止／重试／刷新」类图标按钮的
// 统一闸（统一图标钮批 2026-11-26；作者令逐字：「为什么重置按钮有些不统一」）。
//
// 作者要的不是「再改功能」，是**同一语义的按钮在全产品长一样**。判据必须是机器可读
// 的，否则下一面加入时同样的问题会再出现一次（仓里已有两次同类判例：
// check-settings-button-uniform.mjs 2026-11-18、check-button-style-unify.mjs 2026-11-22）。
//
// 口径单源：.stand/tmp/button-unify-20261126/DESIGN.md（语义→图标→尺寸→墨色→态→aria）。
// 判据：
//   I1 单一映射   js/iconButtons.js 的 NF_ICON 必须**恰好**是本表所列语义键→图标名，
//                多一个/少一个/改一个名字 ⇒ 红（图形是语义的一部分，不是口味）。
//   I2 单点发射   消费面（bgAgents / sidebar / managePanel）不得再内联这些图标名，
//                必须经 nfIconHtml('<语义键>')；且每个语义按钮的标记必须带
//                data-nf-ic="<键>"（= CSS 语义墨的键，两半边同一个字符串）。
//   I3 族块零字面量  统一族块（chat.css「统一图标钮族」）不得出现裸色值、不得出现
//                24/28 之外的尺寸字面量；必须含 hover / active / focus-visible /
//                disabled 四态，焦点环必须是单源令牌组合。
//   I4 尺寸两档   族块只许两档圆钮尺寸（桌面 24 / 触控 28），动作行档由 --set-btn-h
//                供给（不得在族块里再写 44px 一类字面量）。
//   I5 无障碍     零文字圆钮必须同时有 aria-label 与 title；标注变体的 aria-label
//                必须来自 i18n 键 t(...)，禁内联中文。
//
// 自证检测力（破坏 → 红 / 还原 → 绿）：
//   · 把 iconButtons.js 的 restore 图标改成 'refresh-cw' ⇒ I1 红；
//   · 把 bgAgents 的 nfIconHtml('delete') 改回 statusIcon('x', 12) ⇒ I2 红；
//   · 在族块里给 .nf-ic-btn:hover 加 color: #ff0000 ⇒ I3 红。
//
// 用法：node scripts/check-icon-button-family.mjs [--json]
// 退出码：0 = 绿；1 = 红；2 = 环境错误。

import { readFileSync, existsSync } from 'node:fs';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const WEB = join(ROOT, 'src', 'main', 'resources', 'web');
const JSON_OUT = process.argv.includes('--json');

const read = (rel) => {
  const p = join(WEB, rel);
  if (!existsSync(p)) {
    console.error(`环境错误：缺文件 ${p}`);
    process.exit(2);
  }
  return readFileSync(p, 'utf8');
};

const ICONS = read('js/iconButtons.js');
const BG = read('js/main/bgAgents.js');
const SIDEBAR = read('js/sidebar.js');
const MANAGE = read('js/managePanel.js');
const CHAT_CSS = read('css/chat.css');

/** 口径表（DESIGN.md §1）——改表必须先改这里，两处必须逐字一致。 */
const EXPECTED = {
  restore: 'rotate-ccw',
  reset: 'rotate-ccw',
  retry: 'rotate-cw',
  stop: 'square',
  delete: 'x',
  refresh: 'refresh-cw',
  // BU 按需围观入口批 · 支2（2026-12-02 · 设计稿 §二）：面板行围观钮（globe 语义键，
  // 行右槽圆钮族、恢复钮之前）。
  watch: 'globe',
};

const stripComments = (s) => s.replace(/\/\*[\s\S]*?\*\//g, ' ');

// ── I1 单一映射 ──────────────────────────────────────────────────────────
const mapBlock = ICONS.match(/export const NF_ICON = Object\.freeze\(\{([\s\S]*?)\}\)/)?.[1] || '';
const pairs = [...mapBlock.matchAll(/([a-z-]+)\s*:\s*'([^']+)'/g)].map((m) => [m[1], m[2]]);
const gotMap = Object.fromEntries(pairs);
const i1 = [];
if (!mapBlock) i1.push('NF_ICON 表缺失或形态变了（须 export const NF_ICON = Object.freeze({…})）');
else {
  const missing = Object.keys(EXPECTED).filter((k) => !(k in gotMap));
  const extra = Object.keys(gotMap).filter((k) => !(k in EXPECTED));
  const wrong = Object.keys(EXPECTED).filter((k) => gotMap[k] && gotMap[k] !== EXPECTED[k])
    .map((k) => `${k}: ${gotMap[k]} ≠ ${EXPECTED[k]}`);
  if (missing.length) i1.push(`缺语义键 ${missing.join(',')}`);
  if (extra.length) i1.push(`多出未登记语义键 ${extra.join(',')}`);
  i1.push(...wrong.map((w) => `图标名与口径表不符 ${w}`));
}

// ── I2 单点发射（四个消费面都只给语义键，不给图标名）──────────────────────
const rowActions = BG.slice(BG.indexOf('function bgRowActionsHtml'), BG.indexOf('export function bgTaskRowHtml'));
const i2 = [];
if (!/data-nf-ic="restore"/.test(rowActions)) i2.push('bgRowActionsHtml 恢复键缺 data-nf-ic="restore"');
if (!/data-nf-ic="delete"/.test(rowActions)) i2.push('bgRowActionsHtml 删除键缺 data-nf-ic="delete"');
if (!/nfIconHtml\('restore'\)/.test(rowActions)) i2.push("bgRowActionsHtml 恢复键未走 nfIconHtml('restore')");
if (!/nfIconHtml\('delete'\)/.test(rowActions)) i2.push("bgRowActionsHtml 删除键未走 nfIconHtml('delete')");
if (/statusIcon\(\s*'(rotate-ccw|x)'/.test(rowActions)) i2.push("bgRowActionsHtml 仍内联图标名（statusIcon('rotate-ccw'|'x')）");
if (!/data-bg-row-stop/.test(rowActions)) i2.push('运行中行的「停止并删除」语义键（data-bg-row-stop）丢了');

const resetBtn = (SIDEBAR.match(/<button[^>]*id="btn-reset-schedule"[\s\S]*?<\/button>/) || [''])[0];
if (!/data-nf-ic="reset"/.test(resetBtn)) i2.push('设置面重置键缺 data-nf-ic="reset"');
if (!/nfIconHtml\('reset'/.test(resetBtn)) i2.push("设置面重置键未走 nfIconHtml('reset')");
if (!/nf-ic-labeled/.test(resetBtn)) i2.push('设置面重置键未挂标注变体 nf-ic-labeled');
if (!/aria-label=/.test(resetBtn)) i2.push('设置面重置键缺 aria-label');

const segRemove = (SIDEBAR.match(/<button[^>]*class="[^"]*seg-remove[^"]*"[\s\S]*?<\/button>/) || [''])[0];
if (!/data-nf-ic="delete"/.test(segRemove)) i2.push('工作时间表段删除键缺 data-nf-ic="delete"');
if (!/nfIconHtml\('delete'/.test(segRemove)) i2.push("工作时间表段删除键未走 nfIconHtml('delete')");
if (/×/.test(segRemove)) i2.push('工作时间表段删除键仍是 `×` 字符（未换统一图形）');

for (const [key, re] of [['stop', /data-nf-ic',\s*'stop'/], ['retry', /data-nf-ic',\s*'retry'/]]) {
  if (!re.test(MANAGE)) i2.push(`管理面 ${key} 键缺 data-nf-ic='${key}'`);
}
if (!/nfIconHtml\('stop'/.test(MANAGE)) i2.push("管理面停止键未走 nfIconHtml('stop')");
if (!/nfIconHtml\('retry'/.test(MANAGE)) i2.push("管理面恢复/重试键未走 nfIconHtml('retry')");
// 一键全部恢复：同一语义（restore）的标注变体
if (!/data-nf-ic',\s*'restore'/.test(BG)) i2.push("一键全部恢复键缺 data-nf-ic='restore'");
if (!/nfIconHtml\('restore',\s*12\)/.test(BG)) i2.push("一键全部恢复键未走 nfIconHtml('restore')");

// ── I3 / I4 族块（chat.css 统一图标钮族）──────────────────────────────────
const famStart = CHAT_CSS.indexOf('统一图标钮族');
const famRaw = famStart < 0 ? '' : CHAT_CSS.slice(famStart);
// 族块截止 = 下一个大段注释标题（「Mail 续传地址 chip」起都不属本族）——在**未去注释**
// 的原文上切，注释被剥掉后标题就查不到了。
const famEnd = famRaw.indexOf('Mail 续传地址');
const famBlock = stripComments(famEnd > 0 ? famRaw.slice(0, famEnd) : famRaw);
const i3 = [];
if (!famBlock) i3.push('chat.css 找不到「统一图标钮族」块');
const bareColor = famBlock
  .split('\n')
  .filter((line) => /:[^;{}]*;/.test(line))
  .filter((line) => /#[0-9a-fA-F]{3,8}\b/.test(line) || /rgba?\((?![^)]*var\()/.test(line));
if (bareColor.length) i3.push(`族块出现裸色值 ${bareColor.length} 处：${bareColor[0].trim().slice(0, 60)}`);
for (const state of [':hover', ':active', ':focus-visible', ':disabled']) {
  if (!famBlock.includes(state)) i3.push(`族块缺 ${state} 态`);
}
if (!/outline:\s*var\(--nf-focus-ring-w\)\s+solid\s+var\(--nf-focus-ring\)/.test(famBlock)) {
  i3.push('族块焦点环不是单源令牌组合（--nf-focus-ring-w solid --nf-focus-ring）');
}
const geoLiterals = [...famBlock.matchAll(/(?:^|[;{\s])(width|height|min-width|min-height)\s*:\s*([^;}]+)/g)]
  .map((m) => m[2].trim())
  .filter((v) => !/^(100%|auto)$/.test(v));
const badGeo = geoLiterals.filter((v) => !/^(24px|28px)$/.test(v) && !v.startsWith('var('));
if (badGeo.length) i3.push(`族块出现 24/28 之外的尺寸字面量：${badGeo.join(', ')}`);
const i4 = [];
if (!/width:\s*24px/.test(famBlock)) i4.push('族块缺桌面 24px 圆钮档');
if (!/@media\s*\(max-width:\s*560px\)[\s\S]*?28px/.test(famBlock)) i4.push('族块缺 ≤560px 的 28px 触控档');

// ── I5 无障碍：零文字圆钮恒带 aria-label + title ──────────────────────────
const i5 = [];
for (const [name, html] of [
  ['bgRowActionsHtml 恢复键', (rowActions.match(/data-nf-ic="restore"[\s\S]*?<\/button>/) || [''])[0]],
  ['bgRowActionsHtml 删除键', (rowActions.match(/data-nf-ic="delete"[\s\S]*?<\/button>/) || [''])[0]],
]) {
  if (!/aria-label=/.test(html)) i5.push(`${name} 缺 aria-label`);
  if (!/title=/.test(html)) i5.push(`${name} 缺 title`);
}
const manageStop = (MANAGE.match(/data-nf-ic',\s*'stop'[\s\S]{0,400}/) || [''])[0];
for (const [name, html] of [['设置面重置键', resetBtn], ['管理面停止键', manageStop]]) {
  if (!/aria-label/.test(html)) i5.push(`${name} 缺 aria-label`);
  if (/aria-label="[^"$]*[\u4e00-\u9fa5]/.test(html)) i5.push(`${name} 的 aria-label 是内联中文（须走 t(...)）`);
}

const groups = [
  ['I1 单一映射', i1],
  ['I2 单点发射', i2],
  ['I3 族块零字面量', i3],
  ['I4 尺寸两档', i4],
  ['I5 无障碍', i5],
];

if (JSON_OUT) {
  console.log(JSON.stringify(groups.map(([id, errs]) => ({ id, ok: errs.length === 0, errors: errs })), null, 2));
} else {
  for (const [id, errs] of groups) {
    if (!errs.length) { console.log(`PASS ${id}`); continue; }
    console.log(`FAIL ${id}`);
    for (const e of errs) console.log(`  · ${e}`);
  }
  const fails = groups.reduce((n, [, errs]) => n + errs.length, 0);
  console.log(`icon-button-family: ${groups.length} groups, ${fails} violations; scope: restore/reset/retry/stop/delete/refresh（行右槽圆钮 · 设置面重置/段删除 · 管理面停止/重试 · 一键恢复）`);
  if (fails) process.exitCode = 1;
}
