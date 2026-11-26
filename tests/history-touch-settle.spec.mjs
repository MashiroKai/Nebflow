// Chromium real CDP touch input must cancel the initial bottom-settle window.
import assert from 'node:assert/strict';
import {createSession,loadPlaywright} from '../scripts/lib/visual-harness.mjs';
const browser=await loadPlaywright().mod.chromium.launch({headless:true});
const session=await createSession(browser,{width:390,height:844,hasTouch:true,apiStubs:{'/api/nf-authcheck':{status:204}}});
const {page,frame}=session;
try {
 await page.goto('http://localhost:8765/',{waitUntil:'domcontentloaded'});await page.waitForFunction(()=>window.__wsMock);await page.evaluate(()=>{window.__wsMock.readyState=1;window.__wsMock.onopen()});
 await frame({type:'sessionList',sessionId:'visual-root',activeId:'visual-root',folders:[],sessions:[{id:'visual-root',name:'Nebula',agentName:'Nebula'}]});await frame({type:'configData',config:'{}',configured:true,onboarding:'done'});
 await frame({type:'historyPage',sessionId:'visual-root',messages:Array.from({length:80},(_,i)=>({type:'user',text:`row ${i} ${'words '.repeat(30)}`})),offset:50,total:130,hasMore:true});await page.waitForSelector('#chat .row');
 // Wait for the boot overlay to release the actual touch point, not just for rows to exist.
 await page.waitForFunction(()=>{const c=document.querySelector('#chat'),hit=document.elementFromPoint(195,200);return !!c&&!!hit&&c.contains(hit)},{timeout:10000});
 const setup=await page.evaluate(async()=>{const c=document.querySelector('#chat');const m=await import('/js/chat/settleBottom.js');m.settleBottom(c,{duration:5000});window.__touchEvents=[];for(const t of ['touchstart','touchmove'])document.addEventListener(t,e=>{const target=e.target;queueMicrotask(()=>window.__touchEvents.push({type:e.type,trusted:e.isTrusted,prevented:e.defaultPrevented,target:target?.outerHTML?.slice(0,180),touchAction:getComputedStyle(target).touchAction,chatScroll:c.scrollTop}))},true);const hit=document.elementFromPoint(195,200);return {bottom:c.scrollTop,bounds:c.getBoundingClientRect().toJSON(),hit:hit?.outerHTML?.slice(0,180),chatOverflow:getComputedStyle(c).overflowY,chatTouchAction:getComputedStyle(c).touchAction}});
 const cdp=await page.context().newCDPSession(page);const x=195,y=Math.max(setup.bounds.top+60,200);
 await cdp.send('Input.dispatchTouchEvent',{type:'touchStart',touchPoints:[{x,y,id:1}]});
 for(let i=1;i<=10;i++)await cdp.send('Input.dispatchTouchEvent',{type:'touchMove',touchPoints:[{x,y:y+i*25,id:1}]});
 await cdp.send('Input.dispatchTouchEvent',{type:'touchEnd',touchPoints:[]});
 const result=await page.evaluate(async()=>{const c=document.querySelector('#chat');const afterTouch=c.scrollTop;const samples=[];for(let i=0;i<20;i++){await new Promise(requestAnimationFrame);samples.push(c.scrollTop)}return {afterTouch,afterWait:c.scrollTop,samples,events:window.__touchEvents}});
 console.log('touch settle:',JSON.stringify({setup,result}));
 assert.ok(result.events.some(e=>e.type==='touchstart'&&e.trusted));assert.ok(result.events.some(e=>e.type==='touchmove'&&e.trusted));assert.ok(result.afterTouch<setup.bottom,'touch gesture should scroll up');assert.ok(result.samples.every(v=>v<setup.bottom-100),'settle window must not repin after touch');
 console.log('PASS trusted touch cancels bottom settle');await cdp.detach();
}finally{await session.close();await browser.close()}
