import { test, expect } from '@playwright/test';
import { readFileSync, writeFileSync, mkdirSync } from 'node:fs';
import { join, extname, resolve } from 'node:path';

const web = resolve(process.env.WEB_ROOT || 'src/main/resources/web');
const out = process.env.OUT_JSON;
test.skip(!process.env.WEB_ROOT || !out, 'Parity fixture requires an explicit WEB_ROOT and OUT_JSON');
const root = 'parity-root', sid = 'parity-agent';
const mime = {'.html':'text/html','.js':'text/javascript','.css':'text/css','.json':'application/json','.svg':'image/svg+xml','.woff2':'font/woff2'};
const history = [{type:'user',text:'请求'}, {type:'ai',thinking:'思考内容',text:''}, {type:'tool',label:'Read',content:'工具内容',input:{file_path:'/demo'}}, {type:'ai',text:'完成',terminal:true}];

test('process fold parity', async ({browser}) => {
  const results = {};
  const shots = out.replace(/\.json$/, '-shots'); mkdirSync(shots, {recursive:true});
  for (const width of [390,1280]) {
    const page = await browser.newPage({viewport:{width,height:850}});
    await page.addInitScript(() => {localStorage.setItem('nebflow_token','e2e-token'); localStorage.setItem('nebflow_locale','zh-CN');});
    await page.route('**/*', route => {const u = new URL(route.request().url()); let p=decodeURIComponent(u.pathname); if(p==='/') p='/index.html'; if(p.startsWith('/api/')) return route.fulfill({status:200,contentType:'application/json',body:'{}'}); const f=resolve(web,'.'+p); if(!f.startsWith(web+'/')) return route.fulfill({status:403}); try{return route.fulfill({status:200,contentType:mime[extname(f)]||'application/octet-stream',body:readFileSync(f)});}catch{return route.fulfill({status:404});}});
    await page.routeWebSocket(/\/ws/, ws => {const config=()=>ws.send(JSON.stringify({type:'configData',config:'{}',configured:true,onboarding:'done'})); const sessions=()=>ws.send(JSON.stringify({type:'sessionList',sessions:[{id:root,name:'root',agentName:'Nebula'}],folders:[],activeId:root})); config();sessions();ws.onMessage(raw=>{const m=JSON.parse(raw);if(m.type==='getConfig')config();if(m.type==='getSessions'||m.type==='listSessions')sessions();if(m.type==='getHistory')ws.send(JSON.stringify({type:'historyPage',sessionId:m.sessionId,messages:history,hasMore:false,offset:0,total:history.length}));});});
    await page.goto('http://localhost:1/');
    await page.waitForFunction(async id => {const s=(await import('/js/state.js')).default; return s.activeSessionId===id && s.ws?.readyState===1;},root);
    await page.waitForFunction(()=>!document.documentElement.classList.contains('nf-boot-gate'));
    results[width]={};
    const observe=async (group,container,control,body) => {
      const c=page.locator(container).locator(control).first(), b=page.locator(container).locator(body).first();
      await expect(c).toHaveCount(1); await expect(b).toHaveCount(1);
      const states=[];
      for(let i=0;i<3;i++){const visible=await c.isVisible(); let action=i===0?'default':'not-executable'; if(i && visible){await c.click({timeout:5000}); action='clicked';} states.push({entryVisible:await c.isVisible(),entryClickable:await c.isVisible() && await c.isEnabled(),bodyVisible:await b.isVisible(),action}); await page.screenshot({path:join(shots,`${width}-${group}-${i}.png`)});}
      results[width][group]=states;
    };
    await page.evaluate(async () => {const p=await import('/js/persistence.js');p.restoreFromBackendHistory([{type:'ai',thinking:'思考内容',text:''},{type:'tool',label:'Read',content:'工具内容',input:{file_path:'/demo'}}],{});});
    await observe('main-thinking','#chat','.thinking-label','.thinking-content');
    await observe('main-tool','#chat','.tool-card','.tool-card .body');
    await page.evaluate(async sid => (await import('/js/flowAgentPopup.js')).openStepPopup('node','节点','Coder','flow',sid),sid);
    await expect(page.locator('.flow-agent-chat:visible')).toBeVisible();
    await observe('flow-thinking','.flow-agent-chat:visible','.thinking-label','.thinking-content');
    await observe('flow-tool','.flow-agent-chat:visible','.tool-card','.tool-card .body');
    await page.evaluate(async () => (await import('/js/flowAgentPopup.js')).closeStepPopup());
    await page.evaluate(async sid => (await import('/js/bgAgentPopup.js')).openStepPopup(sid+'-bg','Coder','任务'),sid);
    await expect(page.locator('.flow-agent-chat:visible .thinking-label')).toContainText('思考过程');
    await expect(page.locator('.flow-agent-chat:visible .tool-card').first()).toBeVisible({timeout:10000});
    await observe('background-thinking','.flow-agent-chat:visible','.thinking-label','.thinking-content');
    await observe('background-tool','.flow-agent-chat:visible','.tool-card','.tool-card .body');
    await page.close();
  }
  writeFileSync(out,JSON.stringify(results,null,2)+'\n');
});
