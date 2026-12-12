// tests/_capture-message-row-evidence.mjs — 消息行统一批（作者令 2026-12-12）三问实拍取证。
//
// 三问（作者原话口径）+ 09:41 追加裁定：
//   ① 好友窗文件卡卡尾 = 「在 Canvas 打开」，且点击**真的开 Canvas**；
//   ② 连续多条消息每条下方**恰一枚** footer（批2 截图③ 缺口不再现）；
//   ③ 代发消息的 **Bot 头像 + Bot 名字在 footer 原「Agent 代发」位**（作者令 09:41：
//      「就把头像和 BOT 的名字放到 footer 那里显示就好了」），`senderBot` 缺席时同一位
//      降级为通用徽章；footer **不得**出现莫名空白（图标必须真渲染、间距均一）。
//
// 🔴 实拍面 = 真 web 树（真 index.html / 真模块图 / 真 CSS）+ 真渲染器（js/messages.js 的
//   bubbleEl）在真浏览器里出帧；截图 = 浏览器截图。宿主容器由本文件插入（好友窗面板的
//   等价承载），标注行「好友窗（真渲染器）」为取证标注。
// 🔴 图标初始化：真应用在 keyedDiff 之后调 `createIconsIn(flow)`（messages.js:5487）；
//   取证必须同样初始化——否则 `<i data-lucide>` 留 0×0 空盒，footer 会**看起来**有一片
//   空白（作者 09:41 那一问的直接成因）。
//
// Run（落地目录 = 交付清单认定的主 checkout artifact 目录，与 scripts/check-delivery.py 一致）：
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

const setTheme = async (theme) => {
  await page.evaluate((t) => {
    if (t) document.documentElement.setAttribute('data-theme', t);
    else document.documentElement.removeAttribute('data-theme');
  }, theme);
};

/** 建取证宿主 + 内置「造行并初始化图标」的助手（每题重铺）。 */
const mount = async () => {
  await page.evaluate(() => {
    let host = document.getElementById('ev-host');
    if (!host) {
      host = document.createElement('div');
      host.id = 'ev-host';
      document.body.appendChild(host);
    }
    host.setAttribute('style', [
      'position:fixed', 'right:16px', 'top:16px', 'width:470px', 'max-height:840px',
      'overflow:auto', 'padding:14px 16px', 'border-radius:14px', 'z-index:2147483000',
      'background:var(--color-bg, #f5f6f8)', 'box-shadow:0 12px 40px rgba(0,0,0,.18)',
      'display:flex', 'flex-direction:column', 'gap:2px',
    ].join(';'));
    host.innerHTML = '<div style="font:12px/1.6 system-ui;opacity:.6;margin-bottom:6px">好友窗（真渲染器 js/messages.js·bubbleEl）</div>';
  });
};

