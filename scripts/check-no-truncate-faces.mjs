#!/usr/bin/env node
// check-no-truncate-faces.mjs — 「无截断悬浮」受规面的静态点名闸（本批 2026-11-30）。
//
// 为什么有这道闸：noclip-floating 静态腿是「全库扫描 + 具名台账」——台账允许把
// 修不完的历史违规先登记后还债（owner = 作者排期）。代价：**登记在案的违规面
// 会一直绿**。作者「无截断悬浮」裁定（2026-11-30 23:02 反馈 IMG_2117/IMG_2118，
// 23:47 指定标准参照 = 手机「个人主页」）到达后，需要一把「点名面必须干净」的
// 闸；本脚本补这个缺口：受规面在 CSS 里**不得出现任何截断手段**——无台账、
// 无豁免、命中即红。
//
// 受规面（本次裁定纳入；新增受规面 = 作者裁定，逐条登记在 FACES）：
//   F1 工作台项目卡字段值（含描述） mobileLayer.css
//      `body.mobile-layer #mobile-pages .project-field-value`
//      —— IMG_2118：手机端项目卡「描述」被省略号截断（Kai BP / CZT / DOSTEL）。
//   F2 工作台项目卡名              mobileLayer.css
//      `body.mobile-layer #mobile-pages .project-card-name`
//   F3 收藏页条目标题              canvasFavorites.css `.cfp-row-title`
//
// 判据（机械可判定，与 noclip-floating 同一词汇表）：
//   T1 `text-overflow: ellipsis`（省略号裁切本体）；
//   T2 任意 line-clamp 声明（-webkit-line-clamp / line-clamp）；
//   T3 `overflow: hidden|clip` —— 受规面内容必须完整可读，容器不许静默裁切
//      （要换行/增高/滚动，不许藏）；
//   T4 `white-space: nowrap` 与 T3 同现（横向溢出必被藏）。
//
// 用法：node scripts/check-no-truncate-faces.mjs [--json]
// 退出码：0 = 绿；1 = 红；2 = 环境错误。
import { readFileSync, existsSync, statSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { walkRules } from './check-noclip-floating.mjs';

/** --root=<dir> 在另一个检出上跑同一判据（负控/跨树复用）。 */
export const ROOT = (() => {
  const override = (process.argv.slice(2).find((a) => a.startsWith('--root=')) || '').slice(7);
  return override ? resolve(override) : fileURLToPath(new URL('..', import.meta.url));
})();

const CSS_DIR = join(ROOT, 'src', 'main', 'resources', 'web', 'css');

/** 受规面登记表（单源；新增/移除 = 作者裁定）。 */
export const FACES = [
  { id: 'F1', file: 'mobileLayer.css', selector: 'body.mobile-layer #mobile-pages .project-field-value', why: '工作台项目卡字段值（含描述）——IMG_2118 手机端省略号截断' },
  { id: 'F2', file: 'mobileLayer.css', selector: 'body.mobile-layer #mobile-pages .project-card-name', why: '工作台项目卡名' },
  { id: 'F3', file: 'canvasFavorites.css', selector: '.cfp-row-title', why: '收藏页条目标题' },
];

const stripComments = (src) => src.replace(/\/\*[\s\S]*?\*\//g, (m) => m.replace(/[^\n]/g, ' '));

const decls = (body) => [...body.matchAll(/(?:^|;)\s*([a-z-]+)\s*:\s*([^;]+)/gi)]
  .map((m) => ({ prop: m[1].toLowerCase(), value: m[2].replace(/\s+/g, ' ').trim() }));

/** T1–T4 判据：一个规则块内的截断手段命中。 */
export function truncationHits(body) {
  const d = decls(body);
  const hits = [];
  if (d.some((x) => x.prop === 'text-overflow' && /ellipsis/i.test(x.value))) hits.push('T1 ellipsis');
  if (d.some((x) => /line-clamp/.test(x.prop))) hits.push('T2 line-clamp');
  const clips = d.filter((x) => (x.prop === 'overflow' || x.prop === 'overflow-x' || x.prop === 'overflow-y') && /\b(hidden|clip)\b/.test(x.value));
  const nowrap = d.some((x) => x.prop === 'white-space' && /nowrap/i.test(x.value));
  if (clips.length) hits.push(`T3 overflow裁切(${clips.map((x) => `${x.prop}:${x.value}`).join(', ')})`);
  if (clips.length && nowrap) hits.push('T4 nowrap+hidden（溢出必被藏）');
  return hits;
}

/** 扫描单个 CSS 文件：返回受规面命中 [{ face, selector, line, hits }]。 */
export function scanFace(face, source) {
  const out = [];
  const clean = stripComments(source);
  for (const r of walkRules(clean)) {
    const sels = r.selector.split(',').map((s) => s.trim());
    if (!sels.includes(face.selector)) continue;
    const hits = truncationHits(r.body);
    if (hits.length) out.push({ face: face.id, selector: r.selector, line: r.line, hits });
  }
  return out;
}

function main() {
  const json = process.argv.includes('--json');
  if (!existsSync(CSS_DIR)) {
    console.error('no-truncate-faces: SKIP: no css tree (exit 2 = environment)');
    process.exit(2);
  }
  const findings = [];
  for (const face of FACES) {
    const file = join(CSS_DIR, face.file);
    if (!existsSync(file) || !statSync(file).isFile()) {
      findings.push({ face: face.id, selector: face.selector, line: 0, hits: [`受规面文件缺失 css/${face.file}`] });
      continue;
    }
    findings.push(...scanFace(face, readFileSync(file, 'utf8')));
  }
  if (json) { console.log(JSON.stringify({ faces: FACES, findings }, null, 2)); }
  if (findings.length) {
    console.error(`no-truncate-faces: ${findings.length} truncation hit(s) on ruled faces (标准参照 = 个人主页, 无截断):`);
    for (const f of findings) console.error(`  [${f.face}] css/${FACES.find((x) => x.id === f.face)?.file || ''} ${f.selector}:${f.line} — ${f.hits.join('; ')}`);
    process.exit(1);
  }
  console.log(`no-truncate-faces: PASS — ${FACES.length} ruled face(s) clean`);
}

if (process.argv[1] === fileURLToPath(import.meta.url)) main();
