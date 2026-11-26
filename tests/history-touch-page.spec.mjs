// Trusted touch pagination: compare transformed and transform-independent anchor displacement.
import assert from 'node:assert/strict';
import {createSession,loadPlaywright} from '../scripts/lib/visual-harness.mjs';
const browser=await loadPlaywright().mod.chromium.launch({headless:true});
async function run(disableAnimations){
 const s=await createSession(browser,{width:390,height:844,hasTouch:true,apiStubs:{'/api/nf-authcheck':{status:204}}}),p=s.page;
 try{
  await p.goto('http://localhost:8765/',{waitUntil:'domcontentloaded'});await p.waitForFunction(()=>window.__wsMock);await p.evaluate(()=>{window.__wsMock.readyState=1;window.__wsMock.onopen()});
  if(disableAnimations)await p.addStyleTag({content:'* { animation: none !important; transition: none !important; }'});
  await s.frame({type:'sessionList',sessionId:'visual-root',activeId:'visual-root',folders:[],sessions:[{id:'visual-root',name:'Nebula',agentName:'Nebula'}]});await s.frame({type:'configData',config:'{}',configured:true,onboarding:'done'});
  const msgs=start=>Array.from({length:50},(_,i)=>({type:'user',text:`SEQ-${start+i}-END ${'word '.repeat(12)}`}));
  await s.frame({type:'historyPage',sessionId:'visual-root',messages:msgs(50),offset:50,total:100,hasMore:true});await p.waitForSelector('#chat .row');await p.waitForTimeout(1000);
  await p.evaluate(()=>{document.dispatchEvent(new WheelEvent('wheel',{bubbles:true}));const c=document.querySelector('#chat');c.style.overflowAnchor='none';c.scrollTop=700;window.__touchSeen=[];document.addEventListener('touchmove',e=>window.__touchSeen.push(e.isTrusted),true);
   window.__measure=()=>{const row=window.__anchor,c=document.querySelector('#chat');const chain=[];for(let n=row;n;n=n.parentElement){const style=getComputedStyle(n),m=new DOMMatrixReadOnly(style.transform==='none'?undefined:style.transform);if(!m.is2D||Math.abs(m.b)>1e-8||Math.abs(m.c)>1e-8||m.a<=0||m.d<=0||style.translate!=='none'||style.scale!=='none'||style.rotate!=='none')throw Error('unsupported transform');chain.push({n,m,origin:style.transformOrigin.split(' ').map(parseFloat),inline:n.style.getPropertyValue('transform'),priority:n.style.getPropertyPriority('transform')})}
    const painted=row.getBoundingClientRect().top-c.getBoundingClientRect().top;
    try{for(const x of chain)x.n.style.setProperty('transform','none','important');const baseline=row.getBoundingClientRect(),chat=c.getBoundingClientRect();let y=baseline.top;for(const x of chain){const r=x.n.getBoundingClientRect(),origin=r.top+x.origin[1];y=origin+x.m.d*(y-origin)+x.m.f}const reconstructed=y-chat.top;return {painted,layout:baseline.top-chat.top,reconstructed,transforms:chain.filter(x=>x.m.toString()!=='matrix(1, 0, 0, 1, 0, 0)').map(x=>x.m.toString())}}finally{for(const x of chain){if(x.inline)x.n.style.setProperty('transform',x.inline,x.priority);else x.n.style.removeProperty('transform')}}};
  });
  const cdp=await p.context().newCDPSession(p);
  await p.evaluate(()=>{const c=document.querySelector('#chat');window.__anchor=[...c.querySelectorAll('.row')].find(x=>{const r=x.getBoundingClientRect(),b=c.getBoundingClientRect();return r.bottom>b.top&&r.top<b.bottom});window.__trace=[];window.__stopTrace=false;function tick(){if(window.__stopTrace)return;const c=document.querySelector('#chat'),l=c.querySelector(':scope > .history-loader'),pg=c.querySelector(':scope > .history-page'),m=window.__measure();window.__trace.push({t:performance.now(),painted:m.painted,layout:m.layout,scroll:c.scrollTop,slotInBox:!!l&&l.getClientRects().length>0,slotHeight:l?.getBoundingClientRect().height??null,slotVisibility:l?getComputedStyle(l).visibility:null,pageHeight:pg?.getBoundingClientRect().height??null});requestAnimationFrame(tick)}requestAnimationFrame(tick)});
  await cdp.send('Input.dispatchTouchEvent',{type:'touchStart',touchPoints:[{x:195,y:200,id:1}]});for(let i=1;i<=12;i++)await cdp.send('Input.dispatchTouchEvent',{type:'touchMove',touchPoints:[{x:195,y:200+i*25,id:1}]});await cdp.send('Input.dispatchTouchEvent',{type:'touchEnd',touchPoints:[]});
  await p.waitForFunction(()=>window.__wsSent.some(x=>x.type==='getHistory'&&x.beforeIndex===50),null,{timeout:10000});
  const before=await p.evaluate(async()=>{const c=document.querySelector('#chat');let old=-1,stable=0;while(stable<12){await new Promise(requestAnimationFrame);stable=c.scrollTop===old?stable+1:0;old=c.scrollTop}const b=c.getBoundingClientRect();return {...window.__measure(),trust:window.__touchSeen.some(Boolean)}});
  await s.frame({type:'historyPage',sessionId:'visual-root',messages:msgs(0),offset:0,total:100,hasMore:false});await p.waitForSelector('.history-page');
  const after=await p.evaluate(async()=>{await new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r)));return {...window.__measure(),seq:[...document.querySelectorAll('#chat .row.user')].map(r=>Number(r.textContent.match(/SEQ-(\d+)-END/)?.[1]))}});
  await p.waitForTimeout(600);const trace=await p.evaluate(()=>{window.__stopTrace=true;return window.__trace});
  const insertion=trace.findIndex(x=>x.pageHeight!==null);assert.ok(insertion>0,'page insertion must be sampled');
  const residuals=trace.slice(1).map((x,i)=>({frame:i+1,value:x.layout-trace[i].layout+x.scroll-trace[i].scroll}));
  const growth=residuals[insertion-1].value, height=trace[insertion].pageHeight;
  console.log('document invariant',JSON.stringify({disableAnimations,insertion,growth,height,residuals}));
  assert.ok(Math.abs(growth-height)<=1,'prepend document growth must match page height');assert.ok(residuals.filter(x=>x.frame!==insertion).every(x=>Math.abs(x.value)<=0.5),'document position changed outside prepend');
  const result={disableAnimations,before,after,paintedDelta:after.painted-before.painted,layoutDelta:after.layout-before.layout};console.log('touch-page',JSON.stringify(result));
  assert.ok(before.trust,'trusted touchmove missing');for(const sample of [before,after])assert.ok(Math.abs(sample.reconstructed-sample.painted)<=0.5,'matrix reconstruction differs from painted position');assert.deepEqual(after.seq,Array.from({length:100},(_,i)=>i));await cdp.detach();return result;
 }finally{await s.close()}
}
try{await run(false);await run(true);console.log('PASS trusted touch document-space pagination invariant')}finally{await browser.close()}
