import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';
const web = process.env.WEB_TREE || join(dirname(fileURLToPath(import.meta.url)), '..', 'src/main/resources/web');
const root = 'expanded-root', sid = 'delegate-expanded';
const mime = { '.html':'text/html', '.js':'text/javascript', '.css':'text/css', '.json':'application/json', '.svg':'image/svg+xml', '.woff2':'font/woff2' };
const thinking = Array.from({length: 9}, (_, i) => `思考步骤${i + 1}：检查结果`).join('\n\n');
const history = [{type:'user', text:'请检查'}, {type:'ai', thinking, text:''}, {type:'tool', label:'Read', content:'工具结果完整内容', input:{file_path:'/demo'}}, {type:'ai', text:'已完成', terminal:true}];
async function boot(page, replay) {
  await page.addInitScript(() => { localStorage.setItem('nebflow_token','e2e-token'); localStorage.setItem('nebflow_locale','zh-CN'); });
  await page.route('**/*', route => { const u = new URL(route.request().url()); let p = decodeURIComponent(u.pathname); if (p === '/') p = '/index.html'; if (p.startsWith('/api/')) return route.fulfill({status:200, contentType:'application/json', body:'{}'}); const f = normalize(join(web,p)); if (!f.startsWith(web)) return route.fulfill({status:403}); try { return route.fulfill({status:200, contentType:mime[extname(f)] || 'application/octet-stream', body:process.env.RULE_MUTANT === '6' && p === '/js/utils.js' ? readFileSync(f,'utf8').replace("if (bareProcess || card.closest('[data-nf-bare-process-rows=\"1\"]')) {", 'if (false) {') : readFileSync(f)}); } catch { return route.fulfill({status:404}); } });
  const historyRequests = [];
  await page.routeWebSocket(/\/ws/, ws => { const config = () => ws.send(JSON.stringify({type:'configData',config:'{}',configured:true,onboarding:'done'})); const sessions = () => ws.send(JSON.stringify({type:'sessionList',sessions:[{id:root,name:'root',agentName:'Nebula'}],folders:[],activeId:root})); config(); sessions(); ws.onMessage(raw => {const m = JSON.parse(raw); if (m.type === 'getConfig') config(); if (m.type === 'getSessions' || m.type === 'listSessions') sessions(); if (m.type === 'getHistory') { historyRequests.push(m.sessionId); ws.send(JSON.stringify({type:'historyPage',sessionId:m.sessionId,messages:replay && m.sessionId === sid ? history : (replay && m.sessionId === root ? [{type:'user',text:'主会话请求'},{type:'tool',label:'Read',content:'主会话工具'},{type:'ai',isRoot:true,text:'<report>主会话结果</report>',terminal:true}] : []),hasMore:false,offset:0,total:replay && m.sessionId === sid ? history.length : 0})); } }); });
  await page.goto('http://localhost:1/');
  await page.waitForFunction(async id => { const s = (await import('/js/state.js')).default; return s.activeSessionId === id && s.ws?.readyState === 1; }, root);
  await page.waitForFunction(() => !document.documentElement.classList.contains('nf-boot-gate'), null, {timeout:25000});
  await page.evaluate(async id => (await import('/js/bgAgentPopup.js')).openStepPopup(id,'Coder','检查任务'), sid);
  await expect(page.locator('.flow-agent-chat:visible')).toBeVisible();
  return historyRequests;
}
async function frame(page, type, extra = {}) {
  await page.evaluate(async frame => { const s = (await import('/js/state.js')).default; s.ws.onmessage({data:JSON.stringify(frame)}); }, {type,agentId:sid,nodeSessionId:sid,rootSessionId:root,sessionId:sid,name:'Coder',...extra});
}
async function renderLive(page) {
  await frame(page,'agentStart',{taskDescription:'检查任务'});
  await frame(page,'agentThinking',{delta:thinking});
  await frame(page,'agentToolStart',{label:'Read'});
  await frame(page,'agentToolEnd',{label:'Read',summary:'完成',content:'工具结果完整内容',isError:false});
}
async function verify(page) {
  const panel = page.locator('.flow-agent-chat:visible');
  const thinkingEl = panel.locator('.thinking-content').first();
  const card = panel.locator('.tool-card').first();
  await expect(thinkingEl).toBeHidden();
  await expect(card.locator('.body')).toBeHidden();
  await panel.locator('.thinking-label.collapsible').first().click();
  await expect(thinkingEl).toBeVisible();
  await expect(thinkingEl).toContainText('思考步骤9');
  await card.click();
  await expect(card.locator('.body')).toBeVisible();
  await expect(card).toContainText('工具结果完整内容');
  await panel.locator('.thinking-label.collapsible').first().click();
  await card.click();
  await expect(thinkingEl).toBeHidden();
  await expect(card.locator('.body')).toBeHidden();
}
test('断线重连后主会话和子 agent 回放保持折叠', async ({page}) => {
  const requests = await boot(page, true);
  await verify(page);
  const before = requests.length;
  await page.evaluate(async () => { const s = (await import('/js/state.js')).default; window.__oldSocket = s.ws; s.ws.close(); });
  await page.waitForFunction(async () => { const s = (await import('/js/state.js')).default; return s.ws && s.ws !== window.__oldSocket && s.ws.readyState === 1; }, null, {timeout:20000});
  await expect.poll(() => requests.slice(before)).toContain(sid);
  await expect.poll(() => requests.slice(before)).toContain(root);
  await verify(page);
  await expect(page.locator('#chat')).toContainText('主会话结果');
  await expect(page.locator('#chat .turn-header, #chat [data-nf-injection-stack], #chat .nf-chevron')).toHaveCount(0);
});
test('后台工具正文默认收起红绿对照', async ({page}) => {
  await boot(page, false);
  await renderLive(page);
  const card = page.locator('.flow-agent-chat:visible .tool-card').first();
  await expect(card).toBeVisible();
  await expect(card.locator('.body')).toBeHidden();
  await card.click();
  await expect(card.locator('.body')).toBeVisible();
  await expect(card).toContainText('工具结果完整内容');
});
test('子 agent 分页工具正文默认收起', async ({page}) => {
  await boot(page, false);
  await page.evaluate(async sid => {
    const {chatViews,activeView,setActiveView} = await import('/js/chatView.js');
    const {mountHistoryPageChunked} = await import('/js/persistence.js');
    const saved = activeView, view = chatViews['bgagent-' + sid];
    setActiveView(view);
    try { await mountHistoryPageChunked([{type:'tool',label:'Read',content:'分页工具完整结果'}], {}, {onBuilt: container => view.dom.chat.prepend(...container.children)}); } finally {setActiveView(saved);}
  }, sid);
  const card = page.locator('.flow-agent-chat:visible .tool-card').first();
  await expect(card).toHaveAttribute('aria-expanded', 'false');
  await expect(card.locator('.body')).toBeHidden();
  await card.click(); await expect(card).toContainText('分页工具完整结果');
  await expect(card).toHaveAttribute('aria-expanded', 'true');
});
for (const width of [390,1280]) for (const theme of ['light','dark']) for (const state of ['running','done','replay']) {
  test(`规则6 ${width} ${theme} ${state}`, async ({page}) => {
    await page.setViewportSize({width,height:850});
    await boot(page,state === 'replay');
    if (state === 'replay') {
      await page.reload();
      await page.waitForFunction(async id => { const s = (await import('/js/state.js')).default; return s.activeSessionId === id && s.ws?.readyState === 1; }, root);
      await page.waitForFunction(() => !document.documentElement.classList.contains('nf-boot-gate'), null, {timeout:25000});
      await page.evaluate(async id => (await import('/js/bgAgentPopup.js')).openStepPopup(id,'Coder','检查任务'), sid);
    }
    await page.evaluate(t => document.documentElement.setAttribute('data-theme',t), theme);
    if (state !== 'replay') {
      await renderLive(page);
      if (state === 'done') await frame(page,'agentDone', {result:'已完成'});
    }
    await verify(page);
    await page.evaluate(() => Promise.all(document.getAnimations().filter(a => a.playState === 'running' && a.effect?.getTiming().iterations !== Infinity).map(a => a.finished.catch(() => {}))));
    if (process.env.SUBAGENT_SHOTS) await page.screenshot({path:`${process.env.SUBAGENT_SHOTS}/subagent-${width}-${theme}-${state}.png`});
  });
}
