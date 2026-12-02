// msgquote-hitarea.test.mjs — 右键「引用」作用范围（内容盒命中）纯函数单测 +
// chip 居中样式类回归钉（quote-chip-align 批，分支 bug/quote-chip-align-hitarea）。
//
// 覆盖：
//   ① isPointInContentRects：盒内/盒外/边界闭区间/零尺寸矩形忽略/非法入参 false
//   ② getMessageContentRects：按 QUOTE_CONTENT_SELECTOR 收集、零尺寸盒保留由消费端过滤
//   ③ isPointInMessageContent：行内留白（盒外）→ false；气泡内 → true；行对象非法 → false
//   ④ chip 样式回归钉（引用chip居中r2批反转 r1 钉）：.msg-token-chip/
//      .msg-token-fallback 外层必须 vertical-align: baseline 且 overflow 可见
//      （禁 middle／hidden 回退）——r1 的「middle + overflow:hidden」正是居中偏差
//      根因（非 visible 的 overflow 把 inline-block 基线退化成底边距缘）；省略号
//      职责在内层 .msg-token-chip-text（display block + overflow hidden +
//      ellipsis + nowrap）；独占一行不撑高行距的钉保持。
//   ⑤ openQuoteMenuForRow 作用域整体门控（r2）：盒外 ⇒ return false 且一项不弹
//      （复制/引用都不出）；无内容盒 ⇒ 回退行矩形，菜单照常。
//
// 运行：node --test tests/msgquote-hitarea.test.mjs
// 注：msgQuote.js 是浏览器模块（import 链上有 window/localStorage/document 顶层
// 引用），node 侧以最小 stub 引入 —— 只驱动纯函数，不触 DOM 渲染面。

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { fileURLToPath } from 'node:url';

// ── 浏览器全局最小 stub（仅使 import 链顶层可求值；断言全部走纯函数与 CSS 文本）──
globalThis.window = globalThis;
globalThis.addEventListener = () => {};
globalThis.removeEventListener = () => {};
const _store = new Map();
globalThis.localStorage = {
  getItem: (k) => (_store.has(k) ? _store.get(k) : null),
  setItem: (k, v) => _store.set(k, String(v)),
  removeItem: (k) => _store.delete(k),
  clear: () => _store.clear(),
};
globalThis.document = {
  addEventListener: () => {},
  removeEventListener: () => {},
  querySelector: () => null,
  querySelectorAll: () => [],
  // ⑤ 门控用例盒内对照会走到 showPopupMenu 的壳创建（contextMenu.js）：dummy 补齐
  // addEventListener/remove/getBoundingClientRect，防壳链路在 stub 上炸掉。
  createElement: () => ({
    style: {},
    classList: { add() {}, remove() {} },
    setAttribute() {},
    appendChild() {},
    addEventListener() {},
    remove() {},
    querySelector: () => null,
    querySelectorAll: () => [],
    hasAttribute: () => false,
    getAttribute: () => null,
    focus() {},
    blur() {},
    getBoundingClientRect: () => ({ left: 0, right: 0, top: 0, bottom: 0, width: 0, height: 0 }),
  }),
  documentElement: { classList: { contains: () => false } },
  body: { appendChild() {}, classList: { contains: () => false } },
  hidden: false,
};
// openQuoteMenuForRow 读选区（⑤）：无选区态 stub（isCollapsed ⇒ 短路，不触 range）。
globalThis.getSelection = () => ({ isCollapsed: true, rangeCount: 0, toString: () => '' });
// ⑤ 盒内对照/回退用例走到 showPopupMenu → focusTrap.pushLayer 的 instanceof 检查：
// stub 一个空类即可（dummy 不是实例 ⇒ 走默认分支）。
globalThis.HTMLElement = class HTMLElement {};

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const { isPointInContentRects, getMessageContentRects, isPointInMessageContent, openQuoteMenuForRow } = await import(
  pathToFileURL(join(ROOT, 'src/main/resources/web/js/msgQuote.js')).href
);

// ── ① isPointInContentRects ────────────────────────────────────────────────
test('isPointInContentRects 盒内命中（闭区间含边界）', () => {
  const rects = [{ left: 100, right: 300, top: 50, bottom: 90 }];
  assert.equal(isPointInContentRects(200, 70, rects), true);
  assert.equal(isPointInContentRects(100, 50, rects), true, '左上角闭区间');
  assert.equal(isPointInContentRects(300, 90, rects), true, '右下角闭区间');
});

