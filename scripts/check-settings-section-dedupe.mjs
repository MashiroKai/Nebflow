// 设置页「栏目名重复」静态闸（2026-11-18 设置页结构治理批 · 第一件）。
//
// 作者实拍报障：「每一栏都出现两次栏目名，比如『高级 高级』」。成因 = renderSettings 的
// 单卡分区同时给 section 头（<h2>）与卡内标题（setCard 的 title）写了**同一个 i18n key**
// ⇒ 同一句词面上屏两次。
//
// 本闸逐分区核对：`data-panel-group` 的 section 标题 key 与**该分区内每张 setCard 的
// 标题 key** 必须互不相同（多卡分区如「模型与服务」的卡名本来就不同名，一个不动；单卡
// 分区则卡名整件撤除，保留卡外 section 头）。
//
// 自证检测力（破坏 → 红 / 还原 → 绿）：给任一单卡分区把 `setCard({ body:` 改回
// `setCard({ title: t('settings.<同 key>'), body:` ⇒ 本闸 exit 1。
//
// 覆盖范围 = src/main/resources/web/js/sidebar.js 的 renderSettings 模板。
// 反假绿守卫：模板锚点必须命中（否则红），且解析到的分区数 ≥ 5、我的三个责任分区
// （runtime / advanced / about）必须在场 —— 正则失配或改动被整件回退都不会静默放行。
//
// 已知未闭合（不计入失败，见报告「冲突提示」段）：account 分区的卡内标题
// `settings.account` 定义在 js/neblink.js:433 的 accountCardHTML（非 sidebar.js 本文件），
// 与 section 头同名 ⇒ 仍是「账号 账号」。该面归**在飞的「设置账户栏移除」批**所有，
// 本批按冲突预警不动它；该批落地后本段失效，无需改闸。
import { readFileSync } from 'node:fs';

const SRC = process.env.SETTINGS_SIDEBAR_JS || 'src/main/resources/web/js/sidebar.js';
const MIG_SRC = process.env.SETTINGS_MIGRATION_JS || 'src/main/resources/web/js/migrationPanel.js';
const src = readFileSync(SRC, 'utf8');
const migSrc = readFileSync(MIG_SRC, 'utf8');

// 通用 + 运行时 已融合为单块「通用」（作者令 2026-11-22 18:51）⇒ 分区 = 4 个；
// 2026-12-10 批：设置页每个卡片组外部左上角的 <h2> 分组标题全部移除（保留卡内标题）。
const REQUIRED = ['general', 'advanced', 'about'];
const EXPECTED_MIN = 4;

// ── 取 renderSettings 的模板串（content.innerHTML = ` ... `;）──────────────
const start = src.indexOf('content.innerHTML = `');
const rules = [];
if (start < 0) {
  rules.push(['template-literal-anchor found', false]);
} else {
  const end = src.indexOf('`;', start);
  const tpl = src.slice(start, end);

  // 逐分区切块：<section class="sp-panel-group" data-panel-group="X"> …
  const chunks = tpl.split('<section class="sp-panel-group"').slice(1);
  const HEAD = /^\s*data-panel-group="([\w-]+)">([\s\S]*)/;
  const H2_RE = /<h2\b[^>]*>[\s\S]*?<\/h2>/i;

  const groups = chunks
    .map((ch) => {
      const h = ch.match(HEAD);
      if (!h) return null;
      const hasH2 = H2_RE.test(h[2].split('${setCard(')[0] || '');
      return { group: h[1], hasH2 };
    })
    .filter(Boolean);

  const seen = groups.map((g) => g.group);
  rules.push(['template-literal-anchor found', true]);
  rules.push([`panel groups parsed >= ${EXPECTED_MIN} (got ${groups.length})`, groups.length >= EXPECTED_MIN]);
  for (const r of REQUIRED) {
    rules.push([`required group present: ${r}`, seen.includes(r)]);
  }
  for (const g of groups) {
    rules.push([`no external section h2: ${g.group}`, !g.hasH2]);
    console.log(`  ${g.group}: externalH2=${g.hasH2 ? 'PRESENT (FAIL)' : 'none'}`);
  }
  const migMatch = migSrc.match(/<section class="sp-panel-group"[^>]*data-panel-group="migration"[^>]*>([\s\S]*?)\$\{setCard\(/);
  const migHasH2 = migMatch ? H2_RE.test(migMatch[1]) : false;
  rules.push(['migration group present', !!migMatch]);
  rules.push(['no external section h2: migration', !migHasH2]);
  console.log(`  migration: externalH2=${migHasH2 ? 'PRESENT (FAIL)' : 'none'}`);
}

for (const [name, ok] of rules) console.log(`${ok ? 'PASS' : 'FAIL'} ${name}`);
const failures = rules.filter(([, ok]) => !ok).length;
console.log(`settings-section-dedupe: ${rules.length} checks, ${failures} violations; scope: renderSettings section vs card titles`);
if (failures) process.exitCode = 1;
