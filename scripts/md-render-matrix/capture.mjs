import { chromium } from 'playwright';
import { createServer } from 'node:http';
import { readFile, mkdir, writeFile } from 'node:fs/promises';
import { resolve, extname, join } from 'node:path';
const args = process.argv.slice(2);
const value = key => { const i = args.indexOf(key); if (i < 0 || !args[i+1]) throw Error(`missing ${key}`); return resolve(args[i+1]); };
const web = value('--web-root'), out = value('--out');
const surface = args.includes('--surface') ? args[args.indexOf('--surface') + 1] : 'agent';
const samples = JSON.parse(await readFile('/Users/kaiyu/Claude code/Stand/.stand/tmp/md-render-standard/matrix/viewer.json', 'utf8')).samples;
if (Object.keys(samples).length !== 14) throw Error('expected 14 original samples');
const server = createServer(async (req, res) => {
  try {
    const path = new URL(req.url, 'http://localhost').pathname;
    const file = resolve(web, '.' + (path === '/' ? '/index.html' : path));
    if (!file.startsWith(web + '/')) throw Error('invalid path');
    res.setHeader('Content-Type', ({'.js':'text/javascript','.html':'text/html','.css':'text/css'})[extname(file)] || 'application/octet-stream');
    res.end(await readFile(file));
  } catch { res.statusCode = 404; res.end(); }
});
await new Promise(r => server.listen(0, '127.0.0.1', r));
const browser = await chromium.launch({headless:true});
try {
  const page = await browser.newPage();
  let prompt = '';
  await page.addInitScript(() => { localStorage.setItem('nebflow_token', 't'); let fn; window.mdCalls = 0; Object.defineProperty(window, 'renderMarkdown', {configurable:true, get: () => fn, set: value => { fn = (...args) => { window.mdCalls++; return value(...args); }; }}); });
  await page.route('**/api/**', r => { const path = new URL(r.request().url()).pathname; return r.fulfill({json: path === '/api/agents/spider-test' ? {name:'spider-test',systemPrompt:prompt} : path.endsWith('/result') ? {result:prompt} : {}}); });
  await page.goto(`http://127.0.0.1:${server.address().port}/`);
  await mkdir(join(out, 'dom', surface), {recursive:true});
  for (const [name, text] of Object.entries(samples)) {
    prompt = text;
    if (surface === 'agent') await page.evaluate(async () => (await import('/js/agentManager.js')).openAgentDetail('spider-test'));
    else if (surface === 'report') await page.evaluate(async text => {
      const {applyReplayFace} = await import('/js/outputTag.js');
      const box = document.createElement('div'); box.id = 'matrix-result'; document.body.append(box);
      applyReplayFace(box, `<report>${text}</report>`, {root:true, streaming:false, cache:false});
    }, text);
    else if (surface === 'archive') await page.evaluate(async () => { const host = document.createElement('div'); host.className = 'flowmap-view-body'; document.body.append(host); (await import('/js/flowMapArchive.js')).openDetailForMember(host, 'matrix', {id:'matrix-node', status:'completed', hasResult:true}); });
    else if (['social', 'group', 'device'].includes(surface)) await page.evaluate(async ({text, surface}) => { const host = document.createElement('div'); host.id = 'matrix-result'; document.body.append(host); const kind = surface === 'social' ? 'direct' : surface; const conv = {conversationId:'c1', kind, friend:{userId:'u-f',name:'Friend'}, deviceId:'d1', members:[{userId:'u-f',name:'Friend'}]}; host.append((await import('/js/messages.js')).bubbleEl({id:'m1', senderId:'u-f', body:text, createdAt:1, attachments:[]},conv)); }, {text, surface});
    else if (surface === 'todo') await page.evaluate(async text => { const {todoStore} = await import('/js/todoStore.js'); todoStore.__seed({tagList:[], itemList:[{id:'i1',name:'Fixture',detail:text,priority:0}]}); const section = document.createElement('div'); section.className = 'mobile-page'; const body = document.createElement('div'); section.append(body); document.body.append(section); (await import('/js/mobile/todoAppleFace.js')).mountTodoAppleInto('todo-quick-decision',body,{push(){},pop(){}}); }, text);
    else if (surface === 'ask') await page.evaluate(async text => { const s={sid:'matrix-ask',msgs:[{role:'assistant',text}],busy:false}; const d=(await import('/js/askDialog.js')).createAskDialog({tt:zh=>zh,placeholder:'Ask',panelClass:'ask-dock',activeSession:()=>s}); document.body.append(d.panel); d.panel.classList.remove('closed'); d.isOpen=()=>true; d.render(); }, text);
    else throw Error(`unsupported surface: ${surface}`);
    const pane = page.locator(surface === 'agent' ? '#agent-detail-prompt-render' : surface === 'archive' ? '.fm-detail-result' : surface === 'todo' ? '.ta-qd-content' : surface === 'ask' ? '.ask-dock .ai' : '#matrix-result');
    // 终态判据：loaded 或 empty 任一即视为本轮完成。empty 是净化后的诚实终态
    // （例：xssScript 样本的 script 载荷被 mdSanitize 删掉 ⇒ 结果区判空），不是未收敛。
    if (surface === 'archive') await page.waitForFunction(() => ['loaded','empty'].includes(document.querySelector('.fm-detail-result')?.dataset.fmResultState));
    await pane.waitFor({state:'attached'});
    if (surface === 'agent') await page.waitForFunction(() => document.querySelector('#agent-detail-prompt-render')?.innerHTML.length > 0);
    await pane.locator('.nf-math, .nf-mermaid').evaluateAll(els => Promise.all(els.map(el => new Promise((resolve, reject) => { const done = () => ['done','error'].includes(el.getAttribute('data-math-state') || el.getAttribute('data-mermaid-state')); if (done()) return resolve(); const timer = setTimeout(() => { obs.disconnect(); reject(Error('hydration timeout')); }, 30000); const obs = new MutationObserver(() => { if (done()) { clearTimeout(timer); obs.disconnect(); resolve(); } }); obs.observe(el, {attributes:true}); el.scrollIntoView(); }))));
    if (args.includes('--require-entry') && name === 'bold' && !await page.evaluate(() => window.mdCalls > 0)) throw Error(`${surface}: unified entry not called`);
    await writeFile(join(out, 'dom', surface, name + '.html'), await pane.innerHTML());
    await page.reload();
  }
  console.log(`captured agent: ${Object.keys(samples).length} samples`);
} finally { await browser.close(); await new Promise(r => server.close(r)); }