test('isPointInContentRects 盒外与盒间隙不命中', () => {
  const rects = [
    { left: 100, right: 300, top: 50, bottom: 90 },
    { left: 100, right: 300, top: 100, bottom: 140 },
  ];
  assert.equal(isPointInContentRects(200, 95, rects), false, '两盒之间的行间隙');
  assert.equal(isPointInContentRects(50, 70, rects), false, '盒左外留白');
  assert.equal(isPointInContentRects(350, 70, rects), false, '盒右外留白');
  assert.equal(isPointInContentRects(200, 20, rects), false, '盒上方');
  assert.equal(isPointInContentRects(200, 500, rects), false, '盒下方');
});

test('isPointInContentRects 零尺寸/负尺寸矩形被忽略（隐藏行 .nf-tucked 等）', () => {
  const rects = [
    { left: 0, right: 0, top: 10, bottom: 10 },   // w=0
    { left: 0, right: 10, top: 10, bottom: 10 },  // h=0
    { left: 0, right: 10, top: 10, bottom: 5 },   // h<0（异常值）
    null,                                          // 空项跳过
    { left: 100, right: 200, top: 50, bottom: 80 },
  ];
  assert.equal(isPointInContentRects(5, 10, rects), false, '零尺寸盒上的点不算命中');
  assert.equal(isPointInContentRects(150, 60, rects), true, '正常盒仍命中');
});

test('isPointInContentRects width/height 为 0 时整盒跳过（即便 right/bottom 有跨度）', () => {
  // 契约：包含判定用 left/right/top/bottom；width/height（在场时）只驱动零尺寸过滤
  // ——真实 DOMRect 两者本一致；给不一致的桩盒是为了钉死「隐藏行零尺寸不命中」。
  assert.equal(isPointInContentRects(5, 5, [{ left: 0, right: 999, top: 0, bottom: 999, width: 0, height: 0 }]), false, 'width/height=0 ⇒ 忽略整盒');
  assert.equal(isPointInContentRects(5, 5, [{ left: 0, right: 999, top: 0, bottom: 999, width: 10, height: 10 }]), true, 'width/height>0 ⇒ 正常包含判定（界取 left/right/top/bottom）');
  assert.equal(isPointInContentRects(500, 500, [{ left: 0, right: 999, top: 0, bottom: 999 }]), true, '无 width/height ⇒ 同样以 right/bottom 为界');
});

test('isPointInContentRects 非法入参一律 false（不抛错）', () => {
  assert.equal(isPointInContentRects(NaN, 0, [{ left: 0, right: 1, top: 0, bottom: 1 }]), false);
  assert.equal(isPointInContentRects(0, Infinity, [{ left: 0, right: 1, top: 0, bottom: 1 }]), false);
  assert.equal(isPointInContentRects(0, 0, null), false);
  assert.equal(isPointInContentRects(0, 0, []), false);
  assert.equal(isPointInContentRects('1', 1, [{ left: 0, right: 2, top: 0, bottom: 2 }]), false, '非数字坐标');
});

// ── ② getMessageContentRects ──────────────────────────────────────────────
function fakeRow(pairs) {
  // pairs: [selector, [rect...]] —— querySelectorAll(sel) 模拟真实 DOM 对组合选择器
  // （'.bubble, .msg-quote-composite, .tool-card, .pop-group'）的展开匹配。
  return {
    querySelectorAll(sel) {
      const wanted = String(sel).split(',').map((s) => s.trim());
      const rects = pairs.filter((p) => wanted.includes(p[0])).flatMap((p) => p[1]);
      return rects.map((r) => ({
        getBoundingClientRect: () => ({
          left: r.left, right: r.right, top: r.top, bottom: r.bottom,
          width: r.width ?? r.right - r.left, height: r.height ?? r.bottom - r.top,
        }),
      }));
    },
  };
}

test('getMessageContentRects 收集内容盒（气泡/工具卡/媒体组各一）', () => {
  const row = fakeRow([
    ['.bubble', [{ left: 0, right: 200, top: 0, bottom: 40 }]],
    ['.tool-card', [{ left: 0, right: 260, top: 50, bottom: 90 }]],
    ['.pop-group', [{ left: 0, right: 240, top: 100, bottom: 140 }]],
    ['.msg-quote-composite', [{ left: 10, right: 190, top: 2, bottom: 16 }]],
  ]);
  const rects = getMessageContentRects(row);
  assert.equal(rects.length, 4);
  assert.deepEqual(
    rects.map((r) => [r.left, r.right]),
    [[0, 200], [0, 260], [0, 240], [10, 190]],
  );
});

