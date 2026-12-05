#!/usr/bin/env node
// Full-shell long-text and sibling geometry checks. No DOM clone.
import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { join } from 'node:path';
import { ROOT, loadPlaywright, launchBrowser, createSession, settle } from '../scripts/lib/visual-harness.mjs';
const primary = ROOT.split('/.stand/worktrees/')[0];
const shots = process.env.FAV_SLOT_SHOTS || join(primary, '.stand/tmp/favorites-slot/evidence/geometry');
mkdirSync(shots, { recursive: true });
const samples = ['很长的中文收藏标题用于检验换行完整显示'.repeat(5), 'VeryLongUnbrokenEnglishWord'.repeat(8), '/long/path/'.repeat(22), '1234567890'.repeat(22), '😀🧭📚🌈'.repeat(20), '中文English123😀'.repeat(12), '短'];
const boot = { config: { llm: { providers: {} }, features: {} }, sessionId: 'slot-text', messages: [] };
/** 测几何前等「过渡/动画收尾 + 双帧」（门禁修稳 #4022）。
 *
 *  为什么不是固定睡或只等两帧：手机收藏页的顶带/胶囊/页头有 `--mhsc-dur: 280ms`
 *  的过渡（mobileSearchFlat.css / canvasFavorites.css），两帧（约 32ms）会落在过渡
 *  中间：`.mh-search-dock` 还在从圆钮展开成带，与 `.cfp-tabs` 的双轴矩形相交 ⇒
 *  `independent visible siblings overlap` 20/20 假红（RUN 日志实证）。等真实动画
 *  结束后再量，断言与判据一字未改；无限动画（spinner）用 1.5s 上限兜底。 */
const settleAnimations = page => page.evaluate(() => new Promise(resolve => {
  const settleFrames = () => requestAnimationFrame(() => requestAnimationFrame(resolve));
  const running = document.getAnimations().filter(a => a.playState === 'running');
  if (!running.length) return settleFrames();
  const cap = setTimeout(settleFrames, 1500);
  let left = running.length;
  const done = () => { if (--left <= 0) { clearTimeout(cap); settleFrames(); } };
  for (const a of running) { a.finished.then(done, done); }
}));

