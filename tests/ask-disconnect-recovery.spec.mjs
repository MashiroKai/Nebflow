#!/usr/bin/env node
// Real browser + stateful WebSocket stub: no gateway, no real model or external services.
//
// 作者令 2026-12-05 12:44（逐字）：「连接中断，状态未知 canvas ask会出现这个提示 能不能
// 修复 我不知道它在干嘛」——本 spec 把「未知 ≠ 失败」钉成可判红用例：
//   ①在飞时断连 → 说清「是否已执行还不知道」+ 承诺「不会重复执行」+ 动作钮在场；
//   ②重连成功并拿到回放结果 → 提示**消失**、显示真实结果，且提问不重复发出；
//   ③断连且能确定没执行 → 「还没开始」，不出现「未知」；
//   ④断连且已确定失败 → 走既有失败文案，不出现「未知」。
// 红线（对基点树跑）：①②③ 全红（旧实现一律「连接中断，状态未知」且永不自动核对）。
import { chromium } from 'playwright';
import { createServer } from 'node:http';
import { readFileSync } from 'node:fs';
import { extname, join, resolve } from 'node:path';
import { createHash } from 'node:crypto';
import { fileURLToPath } from 'node:url';
import assert from 'node:assert/strict';
import { installTicketMock } from './nf-ticket-mock.mjs';
// 取证接缝（同 scripts/check-ask-status.mjs 的 ASK_STATUS_WEB_ROOT 口径）：指向另一份
// web 树即可对基点树跑「改前红」，不必改动那个检出。
const root=resolve(process.env.ASK_WEB_ROOT||resolve(fileURLToPath(new URL('..',import.meta.url)),'src/main/resources/web'));
const mime={'.html':'text/html','.js':'text/javascript','.css':'text/css','.svg':'image/svg+xml','.json':'application/json'};
const server=createServer((req,res)=>{let p=decodeURIComponent(new URL(req.url,'http://localhost').pathname);if(p==='/')p='/index.html';let f=join(root,p);try{const body=readFileSync(f);res.writeHead(200,{'Content-Type':mime[extname(f)]||'application/octet-stream'});res.end(body)}catch{res.writeHead(404);res.end()}});
await new Promise(ok=>server.listen(0,'127.0.0.1',ok));let browser,failed=0;
try{
 browser=await chromium.launch();const page=await browser.newPage();await page.clock.install();const events=[];let sock;let wake=[];
 const record=e=>{events.push(e);for(const f of wake.splice(0))f()};
 async function waitEvent(pred){for(;;){const e=events.find(pred);if(e)return e;await new Promise((ok,no)=>{const t=setTimeout(()=>no(Error('WS event timeout')),10000);wake.push(()=>{clearTimeout(t);ok()})})}}
 const sid='ask-'+createHash('sha256').update('/tmp/ask-recovery/test.md').digest('hex').slice(0,8);
 // 回放事实随 askOpen 次数变化（第 1 次 = 开场空转录；第 2 次起 = 服务端已有这一条的回答）。
 let askOpenCount=0;
 await page.addInitScript(()=>{localStorage.setItem('nebflow_token','t');localStorage.setItem('neblink_token','t');localStorage.setItem('nebflow_locale','zh-CN');localStorage.setItem('nebflow_canvas_tabs',JSON.stringify({v:2,tabs:[]}))});
 await page.route('**/api/**',r=>r.fulfill({json:{}}));await installTicketMock(page);
 const wire=s=>{
  s.onMessage(raw=>{let m;try{m=JSON.parse(raw)}catch{return}record(m);
   if(m.type==='askOpen'){askOpenCount++;const f=m.file.absPath;const id='ask-'+createHash('sha256').update(f).digest('hex').slice(0,8);
    // 第 2 次起：权威转录里已经有用户那条 + 助手回答（= 那一步确实执行完了）。
    const messages=askOpenCount>1?[{role:'user',text:'test'},{role:'ai',text:'answer after reconnect'}]:[];
    s.send(JSON.stringify({type:'askState',sessionId:id,file:f,fileName:m.file.name,messages}))}
   if(m.type==='getHistory')s.send(JSON.stringify({type:'historyPage',sessionId:m.sessionId,messages:[],hasMore:false,offset:0}));
   if(m.type==='askQuestion'){
    // 第 2 次提问（= 断连期排队后在重连时补发的那条）= 「已确定失败」腿：服务端
    // 明确报错。第 1 次提问不报错（它走的是回放对账的「成功」腿）。
    if(events.filter(e=>e.type==='askQuestion').length>=2)s.send(JSON.stringify({type:'error',sessionId:m.sessionId,message:'model exploded',status:500}));
   }});
  s.send(JSON.stringify({type:'configData',configured:true,onboarding:'done',models:[],defaults:{}}));
  s.send(JSON.stringify({type:'sessionList',sessions:[{id:'sess-1',agentName:'Stand',title:'T'}],activeId:'sess-1',folders:[]}))};
 await page.routeWebSocket(/\/ws/,s=>{sock=s;record({type:'connected'});wire(s)});
 await page.goto('http://127.0.0.1:'+server.address().port+'/index.html');await page.waitForSelector('#activity-bar',{state:'attached'});
 const file='/tmp/ask-recovery/test.md';
 await page.evaluate(f=>window.dispatchEvent(new CustomEvent('workspace-open-item',{detail:{id:'file:'+f,itemType:'markdown',title:'test.md',content:'# test',absPath:f,pinned:true}})),file);
 await page.locator('.canvas-tab-pane[data-tab-id^="file:"]').first().waitFor({state:'visible'});
 await page.click('.ask-fab');await waitEvent(e=>e.type==='askOpen');
 const stateLine=()=>page.locator('.ask-dock .ask-state-line').innerText();
 const isConnected=()=>page.waitForFunction(async()=>{const m=await import('/js/state.js');return m.default.connected===true});
 async function test(name,fn){try{await fn();console.log('PASS '+name)}catch(e){failed++;console.error('FAIL '+name+': '+e.message)}}
 // 发送腿：正常态点 .ask-send。若上一回合仍被判在飞（发送钮被中断钮顶替——正是
 // 「重连后回合永不了结」那个病），走用户现实路径：先点停，再发。
 const sendAsk=async text=>{
   await page.fill('.ask-dock textarea',text);
   if(!(await page.locator('.ask-dock .ask-send').isVisible().catch(()=>false))
      && await page.locator('.ask-dock .ask-stop').isVisible().catch(()=>false)){
     await page.locator('.ask-dock .ask-stop').click({timeout:5000}).catch(()=>{});
   }
   await page.locator('.ask-dock .ask-send').click({timeout:8000});
 };
 const shots=process.env.ASK_SHOTS;

 // ── ② 前提：一回合在飞（已发出、已收流帧）─────────────────────────────
 await sendAsk('test');const q=await waitEvent(e=>e.type==='askQuestion');
 sock.send(JSON.stringify({type:'textDelta',sessionId:q.sessionId,delta:'progress marker'}));
 await test('帧事实跟踪生成进度',async()=>{assert.match(await stateLine(),/生成中/)});

 // ── ① 在飞时断连 → 「是否已执行还不知道」+ 「不会重复执行」+ 动作钮 ──────
 sock.close();await page.waitForFunction(async()=>{const m=await import('/js/state.js');return m.default.connected===false});
 await test('①在飞时断连：说清「是否已执行还不知道」并承诺不会重复执行',async()=>{
   const t=await stateLine();
   assert.match(t,/是否已执行还不知道/);
   assert.match(t,/不会重复执行/);
   assert.doesNotMatch(t,/状态未知/);                       // 旧那句空话必须退场
   assert.equal(await page.locator('.ask-dock .ask-state-retry').isVisible(),true);
 });
 if(shots)await page.screenshot({path:shots+'/unknown-after-drop.png'});

 // ── ② 重连 → 自动核对 → 提示消失、真实结果、提问不重复发 ────────────────
 await page.clock.fastForward(40000);await isConnected();
 await test('②重连后自动核对：提示消失并静默零占位',async()=>{
   const t=await stateLine();
   assert.doesNotMatch(t,/是否已执行还不知道/);
   assert.doesNotMatch(t,/状态未知/);
   assert.equal(await page.locator('.ask-dock .ask-state-line').isVisible(),false);
   assert.equal(events.filter(e=>e.type==='askQuestion').length,1);   // 承诺兑现：没重发
   assert.ok(events.filter(e=>e.type==='askOpen').length>=2);          // 走的是权威回放腿
 });
 if(shots)await page.screenshot({path:shots+'/verified-after-reconnect.png'});

 // ── ③ 断连且能确定没执行（帧仍在 pending 队列）→ 「还没开始」────────────
 sock.close();await page.waitForFunction(async()=>{const m=await import('/js/state.js');return m.default.connected===false});
 await sendAsk('second question');
 await test('③断连且确定没执行：显示「还没开始」且不出现未知',async()=>{
   const t=await stateLine();
   assert.match(t,/还没开始/);
   assert.doesNotMatch(t,/未知/);
   assert.equal(events.filter(e=>e.type==='askQuestion').length,1);   // 确实还没发出去
 });

 // ── ④ 断连且已确定失败 → 走失败文案，不出现「未知」──────────────────────
 await page.clock.fastForward(40000);await isConnected();
 await waitEvent(e=>e.type==='askQuestion'&&events.filter(x=>x.type==='askQuestion').length>=2);
 await page.waitForFunction(()=>/请求失败|模型侧报错/.test(document.querySelector('.ask-dock .ask-state-line').innerText),{timeout:8000}).catch(()=>{});
 await test('④已确定失败：走失败文案，不出现「未知」',async()=>{
   const t=await stateLine();
   assert.match(t,/请求失败|模型侧报错/);
   assert.doesNotMatch(t,/未知/);
   assert.match(t,/更换模型|稍后重试/);   // 可执行的下一步必须给
 });
 sock.close();await page.waitForFunction(async()=>{const m=await import('/js/state.js');return m.default.connected===false});
 await test('④b 失败后再断连：仍是失败文案（不被未知盖掉）',async()=>{
   const t=await stateLine();
   assert.match(t,/请求失败|模型侧报错/);
   assert.doesNotMatch(t,/未知/);
 });
 if(shots)await page.screenshot({path:shots+'/failed-copy.png'});
}finally{if(browser)await browser.close();await new Promise(ok=>server.close(ok))}if(failed)process.exitCode=1;