test('getMessageContentRects 非法行对象返回空数组（不抛错）', () => {
  assert.deepEqual(getMessageContentRects(null), []);
  assert.deepEqual(getMessageContentRects(undefined), []);
  assert.deepEqual(getMessageContentRects({}), []);
});

// ── ③ isPointInMessageContent ─────────────────────────────────────────────
test('气泡内点命中、行内留白/气泡外空白不命中', () => {
  // 布局模拟：行宽 800，用户气泡（右对齐）left=500..760；AI 气泡 left=40..300
  const row = fakeRow([['.bubble', [{ left: 500, right: 760, top: 10, bottom: 60 }]]]);
  assert.equal(isPointInMessageContent(row, 600, 30), true, '气泡正文中');
  assert.equal(isPointInMessageContent(row, 750, 15), true, '气泡内边距区（仍在内容盒内）');
  assert.equal(isPointInMessageContent(row, 400, 30), false, '气泡左外行留白');
  assert.equal(isPointInMessageContent(row, 600, 5), false, '气泡上方行间隙');
  assert.equal(isPointInMessageContent(row, 600, 65), false, '气泡下方行间隙');
});

test('AI 行隐藏气泡（零尺寸）不命中、可见气泡命中', () => {
  const row = fakeRow([
    ['.bubble', [
      { left: 0, right: 0, top: 0, bottom: 0 },          // .nf-main-filtered 隐藏腿
      { left: 40, right: 300, top: 0, bottom: 44 },      // .nf-main-original 可见腿
    ]],
  ]);
  assert.equal(isPointInMessageContent(row, 200, 20), true);
  assert.equal(isPointInMessageContent(row, 20, 20), false, '可见盒外');
});

// ── ④ chip 居中样式回归钉（CSS 文本断言，防 vertical-align 回退）─────────────
const chatCss = readFileSync(join(ROOT, 'src/main/resources/web/css/chat.css'), 'utf8');
function ruleBody(selector) {
  const re = new RegExp(String.raw`${selector.replace(/\./g, '\\.')} \{([^}]*)\}`);
  const m = chatCss.match(re);
  assert.ok(m, `chat.css 内找到 ${selector} 规则`);
  return m[1];
}

test('.msg-token-chip 对齐：vertical-align: baseline（禁 middle 回退）＋外层 overflow 可见', () => {
  const body = ruleBody('.msg-token-chip');
  assert.match(body, /vertical-align:\s*baseline/, 'baseline——外层 overflow 可见 ⇒ inline-block 基线 = 内层文字基线，与相邻行内文字对齐');
  assert.doesNotMatch(body, /vertical-align:\s*middle/, 'middle 是 r1 居中偏差根因，禁回退');
  assert.doesNotMatch(body, /overflow\s*:/, '外层禁 overflow——非 visible 的 overflow 把 inline-block 基线退化成底边距缘；省略号职责在内层');
  assert.doesNotMatch(body, /text-overflow\s*:/, '外层禁 text-overflow——省略号已下放 .msg-token-chip-text');
});

test('.msg-token-fallback 同样 baseline＋外层 overflow 可见', () => {
  const body = ruleBody('.msg-token-fallback');
  assert.match(body, /vertical-align:\s*baseline/);
  assert.doesNotMatch(body, /vertical-align:\s*middle/);
  assert.doesNotMatch(body, /overflow\s*:/);
  assert.doesNotMatch(body, /text-overflow\s*:/);
});

test('.msg-token-chip-text 内层承接省略号（r2 新 DOM，禁删）', () => {
  const body = ruleBody('.msg-token-chip-text');
  // merge-quote-chip 合入批 2026-12-02 对齐：r2 批探针⑤定案内层 display
  // block→inline-block（Chromium 对「inline-block 外层＋block 内层」不按内层文字
  // 基线对齐，内层 inline-block 与直接文字几何全等；作者拍板四象限截图即
  // inline-block 终态）。本钉写于 block 时代未随终态更新——对齐为 inline-block，
  // 钉的意图（内层盒承接 max-width/overflow/ellipsis/nowrap 四件）不变。
  assert.match(body, /display:\s*inline-block/);
  assert.match(body, /max-width:\s*100%/, '窄屏 375×812 超宽短名仍受气泡宽约束');
  assert.match(body, /overflow:\s*hidden/);
  assert.match(body, /text-overflow:\s*ellipsis/);
  assert.match(body, /white-space:\s*nowrap/);
});