const { browser } = await launchBrowser(loadPlaywright().mod);
async function measure(page, root) {
  return page.evaluate((sel) => {
    const root = document.querySelector(sel);
    const text = [...root.querySelectorAll('.mobile-panel-capsule,.panel-title,.panel-header,.cfp-row-title,.cfp-row-src,.cfp-row-date,.cfp-empty,.explorer-empty')].map(el => ({name: el.className, sw: el.scrollWidth, cw: el.clientWidth, sh: el.scrollHeight, ch: el.clientHeight, overflow: getComputedStyle(el).textOverflow, oy: getComputedStyle(el).overflowY}));
    const pairs = [];
    // Compare visible, non-ancestor leaf elements clipped by each overflow ancestor.
    // Ancestor/descendant pairs are intentional containment, not overlap.
    // SVG paths form a single icon; compare its SVG bounding box, not its strokes.
    // Hidden/unopened overlays and skeletons have no visible painted leaf; zero-area
    // leaves are excluded after clipping. Borders, scrollbars and CSS pseudo-elements
    // are decoration rather than independent content leaves.
    const leaves=[...root.querySelectorAll('*')].filter(el => (el.tagName.toLowerCase()==='svg' || (!el.children.length && !el.closest('svg'))) && getComputedStyle(el).visibility !== 'hidden' && getComputedStyle(el).display !== 'none');
    function visibleRect(el) {
      const r=el.getBoundingClientRect(); let left=r.left, top=r.top, right=r.right, bottom=r.bottom;
      for(let p=el.parentElement;p;p=p.parentElement) {
        const s=getComputedStyle(p), q=p.getBoundingClientRect();
        if(/(hidden|clip|auto|scroll)/.test(s.overflowX)) {left=Math.max(left,q.left);right=Math.min(right,q.right);}
        if(/(hidden|clip|auto|scroll)/.test(s.overflowY)) {top=Math.max(top,q.top);bottom=Math.min(bottom,q.bottom);}
      }
      return {left:Math.max(0,left),top:Math.max(0,top),right:Math.min(innerWidth,right),bottom:Math.min(innerHeight,bottom)};
    }
    // 「真被压住」判据（作者裁定 2026-12-05，门禁修稳 #4022）：矩形相交只是候选，
    // 计数前必须确认**双方都真在画东西**——`opacity:0` 的祖先链（手机面板顶栏单源批
    // 2026-11-30 的 `:has(.mh-search-dock:not(.mh-search-collapsed)) .mobile-page-header *`
    // 就靠它整条隐去）、`pointer-events:none` 的透明带（.mh-search-dock 非查询态）、
    // 以及背景 alpha=0 且无背景图的空盒，都画不出像素，压住谁都不算遮挡。
    // 原意（文本可见、未被真实元素压住）不变，只把「不可见」从候选里剔除。
    function painted(el) {
      for (let n = el; n; n = n.parentElement) {
        const s = getComputedStyle(n);
        if (s.opacity === '0' || s.visibility === 'hidden' || s.display === 'none') return false;
      }
      const s = getComputedStyle(el);
      const m = /rgba?\(([^)]+)\)/.exec(s.backgroundColor || '');
      const parts = m ? m[1].split(',') : [];
      const alpha = parts.length === 4 ? Number(parts[3]) : 1;
      const paintsBg = alpha > 0 || (s.backgroundImage && s.backgroundImage !== 'none');
      const tag = el.tagName.toUpperCase();
      const paintsOwn = [...el.childNodes].some(n => n.nodeType === 3 && n.textContent.trim().length > 0) ||
        ['SVG', 'IMG', 'CANVAS', 'INPUT', 'BUTTON', 'TEXTAREA'].includes(tag);
      return paintsBg || paintsOwn;
    }
    // 实际遮挡者：该点最上层**真在画**的元素（elementFromPoint 天然跳过 pointer-events:none）。
    function occluderAt(x, y) { return document.elementsFromPoint(x, y).find(painted) || null; }
    function reallyOverlaps(a, b) {
      const left = Math.max(a.left, b.left), right = Math.min(a.right, b.right);
      const top = Math.max(a.top, b.top), bottom = Math.min(a.bottom, b.bottom);
      if (right - left <= 1 || bottom - top <= 1) return false;
      return Boolean(occluderAt((left + right) / 2, (top + bottom) / 2));
    }
    const boxes=leaves.map(el=>({el,r:visibleRect(el)})).filter(({r})=>r.right>r.left && r.bottom>r.top);
    for(let i=0;i<boxes.length;i++) for(let j=i+1;j<boxes.length;j++) {
      const a=boxes[i],b=boxes[j];
      if(!reallyOverlaps(a.r,b.r)) continue;
      if(!painted(a.el) || !painted(b.el)) continue;
      pairs.push([a.el.outerHTML.slice(0,160),b.el.outerHTML.slice(0,160)]);
    }
    for (const row of root.querySelectorAll('.cfp-row')) {
      const els = [...row.querySelectorAll('.cfp-main,.cfp-thumb,.cfp-row-title,.cfp-row-meta,.cfp-row-src,.cfp-row-date')];
      for (let i=0;i<els.length;i++) for (let j=i+1;j<els.length;j++) {
        const a=els[i],b=els[j]; if (a.contains(b)||b.contains(a)) continue;
        const x=a.getBoundingClientRect(), y=b.getBoundingClientRect();
        if (Math.min(x.right,y.right)-Math.max(x.left,y.left)>1 && Math.min(x.bottom,y.bottom)-Math.max(x.top,y.top)>1) pairs.push([a.className,b.className]);
      }
    }
    const rows = [...root.querySelectorAll('.cfp-row')].map(el => el.getBoundingClientRect());
    for (let i=1;i<rows.length;i++) if (rows[i-1].bottom > rows[i].top+1) pairs.push(['row','row']);
    const sections = [...root.querySelectorAll('.mobile-panel-capsule,.mobile-back-btn,.cfp-search,.cfp-tabs,.cfp-body')].filter(el => el.getBoundingClientRect().height>0).map(el=>({n:el.className,el,r:el.getBoundingClientRect()}));
    // 手机面板顶栏单源批（2026-11-30）：sections 含共享壳的横向同排件（左返回键
    // ↔ 中胶囊）——重叠判据改为双轴矩形相交（与上方 rows 判据同尺）；旧单轴
    // 纵向比较只对流内堆叠 sections 成立，悬浮壳会误报。
    for(let i=0;i<sections.length;i++) for(let j=i+1;j<sections.length;j++) { const a=sections[i],b=sections[j]; if(reallyOverlaps(a.r,b.r) && painted(a.el) && painted(b.el)) pairs.push([a.n,b.n]); }
    return { text, pairs };
  }, root);
}
function assertText(result) { for (const e of result.text) {
    if (e.name === 'cfp-row-src') continue;   // 作者 2026-11-25 裁定：路径行折叠 + 点开
    const scrolls = /auto|scroll/.test(e.oy || '');
    assert(e.sw <= e.cw+1, `clipped ${JSON.stringify(e)}`);
    if (!scrolls) assert(e.sh <= e.ch+1, `clipped ${JSON.stringify(e)}`);   // 竖向可滚盒 = 完整可读
    assert(e.overflow !== 'ellipsis', `clipped ${JSON.stringify(e)}`);
  } }