try {
  await bootChat(page);
  const conv = { id: 'ev-direct', kind: 'direct', friend: { userId: 'friend-1', name: '好友甲' } };

  // ── ① 文件卡卡尾 = 「在 Canvas 打开」────────────────────────────────────
  await setTheme(null);
  await mount();
  const q1 = await page.evaluate(async ({ conv }) => {
    const host = document.getElementById('ev-host');
    const msg = await import('/js/messages.js');
    const utils = await import('/js/utils.js');
    const i18n = await import('/js/i18n.js');
    const row = msg.bubbleEl({
      id: 'ev-file-1', senderId: 'me', ours: true, createdAt: Date.now(), body: '',
      attachments: [{ id: 'att-ev-1', name: '方案笔记.md', size: 71680, mime: 'text/markdown', state: 'ready' }],
    }, conv);
    host.appendChild(row);
    utils.createIconsIn(row);
    const card = row.querySelector('.file-card');
    const tail = card && card.querySelector('.fwd-btn');
    const foot = row.querySelector(':scope > .duration-badge');
    return {
      expectedLabel: i18n.t('chat.popOpenCanvas'),
      cardTailLabel: tail ? tail.getAttribute('aria-label') : '',
      cardDownloadKeys: card ? card.querySelectorAll('.msg-dl').length : -1,
      footerDownloadKeys: row.querySelectorAll(':scope > .duration-badge .msg-dl').length,
      footers: row.querySelectorAll(':scope > .duration-badge').length,
      iconLeft: foot ? foot.querySelectorAll('i[data-lucide]').length : -1,
      emptyKeys: foot ? [...foot.querySelectorAll('button')].filter((x) => {
        const kid = x.querySelector('svg, img, i');
        if (!kid) return true;
        const r2 = kid.getBoundingClientRect();
        return r2.width <= 0 && r2.height <= 0;
      }).length : -1,
    };
  }, { conv });
  // 文案真源 = i18n 键 `chat.popOpenCanvas`（zh「在看板打开」/ en「Open in Canvas」）——
  // 作者口径的「在 Canvas 打开」= 该键的 en 文案，断言锚在键的运行时值上，不写字面量。
  note('① 好友窗文件卡卡尾存在且 = 「在 Canvas 打开」键（chat.popOpenCanvas）',
    q1.cardTailLabel === q1.expectedLabel && q1.cardTailLabel.length > 0,
    `aria-label=${JSON.stringify(q1.cardTailLabel)} key=${JSON.stringify(q1.expectedLabel)}`);
  note('① 卡内零下载键（下载已统一进 footer）', q1.cardDownloadKeys === 0, `card .msg-dl=${q1.cardDownloadKeys}`);
  note('① footer 承载下载键（多件走整组键的同源规则）', q1.footerDownloadKeys === 1,
    `footer .msg-dl=${q1.footerDownloadKeys}`);
  note('① footer 无空洞（图标零残留 + 零空键位）', q1.iconLeft === 0 && q1.emptyKeys === 0,
    `i-left=${q1.iconLeft} emptyKeys=${q1.emptyKeys}`);
  await page.locator('#ev-host').screenshot({ path: join(OUT, '01-friend-file-card-tail.png') });
  await page.locator('#ev-host .row .duration-badge').first().screenshot({ path: join(OUT, '01b-footer-zoom.png') });

  const before = await page.evaluate(() => document.querySelectorAll('[data-attachment-preview="1"]').length);
  await page.locator('#ev-host .file-card .fwd-btn').first().click();
  let opened = 0;
  for (let i = 0; i < 40 && !opened; i++) {
    await page.waitForTimeout(150);
    opened = await page.evaluate(() => document.querySelectorAll('[data-attachment-preview="1"]').length);
  }
  note('① 点击卡尾键 ⇒ Canvas 预览页签真打开', opened > before && opened > 0, `before=${before} after=${opened}`);
  await page.screenshot({ path: join(OUT, '02-canvas-opened-by-card-tail.png') });

  // ── ② 连续多条消息：每条下方恰一枚 footer ────────────────────────────────
  await mount();
  const q2 = await page.evaluate(async ({ conv }) => {
    const host = document.getElementById('ev-host');
    const msg = await import('/js/messages.js');
    const utils = await import('/js/utils.js');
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
    let iconLeft = 0;
    fixtures.forEach((f, i) => {
      const row = msg.bubbleEl({ createdAt: Date.now() - (fixtures.length - i) * 60000, ...f }, conv);
      host.appendChild(row);
      utils.createIconsIn(row);
      counts.push(row.querySelectorAll(':scope > .duration-badge').length);
      iconLeft += row.querySelectorAll('.duration-badge i[data-lucide]').length;
    });
    return { counts, iconLeft };
  }, { conv });
  note('② 连续 4 条消息每条下方恰一枚 footer（零缺口 / 零双枚）',
    q2.counts.length === 4 && q2.counts.every((n) => n === 1), `per-row=${q2.counts.join(',')}`);
  note('② 四行 footer 图标全部真渲染（无空盒）', q2.iconLeft === 0, `i-left=${q2.iconLeft}`);
  await page.locator('#ev-host').screenshot({ path: join(OUT, '03-footer-per-message.png') });

  // ── ③ 代发身份 = footer 原「Agent 代发」位（含降级对照）──────────────────
  for (const theme of [null, 'dark']) {
    await setTheme(theme);
    await mount();
    const q3 = await page.evaluate(async ({ conv }) => {
      const host = document.getElementById('ev-host');
      const msg = await import('/js/messages.js');
      const utils = await import('/js/utils.js');
      const mk = (extra) => {
        const row = msg.bubbleEl({
          senderId: 'me', ours: true, createdAt: Date.now(), ...extra,
        }, conv);
        host.appendChild(row);
        utils.createIconsIn(row);
        return row;
      };
      const withBot = mk({
        id: 'ev-3a', origin: 'agent', senderBot: { id: 'bot-evidence', name: '代码助手' },
        body: '这条消息由 bot 代发：footer 首件应当是 Bot 头像 + Bot 名字（原「Agent 代发」位）。',
      });
      const noBot = mk({
        id: 'ev-3b', origin: 'agent',
        body: '对照：wire 无 senderBot（旧服务端）⇒ 同一位降级为通用「Agent 代发」徽章。',
      });
      const foot = withBot.querySelector(':scope > .duration-badge');
      const pill = foot && foot.querySelector('.bot-identity-pill');
      const av = pill && pill.querySelector('.bot-identity-pill-av');
      const avBox = av ? av.getBoundingClientRect() : null;
      const foot2 = noBot.querySelector(':scope > .duration-badge');
      return {
        rowClass: withBot.className,
        authorPill: withBot.querySelectorAll(':scope > .bot-identity-pill').length,
        footPillText: pill ? (pill.textContent || '').trim() : '',
        footPillFirst: !!(pill && foot.firstElementChild === pill),
        avatarBox: avBox ? { w: +avBox.width.toFixed(1), h: +avBox.height.toFixed(1) } : null,
        withBotGeneric: withBot.querySelectorAll('.fm-msg-agent-badge').length,
        noBotGeneric: (foot2 && foot2.querySelector('.fm-msg-agent-badge') || {}).textContent || '',
        noBotGenericFirst: !!(foot2 && foot2.firstElementChild
          && foot2.firstElementChild.classList.contains('fm-msg-agent-badge')),
        iconLeft: foot ? foot.querySelectorAll('i[data-lucide]').length : -1,
      };
    }, { conv });
    const tag = theme === 'dark' ? 'dark' : 'light';
    note(`③ [${tag}] 代发身份在 footer 首件 = Bot 头像 + 名字`,
      q3.footPillFirst && q3.footPillText.includes('代码助手') && !!q3.avatarBox && q3.avatarBox.w > 0,
      `first=${q3.footPillFirst} text=${JSON.stringify(q3.footPillText)} avatar=${JSON.stringify(q3.avatarBox)}`);
    note(`③ [${tag}] 行首无身份牌；senderBot 在场 footer 无通用徽章`, q3.authorPill === 0 && q3.withBotGeneric === 0,
      `authorPill=${q3.authorPill} generic=${q3.withBotGeneric} row=${q3.rowClass}`);
    note(`③ [${tag}] 缺席态同一位降级为通用「Agent 代发」徽章`,
      !!q3.noBotGeneric && q3.noBotGenericFirst, `text=${JSON.stringify(q3.noBotGeneric)} first=${q3.noBotGenericFirst}`);
    note(`③ [${tag}] footer 图标真渲染（无空盒）`, q3.iconLeft === 0, `i-left=${q3.iconLeft}`);
    await page.locator('#ev-host').screenshot({ path: join(OUT, theme === 'dark' ? '05-agent-bot-in-footer-dark.png' : '04-agent-bot-in-footer.png') });
    await page.locator('#ev-host .row .duration-badge').first().screenshot({ path: join(OUT, theme === 'dark' ? '05b-footer-zoom-dark.png' : '04b-footer-zoom.png') });
  }
  await setTheme(null);

  // ── 细节档（3× scale）：亮/暗两主题下 footer 的近距实拍 + 对比度读数 ─────────
  // 作者 09:41 那一问要求「footer 细节清晰可辨」——1× 截图在 11px 字阶上说明不了问题，
  // 所以另起 3× 上下文拍近距图，并把身份件文案与 footer 底色的 WCAG 对比度一并落读数。
  const ctx3 = await b.newContext({ viewport: { width: 900, height: 420 }, deviceScaleFactor: 3 });
  const zpage = await ctx3.newPage();
  await bootChat(zpage);
  const zoomOut = {};
  for (const theme of [null, 'dark']) {
    const tag = theme === 'dark' ? 'dark' : 'light';
    const r = await zpage.evaluate(async ({ theme }) => {
      if (theme) document.documentElement.setAttribute('data-theme', theme);
      else document.documentElement.removeAttribute('data-theme');
      let host = document.getElementById('zr');
      if (!host) { host = document.createElement('div'); host.id = 'zr'; document.body.appendChild(host); }
      host.setAttribute('style', 'position:fixed;left:8px;top:8px;width:520px;padding:10px;background:var(--color-bg);z-index:9');
      host.innerHTML = '';
      const msg = await import('/js/messages.js');
      const utils = await import('/js/utils.js');
      const conv = { id: 'c', kind: 'direct', friend: { userId: 'f1', name: '好友甲' } };
      const mk = (extra) => {
        const row = msg.bubbleEl({ senderId: 'me', ours: true, createdAt: Date.now(), ...extra }, conv);
        host.appendChild(row); utils.createIconsIn(row); return row;
      };
      const withBot = mk({ id: 'z1', origin: 'agent', senderBot: { id: 'bot-1', name: '代码助手' }, body: '正文' });
      const noBot = mk({ id: 'z2', origin: 'agent', body: '正文' });
      const lum = (c) => {
        const m = String(c).match(/rgba?\(([^)]+)\)/);
        const p = m ? m[1].split(/[,/\s]+/).filter(Boolean).map(Number) : [0, 0, 0];
        const f = (v) => { const x = v / 255; return x <= 0.04045 ? x / 12.92 : ((x + 0.055) / 1.055) ** 2.4; };
        return 0.2126 * f(p[0]) + 0.7152 * f(p[1]) + 0.0722 * f(p[2]);
      };
      const ratio = (a, b2) => { const x = lum(a), y = lum(b2); return +(((Math.max(x, y) + 0.05) / (Math.min(x, y) + 0.05)).toFixed(2)); };
      const nameEl = withBot.querySelector('.bot-identity-pill-name');
      const pageBg = getComputedStyle(host).backgroundColor;
      const foot = withBot.querySelector(':scope > .duration-badge');
      return {
        nameColor: getComputedStyle(nameEl).color,
        contrastName: ratio(getComputedStyle(nameEl).color, pageBg),
        contrastBadge: ratio(getComputedStyle(noBot.querySelector('.fm-msg-agent-badge')).color, pageBg),
        footW: +foot.getBoundingClientRect().width.toFixed(1),
        rowH: +withBot.getBoundingClientRect().height.toFixed(1),
      };
    }, { theme });
    zoomOut[tag] = r;
    note(`细节档 [${tag}] 身份件文案对比度 = 通用徽章同档（≥4.3:1，同一 token ⇒ 不是新增弱对比）`,
      r.contrastName >= 4.3 && r.contrastName === r.contrastBadge,
      `name=${r.contrastName} badge=${r.contrastBadge} color=${r.nameColor} footW=${r.footW}`);
    await zpage.locator('#zr .row .duration-badge').first().screenshot({ path: join(OUT, `06-footer-zoom-3x-${tag}.png`) });
    await zpage.locator('#zr').screenshot({ path: join(OUT, `07-rows-3x-${tag}.png`) });
  }
  await ctx3.close();

  note('页面零 pageerror', errs.length === 0, errs.join(' | '));
} finally {
  await b.close();
}

const failed = results.filter((r) => !r.pass).length;
console.log(`\n${results.length - failed}/${results.length} PASS — 实拍图 ${OUT}`);
process.exit(failed ? 1 : 0);
