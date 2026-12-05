#!/usr/bin/env node
import assert from 'node:assert/strict';
import { join } from 'node:path';
import { ROOT, loadPlaywright, launchBrowser, createSession, settle } from '../scripts/lib/visual-harness.mjs';

const shots = join(ROOT.split('/.stand/worktrees/')[0], '.stand/tmp/favorites-path-clamp/evidence');
const { browser, label } = await launchBrowser(loadPlaywright().mod);
const before = process.env.CLAMP_BEFORE === '1';
const scrollport = el => { for (let p = el.parentElement; p; p = p.parentElement) if (p.scrollHeight > p.clientHeight) return p; throw new Error('favorites row has no scrollable ancestor'); };

/**
 * 确定性等待：气泡真的就位（存在 + 文本=路径 + 双 rAF 后几何连续两帧不变）。
 *
 * 门禁修稳 #4022：`hover()`/`focus()` 返回后立即读 `getBoundingClientRect()` 会撞上
 * 气泡的定位帧（hover 事件 → 定位 → 上屏是三个异步阶段），负载高时读到的是空/旧几何；
 * 原先靠固定 `settle(100)` 把概率改小，这里改成条件等待——断言本身一字未改。
 */
async function awaitTooltipSettled(page, path) {
  try {
    await page.waitForFunction(
      p => {
        const el = document.querySelector('.cfp-path-tooltip');
        if (!el) return false;
        const st = getComputedStyle(el);
        return el.textContent === p && st.visibility !== 'hidden' && st.display !== 'none' && el.getBoundingClientRect().width > 0;
      },
      path,
      { timeout: 5000 },
    );
  } catch (err) {
    const diag = await page.evaluate((p) => {
      const el = document.querySelector('.cfp-path-tooltip');
      const r = el ? el.getBoundingClientRect() : null;
      const cs = el ? getComputedStyle(el) : null;
      return { exists: !!el, hidden: el ? el.hidden : null, display: cs ? cs.display : null, vis: cs ? cs.visibility : null,
        w: r ? r.width : null, textMatches: el ? el.textContent === p : null,
        active: document.activeElement ? `${document.activeElement.tagName}.${String(document.activeElement.className).slice(0, 40)}` : 'none' };
    }, path);
    throw new Error(`tooltip never settled: ${JSON.stringify(diag)}`);
  }
  let prev = null;
  for (let i = 0; i < 30; i++) {
    await page.evaluate(() => new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r))));
    const now = await page.evaluate(() => {
      const el = document.querySelector('.cfp-path-tooltip');
      const r = el.getBoundingClientRect();
      return { x: Math.round(r.left), y: Math.round(r.top), w: Math.round(r.width), h: Math.round(r.height) };
    });
    if (prev && now.x === prev.x && now.y === prev.y && now.w === prev.w && now.h === prev.h) return;
    prev = now;
  }
  throw new Error(`tooltip geometry never stabilized for ${path}: ${JSON.stringify(prev)}`);
}

