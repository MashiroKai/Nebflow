#!/usr/bin/env node
// perm-diff-formatdiff.spec.mjs — 弹卡 diff 统一渲染 + 单行折行硬闸
// （作者 2026-12-12 12:27/12:45 令：「单行自动转多行、按项目内统一渲染逻辑来」）。
//
// 被验缺陷：Write 弹卡「新文件（全部为新增，共 38 行）」长行横向滚动被截断 ——
// 弹卡 realdiff 正文是逐字纯文本 pre，既不折行也没有展开开关（38 行被压进 6 行小窗
// 且打不开）。修法 = realdiff 正文**消费** utils.js 现成的 formatDiff（工具卡
// renderHighlightedContent 同一条产线）+ 内容列折行 + 复用 ① 同款折叠开关。
//
// 判据（EXIT 0 = 全绿）——严格对应验收五点：
//   ① Write 新文件卡：全绿着色 + 行号列 + 长行**在内容列内**折行（tint 连通不断色）+
//      无 `@@` 行 + 超 6 行有「展开全部（共 N 行）」开关且可展开/收起
//   ② Edit 真实 diff 卡：删红 / 加绿 / 上下文灰三态，删行取旧文件行号、加行取新文件行号
//   ③ 无 `@@` 头的载荷兜底腿仍是纯文本（Edit 请求载荷 + 引擎下发但无 hunk 两形态）
//   ④ 明 / 暗两主题各过一遍（暗色 #66bb6a / #f26b6b 档；亮色 #2e7d32 / #d64545 档）
//   ⑤ live 卡与历史重放卡各过一遍：两腿的**生产调用形态**各跑一遍（live
//      `{before: cardBox.firstElementChild}` / persistence `{before: q}`，帧经
//      localStorage 式 JSON 往返），并静态钉住两条历史重放腿仍走同一渲染单点
//   S 静态锚：rendering 单点（permDetail.js 消费 formatDiff 且保留纯文本回退）、
//      CSS 折行落在内容列且只用既有令牌（零硬编码色值）、单点开关（`--perm-cmd-lines`）
//   G 零 pageerror
//
// 负控（`--negative-control`）：把本批改动**中和**（realdiff 正文回退 `textContent`）
// 后跑同一套判据 —— 必须红（exit 0 且逐条打红读数）；中和后仍全绿 ⇒ 本闸无效（exit 1）。
//
// 跑法：
//   node tests/perm-diff-formatdiff.spec.mjs                     # 当前树（应全绿）
//   node tests/perm-diff-formatdiff.spec.mjs --negative-control  # 中和修复（应红）
//   PERM_DIFF_SHOTS=<dir> node tests/…                           # 另存实拍截图目录
//
// 实拍截图默认落 `<project>/.stand/tmp/<wt>/evidence/`（worktree 座位）——
// 过程产物不进 checkout（见 engine/workspace-artifacts.md）。

