// Real held image response: external scrolling and input take precedence over anchoring.
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {createSession,loadPlaywright} from '../scripts/lib/visual-harness.mjs';
let release, requests=0;
const server=createServer((req,res)=>{if(!req.url.startsWith('/api/nf-file?')){res.writeHead(404);return res.end()}requests++;release=()=>{res.writeHead(200,{'content-type':'image/svg+xml','cache-control':'no-store'});res.end('<svg xmlns="http://www.w3.org/2000/svg" width="200" height="300"><rect width="200" height="300"/></svg>')}});
await new Promise(r=>server.listen(0,'127.0.0.1',r));
const browser=await loadPlaywright().mod.chromium.launch({headless:true});
try {
 for(const mode of (process.env.HISTORY_INPUT_MODE ? [process.env.HISTORY_INPUT_MODE] : ['external','wheel','touchmove','pointerdown','PageUp','ArrowUp'])){
  requests=0;release=null;
  const s=await createSession(browser,{width:390,height:844,apiStubs:{'/api/nf-authcheck':{status:204}}}),p=s.page;
  try {
   await p.route('**/api/nf-file?*',r=>r.continue());await p.goto(`http://127.0.0.1:${server.address().port}/`,{waitUntil:'domcontentloaded'});await p.waitForFunction(()=>window.__wsMock);await p.evaluate(()=>{window.__wsMock.readyState=1;window.__wsMock.onopen()});
   await s.frame({type:'sessionList',sessionId:'visual-root',activeId:'visual-root',folders:[],sessions:[{id:'visual-root',name:'Nebula',agentName:'Nebula'}]});await s.frame({type:'configData',config:'{}',configured:true,onboarding:'done'});
   await s.frame({type:'historyPage',sessionId:'visual-root',messages:Array.from({length:50},(_,i)=>({type:'user',text:`baseline ${i} ${'words '.repeat(30)}`})),offset:20,total:70,hasMore:true});await p.waitForSelector('#chat .row');
   await p.evaluate(()=>{document.dispatchEvent(new WheelEvent('wheel',{bubbles:true}));let c=document.querySelector('#chat');c.style.overflowAnchor='none';c.scrollTop=300});
   await s.frame({type:'historyPage',sessionId:'visual-root',messages:Array.from({length:20},(_,i)=>({type:'ai',text:`older ${i}${i===19?`\n\n![image](/api/nf-file?path=${mode}.svg)`:''}`})),offset:0,total:70,hasMore:false});
   await p.waitForSelector('.history-page img',{state:'attached'});assert.equal(requests,1);
   const setup=await p.evaluate(async(mode)=>{const c=document.querySelector('#chat');if(mode==='external')c.scrollTop+=120;await new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r)));const b=c.getBoundingClientRect(),row=[...c.querySelectorAll('.row')].find(x=>{const r=x.getBoundingClientRect();return r.bottom>b.top&&r.top<b.bottom});let layout=()=>{let y=0;for(let n=row;n;n=n.offsetParent)y+=n.offsetTop;return y-c.scrollTop};window.__gate={row,base:layout(),target:c.scrollTop,requestCount:window.__wsSent.filter(x=>x.type==='getHistory').length,samples:[],stop:false};function tick(){let x=window.__gate;if(x.stop)return;x.samples.push(c.scrollTop);requestAnimationFrame(tick)}requestAnimationFrame(tick);if(mode==='wheel')document.dispatchEvent(new WheelEvent('wheel',{bubbles:true}));else if(mode==='touchmove')document.dispatchEvent(new Event('touchmove',{bubbles:true}));else if(mode==='pointerdown')document.dispatchEvent(new PointerEvent('pointerdown',{bubbles:true}));else if(mode==='PageUp'||mode==='ArrowUp')document.dispatchEvent(new KeyboardEvent('keydown',{bubbles:true,key:mode}));window.__gate.pageHeight=document.querySelector('.history-page').getBoundingClientRect().height;window.__gate.target=c.scrollTop;return {target:c.scrollTop,base:layout()};},mode);
   release();release=null;await p.waitForFunction(()=>document.querySelector('.history-page img')?.naturalWidth>0,null,{timeout:10000});
   const result=await p.evaluate(async()=>{await new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(()=>requestAnimationFrame(r))));const c=document.querySelector('#chat'),x=window.__gate;let y=0;for(let n=x.row;n;n=n.offsetParent)y+=n.offsetTop;x.stop=true;return {target:x.target,end:c.scrollTop,anchorDelta:y-c.scrollTop-x.base,growth:document.querySelector('.history-page').getBoundingClientRect().height-x.pageHeight,height:c.clientHeight,max:c.scrollHeight,requests:window.__wsSent.filter(z=>z.type==='getHistory').length-x.requestCount,samples:x.samples}});
   console.log(mode,JSON.stringify({setup,result,images:requests}));assert.equal(requests,1);assert.equal(result.requests,0);assert.ok(result.end>=0&&result.end<=result.max);assert.ok(result.samples.slice(1).every((v,i)=>Math.abs(v-result.samples[i])<2*result.height));
   if(mode==='external')assert.ok(result.end>=result.target-1&&result.end<=result.target+221,'external scroll reversed or excessive');
   else {assert.ok(Math.abs(result.end-result.target)<=1,'input must stop scroll compensation');assert.ok(result.growth>1&&Math.abs(result.anchorDelta-result.growth)<=1,'anchor must move by measured image growth after input');}
   console.log('PASS gated',mode);
  }finally{if(release)release();await s.close()}
 }
}finally{await browser.close();await new Promise(r=>server.close(r))}
