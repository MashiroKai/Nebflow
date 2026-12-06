// mobile-p5-memory.spec.mjs — P5「记忆」读态卡 + 编辑态切换验收
//（mobile-secondary-screens 实施批；样张 v3.5 P5 + 开放点①②③按设计批推荐；
//  面板合并批 2026-10-23 ①③⑤ 更新：记忆面板并入「智能体+记忆」合并面板
//  （#memory-modal 双分区页签），手机记忆键退场 —— 入口 = header 头像 →
//  智能体分区 → 记忆页签。
//  T1 重锚 2026-10-30（存量红挂账清零批）：几何判据从「308×560 悬浮盒居中
//  r16」重锚为 dock 批（894874bd8）「收编面统一页面化几何」—— #memory-modal
//  收编进 profile 页面体 in-flow 全幅（x=0 / w=375 / r0，mobileLayer.css
//  「收编面统一页面化几何（dock 批）」块），浮层 308 几何已整体退役。）
//
// 样张→实机 DOM 映射（实施批口径；T1 几何已按 dock 批换代重锚）：
//   §8-1 盒模型 …… #memory-modal：收编进 profile 页面体 in-flow 全幅
//        （x=0 / w=375 / r0；308×560 悬浮盒形态退役，见文件头重锚注记）。
//   scope seg 措辞（开放点②）…… .memory-tab 文案 =「智能体 · Soul.md /
//        用户 · User.md」（新键 memory.scopeAgent/scopeUser；拆层还原桌面原文）。
//        2026-12-06 订正：agent scope 的读写落盘是 Soul.md（MemoryStore.scala:41），
//        原「智能体 · memory.md」指向本面板不读写的文件（见 memory-panel-entries.spec.mjs）。
//   条目卡（开放点①切分规则采纳）…… .mh-memory-card =「## 标题」分节切
//        （标题 + 摘录两行截断 + scope 文件名脚注）。
//   「编辑」钮（开放点③）…… .mh-memory-edit ⇄ 桌面原 textarea（不做移动
//        编辑器）；Save = 桌面 saveMemory 原样（WS saveMemory 帧）。
//   开放点④ 卡脚更新时间 …… 后端无 mtime 透出，不实施（脚注仅 scope 文件名）。
//
// 数据面 = WS 夹具（getMemory → memoryData，按 scope 给内容），零后端、零 sbt。
// Run: node <stand>/node_modules/@playwright/test/cli.js test tests/mobile-p5-memory.spec.mjs

import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';
import { settlePanel } from './_mobile-panel-settle.mjs';

const WEB = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web');
const MIME = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.json': 'application/json', '.woff2': 'font/woff2', '.woff': 'font/woff',
  '.ttf': 'font/ttf',
};

const SID = 'p5-root-session';
const AGENT_MD = [
  '# 记忆',
  '',
  '项目背景速览。',
  '',
  '## 部署偏好',
  '优先使用 8111 端口启动开发服务器。',
  '',
  '## 代码风格',
  '使用中文注释。测试先行。',
].join('\n');
const USER_MD = '## 沟通偏好\n回复保持简短。';

test.use({ viewport: { width: 375, height: 812 }, hasTouch: true, colorScheme: 'dark' });

