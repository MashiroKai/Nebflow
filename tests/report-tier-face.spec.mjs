// report-tier-face.spec.mjs — 等级泄露修复批（2026-12-11，作者裁定②「temp / ask
// 补注入」+ 裁定③「delegate 过程全部显示」）· 显示面回归。
//
// 判据（真浏览器 + 真模块图，经 _chat-face-harness.mjs；无后端）。可见面读数按
// **真实 CSS 显隐**取（botMode.css：bot/temp 会话显 `.nf-main-original`、隐
// `.nf-main-filtered`；其余会话按 report 块面）：
//   R1 temp 临时会话（sessionKind=temp）带平衡 `<report>` 块 ⇒ 转录零裸标签
//      （补注入后提示词与显示面同等级——注入不得把标签泄漏到用户眼前），块内正文可见。
//   R2 temp 会话零块消息 ⇒ 全文可见可读（零块是合法形态，不吞、不空泡）。
//   R3 后台（delegate/subagent 形态：非 bot/temp、未打 isRoot 戳）零块纯文本 ⇒
//      逐字全文可见（注入回收后后台产出纯文本，过程腿必须全文显示，绝不折叠成空）。
//   R4 后台面带块（自选包裹）⇒ 标签不现形（不回归）。
//
// 运行：./node_modules/.bin/playwright test tests/report-tier-face.spec.mjs --reporter=line
import { test, expect } from '@playwright/test';
import { historyFixture, bootChat } from './_chat-face-harness.mjs';

const now = Date.now();

const REPORT_TEXT = [
  '过程叙述：先读了三处调用点。',
  '<report>',
  '结论：注入面已按可见性分级，temp 面同等级可见。',
  '</report>',
  '框外补充：机器面细节不该进可见面。',
].join('\n');

const TEMP_ZERO_TEXT = 'temp 会话的零块纯文字：没有 report 块，也应当整段可见。\n第二段照常。';

/** temp 面：一轮带块（R1）+ 一轮零块（R2）。 */
function tempHistory() {
  return [
    ...historyFixture(2, { lastRole: 'user' }),
    { type: 'ai', text: REPORT_TEXT, terminal: true, durationMs: 700, model: 'stub-x', isRoot: false, timestamp: now - 20000 },
    { type: 'user', text: '继续', timestamp: now - 10000 },
    { type: 'ai', text: TEMP_ZERO_TEXT, terminal: true, durationMs: 400, model: 'stub-x', isRoot: false, timestamp: now - 5000 },
  ];
}

/** 后台面（delegate 过程腿形态：非 bot/temp、无 isRoot 戳）。 */
function backgroundHistory() {
  return [
    ...historyFixture(2, { lastRole: 'user' }),
    { type: 'user', text: '再来', timestamp: now - 8000 },
  ];
}

/** 页内可见面读数：行是否真正显示（CSS + hidden），以及该行所有气泡的可见文本拼接。 */
function visibleFaceOf() {
  const rows = [...document.querySelectorAll('#chat .row.ai')];
  return rows.map((row) => {
    const bubbles = [...row.querySelectorAll('.bubble')];
    const shown = bubbles.filter((b) => {
      if (b.hidden) return false;
      const cs = getComputedStyle(b);
      return cs.display !== 'none' && cs.visibility !== 'hidden';
    });
    const cs = getComputedStyle(row);
    return {
      text: row.textContent || '',
      rowShown: cs.display !== 'none',
      shownText: shown.map((b) => b.textContent || '').join('\n'),
    };
  });
}

test.describe('report 块等级面：temp 补注入后的可见面 + 后台过程全文', () => {
  test('R1/R2：temp 面零裸标签、块内正文可见；零块消息全文可见', async ({ page }) => {
    await bootChat(page, { history: tempHistory(), sessionKind: 'temp' });
    await page.waitForTimeout(500);
    const faces = await page.evaluate(visibleFaceOf);
    const block = faces.find((f) => f.text.includes('注入面已按可见性分级'));
    const zero = faces.find((f) => f.text.includes('temp 会话的零块纯文字'));
    const allText = await page.evaluate(() => document.getElementById('chat').textContent || '');
    expect(block, '带块轮存在').toBeTruthy();
    expect(block.shownText, 'temp 面块内正文可见').toContain('注入面已按可见性分级');
    expect(/<\/?report>/.test(block.shownText), 'temp 可见面零裸标签').toBe(false);
    expect(/<\/?report>/.test(allText), '整个 temp 转录零裸标签').toBe(false);
    expect(zero, '零块轮存在').toBeTruthy();
    expect(zero.rowShown, 'temp 零块轮整行可见（不塌）').toBe(true);
    expect(zero.shownText, 'temp 零块消息全文可见（不吞文）').toContain('第二段照常');
  });

  test('R3/R4：后台过程腿（注入泡）全文可见；自选包裹的块只显块内且标签不现形', async ({ page }) => {
    await bootChat(page, { history: backgroundHistory() });
    await page.waitForTimeout(400);
    // 真实过程腿 = child-report 进度事件被父会话以**注入泡**呈现（MailboxDrain
    // visibility → emitInjectedUserEvent → renderInjectedBubble）。这里直接驱动同一
    // 构造点：不伪造第二套 DOM。
    await page.evaluate(async () => {
      const chat = await import('./js/chat.js');
      chat.renderInjectedBubble('子代理过程：读文件 3 处，改 1 处，未产生 report 块。', 'child-report', Date.now(), 'progress');
      chat.renderInjectedBubble('<report>自选包裹的块内正文</report>', 'child-report', Date.now(), 'progress');
    });
    await page.waitForTimeout(300);
    const r = await page.evaluate(() => {
      const rows = [...document.querySelectorAll('#chat .row')];
      const rowOf = (needle) => rows.find((row) => (row.textContent || '').includes(needle)) || null;
      const faceOf = (row) => {
        if (!row) return { shown: '', body: null };
        const body = row.querySelector('.injected-content') || row.querySelector('.bubble');
        return {
          shown: body ? body.textContent || '' : '',
          bodyDisplay: body ? getComputedStyle(body).display : 'none',
        };
      };
      return {
        plain: faceOf(rowOf('子代理过程：读文件 3 处')),
        wrapped: faceOf(rowOf('自选包裹的块内正文')),
        chat: document.getElementById('chat').textContent || '',
      };
    });
    expect(r.plain.shown, '后台纯文本过程全文可见（裁定③：过程全部显示）').toContain('未产生 report 块');
    expect(r.wrapped.shown, '自选包裹的块内正文可见').toContain('自选包裹的块内正文');
    expect(/<\/?report>/.test(r.chat), '后台过程面零裸标签').toBe(false);
  });
});
