// Two prepends while the first page's real image response is still pending.
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { execFileSync } from 'node:child_process';
import { createSession, loadPlaywright } from '../scripts/lib/visual-harness.mjs';
const imageHeight=Number(process.env.HISTORY_IMAGE_HEIGHT||300), pageSize=Number(process.env.HISTORY_PAGE_SIZE||20);
let requests=0;
const held=new Map(), events=[];
const server=createServer((req,res)=>{
  if(!req.url.startsWith('/api/nf-file?')){res.writeHead(404);return res.end();}
  const id=new URL(req.url,'http://localhost').searchParams.get('path');requests++;events.push({id,event:'request',at:performance.now()});
  held.set(id,()=>{events.push({id,event:'release',at:performance.now()});res.writeHead(200,{'content-type':'image/svg+xml','cache-control':'no-store'});res.end(`<svg xmlns="http://www.w3.org/2000/svg" width="200" height="${imageHeight}"><rect width="200" height="${imageHeight}"/></svg>`,()=>events.push({id,event:'finish',at:performance.now()}));});
});
await new Promise(r=>server.listen(0,'127.0.0.1',r));
const browser=await loadPlaywright().mod.chromium.launch({headless:true});
const session=await createSession(browser,{width:Number(process.env.HISTORY_VIEW_WIDTH||390),height:844,apiStubs:{'/api/nf-authcheck':{status:204}}});
const {page,frame}=session;
try {
  await page.addInitScript(()=>{const Native=ResizeObserver;window.__ro=[];window.ResizeObserver=class extends Native{constructor(cb){super(entries=>{const c=document.querySelector('#chat'),a=window.__overlap;const snap=()=>{let y=0;if(a?.row)for(let n=a.row;n;n=n.offsetParent)y+=n.offsetTop;return {scroll:c?.scrollTop,anchor:a?.row?y-c.scrollTop:null}};const before=snap(),sizes=entries.map(e=>({className:e.target.className,height:e.target.getBoundingClientRect().height}));cb(entries);window.__ro.push({t:performance.now(),phase:a?.phase,sizes,before,after:snap()})})}}});
  await page.route('**/api/nf-file?*',r=>r.continue());
  await page.goto(`http://127.0.0.1:${server.address().port}/`,{waitUntil:'domcontentloaded'});
  await page.waitForFunction(()=>window.__wsMock);await page.evaluate(()=>{window.__wsMock.readyState=1;window.__wsMock.onopen()});
  await frame({type:'sessionList',sessionId:'visual-root',activeId:'visual-root',folders:[],sessions:[{id:'visual-root',name:'Nebula',agentName:'Nebula'}]});
  await frame({type:'configData',config:'{}',configured:true,onboarding:'done'});
  await frame({type:'historyPage',sessionId:'visual-root',messages:Array.from({length:50},(_,i)=>({type:'user',text:`baseline ${i} ${'words '.repeat(30)}`})),offset:40,total:90,hasMore:true});
  await page.waitForSelector('#chat .row');
  await page.evaluate(()=>{document.dispatchEvent(new WheelEvent('wheel',{bubbles:true}));const c=document.querySelector('#chat');c.style.overflowAnchor='none';c.scrollTop=300});
  const messages=n=>Array.from({length:pageSize},(_,i)=>({type:'ai',text:`page ${n} row ${i}${i===pageSize-1?`\n\n![image](/api/nf-file?path=overlap-${n}.svg)`:''}`}));
  await frame({type:'historyPage',sessionId:'visual-root',messages:messages(1),offset:20,total:90,hasMore:true});
  await page.waitForSelector('.history-page img[src*="overlap-"]',{state:'attached'});
  assert.equal(requests,1);assert.ok(held.has('overlap-1.svg'));assert.ok(!events.some(e=>e.event==='release'));
  await page.evaluate(()=>{const c=document.querySelector('#chat'),b=c.getBoundingClientRect();const row=[...c.querySelectorAll('.row')].find(x=>{const r=x.getBoundingClientRect();return r.bottom>b.top&&r.top<b.bottom});const layout=()=>{let y=0;for(let n=row;n;n=n.offsetParent)y+=n.offsetTop;return y-c.scrollTop};window.__overlap={row,base:layout(),samples:[],stop:false};function tick(){let x=window.__overlap;if(x.stop)return;const r=row.getBoundingClientRect(),b=c.getBoundingClientRect();x.samples.push({t:performance.now(),scroll:c.scrollTop,delta:layout()-x.base,visible:r.bottom>b.top&&r.top<b.bottom});requestAnimationFrame(tick)}requestAnimationFrame(tick)});
  await frame({type:'historyPage',sessionId:'visual-root',messages:messages(2),offset:0,total:90,hasMore:false});
  await page.waitForFunction(()=>document.querySelectorAll('.history-page img[src*="overlap-"]').length===2,null,{timeout:10000});
  await new Promise((resolve,reject)=>{const deadline=setTimeout(()=>reject(new Error('second image request not received')),10000);const onRequest=()=>{if(held.has('overlap-2.svg')){clearTimeout(deadline);server.off('request',onRequest);resolve()}};server.on('request',onRequest);onRequest();});
  assert.equal(requests,2);assert.ok(!events.some(e=>e.event==='release'));
  await page.evaluate(async()=>{const row=window.__overlap.row;const marker=document.createElement('div');marker.id='anchor-marker';marker.style.cssText='height:4px;width:150px;background:#ff00ff;position:absolute;left:0;top:0;z-index:9999';row.style.position='relative';row.style.animation='none';marker.style.top=Math.max(0,document.querySelector('#chat').getBoundingClientRect().top-row.getBoundingClientRect().top+30)+'px';row.append(marker);await new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r)));const m=marker.getBoundingClientRect(),c=document.querySelector('#chat').getBoundingClientRect();if(m.top<c.top||m.bottom>c.bottom||m.width<30)throw Error('marker outside visible chat');});
  const cdp=await page.context().newCDPSession(page), frames=[];
  cdp.on('Page.screencastFrame',async event=>{frames.push(event.data);await cdp.send('Page.screencastFrameAck',{sessionId:event.sessionId}).catch(()=>{});});
  await cdp.send('Page.startScreencast',{format:'png',everyNthFrame:1});
  // Generate two pre-release paints and verify both screenshots contain the marker.
  for(let i=0;i<2;i++){const previous=frames.length;await page.evaluate(i=>document.body.style.setProperty('--probe-paint',String(i)),i);await page.evaluate(i=>{const e=document.createElement('span');e.style.cssText=`position:fixed;left:0;top:0;width:1px;height:1px;background:rgb(${i*100},0,0)`;e.id='cast-pulse';document.querySelector('#cast-pulse')?.remove();document.body.append(e)},i);await new Promise((resolve,reject)=>{const deadline=setTimeout(()=>reject(Error('screencast frame timeout')),5000);const check=()=>{if(frames.length>previous){clearTimeout(deadline);cdp.off('Page.screencastFrame',check);resolve()}};cdp.on('Page.screencastFrame',check);check()});}
  const scan=fs=>JSON.parse(execFileSync('python3',['-c',`import sys,json,base64,io\nfrom PIL import Image\na=[]\nfor s in json.load(sys.stdin):\n im=Image.open(io.BytesIO(base64.b64decode(s))).convert('RGB'); p=im.load(); rows=[y for y in range(im.height) if sum(1 for x in range(im.width) if p[x,y][0]>245 and p[x,y][1]<10 and p[x,y][2]>245)>30]; a.append(min(rows) if rows else None)\nprint(json.dumps(a))`],{input:JSON.stringify(fs),maxBuffer:20*1024*1024}).toString());
  const ready=scan(frames.slice(-2));console.log('pre-release marker:',JSON.stringify(ready));assert.ok(ready.length===2&&ready.every(v=>v!==null),'marker missing before release');
  const releaseFrame=frames.length;
  // rAF precedes ResizeObserver delivery: retain those pre-compensation samples as
  // a diagnostic, but judge geometry after synchronous product RO callbacks and
  // again at the next rAF. No screenshot or paint is inferred from either sample.
  await page.evaluate(()=>{const c=document.querySelector('#chat'),x=window.__overlap;window.__scrollEvents=[];c.addEventListener('scroll',()=>window.__scrollEvents.push({t:performance.now(),scroll:c.scrollTop}));const layout=()=>{let y=0;for(let n=x.row;n;n=n.offsetParent)y+=n.offsetTop;return y-c.scrollTop-x.base};x.post=[];x.next=[];x.testRO=new ResizeObserver(()=>{x.post.push(layout());requestAnimationFrame(()=>x.next.push(layout()))});for(const p of c.querySelectorAll('.history-page'))x.testRO.observe(p)});
  await page.evaluate(()=>{const x=window.__overlap;x.phase=1;x.heights=[...document.querySelectorAll('.history-page')].map(p=>p.getBoundingClientRect().height)});
  held.get('overlap-1.svg')();
  await page.waitForFunction(()=>document.querySelector('img[src*="overlap-1.svg"]')?.naturalWidth>0,null,{timeout:10000});
  await page.waitForFunction(()=>window.__overlap.next.length>=1,null,{timeout:10000});
  await page.evaluate(()=>{window.__overlap.phase=2});
  held.get('overlap-2.svg')();
  await page.waitForFunction(()=>document.querySelector('img[src*="overlap-2.svg"]')?.naturalWidth>0,null,{timeout:10000});
  await page.waitForFunction(()=>window.__overlap.next.length>=2,null,{timeout:10000});
  const result=await page.evaluate(async()=>{await new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r)));let x=window.__overlap;x.stop=true;x.testRO.disconnect();return {base:x.base,heights:x.heights,max:Math.max(...x.samples.map(s=>Math.abs(s.delta))),post:x.post,next:x.next,visible:x.samples.every(s=>s.visible),samples:x.samples,scrollEvents:window.__scrollEvents,observer:window.__ro.filter(e=>e.sizes.some(s=>String(s.className).includes('history-page')))}});
  await cdp.send('Page.stopScreencast');await cdp.detach();
  const ys=scan(frames.slice(releaseFrame));
  console.log('overlap:',JSON.stringify({...result,requests,screencastRows:ys}));
  assert.ok(ys.length>=2&&ys.every(v=>v!==null),'marker must appear on every screencast frame');assert.ok(Math.max(...ys)-Math.min(...ys)<=1,'painted marker drift');
  const growth=result.observer.filter(e=>e.phase&&e.sizes.length===1&&Math.abs(e.before.anchor-e.after.anchor)>1);
  console.log('growth callbacks:',JSON.stringify(growth));
  assert.deepEqual(growth.map(e=>e.phase),[1,2]);
  for(const e of growth){const measured=Math.min(...result.heights.map(h=>Math.abs(e.sizes[0].height-h)));assert.ok(measured>1,'actual page growth observed');assert.ok(Math.abs((e.before.anchor-result.base)-measured)<=2,'pre-callback displacement matches measured growth');assert.ok(Math.abs(e.after.anchor-result.base)<=1,'post-callback anchor restored');}
  assert.equal(requests,2);assert.ok(result.post.length>=2&&result.post.every(v=>Math.abs(v)<=1),'post-observer anchor drift');assert.ok(result.visible,'anchor must remain visible');
  console.log('PASS overlap two slow image pages');
} finally {for(const [id,release] of held)if(!events.some(e=>e.id===id&&e.event==='release'))release();console.log('server events:',JSON.stringify(events));await session.close();await browser.close();await new Promise(r=>server.close(r));}
