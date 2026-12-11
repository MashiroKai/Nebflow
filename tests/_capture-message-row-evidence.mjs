// tests/_capture-message-row-evidence.mjs — 消息行统一批（作者令 2026-12-12）三问实拍取证。
//
// 三问（作者原话口径）：
//   ① 好友窗文件卡卡尾 = 「在 Canvas 打开」，且点击**真的开 Canvas**；
//   ② 连续多条消息每条下方**恰一枚** footer（批2 截图③ 缺口不再现）；
//   ③ agent 代发消息行首 = `@bot` 头像 + 名字身份牌。
//
// 🔴 实拍面 = 真 web 树（真 index.html / 真模块图 / 真 CSS）+ 真渲染器（js/messages.js 的
//   bubbleEl）在真浏览器里出帧；截图 = 浏览器截图（不是手绘、不是 DOM 描述）。宿主容器由
//   本文件插入（好友窗面板的等价承载），标注行「好友窗（真渲染器）」为取证标注。
//
// Run（本次交付实拍取自第二条命令；落地目录 = 交付清单认定的**主 checkout** artifact 目录，
//     与 scripts/check-delivery.py 的推断一致）：
//   node tests/_capture-message-row-evidence.mjs
//   EV_OUT=D:/stand/stand/.stand/tmp/<wt>/evidence node tests/_capture-message-row-evidence.mjs

import { chromium } from 'playwright';
import { mkdir } from 'node:fs/promises';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { bootChat } from './_chat-face-harness.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const OUT = resolve(process.env.EV_OUT || join(HERE, '..', '.stand', 'tmp', 'message-row-evidence'));

const results = [];
const note = (name, pass, extra = '') => {
  results.push({ name, pass, extra });
  console.log(`${pass ? 'PASS' : 'FAIL'}  ${name}${extra ? '  — ' + extra : ''}`);
};

await mkdir(OUT, { recursive: true });
const b = await chromium.launch();
const page = await b.newPage({ viewport: { width: 1280, height: 860 } });
const errs = [];
page.on('pageerror', (e) => errs.push(String(e)));

