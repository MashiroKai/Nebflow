// Initial WebKit replay preserves the full sequence without duplicate rows.
import assert from 'node:assert/strict';
import {createSession,loadPlaywright} from '../scripts/lib/visual-harness.mjs';
const browser=await loadPlaywright().mod.webkit.launch({headless:true});
try {
 for(let run=0;run<10;run++){
  const s=await createSession(browser,{width:390,height:844,apiStubs:{'/api/nf-authcheck':{status:204}}}),p=s.page;
  try{
   await p.goto('http://localhost:8765/',{waitUntil:'commit',timeout:30000});await p.waitForFunction(()=>window.__wsMock);await p.evaluate(()=>{window.__wsMock.readyState=1;window.__wsMock.onopen()});
   await s.frame({type:'sessionList',sessionId:'visual-root',activeId:'visual-root',folders:[],sessions:[{id:'visual-root',name:'Nebula',agentName:'Nebula'}]});await s.frame({type:'configData',config:'{}',configured:true,onboarding:'done'});
   const messages=Array.from({length:50},(_,i)=>({type:'user',text:`INITIALSEQ-${i}-END`}));
   const history={type:'historyPage',sessionId:'visual-root',messages,offset:50,total:100,hasMore:true};await s.frame(history);
   await p.waitForFunction(()=>document.querySelectorAll('#chat .row.user').length===50,null,{timeout:15000});
   const seq=await p.evaluate(()=>[...document.querySelectorAll('#chat .row.user')].map(r=>Number(r.textContent.match(/INITIALSEQ-(\d+)-END/)?.[1])));
   assert.deepEqual(seq,Array.from({length:50},(_,i)=>i));console.log(`PASS webkit initial replay ${run+1}: 50 ordered unique`);
  }finally{await s.close()}
 }
}finally{await browser.close()}