import { createServer } from 'node:http';
import { readFileSync, existsSync, mkdirSync, writeFileSync } from 'node:fs';
import { join, dirname, extname, normalize, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = dirname(HERE);
const WEB = join(REPO, 'src', 'main', 'resources', 'web');
const NEGATIVE = process.argv.includes('--negative-control');
const PORT = Number(process.env.PERM_DIFF_PORT || 8327);

/** 截图/读数落盘目录：worktree 座位 → `<project>/.stand/tmp/<wt>/evidence/`；否则仓内 .nebflow。 */
function defaultOutDir() {
  const m = /[\\/]\.stand[\\/]worktrees[\\/]([^\\/]+)$/.exec(REPO);
  if (m) {
    const project = REPO.slice(0, m.index);
    return join(project, '.stand', 'tmp', m[1], 'evidence');
  }
  return join(REPO, '.nebflow', 'evidence', 'perm-diff-formatdiff');
}
const OUT_DIR = process.env.PERM_DIFF_SHOTS || defaultOutDir();
const SHOTS = process.env.PERM_DIFF_SHOTS || OUT_DIR;

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.woff2': 'font/woff2',
  '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

const failures = [];
const passes = [];
const log = (s) => console.log(s);
const ok = (id, name, extra = '') => { passes.push(`${id} ${name}${extra ? ' — ' + extra : ''}`); log(`PASS  ${id} ${name}${extra ? '  — ' + extra : ''}`); };
const bad = (id, name, detail = '') => { failures.push(`${id} ${name}${detail ? ' — ' + detail : ''}`); log(`FAIL  ${id} ${name}${detail ? '  — ' + detail : ''}`); };

// ── 判据载荷（引擎真实帧的投影形状；长行 / 行号区间取作者报障件同款） ────────
// new_file 帧：engineDiff.status=new_file ⇒ callBodyOf 正文为空、只有 realdiff 块
// （与生产同源，不会出现「正文 + diff」两份）。行 3 是作者报障的那类长行。
const LONG_CJK = '> 本文件用于沉淀跨周期的稳定事实与操作约定，供后续分析与巡检直接引用，避免重复口头同步与口径漂移。'
  + '这一行刻意写得比弹卡宽度长很多，用来验证长行在内容列内自动折行而不是横向滚动截断。';
const LONG_TOKEN = 'TOKEN_' + 'abcdefghij'.repeat(12);
const NEW_FILE_TEXT = [
  '@@ -0,0 +1,8 @@',
  '+# TokenWorks 项目记忆（长期维护）',
  '+',
  '+' + LONG_CJK,
  '+',
  '+## 设备与工作目录',
  '+  - ' + LONG_TOKEN + '',
  '+## 操作约定',
  '+  - 巡检前先读本文件',
].join('\n');

// Edit 真实 diff 帧：hunk 头 -11,6 +11,7 ⇒ 删行取旧文件行号（12/13）、加行取新文件
// 行号（12/13/14），上下文行灰态无底色。
const EDIT_DIFF_TEXT = [
  '@@ -11,6 +11,7 @@',
  ' 上下文行：两套行号计数器同时前进',
  '-旧的一句被替换的较长文本，演示删行着色与旧文件行号列',
  '-旧的第二行',
  '+新的一句替换后的文本，加行取新文件行号',
  '+新的第二行',
  '+新的第三行',
  ' 尾部上下文行',
].join('\n');

const FRAME_NEW_FILE = {
  toolName: 'Write',
  input: { file_path: '/work/tokenworks/AGENTS.md', content: '(引擎下发 diff，正文块不渲染)' },
  permDetail: {
    tool: 'Write',
    command: '/work/tokenworks/AGENTS.md',
    reason: { label: '新建文件', level: 2 },
    scope: { device: 'DESKTOP-SPE3UDA', cwd: '/work/tokenworks', target: '/work/tokenworks/AGENTS.md' },
    diff: { status: 'new_file', text: NEW_FILE_TEXT, reason: '', isNewFile: true, addedLines: 8, removedLines: 0 },
  },
};
const FRAME_EDIT_DIFF = {
  toolName: 'Edit',
  input: { file_path: '/work/tokenworks/AGENTS.md', old_string: '旧…', new_string: '新…' },
  permDetail: {
    tool: 'Edit',
    command: '/work/tokenworks/AGENTS.md',
    reason: { label: '修改受保护文件', level: 2 },
    scope: { device: 'DESKTOP-SPE3UDA', cwd: '/work/tokenworks', target: '/work/tokenworks/AGENTS.md' },
    diff: { status: 'diff', text: EDIT_DIFF_TEXT, reason: '', isNewFile: false, addedLines: 3, removedLines: 2 },
  },
};
// ③ 载荷兜底腿（无 diff 键 ⇒ callBodyOf 回落请求载荷的 -旧/+新 + 说明行）
const FRAME_EDIT_PAYLOAD = {
  toolName: 'Edit',
  input: { file_path: '/work/tokenworks/AGENTS.md', old_string: '旧的一句', new_string: '新的一句' },
  permDetail: {
    tool: 'Edit',
    command: '/work/tokenworks/AGENTS.md',
    reason: { label: '修改受保护文件', level: 2 },
    scope: { device: 'DESKTOP-SPE3UDA', cwd: '/work/tokenworks', target: '/work/tokenworks/AGENTS.md' },
  },
};
// ③b 引擎下发 diff 但正文无 hunk 头（防御形态）⇒ realdiff 块回退纯文本，不崩
const FRAME_DIFF_NO_HUNK = {
  toolName: 'Edit',
  input: { file_path: '/work/tokenworks/AGENTS.md' },
  permDetail: {
    tool: 'Edit',
    command: '/work/tokenworks/AGENTS.md',
    reason: { label: '修改受保护文件', level: 2 },
    scope: { device: 'DESKTOP-SPE3UDA', cwd: '/work/tokenworks', target: '/work/tokenworks/AGENTS.md' },
    diff: { status: 'diff', text: '-旧的一句\n+新的一句', reason: '', isNewFile: false, addedLines: 1, removedLines: 1 },
  },
};

// 主题期望色（令牌真值；暗色档 = base.css `html[data-theme="dark"]`）
const THEME_TOKENS = {
  light: { add: 'rgb(46, 125, 50)', del: 'rgb(214, 69, 69)' },   // #2e7d32 / #d64545
  dark: { add: 'rgb(102, 187, 106)', del: 'rgb(242, 107, 107)' }, // #66bb6a / #f26b6b
};

// ── 静态判据（源码锚） ───────────────────────────────────────────────────
function staticAssertions() {
  const read = (p) => readFileSync(join(REPO, p), 'utf8');
  const permJs = read('src/main/resources/web/js/permDetail.js');
  const css = read('src/main/resources/web/css/chat.css');
  const persistence = read('src/main/resources/web/js/persistence.js');
  const chatJs = read('src/main/resources/web/js/chat.js');
  const utils = read('src/main/resources/web/js/utils.js');

  // S1 渲染单点：消费 utils.formatDiff，且返回 null 时保留纯文本回退（契约不破）
  const importsFormatDiff = /import \{ formatDiff \} from '\.\/utils\.js';/.test(permJs);
  const usesFormatDiff = /const formatted = formatDiff\(diffText\);/.test(permJs);
  const keepsTextFallback = /else pre\.textContent = diffText;/.test(permJs);
  (importsFormatDiff && usesFormatDiff && keepsTextFallback)
    ? ok('S1', '弹卡 realdiff 正文消费统一渲染器 utils.formatDiff，且保留纯文本回退')
    : bad('S1', 'realdiff 正文必须消费 utils.formatDiff 并保留纯文本回退',
      `import=${importsFormatDiff} use=${usesFormatDiff} fallback=${keepsTextFallback}`);

  // S2 零新渲染器 / 零新 vendor：弹卡侧不自建 diff 标记（HTML 只由 formatDiff 产出）
  const noSecondRenderer = !/<div class="diff-line"/.test(permJs) && !/diff-add|diff-del/.test(permJs);
  const singleSource = (utils.match(/export function formatDiff\(/g) || []).length === 1;
  (noSecondRenderer && singleSource)
    ? ok('S2', '零新渲染器（formatDiff 单点，弹卡不自建第二份标记）')
    : bad('S2', '不得新增第二份 diff 渲染器', `permDetail=${noSecondRenderer} utils=${singleSource}`);

  // S3 折行落在内容列 + 令牌同源（零硬编码色值）
  const wrapRule = /\.perm-realdiff \.diff-content \{[^}]*white-space:\s*pre-wrap;[^}]*overflow-wrap:\s*anywhere;/s.test(css);
  const linenoRule = /\.perm-realdiff \.diff-lineno \{[^}]*color:\s*var\(--ds-text-dim\);/s.test(css);
  const tintRule = /\.perm-realdiff \.diff-add \{[^}]*color-mix\(in srgb, var\(--ds-success-icon\) 12%, transparent\)/s.test(css)
    && /\.perm-realdiff \.diff-del \{[^}]*color-mix\(in srgb, var\(--ds-danger-icon\) 12%, transparent\)/s.test(css);
  const block = (css.match(/\.perm-realdiff \.diff-line \{[\s\S]*?\.perm-realdiff \.diff-content \{[^}]*\}/) || [''])[0];
  const hardcoded = (block.match(/#[0-9a-fA-F]{3,8}\b|rgba?\(\s*\d/g) || []);
  (wrapRule && linenoRule && tintRule && hardcoded.length === 0)
    ? ok('S3', '折行落在内容列 + 行号/三态令牌同源（零硬编码色值）')
    : bad('S3', '折行与三态样式必须落内容列且只用既有令牌',
      `wrap=${wrapRule} lineno=${linenoRule} tint=${tintRule} hardcoded=${JSON.stringify(hardcoded)}`);

  // S4 折叠单点：开关只有一个实现（`--perm-cmd-lines` 单点 + 两处正文共用）
  const toggleImpls = (permJs.match(/e\.className = 'perm-cmd-toggle'/g) || []).length;
  const foldCalls = (permJs.match(/mountCmdFold\(/g) || []).length;
  const cssSinglePoint = /--perm-cmd-lines:\s*6;/.test(css);
  (toggleImpls === 1 && foldCalls >= 3 && cssSinglePoint) // 1 定义 + 2 调用点
    ? ok('S4', '折叠开关单点实现（两处正文共用）、行数上限单点在 CSS', `impl=${toggleImpls} calls=${foldCalls - 1}`)
    : bad('S4', '折叠开关必须单点实现且两处正文共用', `impl=${toggleImpls} calls=${foldCalls} css=${cssSinglePoint}`);

  // S5 两腿单点（⑤ 的静态面）：live 与两条历史重放腿都走 renderPermDetail
  const liveCalls = (chatJs.match(/renderPermDetail\(cardBox, detailInfo, t, \{ before: cardBox\.firstElementChild,/g) || []).length;
  const histCalls = (persistence.match(/renderPermDetail\(box, histDetail, t, \{ before: q,/g) || []).length;
  (liveCalls === 1 && histCalls >= 2)
    ? ok('S5', 'live 腿与两条历史重放腿同走 renderPermDetail（单点改完两腿生效）', `live=${liveCalls} hist=${histCalls}`)
    : bad('S5', 'live 与历史重放腿必须同走单一渲染点', `live=${liveCalls} hist=${histCalls} (expect 1 / ≥2)`);

  // S6 不可破契约：unavailable 回退路径与脱敏红线未动
  const unavailableKept = /status === 'unavailable'/.test(permJs) && /realdiff\.unavailable/.test(permJs);
  unavailableKept ? ok('S6', 'engineDiff.status=unavailable 回退路径保持原样')
    : bad('S6', 'unavailable 回退路径不得改动');
}

// ── 浏览器判据（真渲染器 + 产品样式表） ───────────────────────────────────
function productStylesheets() {
  const html = readFileSync(join(WEB, 'index.html'), 'utf8');
  const hrefs = [...html.matchAll(/<link\s+[^>]*rel="stylesheet"[^>]*href="([^"]+)"/g)].map((m) => m[1]);
  return [...new Set(hrefs)].map((h) => `<link rel="stylesheet" href="/${h.replace(/^\.?\//, '')}">`).join('\n');
}

// 宿主复刻产品两腿的**落点形态**（live = chat.js renderPermissionPrompt 的卡盒；
// history = persistence.js 的 `.permission-pending-box option-box`）——卡内事实本身
// 仍由产品真函数 renderPermDetail 生成，不另拼一份。
const HARNESS = `<!doctype html>
<html lang="zh-CN" data-theme="light"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>perm-diff-formatdiff harness</title>
${productStylesheets()}
</head><body>
<div id="stage" style="padding:18px;background:var(--color-bg);min-height:100vh;">
  <div id="chat"><div class="row ai"><div id="host"></div></div></div>
</div>
<script type="module">
import { renderPermDetail, permDetailFrom } from '/js/permDetail.js';
import { t } from '/js/i18n.js';
window.__err = [];
window.addEventListener('error', (e) => window.__err.push(String(e.message || e)));
const LEVEL_CLS = { 1: 'perm-warning', 2: 'perm-dangerous', 3: 'perm-critical' };
const t0 = performance.now();
window.__render = (opts) => {
  const { frame, leg, theme } = opts;
  document.documentElement.dataset.theme = theme === 'dark' ? 'dark' : 'light';
  const level = Number(frame.permDetail && frame.permDetail.reason && frame.permDetail.reason.level) || 0;
  const host = document.getElementById('host');
  host.className = 'bubble ai ob-ghost-seat' + (LEVEL_CLS[level] ? ' ' + LEVEL_CLS[level] : '');
  host.style.width = 'min(680px, 92vw)';
  host.textContent = '';
  const banner = document.createElement('div');
  banner.className = 'perm-danger-banner';
  const riskLabel = (frame.permDetail.reason && (frame.permDetail.reason.label || frame.permDetail.reason.levelLabel)) || '';
  const keys = { 1: 'chat.permLevel.warning', 2: 'chat.permLevel.dangerous', 3: 'chat.permLevel.critical' };
  const bspan = document.createElement('span');
  bspan.textContent = keys[level] ? t(keys[level], { detail: riskLabel }) : '';
  banner.appendChild(bspan);
  host.appendChild(banner);
  // 卡盒：两腿形状差（history 腿多一个 .permission-pending-box 且按钮禁用）
  const box = document.createElement('div');
  box.className = (leg === 'history' ? 'permission-pending-box ' : '') + 'option-box';
  const q = document.createElement('div');
  q.className = 'option-q';
  q.textContent = t('chat.allowTool', { tool: frame.toolName });
  box.appendChild(q);
  const opts2 = document.createElement('div');
  opts2.className = 'option-opts';
  for (const label of [t('chat.allow'), t('chat.deny')]) {
    const b = document.createElement('button');
    b.type = 'button';
    b.className = 'option-btn';
    b.textContent = label;
    if (leg === 'history') { b.disabled = true; b.style.opacity = '0.5'; }
    opts2.appendChild(b);
  }
  box.appendChild(opts2);
  host.appendChild(box);
  const detail = permDetailFrom({ toolName: frame.toolName, input: frame.input ?? null, permDetail: frame.permDetail });
  // 生产调用形态逐字照抄：live = chat.js:4423（before: cardBox.firstElementChild）/
  // history = persistence.js:1100/1699（before: q）。
  const anchor = leg === 'history' ? q : box.firstElementChild;
  const node = renderPermDetail(box, detail, t, { before: anchor, labelShown: level >= 2 && !!riskLabel });
  return { rendered: !!node, level, rms: performance.now() - t0 };
};
window.__READY = true;
</script>
</body></html>`;

function serve() {
  return new Promise((resolveSrv) => {
    const server = createServer((req, res) => {
      const url = decodeURIComponent((req.url || '/').split('?')[0]);
      if (url === '/__harness.html') {
        res.writeHead(200, { 'content-type': MIME['.html'] });
        res.end(HARNESS);
        return;
      }
      const file = normalize(join(WEB, url));
      if (!file.startsWith(WEB + sep) && file !== WEB) { res.writeHead(403).end(); return; }
      if (!existsSync(file)) { res.writeHead(404).end(); return; }
      let body = readFileSync(file);
      // 负控：把本批修复**中和**（realdiff 正文回到纯文本）⇒ 同一套判据必须变红。
      if (NEGATIVE && file.endsWith(join('js', 'permDetail.js'))) {
        const src = body.toString('utf8');
        const neutralized = src.replace('if (innerHtml !== null) pre.innerHTML = innerHtml;', 'if (false) pre.innerHTML = innerHtml;');
        if (neutralized === src) {
          console.error('perm-diff-formatdiff: negative control failed to neutralize permDetail.js');
          process.exit(1);
        }
        body = Buffer.from(neutralized, 'utf8');
      }
      res.writeHead(200, { 'content-type': MIME[extname(file)] || 'application/octet-stream' });
      res.end(body);
    });
    server.listen(PORT, '127.0.0.1', () => resolveSrv(server));
  });
}

/** 读一张卡的 diff 面读数（行号列 / 三态 / 折行几何 / 折叠开关）。 */
async function readDiff(page) {
  return page.evaluate(() => {
    const box = document.querySelector('.option-box');
    const pre = box ? box.querySelector('.perm-realdiff-body') : null;
    const toggle = box ? box.querySelector('.perm-cmd-toggle') : null;
    const rows = box ? [...box.querySelectorAll('.perm-realdiff .diff-line')] : [];
    const measure = (el) => {
      const r = el.getBoundingClientRect();
      return { w: r.width, h: r.height, left: r.left, right: r.right, top: r.top };
    };
    const cs = pre ? getComputedStyle(pre) : null;
    const lineHeight = cs ? parseFloat(cs.lineHeight) || 0 : 0;
    return {
      hostText: (document.getElementById('host') || {}).textContent || '',
      preText: pre ? pre.textContent : '',
      hasPre: !!pre,
      clientH: pre ? pre.clientHeight : 0,
      clientW: pre ? pre.clientWidth : 0,
      scrollH: pre ? pre.scrollHeight : 0,
      scrollW: pre ? pre.scrollWidth : 0,
      lineHeight,
      overflowX: cs ? cs.overflowX : '',
      whiteSpace: cs ? cs.whiteSpace : '',
      toggleHidden: toggle ? toggle.hidden : true,
      toggleText: toggle ? toggle.textContent : '',
      expanded: pre ? pre.classList.contains('expanded') : false,
      rows: rows.map((row) => {
        const content = row.querySelector('.diff-content');
        const lineno = row.querySelector('.diff-lineno');
        const ccs = content ? getComputedStyle(content) : null;
        return {
          lineno: lineno ? lineno.textContent : '',
          linenoBox: lineno ? measure(lineno) : null,
          contentBox: content ? measure(content) : null,
          rowBox: measure(row),
          bg: ccs ? ccs.backgroundColor : '',
          // color-mix 产物在计算值里可能是 `color(srgb … / .12)` 而不是 rgba ⇒
          // 只判「非透明」语义，不判颜色函数拼法（色档由 B3 的 color 精确判）。
          bgTinted: ccs
            ? !!ccs.backgroundColor && ccs.backgroundColor !== 'transparent'
              && ccs.backgroundColor !== 'rgba(0, 0, 0, 0)' && !/\/\s*0\)$/.test(ccs.backgroundColor)
            : false,
          color: ccs ? ccs.color : '',
          add: !!(content && content.classList.contains('diff-add')),
          del: !!(content && content.classList.contains('diff-del')),
          contentScrollW: content ? content.scrollWidth : 0,
          contentClientW: content ? content.clientWidth : 0,
          text: content ? content.textContent : '',
        };
      }),
      // 正文块里的纯文本行（③ 兜底腿没有 .diff-line）
      plainText: (() => {
        const p = box ? [...box.querySelectorAll('pre')].find((x) => !x.closest('.perm-realdiff')) : null;
        return p ? p.textContent : '';
      })(),
      noteText: box ? [...box.querySelectorAll('.perm-cmd-note')].map((n) => n.textContent).join(' | ') : '',
      realdiffTitle: (() => { const t1 = box ? box.querySelector('.perm-realdiff-title') : null; return t1 ? t1.textContent : ''; })(),
      errors: window.__err || [],
    };
  });
}

async function newPageFn(browser) {
  const page = await browser.newPage({ viewport: { width: 1440, height: 1100 } });
  const pageErrors = [];
  page.on('pageerror', (e) => pageErrors.push(String(e)));
  await page.goto(`http://127.0.0.1:${PORT}/__harness.html`, { waitUntil: 'load' });
  await page.waitForFunction(() => window.__READY === true, null, { timeout: 15000 });
  return { page, pageErrors };
}

const persist = (obj) => JSON.parse(JSON.stringify(obj)); // localStorage / 后端历史线形态

async function shot(page, name) {
  if (NEGATIVE) return; // 负控跑的是被中和的渲染器 ⇒ 不覆盖实拍证据
  try {
    mkdirSync(SHOTS, { recursive: true });
    const el = await page.$('#stage');
    if (el) await el.screenshot({ path: join(SHOTS, name) });
  } catch (e) { /* 截图是证据面，量测不受影响 */ }
}

/** ① Write 新文件卡：全绿 + 行号列 + 内容列内折行 + 无 @@ + 展开开关。 */
async function assertNewFile(page, leg, theme) {
  await page.evaluate((o) => window.__render(o), { frame: leg === 'history' ? persist(FRAME_NEW_FILE) : FRAME_NEW_FILE, leg, theme });
  await page.waitForTimeout(120);
  const st = await readDiff(page);
  const tag = `①${leg}/${theme}`;

  const allAdd = st.rows.length === 8 && st.rows.every((r) => r.add);
  allAdd
    ? ok(`A1[${tag}]`, '新文件卡全部为新增行（全绿三态）', `rows=${st.rows.length}`)
    : bad(`A1[${tag}]`, '新文件卡必须全部是新增行', `rows=${JSON.stringify(st.rows.map((r) => ({ a: r.add, d: r.del })))}`);

  const linenos = st.rows.map((r) => Number(r.lineno));
  const seqOk = JSON.stringify(linenos) === JSON.stringify([1, 2, 3, 4, 5, 6, 7, 8]);
  seqOk ? ok(`A2[${tag}]`, '行号列存在且按新文件行号连续', `lineno=${linenos.join(',')}`)
    : bad(`A2[${tag}]`, '行号列必须按新文件行号连续', `lineno=${JSON.stringify(linenos)}`);

  const noHunk = !st.rows.some((r) => r.text.includes('@@')) && !st.preText.includes('@@');
  noHunk ? ok(`A3[${tag}]`, '`@@` hunk 行不渲染（只校行号）')
    : bad(`A3[${tag}]`, '`@@` 行不得渲染', `preText=${JSON.stringify(st.preText.slice(0, 80))}`);

  // 长行折行：不横向溢出（正文块 / 内容列），且换成多视觉行、tint 纵向连通
  const noHScroll = st.scrollW <= st.clientW + 1;
  const longRow = st.rows[2];
  const wrapped = !!longRow && longRow.rowBox.h > st.lineHeight * 2;
  const contentInColumn = !!longRow
    && longRow.contentScrollW <= longRow.contentClientW + 1
    && longRow.contentBox.h >= longRow.rowBox.h - 1;
  const gutter = !!longRow && !!longRow.linenoBox && longRow.contentBox.left >= longRow.linenoBox.right - 1;
  const tintOn = !!longRow && longRow.bgTinted;
  (noHScroll && wrapped && contentInColumn && gutter && tintOn)
    ? ok(`A4[${tag}]`, '长行在内容列内折行（tint 连通不断色、行号列是吊挂沟槽、零横向溢出）',
      `rowH=${longRow.rowBox.h.toFixed(1)} lh=${st.lineHeight} contentW=${longRow.contentBox.w.toFixed(1)} scrollW=${st.scrollW}/${st.clientW} bg=${longRow.bg}`)
    : bad(`A4[${tag}]`, '长行必须在内容列内折行且不横向溢出',
      `noHScroll=${noHScroll} wrapped=${wrapped} inColumn=${contentInColumn} gutter=${gutter} tint=${tintOn} row=${JSON.stringify(longRow && { rowH: longRow.rowBox.h, contentW: longRow.contentBox.w, contentClientW: longRow.contentClientW, contentScrollW: longRow.contentScrollW, bg: longRow.bg })}`);

  // 折叠纪律：6 视觉行上限 + 「展开全部（共 N 行）」真开关
  const folded = st.clientH <= st.lineHeight * 6 + 12 && st.scrollH > st.clientH + 1;
  folded ? ok(`A5[${tag}]`, '默认折叠在上限内（6 视觉行，全文仍在 DOM）',
    `clientH=${st.clientH} scrollH=${st.scrollH} lh=${st.lineHeight}`)
    : bad(`A5[${tag}]`, '默认必须折叠为 6 视觉行且全文在 DOM', `clientH=${st.clientH} scrollH=${st.scrollH} lh=${st.lineHeight}`);

  const toggleShown = !st.toggleHidden && /展开/.test(st.toggleText);
  toggleShown ? ok(`A6[${tag}]`, '超 6 行给出「展开」开关（不静默截断）', st.toggleText)
    : bad(`A6[${tag}]`, '超 6 行必须给出展开开关', `hidden=${st.toggleHidden} text=${JSON.stringify(st.toggleText)}`);

  if (toggleShown) {
    await page.click('.perm-cmd-toggle');
    await page.waitForTimeout(80);
    const ex = await readDiff(page);
    const expandOk = ex.expanded && ex.clientH >= ex.scrollH - 2;
    expandOk ? ok(`A7[${tag}]`, '展开后全文可见（不设上限）', `clientH=${ex.clientH} scrollH=${ex.scrollH}`)
      : bad(`A7[${tag}]`, '展开必须让全文可见', `clientH=${ex.clientH} scrollH=${ex.scrollH} expanded=${ex.expanded}`);
    if (theme === 'light' && leg === 'live') await shot(page, '02-write-newfile-light-expanded.png');
    if (theme === 'dark' && leg === 'live') await shot(page, '04-write-newfile-dark-expanded.png');
    await page.click('.perm-cmd-toggle');
    await page.waitForTimeout(80);
    const co = await readDiff(page);
    const collapseOk = !co.expanded && co.scrollH > co.clientH + 1;
    collapseOk ? ok(`A8[${tag}]`, '收起回到折叠态（6 视觉行）', `clientH=${co.clientH}`)
      : bad(`A8[${tag}]`, '收起必须回到折叠态', `clientH=${co.clientH} expanded=${co.expanded}`);
    if (theme === 'light' && leg === 'live') await shot(page, '01-write-newfile-light.png');
    if (theme === 'dark' && leg === 'live') await shot(page, '03-write-newfile-dark.png');
  }
}

/** ② Edit 真实 diff：三态 + 旧/新文件行号 + 主题色档。 */
async function assertEditDiff(page, leg, theme) {
  await page.evaluate((o) => window.__render(o), { frame: leg === 'history' ? persist(FRAME_EDIT_DIFF) : FRAME_EDIT_DIFF, leg, theme });
  await page.waitForTimeout(120);
  const st = await readDiff(page);
  const tag = `②${leg}/${theme}`;
  const del = st.rows.filter((r) => r.del);
  const add = st.rows.filter((r) => r.add);
  const ctx = st.rows.filter((r) => !r.add && !r.del);

  (del.length === 2 && add.length === 3 && ctx.length === 2)
    ? ok(`B1[${tag}]`, '三态齐全（删 2 / 加 3 / 上下文 2）', `del=${del.length} add=${add.length} ctx=${ctx.length}`)
    : bad(`B1[${tag}]`, '三态必须齐全', `del=${del.length} add=${add.length} ctx=${ctx.length}`);

  const delNo = del.map((r) => Number(r.lineno));
  const addNo = add.map((r) => Number(r.lineno));
  (JSON.stringify(delNo) === JSON.stringify([12, 13]) && JSON.stringify(addNo) === JSON.stringify([12, 13, 14]))
    ? ok(`B2[${tag}]`, '删行取旧文件行号、加行取新文件行号', `del=${delNo.join(',')} add=${addNo.join(',')}`)
    : bad(`B2[${tag}]`, '删/加行行号必须分别取旧/新文件行号', `del=${JSON.stringify(delNo)} add=${JSON.stringify(addNo)}`);

  const expect = THEME_TOKENS[theme];
  const colorOk = del.every((r) => r.color === expect.del) && add.every((r) => r.color === expect.add);
  colorOk ? ok(`B3[${tag}]`, `三态色档正确（${theme}：删 ${expect.del} / 加 ${expect.add}）`,
    `del=${del.map((r) => r.color)[0]} add=${add.map((r) => r.color)[0]}`)
    : bad(`B3[${tag}]`, '三态颜色必须取主题令牌档', `del=${del.map((r) => r.color)[0]} add=${add.map((r) => r.color)[0]} expect=${JSON.stringify(expect)}`);

  const tintOk = del.every((r) => r.bgTinted) && add.every((r) => r.bgTinted)
    && ctx.every((r) => !r.bgTinted);
  tintOk ? ok(`B4[${tag}]`, '混底着色只落在删/加行（上下文行无底色）', `ctxBg=${ctx.map((r) => r.bg)[0]}`)
    : bad(`B4[${tag}]`, '上下文行不得带三态底色', `ctxBg=${JSON.stringify(ctx.map((r) => r.bg))} delBg=${del.map((r) => r.bg)[0]}`);

  const noHunk = !st.preText.includes('@@');
  const noHScroll = st.scrollW <= st.clientW + 1;
  (noHunk && noHScroll)
    ? ok(`B5[${tag}]`, '`@@` 行不渲染且无横向溢出', `scrollW=${st.scrollW}/${st.clientW}`)
    : bad(`B5[${tag}]`, '不得渲染 @@ 行、不得横向溢出', `noHunk=${noHunk} scrollW=${st.scrollW}/${st.clientW}`);

  if (leg === 'live') {
    if (theme === 'light') await shot(page, '05-edit-diff-light.png');
    else await shot(page, '06-edit-diff-dark.png');
  }
}

/** ③ 载荷兜底腿：无 diff 键 ⇒ 纯文本 + 说明行；无 hunk ⇒ realdiff 块纯文本。 */
async function assertFallbacks(page, leg) {
  const tag = `③${leg}`;
  await page.evaluate((o) => window.__render(o), { frame: leg === 'history' ? persist(FRAME_EDIT_PAYLOAD) : FRAME_EDIT_PAYLOAD, leg, theme: 'light' });
  await page.waitForTimeout(100);
  const st = await readDiff(page);
  const plainOk = st.rows.length === 0 && /-旧的一句/.test(st.plainText) && /\+新的一句/.test(st.plainText)
    && /请求载荷|载荷/.test(st.noteText);
  plainOk ? ok(`C1[${tag}]`, '无 diff 键的 Edit 载荷腿仍是纯文本 + 说明行（契约不破）',
    `rows=${st.rows.length} note=${JSON.stringify(st.noteText)}`)
    : bad(`C1[${tag}]`, 'Edit 载荷腿必须保持纯文本 + 说明行',
      `rows=${st.rows.length} plain=${JSON.stringify(st.plainText.slice(0, 40))} note=${JSON.stringify(st.noteText)}`);

  await page.evaluate((o) => window.__render(o), { frame: leg === 'history' ? persist(FRAME_DIFF_NO_HUNK) : FRAME_DIFF_NO_HUNK, leg, theme: 'light' });
  await page.waitForTimeout(100);
  const st2 = await readDiff(page);
  const noHunkFallback = st2.hasPre && st2.rows.length === 0 && st2.preText.trim() === '-旧的一句\n+新的一句';
  noHunkFallback ? ok(`C2[${tag}]`, '引擎下发但无 hunk 头 ⇒ realdiff 正文回退纯文本（不崩、不空）',
    `text=${JSON.stringify(st2.preText)}`)
    : bad(`C2[${tag}]`, '无 hunk 头必须回退纯文本', `hasPre=${st2.hasPre} rows=${st2.rows.length} text=${JSON.stringify(st2.preText)}`);
}

async function browserAssertions() {
  let chromium;
  try {
    ({ chromium } = await import('playwright'));
  } catch {
    try {
      ({ chromium } = await import('@playwright/test'));
      if (!chromium) throw new Error('@playwright/test has no chromium export');
    } catch {
      try {
        const pwPath = (process.env.NEBFLOW_PW_PATH
          || 'D:/stand-cache/npm/_npx/e41f203b7505f1fb/node_modules/playwright').replace(/\\/g, '/');
        let mod = null;
        try { mod = await import('file:///' + pwPath + '/index.mjs'); } catch { mod = await import('file:///' + pwPath + '/index.js'); }
        chromium = mod.chromium || (mod.default && mod.default.chromium);
        if (!chromium) throw new Error('playwright loaded but chromium missing');
      } catch (e) {
        bad('G1', 'playwright 不可用', String(e && e.message));
        return;
      }
    }
  }
  const server = await serve();
  const browser = await chromium.launch({
    headless: true,
    executablePath: process.env.NEBFLOW_CHROME_PATH || 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe',
  });
  const pageErrors = [];
  try {
    const { page, pageErrors: pe } = await newPageFn(browser);
    pageErrors.push(...pe);
    // ④ 明暗两主题 × ⑤ 两腿（live / history 重放）全覆盖
    for (const leg of ['live', 'history']) {
      for (const theme of ['light', 'dark']) {
        await assertNewFile(page, leg, theme);
        await assertEditDiff(page, leg, theme);
      }
      await assertFallbacks(page, leg);
    }
    const errs = pageErrors.concat((await readDiff(page)).errors || []);
    errs.length === 0 ? ok('G1', '零 pageerror') : bad('G1', '页面不得报错', errs.slice(0, 3).join(' | '));
  } finally {
    await browser.close().catch(() => {});
    server.close();
  }
}

staticAssertions();
await browserAssertions();

const summary = [
  `perm-diff-formatdiff ${NEGATIVE ? '(negative control)' : ''} themes=light,dark legs=live,history`,
  `passes=${passes.length} failures=${failures.length}`,
  ...passes.map((p) => '  PASS ' + p),
  ...failures.map((f) => '  FAIL ' + f),
].join('\n');
log(summary);
try {
  mkdirSync(OUT_DIR, { recursive: true });
  writeFileSync(join(OUT_DIR, NEGATIVE ? 'perm-diff-formatdiff-negative.txt' : 'perm-diff-formatdiff.log'), summary + '\n');
} catch { /* 证据目录可选 */ }

if (NEGATIVE) {
  if (failures.length > 0) {
    log(`NEGATIVE-CONTROL: RED as expected (${failures.length} assertion(s) red with the fix neutralized) — 闸有效`);
    process.exit(0);
  }
  log('NEGATIVE-CONTROL: still green with the fix neutralized — 本闸无效');
  process.exit(1);
}

if (failures.length) {
  log(`perm-diff-formatdiff: FAILED (${failures.length})`);
  process.exit(1);
}
log('perm-diff-formatdiff: OK（弹卡 diff 走统一渲染 + 单行折行 + 折叠开关；明暗两主题、live 与历史重放两腿全绿）');
process.exit(0);