try {
  await bootChat(page);

  // 取证宿主：好友窗面板等价承载（真 CSS、真渲染器出帧）。
  await page.evaluate(() => {
    const host = document.createElement('div');
    host.id = 'ev-host';
    host.setAttribute('style', [
      'position:fixed', 'right:16px', 'top:16px', 'width:470px', 'max-height:820px',
      'overflow:auto', 'padding:14px 16px', 'border-radius:14px', 'z-index:2147483000',
      'background:var(--color-bg, #f5f6f8)', 'box-shadow:0 12px 40px rgba(0,0,0,.18)',
      'display:flex', 'flex-direction:column', 'gap:2px',
    ].join(';'));
    const cap = document.createElement('div');
    cap.textContent = '好友窗（真渲染器 js/messages.js·bubbleEl）';
    cap.setAttribute('style', 'font:12px/1.6 system-ui;opacity:.6;margin-bottom:6px');
    host.appendChild(cap);
    document.body.appendChild(host);
    window.__evHost = host;
  });

  const conv = { id: 'ev-direct', kind: 'direct', friend: { userId: 'friend-1', name: '好友甲' } };

  // ── ① 文件卡卡尾 = 「在 Canvas 打开」────────────────────────────────────
  const q1 = await page.evaluate(({ conv }) => {
    const host = window.__evHost;
    [...host.querySelectorAll('.row')].forEach((n) => n.remove());
    return Promise.all([import('/js/messages.js'), import('/js/i18n.js')]).then(([msg, i18n]) => {
      const m = {
        id: 'ev-file-1', senderId: 'me', ours: true, createdAt: Date.now(), body: '',
        attachments: [{ id: 'att-ev-1', name: '方案笔记.md', size: 71680, mime: 'text/markdown', state: 'ready' }],
      };
      const row = msg.bubbleEl(m, conv);
      host.appendChild(row);
      const card = row.querySelector('.file-card');
      const tail = card && card.querySelector('.fwd-btn');
      return {
        expectedLabel: i18n.t('chat.popOpenCanvas'),
        cardTailLabel: tail ? tail.getAttribute('aria-label') : '',
        cardTailText: tail ? (tail.textContent || '').trim() : '',
        cardDownloadKeys: card ? card.querySelectorAll('.msg-dl').length : -1,
        footerDownloadKeys: row.querySelectorAll(':scope > .duration-badge .msg-dl').length,
        footers: row.querySelectorAll(':scope > .duration-badge').length,
        rowClass: row.className,
      };
    });
  }, { conv });

  // 文案真源 = i18n 键 `chat.popOpenCanvas`（zh「在看板打开」/ en「Open in Canvas」）——
  // 断言锚在键的运行时值上，不写字面量（作者口径的「在 Canvas 打开」= 该键的 en 文案）。
  note('① 好友窗文件卡卡尾存在且 = 「在 Canvas 打开」键（chat.popOpenCanvas）',
    q1.cardTailLabel === q1.expectedLabel && q1.cardTailLabel.length > 0,
    `aria-label=${JSON.stringify(q1.cardTailLabel)} key=${JSON.stringify(q1.expectedLabel)}`);
  note('① 卡内零下载键（下载已统一进 footer）', q1.cardDownloadKeys === 0, `card .msg-dl=${q1.cardDownloadKeys}`);
  note('① footer 承载下载键（多件走整组键的同源规则）', q1.footerDownloadKeys === 1,
    `footer .msg-dl=${q1.footerDownloadKeys}`);
  await page.locator('#ev-host').screenshot({ path: join(OUT, '01-friend-file-card-tail.png') });

  // 点击卡尾键 ⇒ 真开 Canvas（attachmentPreview 面板页签落地）
  const before = await page.evaluate(() => document.querySelectorAll('[data-attachment-preview="1"]').length);
  await page.locator('#ev-host .file-card .fwd-btn').first().click();
  let opened = 0;
  for (let i = 0; i < 40 && !opened; i++) {
    await page.waitForTimeout(150);
    opened = await page.evaluate(() => document.querySelectorAll('[data-attachment-preview="1"]').length);
  }
  note('① 点击卡尾键 ⇒ Canvas 预览页签真打开', opened > before && opened > 0,
    `before=${before} after=${opened}`);
  await page.screenshot({ path: join(OUT, '02-canvas-opened-by-card-tail.png') });

  // ── ② 连续多条消息：每条下方恰一枚 footer ────────────────────────────────
  const q2 = await page.evaluate(({ conv }) => {
    const host = window.__evHost;
    host.querySelectorAll('.row').forEach((n) => n.remove());
    return Promise.all([import('/js/messages.js'), import('/js/i18n.js')]).then(([msg, i18n]) => {
      const fixtures = [
        { id: 'ev-2a', ours: true, senderId: 'me', body: '第一条：连续消息 footer 计数取证。' },
        { id: 'ev-2b', ours: false, senderId: 'friend-1', body: '第二条：对方发来的纯文本。' },
        {
          id: 'ev-2c', ours: true, senderId: 'me', body: '',
          attachments: [{ id: 'att-ev-2', name: '报告.pdf', size: 204800, mime: 'application/pdf', state: 'ready' }],
        },
        { id: 'ev-2d', ours: true, senderId: 'me', body: '第四条：紧接文件行之后。' },
      ];
      const counts = [];
      fixtures.forEach((f, i) => {
        const row = msg.bubbleEl({ createdAt: Date.now() - (fixtures.length - i) * 60000, ...f }, conv);
        host.appendChild(row);
        counts.push(row.querySelectorAll(':scope > .duration-badge').length);
      });
      return { counts };
    });
  }, { conv });
  note('② 连续 4 条消息每条下方恰一枚 footer（零缺口 / 零双枚）',
    q2.counts.length === 4 && q2.counts.every((n) => n === 1), `per-row=${q2.counts.join(',')}`);
  await page.locator('#ev-host').screenshot({ path: join(OUT, '03-footer-per-message.png') });

  // ── ③ agent 代发行首 = @bot 身份牌 ─────────────────────────────────────
  const q3 = await page.evaluate(({ conv }) => {
    const host = window.__evHost;
    host.querySelectorAll('.row').forEach((n) => n.remove());
    return Promise.all([import('/js/messages.js'), import('/js/i18n.js')]).then(([msg, i18n]) => {
      const row = msg.bubbleEl({
        id: 'ev-3a', senderId: 'me', ours: true, origin: 'agent', createdAt: Date.now(),
        senderBot: { id: 'bot-evidence', name: '代码助手' },
        body: '这条消息由 bot 代发：行首应出现 @bot 头像 + 名字身份牌。',
      }, conv);
      host.appendChild(row);
      // 同一夹具的降级对照（senderBot 缺席 ⇒ footer 通用徽章）
      const row2 = msg.bubbleEl({
        id: 'ev-3b', senderId: 'me', ours: true, origin: 'agent', createdAt: Date.now() + 1000,
        body: '对照：wire 无 senderBot（旧服务端）⇒ 降级为通用「Agent 代发」徽章。',
      }, conv);
      host.appendChild(row2);
      const pill = row.querySelector(':scope > .bot-identity-pill');
      return {
        pillText: pill ? (pill.textContent || '').trim() : '',
        pillBotId: pill ? pill.getAttribute('data-bot-id') || pill.getAttribute('bot-id') || '' : '',
        pillFirst: row.firstElementChild === pill,
        rowClass: row.className,
        withBotBadge: row.querySelectorAll('.fm-msg-agent-badge').length,
        noBotBadge: row2.querySelectorAll('.fm-msg-agent-badge').length,
        fallbackText: (row2.querySelector('.fm-msg-agent-badge') || {}).textContent || '',
      };
    });
  }, { conv });
  note('③ 代发消息行首 = bot 身份牌（含名字）', q3.pillFirst && q3.pillText.includes('代码助手'),
    `first=${q3.pillFirst} pill=${JSON.stringify(q3.pillText)} row=${q3.rowClass}`);
  note('③ senderBot 在场 ⇒ footer 无通用徽章；缺席 ⇒ 降级徽章在场',
    q3.withBotBadge === 0 && q3.noBotBadge === 1,
    `with=${q3.withBotBadge} without=${q3.noBotBadge} ${JSON.stringify(q3.fallbackText)}`);
  await page.locator('#ev-host').screenshot({ path: join(OUT, '04-agent-senderbot-pill.png') });

  note('页面零 pageerror', errs.length === 0, errs.join(' | '));
} finally {
  await b.close();
}

const failed = results.filter((r) => !r.pass).length;
console.log(`\n${results.length - failed}/${results.length} PASS — 实拍图 ${OUT}`);
process.exit(failed ? 1 : 0);
