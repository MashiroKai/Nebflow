// Trusted CDP touch crosses the history threshold; the old boundary stays anchored.
import assert from 'node:assert/strict';
import {createSession,loadPlaywright} from '../scripts/lib/visual-harness.mjs';
const browser=await loadPlaywright().mod.chromium.launch({headless:true});
const s=await createSession(browser,{width:390,height:844,hasTouch:true,apiStubs:{'/api/nf-authcheck':{status:204}}}),p=s.page;
try{
 await p.goto('http://localhost:8765/',{waitUntil:'domcontentloaded'});await p.waitForFunction(()=>window.__wsMock);await p.evaluate(()=>{window.__wsMock.readyState=1;window.__wsMock.onopen()});
 await s.frame({type:'sessionList',sessionId:'visual-root',activeId:'visual-root',folders:[],sessions:[{id:'visual-root',name:'Nebula',agentName:'Nebula'}]});await s.frame({type:'configData',config:'{}',configured:true,onboarding:'done'});
 const msgs=(start)=>Array.from({length:50},(_,i)=>({type:'user',text:`SEQ-${start+i}-END ${'word '.repeat(12)}`}));
 await s.frame({type:'historyPage',sessionId:'visual-root',messages:msgs(50),offset:50,total:100,hasMore:true});await p.waitForSelector('#chat .row');
 await p.waitForTimeout(1000);
 await p.evaluate(()=>{document.dispatchEvent(new WheelEvent('wheel',{bubbles:true}));const c=document.querySelector('#chat');c.style.overflowAnchor='none';c.scrollTop=700;window.__touchSeen=[];document.addEventListener('touchmove',e=>window.__touchSeen.push(e.isTrusted),true)});
 const cdp=await p.context().newCDPSession(p);await cdp.send('Input.dispatchTouchEvent',{type:'touchStart',touchPoints:[{x:195,y:200,id:1}]});for(let i=1;i<=12;i++)await cdp.send('Input.dispatchTouchEvent',{type:'touchMove',touchPoints:[{x:195,y:200+i*25,id:1}]});await cdp.send('Input.dispatchTouchEvent',{type:'touchEnd',touchPoints:[]});
 await p.waitForFunction(()=>window.__wsSent.some(x=>x.type==='getHistory'&&x.beforeIndex===50),null,{timeout:10000});
 const before=await p.evaluate(async()=>{const c=document.querySelector('#chat');let old=-1,stable=0;while(stable<12){await new Promise(requestAnimationFrame);stable=c.scrollTop===old?stable+1:0;old=c.scrollTop}const b=c.getBoundingClientRect(),row=[...c.querySelectorAll('.row')].find(x=>{let r=x.getBoundingClientRect();return r.bottom>b.top&&r.top<b.bottom});window.__anchor=row;return {top:row.getBoundingClientRect().top-b.top,trust:window.__touchSeen.some(Boolean)}});
 await s.frame({type:'historyPage',sessionId:'visual-root',messages:msgs(0),offset:0,total:100,hasMore:false});await p.waitForSelector('.history-page');
 const after=await p.evaluate(async()=>{await new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r)));const c=document.querySelector('#chat');return {top:window.__anchor.getBoundingClientRect().top-c.getBoundingClientRect().top,seq:[...c.querySelectorAll('.row.user')].map(r=>Number(r.textContent.match(/SEQ-(\d+)-END/)?.[1]))}});
 console.log('touch-page',JSON.stringify({before,after}));assert.ok(before.trust,'trusted touchmove missing');assert.ok(Math.abs(before.top-after.top)<=1,'history prepend moved anchor');assert.deepEqual(after.seq,Array.from({length:100},(_,i)=>i));console.log('PASS trusted touch history page anchored and unique');await cdp.detach();
}finally{await s.close();await browser.close()}