test('chip 行高收紧（1.3）：独占一行不撑高行距（≤ 气泡正文行距 1.55）', () => {
  const chip = ruleBody('.msg-token-chip');
  assert.match(chip, /line-height:\s*1\.3/);
  // 气泡正文行距口径（.bubble 行高 1.55 × 13px ≈ 20.2px；chip 盒 ≈ 12×1.3+2+2 ≈ 19.6px）
  // chip 盒高 19.6 < 气泡行距 20.2 ⇒ 独占一行行距不被撑高。
  const chipH = 12 * 1.3 + 2 * 1 + 2 * 1; // fs×lh + padding(--ds-space-hair×2) + border(1px×2)
  const bubbleLine = 13 * 1.55;
  assert.ok(chipH <= bubbleLine, `chip 盒高 ${chipH}px 须 ≤ 气泡行距 ${bubbleLine.toFixed(2)}px`);
});

// ── ⑤ openQuoteMenuForRow 作用域整体门控（引用chip居中r2批）───────────────────
function fakeMenuRow(pairs, opts = {}) {
  // 在 ② 的 fakeRow 上补 openQuoteMenuForRow 需要的行面：内容盒命中（pairs）、
  // 可选行矩形（无内容盒回退用）、matches（resolveQuoteDesc 的 AI 行判断 → false）。
  // 描述符不带 messageId/sessionId ⇒ quoteKeyOf 空键短路，isQuotedTarget 不触 state。
  const row = fakeRow(pairs);
  row.matches = () => false;
  row.dataset = {}; // resolveQuoteDesc 读 dataset.msgId（无 ⇒ 空 id，走既有回落链）
  if (opts.rowRect) {
    row.getBoundingClientRect = () => ({
      left: opts.rowRect.left, right: opts.rowRect.right, top: opts.rowRect.top, bottom: opts.rowRect.bottom,
      width: opts.rowRect.right - opts.rowRect.left, height: opts.rowRect.bottom - opts.rowRect.top,
    });
  }
  if (opts.desc) row.__nfQuoteDesc = opts.desc;
  return row;
}

test('⑤ 盒外 return false 且不 push 任何项（r2 门控收上来管全菜单）', () => {
  const row = fakeMenuRow([['.bubble', [{ left: 500, right: 760, top: 10, bottom: 60 }]]], {
    desc: { text: '正文内容' },
  });
  assert.equal(openQuoteMenuForRow(row, 400, 30), false, '气泡左外行留白 ⇒ 整个菜单不出（r1 在此还会弹「复制」）');
  assert.equal(openQuoteMenuForRow(row, 600, 5), false, '气泡上方行间隙 ⇒ 不出');
  assert.equal(openQuoteMenuForRow(row, 600, 65), false, '气泡下方行间隙 ⇒ 不出');
  assert.equal(openQuoteMenuForRow(row, 600, 30), true, '对照：气泡内照常放行（复制+引用全菜单）');
});

test('⑤ 无内容盒回退 row rect（r2 防回归：选择器未命中的行菜单不消失）', () => {
  const row = fakeMenuRow([], {
    rowRect: { left: 0, right: 800, top: 0, bottom: 60 },
    desc: { text: '正文内容' },
  });
  assert.equal(openQuoteMenuForRow(row, 700, 30), true, '行内、无内容盒 ⇒ 回退行矩形，菜单照常');
  assert.equal(openQuoteMenuForRow(row, 700, 100), false, '行外 ⇒ 不出');
  assert.equal(openQuoteMenuForRow(row, 900, 30), false, '行右外 ⇒ 不出');
});

test('⑤ 非法行/无描述符维持原短路（门控不影响既有守卫）', () => {
  assert.equal(openQuoteMenuForRow(null, 10, 10), false);
  assert.equal(openQuoteMenuForRow(undefined, 10, 10), false);
  const row = fakeMenuRow([], { rowRect: { left: 0, right: 800, top: 0, bottom: 60 } });
  assert.equal(openQuoteMenuForRow(row, 700, 30), false, '无 __nfQuoteDesc ⇒ 原短路 return false 不变');
});