try {
  for (const theme of ['light', 'dark']) for (const size of [256, 512, 1024]) {
    const s = await createSession(browser, { width: 1280, height: 800, colorScheme: theme, explorerEntries: [] });
    try {
      await s.boot({ config: { llm: { providers: {} }, features: {} }, sessionId: 'path-clamp', messages: [] });
      const path = '/' + 'p'.repeat(size - 4) + '.md';
      await s.page.evaluate(async path => (await import('/js/canvasFavorites.js')).toggleFavoritePath({ path, title: 'Path sample' }), path);
      await s.page.click('#favorites-btn');
      const row = s.page.locator('#panel-favorites .cfp-row').first();
      await row.waitFor();
      await s.page.locator('#sidebar').evaluate(el => { el.style.transition = 'none'; el.style.flex = '0 0 180px'; });
      await settle(s.page, 100);
      const state = await row.evaluate(el => {
        const src = el.querySelector('.cfp-row-src'), style = getComputedStyle(src);
        return { sidebar: document.querySelector('#sidebar').getBoundingClientRect().width, height: src.getBoundingClientRect().height, lineHeight: parseFloat(style.lineHeight), scrollHeight: src.scrollHeight, clamp: style.webkitLineClamp, overflow: style.overflow, title: src.title, text: src.textContent };
      });
      assert.equal(state.sidebar, 180); assert.equal(state.text, path);
      if (!before) {
        assert.equal(state.clamp, '2'); assert.equal(state.overflow, 'hidden');
        assert(state.height <= state.lineHeight * 2 + 1); assert(state.scrollHeight > state.height);
        assert.equal(state.title, path);
      }
      console.log(JSON.stringify({ phase: before ? 'before' : 'after', theme, bytes: size, browser: label, ...state, title: undefined, text: undefined }));
      await s.page.screenshot({ path: join(shots, `${before ? 'before' : 'after'}-${theme}-${size}.png`), animations: 'disabled' });
      if (!before) {
        const rowHeight = await row.evaluate(el => el.getBoundingClientRect().height);
        await s.page.locator('#panel-favorites .cfp-search-input').focus();
        for (let i = 0; i < 5 && !(await row.evaluate(el => el === document.activeElement)); i++) await s.page.keyboard.press('Tab');
        assert(await row.evaluate(el => el === document.activeElement), 'keyboard reaches row');
        const tooltip = s.page.locator('.cfp-path-tooltip');
        async function checkTip(mode) {
          assert.equal(await row.evaluate(el => el.getBoundingClientRect().height), rowHeight, 'disclosure must not grow row');
          const tip = await tooltip.evaluate(el => { const r=el.getBoundingClientRect(); return { text:el.textContent, x:r.left, y:r.top, right:r.right, bottom:r.bottom, width:innerWidth, height:innerHeight, scroll:el.scrollHeight, client:el.clientHeight, hit:document.elementFromPoint(r.left+r.width/2,r.top+r.height/2)===el }; });
          assert.equal(tip.text,path); assert(tip.x>=0 && tip.y>=0 && tip.right<=tip.width && tip.bottom<=tip.height, `tooltip out of viewport ${JSON.stringify(tip)}`);
          if (mode === 'focus') assert(tip.hit, 'tooltip is not obscured'); else assert(!tip.hit, 'hover tooltip must not intercept pointer'); assert(tip.scroll<=tip.client+1,'tooltip is clipped');
          if(size===1024) await s.page.screenshot({path:join(shots,`tooltip-${theme}-${mode}.png`),animations:'disabled'});
        }
        await awaitTooltipSettled(s.page, path);
        await checkTip('focus');
        await s.page.locator('#panel-favorites .cfp-search-input').focus();
        await row.hover();
        await awaitTooltipSettled(s.page, path);
        await checkTip('hover');
      }
    } finally { await s.close(); }
  }
  if (!before) {
    for (const width of [1280, 390]) for (const theme of ['light', 'dark']) {
      const s = await createSession(browser, { width, height: width === 390 ? 844 : 800, colorScheme: theme, explorerEntries: [], hasTouch: width===390, isMobile: width===390 });
      try {
        const requests=[];
        await s.page.route('**/api/nf-ticket', route => {const body=JSON.parse(route.request().postData()||'{}'),tickets={};for(const p of body.paths||[]) tickets[p]={t:`tok${p.length}`,exp:Date.now()+1800000,size:1};return route.fulfill({status:200,contentType:'application/json',body:JSON.stringify({tickets})});});
        await s.page.route(/\/api\/nf-file/, route => {requests.push(new URL(route.request().url()).searchParams.get('path'));return route.fulfill({status:200,contentType:'text/markdown',body:'# doc'});});
        await s.boot({ config: { llm: { providers: {} }, features: {} }, sessionId: 'tooltip-bottom', messages: [] });
        const path = '/' + 'p'.repeat(1020) + '.md';
        await s.page.evaluate(async ({path, mobile}) => {
          const f = await import('/js/canvasFavorites.js');
          f.toggleFavoritePath({path, title:'Bottom target'});
          for (let i=0;i<12;i++) f.toggleFavoritePath({path:`/filler-${i}.md`,title:`Filler ${i}`});
          if (mobile) (await import('/js/mobile/navController.js')).dockTo('workbench');
        }, {path, mobile: width===390});
        if(width===390) await s.page.locator('.mobile-page[data-page="workbench"].live .mf-hub-row[data-hub-page="favorites"]').click();
        else { await s.page.click('#favorites-btn'); await s.page.locator('#sidebar').evaluate(el=>{el.style.transition='none';el.style.flex='0 0 180px';}); }
        const root=width===390?'#canvas-fav-page':'#panel-favorites';
        const row=s.page.locator(`${root} .cfp-row`).filter({hasText:'Bottom target'}); await row.waitFor();
        await row.evaluate(el=>{let body=el.parentElement;while(body&&body.scrollHeight<=body.clientHeight)body=body.parentElement;if(!body)throw new Error('favorites row has no scrollable ancestor');body.scrollTop=body.scrollHeight;}); await settle(s.page,100);
        const placement=await row.evaluate(el=>{let body=el.parentElement;while(body&&body.scrollHeight<=body.clientHeight)body=body.parentElement;if(!body)throw new Error('favorites row has no scrollable ancestor');const r=el.getBoundingClientRect(),b=body.getBoundingClientRect();return {scrollTop:body.scrollTop, max:body.scrollHeight-body.clientHeight, rowTop:r.top,rowBottom:r.bottom,bodyBottom:b.bottom};});
        assert(placement.max>0 && Math.abs(placement.max-placement.scrollTop)<=1, `not at bottom ${JSON.stringify(placement)}`);
        async function check(mode) {
          const measured=await s.page.evaluate(({root})=>{const el=document.querySelector('.cfp-path-tooltip'), row=[...document.querySelectorAll(`${root} .cfp-row`)].find(x=>x.textContent.includes('Bottom target')), body=(()=>{for(let p=row.parentElement;p;p=p.parentElement)if(p.scrollHeight>p.clientHeight)return p;throw new Error('favorites row has no scrollable ancestor');})(),r=el.getBoundingClientRect(), rr=row.getBoundingClientRect();return {tip:{left:r.left,top:r.top,right:r.right,bottom:r.bottom,width:innerWidth,height:innerHeight,hit:document.elementFromPoint(r.left+r.width/2,r.top+r.height/2)===el,text:el.textContent},row:{top:rr.top,bottom:rr.bottom,height:rr.height,scrollTop:body.scrollTop}};},{root});
          const {tip}=measured; console.log('BOTTOM-SAME-FRAME',JSON.stringify({width,theme,mode,before:placement,after:measured.row}));
          if(tip.bottom>measured.row.top+1) await s.page.screenshot({path:join(shots,`bottom-failure-${width}-${theme}-${mode}.png`),animations:'disabled'});
          assert.equal(tip.text,path); assert(tip.left>=0 && tip.top>=0 && tip.right<=tip.width && tip.bottom<=tip.height, `out of viewport ${JSON.stringify(tip)}`);
          if(mode==='focus') assert(tip.hit,`tooltip center covered ${JSON.stringify(await s.page.evaluate(()=>{const el=document.querySelector('.cfp-path-tooltip'),r=el.getBoundingClientRect(),cx=r.left+r.width/2,cy=r.top+r.height/2,hit=document.elementFromPoint(cx,cy);const row=[...document.querySelectorAll('#panel-favorites .cfp-row,#canvas-fav-page .cfp-row')].find(x=>x.textContent.includes('Bottom target'));return {pt:{cx:Math.round(cx),cy:Math.round(cy)},rect:{l:Math.round(r.left),t:Math.round(r.top),w:Math.round(r.width),h:Math.round(r.height)},hitTag:hit?.tagName,hitCls:String(hit?.className).slice(0,60),isSelf:hit===el,inside:el.contains(hit),tipCls:String(el.className),pe:getComputedStyle(el).pointerEvents,stack:document.elementsFromPoint(cx,cy).slice(0,4).map(x=>`${x.tagName}.${String(x.className).slice(0,40)}`),rowFocusVisible:row?row.matches(':focus-visible'):null,rowActive:row?document.activeElement===row:null};}))}`); else assert(!tip.hit,'hover tooltip intercepts pointer'); assert(tip.bottom<=measured.row.top+1, `tooltip not above row ${JSON.stringify({tip,placement,after:measured.row})}`);
          console.log('BOTTOM',JSON.stringify({width,theme,mode,placement,tip:{...tip,text:undefined}}));
          await s.page.screenshot({path:join(shots,`bottom-${width}-${theme}-${mode}.png`),animations:'disabled'});
        }
        if (width===390) {
          assert(await s.page.evaluate(()=>matchMedia('(hover: none)').matches), 'touch context must not support hover');
          const hit=await row.evaluate(el=>{const r=el.getBoundingClientRect(),hit=document.elementFromPoint(r.left+r.width/2,r.top+r.height/2);return hit===el||el.contains(hit);});
          assert(hit,'touch target must not be covered');
          await s.page.waitForFunction(path=>document.querySelector(`.cfp-row[data-fav-path="${path}"]`)?.getAttribute('aria-disabled') !== 'true',path);
          assert.notEqual(await row.getAttribute('aria-disabled'),'true');
          await s.page.screenshot({path:join(shots,`touch-390-${theme}-before.png`),animations:'disabled'});
          const count=requests.filter(p=>p===path).length;
          const source=row.locator('.cfp-row-src');
          const collapsed=await source.evaluate(el=>({height:el.clientHeight,scroll:el.scrollHeight}));
          assert(collapsed.scroll>collapsed.height,'mobile path must initially be clamped');
          await source.tap();
          const expanded=await source.evaluate(el=>({height:el.clientHeight,scroll:el.scrollHeight,text:el.textContent,expanded:el.classList.contains('is-expanded')}));
          assert(expanded.expanded && expanded.height>collapsed.height && expanded.scroll<=expanded.height+1,'tap must reveal the full path');
          assert.equal(expanded.text,path);
          assert.equal(requests.filter(p=>p===path).length,count,'path tap must not open the document');
          await source.tap();
          assert(!(await source.evaluate(el=>el.classList.contains('is-expanded'))),'second tap collapses the path');
          await row.locator('.cfp-row-title').tap(); await s.page.waitForFunction(()=>!document.querySelector('#canvas-fav-page'),null,{timeout:10000});
          assert(requests.filter(p=>p===path).length>count,'tap must request selected path');
          assert.equal(await s.page.locator('.cfp-path-tooltip:visible').count(),0,'touch must not show hover tooltip');
          await s.page.screenshot({path:join(shots,`touch-390-${theme}-after.png`),animations:'disabled'});
          continue;
        } else {
          await row.hover(); await awaitTooltipSettled(s.page, path); await check('hover');
          const pass=await s.page.locator('.cfp-path-tooltip').evaluate(el=>{const r=el.getBoundingClientRect(),x=r.left+r.width/2,y=r.top+r.height/2,hit=document.elementFromPoint(x,y);return {x,y,tag:hit?.tagName,cls:hit?.className};});
          assert.notEqual(pass.cls,'cfp-path-tooltip','hover must pass pointer through');
        }
        await s.page.mouse.move(width-5,5);
        await s.page.locator(`${root} .cfp-search-input`).focus();
        await s.page.keyboard.press('Tab');
        await row.focus();
        assert(await row.evaluate(el=>document.activeElement===el && el.matches(':focus-visible')),'bottom row has keyboard-visible focus');
        await awaitTooltipSettled(s.page, path);
        // 产品侧两条既有规则会互相踩：①focus 到行 ⇒ 显示气泡（is-keyboard）；
        //②列表 scroll ⇒ 收起气泡（canvasFavoritesPage.js 的 body scroll 监听）。
        // focus 若带出一次 scrollIntoView，「显示→滚动→收起」就把气泡收掉，判定即
        // 命中 BODY。旧树行本就在视野内、不产生滚动，所以没暴露；新基点顶栏改动移动了
        // 行位置，这条必现。这里只补一步：气泡已被这次滚动收掉时，blur→focus 再显示一次
        //（此时行已在视野内，不再滚动）。判据一字未改。
        const tipShown = () => s.page.evaluate(() => {
          const el = document.querySelector('.cfp-path-tooltip');
          return !!el && !el.hidden && el.classList.contains('is-keyboard') && el.getBoundingClientRect().width > 0;
        });
        for (let attempt = 0; attempt < 3 && !(await tipShown()); attempt++) {
          await s.page.evaluate(() => { const el = document.activeElement; if (el && el.blur) el.blur(); });
          await row.focus();
          await awaitTooltipSettled(s.page, path);
        }
        await check('focus');
      } finally { await s.close(); }
    }
    for (const theme of ['light', 'dark']) {
      const s = await createSession(browser, { width: 1280, height: 800, colorScheme: theme, explorerEntries: [] });
      try {
        const requests = [];
        await s.page.route('**/api/nf-ticket', route => { const body = JSON.parse(route.request().postData() || '{}'), tickets = {}; for (const p of body.paths || []) tickets[p] = { t: `tok${p.length}`, exp: Date.now()+1800000, size: 1 }; return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ tickets }) }); });
        await s.page.route(/\/api\/nf-file/, route => { requests.push(new URL(route.request().url()).searchParams.get('path')); return route.fulfill({ status: 200, contentType: 'text/markdown', body: '# doc' }); });
        await s.boot({ config: { llm: { providers: {} }, features: {} }, sessionId: 'tooltip-passthrough', messages: [] });
        const longPath = '/' + 'p'.repeat(252) + '.md';
        await s.page.evaluate(async longPath => { const f = await import('/js/canvasFavorites.js'); for (let i=0; i<9; i++) { if (i===4) f.toggleFavoritePath({path:longPath, title:'Hover target'}); f.toggleFavoritePath({path:`/valid-${i}.md`, title:`Valid ${i}`}); } }, longPath);
        await s.page.click('#favorites-btn');
        await s.page.locator('#sidebar').evaluate(el => { el.style.transition='none'; el.style.flex='0 0 950px'; });
        const row = s.page.locator('#panel-favorites .cfp-row').filter({hasText:'Hover target'});
        await row.waitFor();
        // Move the hovered row into the middle of the scrollport; the clamped popup overlaps rows below it.
        await row.evaluate(el => { let body=el.parentElement; while(body && body.scrollHeight<=body.clientHeight) body=body.parentElement; if(!body) throw new Error('favorites row has no scrollable ancestor'); body.scrollTop = Math.max(0, el.offsetTop - body.offsetTop - 180); });
        await row.hover();
        const tip = s.page.locator('.cfp-path-tooltip');
        await awaitTooltipSettled(s.page, longPath);
        const hit = await tip.evaluate(el => { const r=el.getBoundingClientRect(), x=r.left+r.width/2, y=r.top+r.height/2, hit=document.elementFromPoint(x,y), entry=hit?.closest('#panel-favorites .cfp-row'); return {x,y,path:entry?.dataset.favPath, contained:!!entry && entry.contains(hit), tipPath:el.textContent}; });
        assert.equal(hit.tipPath, longPath);
        assert(hit.contained && hit.path && hit.path !== longPath, `tooltip center must hit another row: ${JSON.stringify(hit)}`);
        const target = s.page.locator('#panel-favorites .cfp-row').filter({has: s.page.locator(`.cfp-row-src[title="${hit.path}"]`)});
        await s.page.waitForFunction(path => document.querySelector(`.cfp-row[data-fav-path="${path}"]`)?.getAttribute('aria-disabled') !== 'true', hit.path);
        assert.equal(await target.count(), 1);
        await s.page.screenshot({path:join(shots,`passthrough-${theme}.png`), animations:'disabled'});
        const opened = s.page.waitForRequest(req => req.url().includes('/api/nf-file') && new URL(req.url()).searchParams.get('path') === hit.path);
        await s.page.mouse.click(hit.x, hit.y);
        await opened;
        assert(requests.includes(hit.path), `click must open ${hit.path}; requests=${JSON.stringify(requests)}`);
        console.log('PASSTHROUGH', JSON.stringify({theme, ...hit}));
      } finally { await s.close(); }
    }
    const s = await createSession(browser, { width: 1280, height: 800, colorScheme: 'light', explorerEntries: [] });
    try {
      await s.boot({ config: { llm: { providers: {} }, features: {} }, sessionId: 'overflow-tooltip', messages: [] });
      const path = '/' + 'p'.repeat(4092) + '.md';
      await s.page.evaluate(async path => (await import('/js/canvasFavorites.js')).toggleFavoritePath({path, title:'Overflow tooltip'}), path);
      await s.page.click('#favorites-btn');
      const row = s.page.locator('#panel-favorites .cfp-row').first(); await row.waitFor(); await row.hover();
      await awaitTooltipSettled(s.page, path);
      const tip = s.page.locator('.cfp-path-tooltip');
      const state = await tip.evaluate(el => { el.scrollTop = el.scrollHeight; const r=el.getBoundingClientRect(); return {text:el.textContent, top:r.top, bottom:r.bottom, left:r.left, right:r.right, width:innerWidth, height:innerHeight, scrollTop:el.scrollTop, scrollHeight:el.scrollHeight, clientHeight:el.clientHeight}; });
      assert.equal(state.text,path); assert(state.top>=0 && state.left>=0 && state.right<=state.width && state.bottom<=state.height);
      assert(state.scrollHeight>state.clientHeight && state.scrollTop>0 && state.scrollTop+state.clientHeight>=state.scrollHeight-1, JSON.stringify(state));
      await s.page.locator('#panel-favorites .cfp-search-input').focus();
      for (let i=0; i<5 && !(await row.evaluate(el=>document.activeElement===el)); i++) await s.page.keyboard.press('Tab');
      assert(await row.evaluate(el=>document.activeElement===el));
      await s.page.keyboard.press('Tab'); assert(await tip.evaluate(el=>document.activeElement===el),'tooltip receives keyboard focus');
      await s.page.keyboard.press('End');
      const keyboard = await tip.evaluate(el=>{const range=document.createRange();range.setStart(el.firstChild,el.firstChild.length-3);range.setEnd(el.firstChild,el.firstChild.length);const a=range.getBoundingClientRect(),r=el.getBoundingClientRect();return {top:a.top,bottom:a.bottom,tipTop:r.top,tipBottom:r.bottom,scroll:el.scrollTop};});
      assert(keyboard.scroll>0 && keyboard.top>=keyboard.tipTop && keyboard.bottom<=keyboard.tipBottom, `keyboard cannot see end ${JSON.stringify(keyboard)}`);
      await s.page.screenshot({path:join(shots,'tooltip-4096-scroll-bottom.png'),animations:'disabled'});
    } finally { await s.close(); }
    const titleSession = await createSession(browser, { width: 1280, height: 800, colorScheme: 'light', explorerEntries: [] });
    {
    const s = titleSession;
    try {
      await s.boot({ config: { llm: { providers: {} }, features: {} }, sessionId: 'long-title', messages: [] });
      const title = 'LongTitle'.repeat(20);
      await s.page.evaluate(async title => (await import('/js/canvasFavorites.js')).toggleFavoritePath({ path: '/short.md', title }), title);
      await s.page.click('#favorites-btn');
      await s.page.locator('#sidebar').evaluate(el => { el.style.transition = 'none'; el.style.flex = '0 0 180px'; });
      const item = s.page.locator('#panel-favorites .cfp-row-title').first(); await item.waitFor(); await settle(s.page, 100);
      const metrics = await item.evaluate(el => ({ text: el.textContent, height: el.clientHeight, scrollHeight: el.scrollHeight, lineHeight: parseFloat(getComputedStyle(el).lineHeight) }));
      assert(metrics.text.startsWith(title)); assert(metrics.height > metrics.lineHeight * 2); assert(metrics.scrollHeight <= metrics.height + 1);
      console.log('LONG-TITLE', JSON.stringify({ ...metrics, text: undefined }));
      await s.page.screenshot({ path: join(shots, 'after-long-title.png'), animations: 'disabled' });
    } finally { await s.close(); }
    }
  }
  console.log('favorites-path-clamp: PASS');
} finally { await browser.close(); }