async function bootApp(page, {longMemory = false} = {}) {
  /** @type {string[]} */
  const sentTypes = [];
  await page.addInitScript(() => {
    localStorage.setItem('nebflow_token', 'e2e-token');
    localStorage.setItem('nebflow_locale', 'zh-CN');
  });
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    let p = decodeURIComponent(url.pathname);
    if (p === '/') p = '/index.html';
    if (p.startsWith('/api/')) {
      if (p === '/api/sessions') {
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }], activeId: SID }) });
      }
      return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    }
    const file = normalize(join(WEB, p));
    if (!file.startsWith(WEB)) return route.fulfill({ status: 403, body: 'forbidden' });
    try {
      return route.fulfill({ status: 200, contentType: MIME[extname(file)] || 'application/octet-stream', body: readFileSync(file) });
    } catch {
      return route.fulfill({ status: 404, body: 'not found' });
    }
  });
  await page.routeWebSocket(/\/ws/, (ws) => {
    const sendConfig = () => ws.send(JSON.stringify({
      type: 'configData', config: '{}', configured: true, onboarding: 'done',
    }));
    const sendSessions = () => ws.send(JSON.stringify({
      type: 'sessionList',
      sessions: [{ id: SID, name: 'root', agentName: 'Nebula' }],
      folders: [], activeId: SID,
    }));
    sendConfig();
    sendSessions();
    ws.onMessage((raw) => {
      let parsed;
      try { parsed = JSON.parse(raw); } catch { return; }
      sentTypes.push(String(parsed.type || ''));
      if (parsed.type === 'getConfig') sendConfig();
      else if (parsed.type === 'getSessions' || parsed.type === 'listSessions') sendSessions();
      else if (parsed.type === 'getMemory') {
        const content = parsed.scope === 'user' ? USER_MD : (longMemory ? Array.from({length:30},(_,i)=>`## Long memory title ${i}\n${'Memory body '.repeat(20)}`).join('\n\n') : AGENT_MD);
        ws.send(JSON.stringify({ type: 'memoryData', scope: parsed.scope, content }));
      } else if (parsed.type === 'getHistory') {
        ws.send(JSON.stringify({
          type: 'historyPage', sessionId: parsed.sessionId, messages: [], hasMore: false, offset: 0,
        }));
      }
    });
  });
  await page.goto('http://localhost:1/');
  await page.waitForFunction(async (rootSid) => {
    const s = (await import('/js/state.js')).default;
    return s.activeSessionId === rootSid && s.ws && s.ws.readyState === 1;
  }, SID, { timeout: 15000 });
  await page.waitForTimeout(300);
  return { sentTypes };
}

/** 开面板（面板合并批 ①③ 后形态）：记忆键退场（display:none 守护断言）——
 *  入口 = header 头像 → 合并面板（智能体分区默认）→ 记忆页签 → 读态卡。 */
async function openPanel(page) {
  await expect(page.locator('#memory-btn')).toBeHidden();
  await page.locator('#agent-avatar-btn').click();
  await expect(page.locator('#memory-overlay')).toHaveClass(/on/);
  await expect(page.locator('#memory-modal')).toBeVisible();
  await expect(page.locator('#memory-modal')).toHaveAttribute('data-pane', 'agent');
  await settlePanel(page, { overlaySel: '#memory-overlay', panelSel: '#memory-modal' });
  // 顶层页签切到记忆分区 → 记忆 scope tabs + 读态卡。
  await page.locator('.merged-tab[data-pane="memory"]').click();
  await settlePanel(page, { overlaySel: '#memory-overlay', panelSel: '#memory-modal' });
  await expect(page.locator('.mh-memory-card').first()).toBeVisible();
}

function watchErrors(page) {
  const errors = [];
  page.on('pageerror', (e) => errors.push(`pageerror: ${e.message}`));
  page.on('console', (m) => { if (m.type() === 'error') errors.push(`console: ${m.text()}`); });
  return errors;
}

test.beforeEach(async ({ page }, testInfo) => {
  harness = await bootApp(page, {longMemory: testInfo.title.startsWith('mobile memory audit')});
});
/** @type {{sentTypes: string[]}|null} */
let harness = null;

