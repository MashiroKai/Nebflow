// Asynchronously growing a prepended page must preserve the reading anchor until input.
import assert from 'node:assert/strict';
import { createSession, loadPlaywright } from '../scripts/lib/visual-harness.mjs';
const browser = await loadPlaywright().mod.chromium.launch({ headless: true });
const session = await createSession(browser, { width: 390, height: 844, apiStubs: { '/api/nf-authcheck': { status: 204 } } });
const { page, frame } = session;
try {
  await page.addInitScript(() => {
    const Native = window.ResizeObserver;
    window.__resizeTrace = [];
    window.ResizeObserver = class extends Native {
      constructor(callback) { super(entries => {
        const c = document.querySelector('#chat'), anchor = window.__debugAnchor;
        const before = c?.scrollTop, topBefore = anchor?.getBoundingClientRect().top;
        const sizes = entries.map(e => ({ height: e.target.getBoundingClientRect().height }));
        callback(entries);
        window.__resizeTrace.push({t:performance.now(), sizes, before, after:c?.scrollTop, topBefore, topAfter:anchor?.getBoundingClientRect().top});
      }); }
    };
  });
  await page.goto('http://localhost:8765/', { waitUntil: 'domcontentloaded' });
  await page.waitForFunction(() => window.__wsMock);
  await page.evaluate(() => { window.__wsMock.readyState = 1; window.__wsMock.onopen(); });
  await frame({ type: 'sessionList', sessionId: 'visual-root', activeId: 'visual-root', folders: [], sessions: [{ id: 'visual-root', name: 'Nebula', agentName: 'Nebula' }] });
  await frame({ type: 'configData', config: '{}', configured: true, onboarding: 'done' });
  await frame({ type: 'historyPage', sessionId: 'visual-root', messages: Array.from({length: 40}, (_,i) => ({type:'user',text:`row ${i} ${'word '.repeat(20)}`})), offset: 20, total: 60, hasMore: true });
  await page.waitForSelector('#chat .row');
  await page.evaluate(() => { document.dispatchEvent(new WheelEvent('wheel',{bubbles:true})); const c=document.querySelector('#chat');c.style.overflowAnchor='none';c.scrollTop=300; });
  await frame({type:'historyPage',sessionId:'visual-root',messages:Array.from({length:20},(_,i)=>({type:'ai',text:`older ${i}`})),offset:0,total:60,hasMore:false});
  await page.waitForSelector('#chat .history-page');
  const result=await page.evaluate(async()=>{
    const c=document.querySelector('#chat'), container=c.querySelector('.history-page');
    const bounds=c.getBoundingClientRect();const row=[...c.querySelectorAll('.row')].find(x=>{const r=x.getBoundingClientRect();return r.bottom>bounds.top&&r.top<bounds.bottom});
    window.__debugAnchor=row;
    const layout=()=>{let y=0;for(let n=row;n;n=n.offsetParent)y+=n.offsetTop;return y-c.scrollTop};
    const top=layout();
    const img=document.createElement('img');img.style.display='block';img.style.width='40px';img.style.height='0px';container.prepend(img);
    await new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r)));
    img.style.height='240px';
    // Stable = observed page height unchanged for 12 consecutive frames and all images complete.
    let stable=0,last=-1;
    while(stable<12) {
      await new Promise(requestAnimationFrame);
      const height=container.getBoundingClientRect().height;
      stable=height===last && [...container.querySelectorAll('img')].every(image=>image.complete) ? stable+1 : 0;
      last=height;
    }
    const after=layout();
    await new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r)));
    const afterExtra=layout();
    document.dispatchEvent(new WheelEvent('wheel',{bubbles:true}));
    img.style.height='400px';
    await new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(()=>requestAnimationFrame(r))));
    return {top,after,afterExtra,afterInput:layout(),trace:window.__resizeTrace.slice(-12)};
  });
  console.log('async anchor:',JSON.stringify(result));
  assert.ok(Math.abs(result.after-result.top)<=1,'async growth shifts anchor');
  assert.ok(Math.abs(result.afterInput-result.after)>100,'input must stop compensation');
  console.log('PASS history async anchor follows size until input');
  // External programmatic scroll must not be overwritten by a later resize.
  await frame({type:'historyPage',sessionId:'visual-root',messages:Array.from({length:40},(_,i)=>({type:'user',text:`reset ${i} ${'word '.repeat(20)}`})),offset:40,total:80,hasMore:true});
  await page.evaluate(()=>{const c=document.querySelector('#chat');c.scrollTop=300;});
  await frame({type:'historyPage',sessionId:'visual-root',messages:Array.from({length:20},(_,i)=>({type:'ai',text:`prior ${i}`})),offset:20,total:80,hasMore:true});
  await page.waitForFunction(()=>document.querySelectorAll('#chat .history-page').length===1);
  const external=await page.evaluate(async()=>{
    const c=document.querySelector('#chat'),p=c.querySelector('.history-page');
    const img=document.createElement('img');img.style.cssText='display:block;width:40px;height:0';p.prepend(img);
    await new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r)));
    c.scrollTop=1000;
    await new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r)));
    const target=c.scrollTop;
    img.style.height='160px';
    await new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(()=>requestAnimationFrame(r))));
    return {target,after:c.scrollTop};
  });
  console.log('external scroll:',JSON.stringify(external));
  assert.ok(external.after>=external.target-1&&external.after<=external.target+161,'external scroll must not be reversed');
  console.log('PASS external scroll not reversed');
} finally { await session.close(); await browser.close(); }