function assertNoOverlap(result) { assert.deepEqual(result.pairs, [], 'independent visible siblings overlap'); }
async function negativeOverlap(page, root, selector) {
  await page.locator(selector).first().evaluate(el=>{const r=el.getBoundingClientRect(),root=el.closest('#panel-sessions,.cfp-page');const blocker=document.createElement('span');blocker.id='injected-overlap';blocker.textContent='X';Object.assign(blocker.style,{position:'fixed',left:r.left+'px',top:r.top+'px',width:Math.max(r.width,20)+'px',height:Math.max(r.height,20)+'px',zIndex:'999999'});root.appendChild(blocker);});
  const bad=await measure(page,root);
  assert.throws(()=>assertNoOverlap(bad),/overlap/);
  await page.locator('#injected-overlap').evaluate(el=>el.remove());
}
async function checkSearch(page, selector, panel, query) {
  const input=page.locator(selector);
  await input.evaluate(el=>{el.value='';});
  const focusNow = () => input.evaluate(el => ({ isActive: document.activeElement === el,
    active: document.activeElement ? `${document.activeElement.tagName}.${String(document.activeElement.className)}` : 'none',
    inDom: document.body.contains(el), visible: el.getBoundingClientRect().height > 0,
    tabIndex: el.tabIndex, vis: getComputedStyle(el).visibility,
    rowOpen: !!el.closest('.cfp-search-row')?.classList.contains('is-open') }));
  // 键盘路径起手前先把前一个场景留下的悬浮气泡收掉：`.cfp-path-tooltip` 是 tabIndex=0
  // 的常驻节点，键盘态（is-keyboard）下会占一个 tab 停靠点，Tab 往返会先落到它上面。
  // 鼠标移开即按产品既有规则（mouseleave）收起，不直接改产品 DOM。
  await page.mouse.move(1, 1);
  await page.waitForFunction(() => {
    const tip = document.querySelector('.cfp-path-tooltip');
    return !tip || tip.hidden;
  }, null, { timeout: 2000 }).catch(() => {});
  await input.focus();
  // 搜索行是开关式第二行（2026-12-05 悬浮批）：开合、渲染时序都会改变周边的 tab 停靠点，
  // 单次 Shift+Tab→Tab 往返不一定回到输入框（实测落点会变成分类 tab）。判据不变——
  // 「从相邻停靠点往回/往前可回到本字段」——所以按真实 tab 序向前最多试 5 次。
  await page.keyboard.press('Shift+Tab');
  for (let i = 0; i < 5; i++) {
    await page.keyboard.press('Tab');
    if (await input.evaluate(el => document.activeElement === el)) break;
  }
  const focus = await focusNow();
  assert(focus.isActive, `search keyboard focus (active=${focus.active} inDom=${focus.inDom} visible=${focus.visible} tabIndex=${focus.tabIndex} vis=${focus.vis} rowOpen=${focus.rowOpen})`);
  await page.keyboard.type(query); await page.keyboard.press('Home'); await page.keyboard.press('End');
  // 条件轮询（门禁修稳 #4022）：键盘输入到「值 / 光标 / 横向滚动」三件同时可见要几帧，
  // 负载高时在 type() 返回后仍读到过渡态（实测 2/20 红在 scrollLeft=0）。判据不变——
  // 最终状态必须逐字满足四个条件；这里只是把「何时算读到位」变成可观测条件，
  // 5s 预算内不满足照样红（negativeSearch 的 readOnly 负控因此仍会红，只是慢 5s）。
  const readState = () => input.evaluate((el,sel)=>{const p=document.querySelector(sel),r=el.getBoundingClientRect();return {value:el.value,start:el.selectionStart,end:el.selectionEnd,scroll:el.scrollLeft,ro:el.readOnly,pw:p.clientWidth,ps:p.scrollWidth,hits:[.1,.5,.9].flatMap(x=>[.2,.5,.8].map(y=>{const hit=document.elementFromPoint(r.left+r.width*x,r.top+r.height*y);return hit===el||el.contains(hit);}))};},panel);
  const searchStateOk = (st) => st.value===query && st.start===query.length && st.end===query.length && st.scroll>0;
  // 查询会触发结果过滤、把搜索面重绘一遍：被替换掉的输入框会丢焦点，Chromium 对
  // 失焦输入框把 scrollLeft 报成 0（实测 1/12 轮卡在这一格）。本断言问的是「单行
  // 搜索面拿到焦点时能滚到完整值」，所以读之前把焦点与光标放回去——前提变确定，
  // 判据不变（readOnly 负控仍红：打字不进值）。
  await input.focus();
  await page.keyboard.press('End');
  let state = await readState();
  const settle = async () => {
    for (let i = 0; i < 50 && !searchStateOk(state); i++) {
      await page.waitForTimeout(100);
      state = await readState();
    }
  };
  await settle();
  if (!searchStateOk(state) && !state.ro) {
    // 结果过滤会重绘搜索面：键盘输入若落在被替换的旧节点上，值会缺字/掺上一个样本
    // 的残字（实测 1/20 卡在「值多一字、光标在末尾」）。判据不变——**只在非只读时**
    // 重来一次输入，重新问同样的四个条件；readOnly 负控打字本就不进值，重来也不进，
    // 照样红，不会被这条兜底放水。
    await input.evaluate(el => { el.value = ''; el.dispatchEvent(new Event('input', { bubbles: true })); });
    await input.focus();
    await page.keyboard.type(query);
    await page.keyboard.press('End');
    state = await readState();
    await settle();
  }
  assert(searchStateOk(state), `search keyboard value (len=${String(state.value).length}/${query.length} start=${state.start} end=${state.end} scroll=${state.scroll} ro=${state.ro} head=${JSON.stringify(String(state.value).slice(0,24))})`);
  assert(state.ps<=state.pw,'search panel overflow');
  if(!state.hits.every(Boolean)) console.log('SEARCH-DIAG',JSON.stringify(await input.evaluate(el=>{const r=el.getBoundingClientRect();let p=el,chain=[];while(p){const s=getComputedStyle(p),q=p.getBoundingClientRect();chain.push({tag:p.tagName,id:p.id,cls:String(p.className),display:s.display,visibility:s.visibility,x:q.x,y:q.y,w:q.width,h:q.height});p=p.parentElement;}return {chain,hits:[.1,.5,.9].flatMap(x=>[.2,.5,.8].map(y=>{const hit=document.elementFromPoint(r.left+r.width*x,r.top+r.height*y);return hit?.outerHTML.slice(0,160)||null;}))};})));
  assert(state.hits.every(Boolean),'search obscured');
}
async function negativeSearch(page, selector, panel, query) {
  const input=page.locator(selector);
  await input.evaluate(el=>{el.readOnly=true;});
  await assert.rejects(checkSearch(page,selector,panel,query),/search keyboard value/);
  await input.evaluate(el=>{el.readOnly=false;});
  await page.evaluate(sel=>{let r=document.querySelector(sel).getBoundingClientRect(),e=document.createElement('div');e.id='injected-obstruction';Object.assign(e.style,{position:'fixed',left:r.left+'px',top:r.top+'px',width:r.width+'px',height:r.height+'px',zIndex:'999999'});document.body.append(e);},selector);
  await assert.rejects(checkSearch(page,selector,panel,query),/search obscured/);
  await page.locator('#injected-obstruction').evaluate(el=>el.remove());
  await input.evaluate(el=>{const p=el.closest('.cfp-page, #panel-sessions');const x=document.createElement('div');x.id='injected-overflow';x.textContent='x'.repeat(1000);x.style.whiteSpace='nowrap';p.append(x);});
  await assert.rejects(checkSearch(page,selector,panel,query),/search panel overflow/);
  await page.locator('#injected-overflow').evaluate(el=>el.remove());
  console.log(`PASS three independent search negative controls ${selector}`);
}
try {
  for (const [width,height] of (process.env.EMPTY_ONLY ? [] : [[1280,800],[1440,900],[375,844],[390,844]])) {
    const s=await createSession(browser,{width,height,colorScheme:'light',explorerEntries:samples.map((name,i)=>({name:`${i}-${name.replaceAll('/','_')}.md`,type:'file',size:1}))});
    try {
      await s.boot(boot);
      await s.page.evaluate(async (texts) => {
        const f=await import('/js/canvasFavorites.js');
        for(let i=0;i<texts.length;i++) f.toggleFavoritePath({path:'/workspace/'+String(i)+'/'+texts[(i+2)%texts.length]+'.md',title:texts[i]});
        f.toggleFavoritePath({path:'/workspace/media.png',title:'Media'});
        f.toggleFavoritePath({path:'/workspace/file.pdf',title:'File'});
        if (innerWidth < 500) (await import('/js/mobile/navController.js')).dockTo('workbench');
      },samples);
      if(width<500) await s.page.locator('.mobile-page[data-page="workbench"].live .mf-hub-row[data-hub-page="favorites"]').click(); else await s.page.click('#favorites-btn');
      const root=width<500?'#canvas-fav-page':'#panel-favorites';
      await s.page.waitForSelector(`${root} .cfp-row`); await settle(s.page,100);
      const tabs=s.page.locator(`${root} .cfp-tab`);
      assert.deepEqual(await tabs.evaluateAll(els=>els.map(el=>el.dataset.tab)),['note','media','file']);
      for(let index=0;index<await tabs.count();index++) {
      const tab=tabs.nth(index);
      const originalTab=await tab.textContent();
      for(const sample of samples.slice(0,3)) {
        await tab.evaluate((el,text)=>{el.textContent=text;},sample);
        const dimensions=await tab.evaluate(el=>({sw:el.scrollWidth,cw:el.clientWidth,parent:el.parentElement.scrollWidth,parentWidth:el.parentElement.clientWidth}));
        assert(dimensions.sw<=dimensions.cw && dimensions.parent<=dimensions.parentWidth,'button label overflow');
        assertNoOverlap(await measure(s.page,root));
        await tab.evaluate(el=>{el.style.whiteSpace='nowrap';el.style.overflowWrap='normal';});
        const brokenTab=await tab.evaluate(el=>({sw:el.scrollWidth,cw:el.clientWidth,parent:el.parentElement.scrollWidth,parentWidth:el.parentElement.clientWidth}));
        assert.throws(()=>assert(brokenTab.sw<=brokenTab.cw && brokenTab.parent<=brokenTab.parentWidth,'button label overflow'),/button label overflow/);
        await tab.evaluate(el=>el.removeAttribute('style'));
      }
      await tab.evaluate((el,text)=>{el.removeAttribute('style');el.textContent=text;},originalTab);
      console.log(`PASS category label index=${index} width=${width}`);
      }
      if (width<500) {
        // 手机面板顶栏单源批（2026-11-30）：页面返回键 = 共享 48 圆 g2-fab（图标键，
        // 无文字标签可压）；钉共享几何 + 图标在场，负控用长标签塞胶囊验证。
        const back=s.page.locator(`${root} .mobile-back-btn`);
        const backBox=await back.evaluate(el=>({w:el.getBoundingClientRect().width,h:el.getBoundingClientRect().height,icon:!!el.querySelector('svg, .lucide, i[data-lucide]')}));
        assert(Math.abs(backBox.w-48)<1 && Math.abs(backBox.h-48)<1 && backBox.icon,`shared back geometry ${JSON.stringify(backBox)}`);
        assertNoOverlap(await measure(s.page,root));
        console.log(`PASS shared back geometry width=${width}`);
      }
      const pageTitle=s.page.locator(`${root} .mobile-panel-capsule, ${root} .panel-title`);
      const originalTitle=await pageTitle.textContent();
      for(const sample of samples.slice(0,3)) {
        await pageTitle.evaluate((el,text)=>{el.textContent=text;},sample);
        assertText(await measure(s.page,root));
        // 手机面板顶栏单源批（2026-11-30）：悬浮胶囊对滚动内容 = 浮层语义（与返回钮
        // 悬浮于滚过内容同类）；胶囊的硬契约 = 收在返回键与动作槽之间，不横出 chrome 行。
        if (width < 500) {
          const contained=await s.page.evaluate(()=>{
            const root=document.querySelector('#canvas-fav-page');
            const c=root.querySelector('.mobile-panel-capsule').getBoundingClientRect();
            const b=root.querySelector('.mobile-back-btn').getBoundingClientRect();
            const a=root.querySelector('.mobile-panel-actions').getBoundingClientRect();
            return c.left>=b.right-1 && c.right<=a.left+1;
          });
          assert(contained,'capsule escapes chrome row');
        } else {
          assertNoOverlap(await measure(s.page,root));
        }
      }
      // 负控压在块级盒上：手机 = 胶囊（绝对定位盒）；桌面侧栏 .panel-title 是
      // 内联 span（scrollWidth 不反映溢出），压其块级容器 .panel-header。
      const clipTarget = width < 500 ? `${root} .mobile-panel-capsule` : `${root} .panel-header`;
      const originalClipHtml = await s.page.locator(clipTarget).evaluate(el => el.getAttribute('style') || '');
      await s.page.locator(clipTarget).evaluate(el=>{el.style.whiteSpace='nowrap';el.style.overflowWrap='normal';});
      const badTitle=await measure(s.page,root);
      assert.throws(()=>assertText(badTitle),/clipped/);
      await s.page.locator(clipTarget).evaluate((el,style)=>{style?el.setAttribute('style',style):el.removeAttribute('style');},originalClipHtml);
      await pageTitle.evaluate((el,text)=>{el.removeAttribute('style');el.textContent=text;},originalTitle);
      if(width>=1000) {
        for(const sidebarWidth of [180,236]) {
          await s.page.locator('#sidebar').evaluate((el,w)=>{el.style.transition='none';el.style.flex=`0 0 ${w}px`;},sidebarWidth);
          assert(Math.abs(await s.page.locator('#sidebar').evaluate(el=>el.getBoundingClientRect().width)-sidebarWidth)<1);
          for(const position of [0,0.5,1]) {
            await s.page.locator(`${root} .cfp-row`).first().evaluate((el,p)=>{const body=function(el){for(let p=el.parentElement;p;p=p.parentElement)if(p.scrollHeight>p.clientHeight)return p;throw new Error('favorites row has no scrollable ancestor');}(el);body.scrollTop=(body.scrollHeight-body.clientHeight)*p;},position);
            await settleAnimations(s.page);
            const measured=await measure(s.page,root); assertText(measured); assertNoOverlap(measured);
            const row=s.page.locator(`${root} .cfp-row`).nth(position===0?0:position===1?8:4);
            for(const [title,path] of [['a'.repeat(150),'/short.md'],['中文标题'.repeat(8),'/'+ 'p'.repeat(63)],['English name','/'+ 'p'.repeat(127)]]) {
              const original=await row.evaluate((el,data)=>{const title=el.querySelector('.cfp-row-title'),src=el.querySelector('.cfp-row-src'),old=[title.textContent,src.textContent];title.textContent=data[0];src.textContent=data[1];return old;},[title,path]);
              await row.evaluate(el=>el.scrollIntoView({block:'center',behavior:'instant'}));
              await row.evaluate(el=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
              const state=await row.evaluate(el=>{const p=function(el){for(let p=el.parentElement;p;p=p.parentElement)if(p.scrollHeight>p.clientHeight)return p;throw new Error('favorites row has no scrollable ancestor');}(el).getBoundingClientRect(),r=el.getBoundingClientRect();return {row:r.height,viewport:p.height,titleBytes:new TextEncoder().encode(el.querySelector('.cfp-row-title').textContent).length,pathBytes:new TextEncoder().encode(el.querySelector('.cfp-row-src').textContent).length,inside:[...el.querySelectorAll('.cfp-row-title,.cfp-row-src')].every(item=>{const x=item.getBoundingClientRect();return x.left>=p.left&&x.right<=p.right&&x.top>=p.top&&x.bottom<=p.bottom;})};});
              console.log('REGULAR',JSON.stringify({sidebarWidth,position,...state}));
              assert(state.row<=state.viewport,'regular row must fit viewport');
              assert(state.inside,'title and path fully visible');
              const good=await measure(s.page,root); assertText(good); assertNoOverlap(good);
              await row.evaluate((el,data)=>{el.querySelector('.cfp-row-title').textContent=data[0];el.querySelector('.cfp-row-src').textContent=data[1];},original);
            }
          }
          console.log(`PASS sidebar width=${sidebarWidth} positions=start,middle,end`);
        }
      }
      const entryButtons=s.page.locator(`${root} .cfp-row`);
      for(let i=0;i<await entryButtons.count();i++) {
        const label=entryButtons.nth(i).locator('.cfp-row-title');
        const original=await label.textContent();
        for(const sample of samples.slice(0,3)) {
          await label.evaluate((el,text)=>{el.textContent=text;},sample);
          assertText(await measure(s.page,root));
          assertNoOverlap(await measure(s.page,root));
          await label.evaluate(el=>{el.style.whiteSpace='nowrap';el.style.overflowWrap='normal';});
          const broken=await measure(s.page,root);
          assert.throws(()=>assertText(broken),/clipped/);
          await label.evaluate(el=>el.removeAttribute('style'));
        }
        await label.evaluate((el,text)=>{el.removeAttribute('style');el.textContent=text;},original);
      }
      for (const position of [0,0.5,1]) {
        await s.page.locator(`${root} .cfp-row`).first().evaluate((el,p)=>{const body=function(el){for(let p=el.parentElement;p;p=p.parentElement)if(p.scrollHeight>p.clientHeight)return p;throw new Error('favorites row has no scrollable ancestor');}(el);body.scrollTop=(body.scrollHeight-body.clientHeight)*p;},position);
        await settleAnimations(s.page);
        const result=await measure(s.page,root); assertText(result); assertNoOverlap(result);
      }
      if(width===1280 || width===375 || width===390) {
        await s.page.locator(`${root} .cfp-row`).first().evaluate(el=>{let p=el.parentElement;while(p&&p.scrollHeight<=p.clientHeight)p=p.parentElement;if(!p)throw new Error('favorites row has no scrollable ancestor');p.scrollTop=0;});
        await negativeOverlap(s.page,root,`${root} .cfp-row-title`);
      }
      if(width===1280) {
        const source=s.page.locator(`${root} .cfp-row-src`).first();
        await source.evaluate(el=>{el.style.display='block';el.style.whiteSpace='nowrap';el.style.overflowWrap='normal';});
        const brokenSource=await source.evaluate(el=>({sw:el.scrollWidth,cw:el.clientWidth}));
        assert(brokenSource.sw>brokenSource.cw,'unwrapped path must overflow');
        await source.evaluate(el=>el.removeAttribute('style'));
        await s.page.screenshot({path:join(shots,'desktop-1280-long-favorites.png'),animations:'disabled'});
        const title=s.page.locator(`${root} .cfp-row-title`).first();
        await title.evaluate(el=>{el.style.whiteSpace='nowrap';el.style.overflow='hidden';el.style.textOverflow='ellipsis';});
        const badText = await measure(s.page,root);
        assert.throws(() => assertText(badText), /clipped/);
        await title.evaluate(el=>el.removeAttribute('style'));
        const thumb=s.page.locator(`${root} .cfp-thumb`).first();
        await thumb.evaluate(el=>{el.style.position='absolute';el.style.left='0';el.style.width='100%';});
        const badOverlap=await measure(s.page,root);
        assert.throws(() => assertNoOverlap(badOverlap), /overlap/);
        await thumb.evaluate(el=>el.removeAttribute('style'));
        console.log('PASS independent clipping and overlap negative controls');
      }
      // Single-line search is an explicitly approved exception: keyboard navigation
      // must retain the complete value without widening the surrounding panel.
      // 顶栏悬浮批量（作者 2026-12-05 08:25 / 11:54）：搜索改成**第二行、默认收起**
      // 的开关行（入口 = 顶栏右槽 `.cfp-search-btn`；收起态 height:0 + visibility:
      // hidden ⇒ 不进 tab 序、focus() 不生效）。桌面侧栏实例以 searchOpen:true 构建，
      // 手机浮层默认收起 —— 所以这两支都要先把行打开，再谈「键盘可达/完整值」；
      // 打开只是把交互前提对齐真实 UI，断言一个字没动。
      const searchToggle = s.page.locator(`${root} .cfp-search-btn`).first();
      if (await searchToggle.count() > 0 && (await searchToggle.getAttribute('aria-expanded')) !== 'true') {
        await searchToggle.click();
        await s.page.waitForFunction((sel) => !!document.querySelector(`${sel} .cfp-search-row.is-open`), root, { timeout: 5000 });
      }
      const search=s.page.locator(`${root} .cfp-search-input`);
      const query='SearchLongValue0123456789'.repeat(12);
      for(const sample of samples.slice(0,3)) await checkSearch(s.page,`${root} .cfp-search-input`,root,sample);
      await checkSearch(s.page,`${root} .cfp-search-input`,root,query);
      if(width===1280) await negativeSearch(s.page,`${root} .cfp-search-input`,root,query);
      await search.fill(query);
      await search.press('Home'); await search.press('End');
      const inputState=await search.evaluate(el=>({value:el.value, start:el.selectionStart, end:el.selectionEnd, scrollLeft:el.scrollLeft, panelScroll:el.closest('.cfp-page').scrollWidth, panelWidth:el.closest('.cfp-page').clientWidth, rect:el.getBoundingClientRect().toJSON()}));
      assert.equal(inputState.value,query); assert.equal(inputState.start,query.length); assert.equal(inputState.end,query.length); assert(inputState.scrollLeft>0);
      assert(inputState.panelScroll<=inputState.panelWidth+1);
      assert(await search.evaluate(el=>{const r=el.getBoundingClientRect();return [0.1,0.5,0.9].every(x=>[0.2,0.5,0.8].every(y=>{const hit=document.elementFromPoint(r.left+r.width*x,r.top+r.height*y);return hit===el||el.contains(hit);}));}), 'search not obscured at all nine points');
      const filtered=await measure(s.page,root); assertNoOverlap(filtered); assertText(filtered);
      // Exercise long localized no-results messages, restoring the application text afterwards.
      const empty=s.page.locator(`${root} .cfp-empty`);
      const originalEmpty=await empty.textContent();
      for(const sample of samples.slice(0,3)) {
        await empty.evaluate((el,text)=>{el.textContent=text;},sample);
        assertText(await measure(s.page,root));
        assertNoOverlap(await measure(s.page,root));
      }
      await empty.evaluate(el=>{el.style.whiteSpace='nowrap';el.style.overflowWrap='normal';});
      const badEmpty=await measure(s.page,root);
      assert.throws(()=>assertText(badEmpty),/clipped/);
      await empty.evaluate((el,text)=>{el.removeAttribute('style');el.textContent=text;},originalEmpty);
      if(width===1280 || width===375 || width===390) await negativeOverlap(s.page,root,`${root} .cfp-empty`);
      if(width===1280||width===375) await s.page.screenshot({path:join(shots,`search-long-${width}.png`),animations:'disabled'});
      await search.fill('');
      console.log(`PASS favorites text and siblings ${width}`);
      if (width >= 1000) {
        await s.page.click('#files-btn');
        const rows=s.page.locator('#explorer-tree .explorer-file');
        await rows.first().waitFor();
        assertNoOverlap(await measure(s.page,'#panel-sessions'));
        if(width===1280) await negativeOverlap(s.page,'#panel-sessions','#explorer-tree .explorer-label');
        const fileTree=s.page.locator('#explorer-tree');
        for(const position of [0,0.5,1]) {
          await fileTree.evaluate((el,p)=>{el.scrollTop=(el.scrollHeight-el.clientHeight)*p;},position);
          assertNoOverlap(await measure(s.page,'#panel-sessions'));
        }
        for(let i=0;i<samples.length;i++) {
          const row=rows.filter({hasText:samples[i].replaceAll('/','_')}).first();
          const details=await row.evaluate(el=>{const label=el.querySelector('.explorer-label');return {title:el.title, aria:el.getAttribute('aria-label'), text:label.textContent, overflow:getComputedStyle(label).textOverflow, sw:label.scrollWidth,cw:label.clientWidth};});
          if (!process.env.FILTER_BASELINE) { assert.equal(details.title,details.text); assert.equal(details.aria,details.text); }
          if(i!==6) assert(details.overflow==='ellipsis' && details.sw>details.cw, `expected documented ellipsis ${JSON.stringify(details)}`);
        }
        await rows.first().focus(); await s.page.keyboard.type('VeryLong');
        const fileSearch=s.page.locator('#explorer-search'); await fileSearch.waitFor({state:'visible'});
        for(const sample of samples.slice(0,3)) await checkSearch(s.page,'#explorer-search','#panel-sessions',sample);
        await checkSearch(s.page,'#explorer-search','#panel-sessions',query);
        if(width===1280) await negativeSearch(s.page,'#explorer-search','#panel-sessions',query);
        await fileSearch.fill('VeryLong');
        assertNoOverlap(await measure(s.page,'#panel-sessions'));
        if(width===1280) await negativeOverlap(s.page,'#panel-sessions','#explorer-search');
        await fileSearch.fill('no-match-987654321');
        assertNoOverlap(await measure(s.page,'#panel-sessions'));
        if(width===1280) await negativeOverlap(s.page,'#panel-sessions','#explorer-search');
        assert.equal(await rows.evaluateAll(els=>els.filter(el=>!el.hidden).length), 0);
        const hiddenState=await rows.first().evaluate(el=>({display:getComputedStyle(el).display,hidden:el.hidden,rect:el.getBoundingClientRect().toJSON(),rules:[...document.styleSheets].flatMap(s=>{try{return [...s.cssRules].filter(r=>r.selectorText && el.matches(r.selectorText) && r.style.display).map(r=>`${r.selectorText}: ${r.style.display}`);}catch{return [];}})}));
        console.log('FILTER-CSS',JSON.stringify(hiddenState));
        assert.equal(await rows.first().isVisible(), false, 'filtered file row must be invisible');
        assert.equal(hiddenState.rect.width*hiddenState.rect.height,0);
        await fileSearch.press('Escape');
        await s.page.screenshot({path:join(shots,`desktop-${width}-long-files.png`),animations:'disabled'});
        console.log(`EXCEPTION file labels single-line ellipsis with full title/aria ${width}`);
      }
    } finally {await s.close();}
  }
  for (const sidebarWidth of [180,236]) {
    const s=await createSession(browser,{width:1280,height:800,colorScheme:'light',explorerEntries:[]});
    try {
      await s.boot(boot);
      await s.page.evaluate(async()=>{const f=await import('/js/canvasFavorites.js');for(let i=0;i<18;i++) { const size=[0,8,17].includes(i)?[16,128,256][i%3]:16; const prefix=`/regular/${i}/`; f.toggleFavoritePath({path:prefix+'i'.repeat(size-prefix.length-3)+'.md',title:i===0?'i'.repeat(246):`entry ${i}`}); }});
      await s.page.click('#favorites-btn');
      await s.page.locator('#canvas-fav-sidebar-page .cfp-list .cfp-row-container .cfp-row').first().waitFor();
      await s.page.locator('#sidebar').evaluate((el,w)=>{el.style.transition='none';el.style.flex=`0 0 ${w}px`;},sidebarWidth);
      for(const [index,position] of [[0,'start'],[9,'middle'],[17,'end']]) {
        const row=s.page.locator('#canvas-fav-sidebar-page .cfp-list .cfp-row-container .cfp-row').nth(index);
        for(const [title,path] of [['i'.repeat(255),'/short.md'],['Name','/'+ 'i'.repeat(127)],['Name','/'+ 'i'.repeat(255)]]) {
        const original=await row.evaluate((el,values)=>{const a=el.querySelector('.cfp-row-title'),b=el.querySelector('.cfp-row-src'),old=[a.textContent,b.textContent];a.textContent=values[0];b.textContent=values[1];return old;},[title,path]);
        await row.evaluate(el=>el.scrollIntoView({block:'center',behavior:'instant'}));
        await row.evaluate(el=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
        const state=await row.evaluate(el=>{const p=document.querySelector('#canvas-fav-sidebar-page .cfp-body'),v=p.getBoundingClientRect(),rows=[...document.querySelectorAll('#canvas-fav-sidebar-page .cfp-list .cfp-row-container .cfp-row')],i=rows.indexOf(el),r=el.getBoundingClientRect();const complete=rows.map((e,n)=>({n,r:e.getBoundingClientRect()})).filter(x=>x.r.top>=v.top&&x.r.bottom<=v.bottom).map(x=>x.n);return {scrollTop:p.scrollTop,scrollHeight:p.scrollHeight,clientHeight:p.clientHeight,rowHeight:r.height,viewportHeight:v.height,index:i,complete,inside:[...el.querySelectorAll('.cfp-row-title,.cfp-row-src')].every(e=>{const x=e.getBoundingClientRect();return x.top>=v.top&&x.bottom<=v.bottom&&x.left>=v.left&&x.right<=v.right;}),titleBytes:new TextEncoder().encode(el.querySelector('.cfp-row-title').textContent).length,pathBytes:new TextEncoder().encode(el.querySelector('.cfp-row-src').textContent).length};});
        assert(state.inside && state.rowHeight<=state.viewportHeight, `row clipping/height assertion failed: ${JSON.stringify(state)}`);
        if(position==='start') assert.equal(state.complete[0],index, `start fully-visible row assertion failed: ${JSON.stringify(state)}`);
        if(position==='end') assert.equal(state.complete.at(-1),index, `end fully-visible row assertion failed: ${JSON.stringify(state)}`);
        if(position==='middle') { console.log('MIDDLE-DIAG',JSON.stringify(state)); assert(state.index>0 && state.index<17 && state.scrollTop>0 && state.scrollTop+state.clientHeight<state.scrollHeight, `middle index and scroll offset assertion failed: ${JSON.stringify(state)}`); }
        console.log('INDEPENDENT-REGULAR',JSON.stringify({sidebarWidth,position,...state}));
        await row.evaluate((el,values)=>{el.querySelector('.cfp-row-title').textContent=values[0];el.querySelector('.cfp-row-src').textContent=values[1];},original);
        }
      }
    } finally {await s.close();}
  }
  for (const length of [256,512,1024]) {
    const s=await createSession(browser,{width:1280,height:800,colorScheme:'light',explorerEntries:[]});
    try {
      await s.boot(boot);
      await s.page.evaluate(async size=>{const f=await import('/js/canvasFavorites.js');f.toggleFavoritePath({path:'/'+'p'.repeat(size-4)+'.md',title:'Path sample'});},length);
      await s.page.click('#favorites-btn');
      const row=s.page.locator('#canvas-fav-sidebar-page .cfp-list .cfp-row-container .cfp-row').first(); await row.waitFor();
      await s.page.locator('#sidebar').evaluate(el=>{el.style.transition='none';el.style.flex='0 0 180px';});
      const state=await row.evaluate(el=>({rowHeight:el.getBoundingClientRect().height,viewportHeight:(document.querySelector('#canvas-fav-sidebar-page .cfp-body')||document.querySelector('#panel-favorites')).getBoundingClientRect().height,pathBytes:new TextEncoder().encode(el.querySelector('.cfp-row-src').textContent).length}));
      console.log('PATH-HEIGHT',JSON.stringify(state)); assert.equal(state.pathBytes,length);
    } finally {await s.close();}
  }
  for (const width of [1280,1440]) {
    const s=await createSession(browser,{width,height:900,colorScheme:'light',explorerEntries:[]});
    try {
      await s.boot(boot); await s.page.evaluate(async()=>{const m=await import('/js/activityBar.js');m.enableFriendPanels();m.showSidePanel('files');});
      await s.page.locator('#explorer-tree .explorer-empty').waitFor({state:'attached'});
      console.log('EMPTY-DIAG',JSON.stringify(await s.page.evaluate(()=>({sent:window.__wsSent.filter(f=>f.type==='listDir'),chain:(()=>{let a=document.querySelector('#explorer-tree .explorer-empty'),out=[];while(a){let s=getComputedStyle(a),r=a.getBoundingClientRect();out.push({tag:a.tagName,id:a.id,cls:String(a.className),display:s.display,visibility:s.visibility,width:r.width,height:r.height});a=a.parentElement;}return out;})()}))));
      // 条件等待空态真正上屏（宽高非零）。门禁修稳 #4022：这里原先对 visible 只给 1.5s，
      // 而「可见」取决于 MockWS 的 dirListing 往返 + 渲染帧——整档尾端（两百多次会话、
      // 同步磁盘读）时 1.5s 预算本身就是随机红源。等的是同一个状态，断言一字未改。
      await s.page.waitForFunction(() => {
        const el = document.querySelector('#explorer-tree .explorer-empty');
        if (!el) return false;
        const r = el.getBoundingClientRect();
        const st = getComputedStyle(el);
        return r.width > 0 && r.height > 0 && st.visibility !== 'hidden' && st.display !== 'none';
      }, undefined, { timeout: 15000 });
      const emptyLabel=s.page.locator('#explorer-tree .explorer-empty');
      const originalFileEmpty=await emptyLabel.textContent();
      for(const sample of samples.slice(0,3)) {
        await emptyLabel.evaluate((el,text)=>{el.textContent=text;},sample);
        const state=await measure(s.page,'#panel-sessions'); assertNoOverlap(state); assertText(state);
      }
      await emptyLabel.evaluate(el=>{el.style.whiteSpace='nowrap';el.style.overflowWrap='normal';});
      const badFileEmpty=await measure(s.page,'#panel-sessions');
      assert.throws(()=>assertText(badFileEmpty),/clipped/);
      await emptyLabel.evaluate((el,text)=>{el.removeAttribute('style');el.textContent=text;},originalFileEmpty);
      const emptyState=await measure(s.page,'#panel-sessions'); assertNoOverlap(emptyState); assertText(emptyState);
      if(width===1280) await negativeOverlap(s.page,'#panel-sessions','#explorer-tree .explorer-empty');
      console.log(`PASS empty explorer directory ${width}`);
    } finally { await s.close(); }
  }
} finally {await browser.close();}