test('mobile memory audit: card geometry and long title', async ({ page }) => {
  await openPanel(page);
  const header = page.locator('.mobile-page[data-page="profile"] .mobile-back-btn');
  await expect(header).toBeVisible();
  const title = page.locator('.mh-memory-card-title').first();
  await title.evaluate(el => { el.textContent = 'long-memory-title-without-spaces-'.repeat(20); });
  const text = await title.evaluate(el => { const r=el.getBoundingClientRect(), cs=getComputedStyle(el); return {left:r.left,right:r.right,over:el.scrollWidth>el.clientWidth,ellipsis:cs.textOverflow}; });
  expect(text.left).toBeGreaterThanOrEqual(0); expect(text.right).toBeLessThanOrEqual(375);
  expect(text.over).toBe(true); expect(text.ellipsis).toBe('ellipsis');
  const scroll = page.locator('.mh-memory-cards');
  for (const f of [0,0.5,1]) {
    const r = await scroll.evaluate((el, fraction) => {el.scrollTop=(el.scrollHeight-el.clientHeight)*fraction; const b=el.getBoundingClientRect(), h=document.querySelector('.mobile-page[data-page="profile"] .mobile-back-btn').getBoundingClientRect(); const items=[...el.querySelectorAll('.mh-memory-card')].map(n=>n.getBoundingClientRect()).filter(r=>r.bottom>b.top && r.top<b.bottom).map(r=>({left:r.left,right:r.right,top:r.top})); return {left:b.left,right:b.right,top:b.top,headerBottom:h.bottom,scroll:el.scrollTop,max:el.scrollHeight-el.clientHeight,items};},f);
    expect(r.left).toBeGreaterThanOrEqual(0); expect(r.right).toBeLessThanOrEqual(375); expect(r.top).toBeGreaterThanOrEqual(r.headerBottom-1);
    expect(r.max).toBeGreaterThan(0); expect(Math.abs(r.scroll-r.max*f)).toBeLessThan(2);
    const hit=await header.evaluate(el=>{const b=el.getBoundingClientRect(),n=document.elementFromPoint(b.left+b.width/2,b.top+b.height/2); return n===el||el.contains(n)}); expect(hit).toBe(true);
    expect(r.items.length).toBeGreaterThan(0); for(const item of r.items) {expect(item.left).toBeGreaterThanOrEqual(0); expect(item.right).toBeLessThanOrEqual(375); if(item.top>=r.top) expect(item.top).toBeGreaterThanOrEqual(r.headerBottom-1);}
  }
  const cards=page.locator('.mh-memory-card');
  for(let i=0;i<await cards.count();i++) {const item=cards.nth(i); await item.evaluate(el=>el.scrollIntoView({block:'center',behavior:'instant'})); const b=await item.boundingBox(),h=await header.boundingBox(),d=await page.locator('#mobile-dock').boundingBox(); expect(b.y).toBeGreaterThanOrEqual(h.y+h.height); expect(b.y+b.height).toBeLessThanOrEqual(d.y);}
  await page.locator('.mh-memory-edit').click();
  await expect(page.locator('#memory-modal-body')).toBeVisible();
  const edit = await page.locator('#memory-modal-body').boundingBox();
  expect(edit.x).toBeGreaterThanOrEqual(0); expect(edit.x+edit.width).toBeLessThanOrEqual(375);
  await page.locator('.mh-memory-edit').click();
  const out=process.env.MOBILE_AUDIT_EVIDENCE;
  if(out) { const {mkdirSync}=await import('node:fs'); mkdirSync(out,{recursive:true}); await page.screenshot({path:join(out,'记忆.png'),animations:'disabled'}); }
});

test('T1 merged panel geometry: page-ized full-bleed adoption in profile page (dock 批换代判据)', async ({ page }) => {
  const errors = watchErrors(page);
  // 开面板（停在智能体分区）验证页面化盒模型；再切记忆分区验证读态默认。
  await expect(page.locator('#memory-btn')).toBeHidden();
  await page.locator('#agent-avatar-btn').click();
  await expect(page.locator('#memory-overlay')).toHaveClass(/on/);
  await settlePanel(page, { overlaySel: '#memory-overlay', panelSel: '#memory-modal' });
  // dock 批「收编面统一页面化几何」：收编面在页面体内 in-flow 全幅
  // （x=0 / w=375 / r0；原 308×560 悬浮盒居中 r16 形态已退役）。
  const geo = () => page.evaluate(() => {
    const m = document.getElementById('memory-modal');
    const r = m.getBoundingClientRect();
    return { x: Math.round(r.x), w: Math.round(r.width), radius: getComputedStyle(m).borderRadius, vw: window.innerWidth };
  });
  await expect.poll(geo, { timeout: 8000 }).toEqual({
    x: 0, w: 375, radius: '0px', vw: 375,
  });
  // 顶层双页签在场（合并面板注册形态）。
  await expect(page.locator('.merged-tab')).toHaveCount(2);
  await expect(page.locator('#memory-modal .ap-pane')).toBeVisible();
  // 记忆分区：读态默认 —— 卡显、textarea 隐。
  await page.locator('.merged-tab[data-pane="memory"]').click();
  await expect(page.locator('#mh-memory-cards')).toBeVisible();
  await expect(page.locator('#memory-content-input')).toBeHidden();
  expect(errors).toEqual([]);
});

