// bad-msg-token-fallback.test.mjs — 坏引用牌兜底红测（chatmeta 批 2026-12-01）。
// 规则（作者令）：坏牌（ID 缺失／「未知」「unknown」「none」「N/A」占位／格式残缺）
// 及引擎投递面的 `[引用未能解析：{{msg:…}}] 原因：…` 残牌标记，渲染输出**绝不原样
// 露出** `{{msg:` 花括号原文与 `[引用未能解析` 包裹文本——收进很小的弱化标记；
// 合法带名牌照常渲染成可点小牌 `.msg-token-chip`。
// 载体：node 直跑——utils.js 的 7 个相对导入全部按 md-render.test.mjs 同款
// data:URL 桩替换；marked 自 npm 注入全局（utils.js 走 `typeof marked` 全局读数）。
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import vm from 'node:vm';

async function loadUtils() {
  // 节点域浏览器全局桩（utils.js/marked UMD 顶层只读不写这些面）。
  if (typeof globalThis.window === 'undefined') globalThis.window = globalThis;
  if (typeof globalThis.document === 'undefined') {
    const fakeEl = () => ({ style: {}, dataset: {}, classList: { add() {}, remove() {}, toggle() {} },
      setAttribute() {}, appendChild() {}, addEventListener() {}, insertBefore() {} });
    globalThis.document = { createElement: fakeEl, createTextNode: () => ({}), addEventListener() {} };
  }
  // marked = vendor UMD（web/vendor/marked.min.js，index.html 全局脚本）。工作树无
  // node_modules ⇒ 用 vm 以 CommonJS 形态执行 UMD，取 exports.marked 注入全局。
  const vendor = new URL('../../src/main/resources/web/vendor/marked.min.js', import.meta.url);
  const mod = { exports: {} };
  vm.runInThisContext(new Function('module', 'exports', await readFile(vendor, 'utf8'))
    .call(mod.exports, mod, mod.exports));
  globalThis.marked = mod.exports.marked || mod.exports;
  const file = new URL('../../src/main/resources/web/js/utils.js', import.meta.url);
  const source = await readFile(file, 'utf8');
  const stubs = [
    "const sanitizeMarkdownHtml = (h) => h;",
    "const markTrustedMath = (x) => x;",
    "const state = { getActiveView: () => null };",
    "const t = (k) => k; const getLocale = () => 'zh-CN';",
    "const currentSelfDeviceName = () => '';",
    "const voiceEnabled = () => false;",
    "const createScrollPill = () => null;",
    "const countUnread = () => 0;",
  ].join('\n');
  const stripped = source.replace(/^import [^;]+ from '\.\/[^']+';.*$/gm, '');
  return import('data:text/javascript,' + encodeURIComponent(stubs + '\n' + stripped));
}

const BAD_WRAPPER = '[引用未能解析：{{msg:未知|模型比较}}] 原因：格式残缺——牌面核心格式不符：须 `msg:` + 8 位小写十六进制会话短码 + `-` + 6 位序号（可选 `|短名`，短名 1-40 字、禁花括号/竖线/换行）。请让发送方按「双花括号 + msg:sid8-seq6」重写。';

test('好牌照常渲染成可点小牌（现状契约不回退）', async () => {
  const { renderMarkdownWithMath } = await loadUtils();
  const html = renderMarkdownWithMath('{{msg:abcd1234-000001|模型比较}}', true, { cache: false });
  assert.match(html, /msg-token-chip/);
  assert.ok(!html.includes('{{msg:'), '好牌输出不得出现花括号原文');
});

test('坏牌占位 ID（未知）→ 不露出花括号原文，收进弱化小牌', async () => {
  const { renderMarkdownWithMath } = await loadUtils();
  const html = renderMarkdownWithMath('{{msg:未知|模型比较}}', true, { cache: false });
  assert.ok(!html.includes('{{msg:'), '坏牌输出不得出现 {{msg: 原文');
  assert.match(html, /msg-token-fallback/);
});

test('残牌标记包裹形态（投递面兜底原文被回显）→ 整段收进弱化标记', async () => {
  const { renderMarkdownWithMath } = await loadUtils();
  const html = renderMarkdownWithMath(BAD_WRAPPER + '\n\n如果只看我这边：我是 GPT。', true, { cache: false });
  assert.ok(!html.includes('{{msg:'), '输出不得出现 {{msg: 原文');
  assert.ok(!html.includes('[引用未能解析'), '输出不得原样露出 [引用未能解析 包裹文本');
  assert.ok(!html.includes('原因：格式残缺'), '输出不得原样露出兜底原因长文');
});

test('残牌标记与正文同行混排 → 只压标记，正文保留', async () => {
  const { renderMarkdownWithMath } = await loadUtils();
  const html = renderMarkdownWithMath(BAD_WRAPPER + '如果只看我这边：我是 GPT。谁更聪明得看具体任务和版本。', true, { cache: false });
  assert.ok(!html.includes('{{msg:'));
  assert.ok(!html.includes('[引用未能解析'));
  assert.ok(html.includes('谁更聪明得看具体任务和版本'), '正文必须保留');
});