test('T2 scope seg wording「智能体 · Soul.md / 用户 · User.md」(open point ②)', async ({ page }) => {
  const errors = watchErrors(page);
  await openPanel(page);
  const tabs = page.locator('.memory-tab');
  await expect(tabs).toHaveCount(2);
  expect(await tabs.nth(0).textContent()).toBe('智能体 · Soul.md');
  expect(await tabs.nth(1).textContent()).toBe('用户 · User.md');
  expect(errors).toEqual([]);
});

test('T3 entry cards parsed by「##」sections: title + excerpt + scope-file foot (open point ①)', async ({ page }) => {
  const errors = watchErrors(page);
  await openPanel(page);
  const cards = page.locator('.mh-memory-card');
  await expect(cards).toHaveCount(3); // 导言卡 + 两个 ## 节
  const titles = await cards.locator('.mh-memory-card-title').allTextContents();
  expect(titles).toEqual(['项目背景速览。', '部署偏好', '代码风格']);
  await expect(cards.nth(1).locator('.mh-memory-card-excerpt')).toHaveText('优先使用 8111 端口启动开发服务器。');
  await expect(cards.nth(1).locator('.mh-memory-card-foot')).toHaveText('Soul.md');
  expect(errors).toEqual([]);
});

test('T4 edit toggle ⇄ existing editor; Save = desktop saveMemory WS frame (open point ③)', async ({ page }) => {
  const errors = watchErrors(page);
  await openPanel(page);

  const editBtn = page.locator('.mh-memory-edit');
  await expect(editBtn).toHaveText('编辑');
  await editBtn.click();
  // 编辑态：桌面原 textarea + Save/Cancel 显；卡隐。
  await expect(page.locator('#memory-content-input')).toBeVisible();
  await expect(page.locator('#memory-content-input')).toHaveValue(AGENT_MD);
  await expect(page.locator('.mh-memory-cards')).toBeHidden();
  await expect(editBtn).toHaveText('完成');
  expect(await page.evaluate(() => document.body.classList.contains('mh-memory-editing'))).toBe(true);

  // 保存 = 桌面 saveMemory 原样（WS saveMemory 帧走同一路径）。
  await page.locator('#memory-modal-save').click();
  await expect.poll(() => harness?.sentTypes.includes('saveMemory'), { timeout: 5000 }).toBe(true);

  // 完成 → 回读态（按最新内容重切）。
  await editBtn.click();
  await expect(page.locator('#memory-content-input')).toBeHidden();
  await expect(page.locator('.mh-memory-cards')).toBeVisible();
  expect(await page.evaluate(() => document.body.classList.contains('mh-memory-editing'))).toBe(false);
  expect(errors).toEqual([]);
});

test('T5 scope switch: user tab → User.md content + foot, empty scope hint', async ({ page }) => {
  const errors = watchErrors(page);
  await openPanel(page);

  await page.locator('.memory-tab[data-scope="user"]').click();
  await expect(page.locator('.memory-tab[data-scope="user"]')).toHaveClass(/active/);
  await expect(page.locator('.mh-memory-card')).toHaveCount(1);
  await expect(page.locator('.mh-memory-card-title')).toHaveText('沟通偏好');
  await expect(page.locator('.mh-memory-card-foot')).toHaveText('User.md');
  await expect(page.locator('.mh-memory-card-excerpt')).toHaveText('回复保持简短。');
  expect(errors).toEqual([]);
});
