import assert from 'node:assert/strict';
import { createSession, loadPlaywright } from '../scripts/lib/visual-harness.mjs';
const expected = {
 light: {background:'rgb(255, 255, 255)',border:'rgb(228, 228, 231)',radius:'10px',shadow:'rgba(0, 0, 0, 0.12) 0px 8px 24px 0px',color:'rgb(24, 24, 27)',selected:'rgb(244, 244, 245)'},
 dark: {background:'rgb(22, 24, 28)',border:'rgb(44, 48, 56)',radius:'10px',shadow:'rgba(0, 0, 0, 0.12) 0px 8px 24px 0px',color:'rgb(244, 244, 245)',selected:'rgb(31, 34, 40)'}
};
const expectedFocusColor = { light: 'rgb(24, 24, 27)', dark: 'rgb(244, 244, 245)' };
const { mod } = loadPlaywright();
const browser = await mod.chromium.launch({ headless: true });
try {
 for (const theme of ['light', 'dark']) {
  const s = await createSession(browser, { width:1280, height:844, colorScheme:theme, baseURL:'https://stand.test/', apiStubs:{
   '/api/canvas-writer':{body:{role:'writer',epoch:1}},
   '/api/canvas-tabs':{body:{v:2,tabs:[]}},
   '/api/projects':{body:{projects:[{name:'Example',workspace:'/example/workspace',description:'Project workspace'}]}},
   '/api/project-open-apps':{body:{apps:[{id:'editor',label:'Editor',icon:'/favicon-32.png'}]}},
   '/api/projects/Example/open-in-app':{body:{ok:true}}
  }});
  await s.boot(); const {page}=s;
  // 2026-11-18 作者令：控制台多开只做检测，卡片与「取回控制权」状态机退役。
  // 旧读口 `.canvas-writer-controls [role=status]`（值 'Canvas：可写'）随状态机一并
  // 删除 —— 这里改钉**新语义**：不再有任何接管/让出卡片或取回控制权入口。
  await page.waitForSelector('#activity-bar', { state: 'attached' });
  assert.equal(await page.locator('#takeover-box').isVisible(), false, 'console takeover card hidden on boot');
  assert.equal(await page.locator('.canvas-writer-controls').count(), 0, 'the retired writer-status control must not come back');
  assert.equal(await page.getByText('取回控制权').count(), 0, 'no retake affordance');
  await page.evaluate(async theme=>{document.documentElement.dataset.theme=theme; (await import('/js/projectTab.js')).openProjectsTab();},theme);
  const button=page.locator('.project-card [data-open-menu]').first(); await button.waitFor({state:'visible'});
  for(let i=0;i<20;i++) {
   await button.click(); const menu=page.locator('.project-open-menu'); await menu.waitFor({state:'visible'});
   const items=menu.locator('button'); const selected=items.first(); const other=items.nth(1);
   const geometry=await page.evaluate(()=>{const a=document.querySelector('.project-open-caret').getBoundingClientRect(),b=document.querySelector('.project-open-menu').getBoundingClientRect();return {ar:a.right,ab:a.bottom,br:b.right,bt:b.top};});
   assert.ok(Math.abs(geometry.ar-geometry.br)<1 && Math.abs(geometry.bt-geometry.ab-4)<1, JSON.stringify(geometry));
   const styles=await menu.evaluate(el=>{const c=getComputedStyle(el),s=getComputedStyle(el.querySelector('button')); return {background:c.backgroundColor,border:c.borderColor,radius:c.borderRadius,shadow:c.boxShadow,color:s.color,selected:s.backgroundColor};});
   if(i===0) console.log('RECORDED',theme,JSON.stringify(styles));
   assert.deepEqual(styles,expected[theme],`${theme} computed menu styles`);
   await other.hover(); const hover=await other.evaluate(el=>getComputedStyle(el).backgroundColor); assert.equal(hover,expected[theme].selected,`${theme} hover color`);
   await page.keyboard.press('ArrowDown'); const outline=await other.evaluate(el=>({style:getComputedStyle(el).outlineStyle,width:getComputedStyle(el).outlineWidth,color:getComputedStyle(el).outlineColor})); assert.deepEqual(outline,{style:'solid',width:'2px',color:expectedFocusColor[theme]});
   await page.keyboard.press('Escape'); assert.equal(await menu.count(),0); assert.ok(await button.evaluate(el=>document.activeElement===el));
   await button.click(); await menu.waitFor({state:'visible'}); await page.mouse.click(2,2); await menu.waitFor({state:'detached'});
   await button.click(); await menu.locator('button').nth(1).click(); await page.waitForFunction(() => document.querySelector('.project-card .project-open-primary-label')?.textContent === 'Editor');
   await button.click(); assert.equal(await menu.locator('button').nth(1).getAttribute('aria-checked'),'true'); await page.keyboard.press('Escape');
   // Restore the baseline selected state for the next iteration.
   await button.click(); await menu.locator('button').first().click();
  }
  console.log(`PASS real project dropdown ${theme}: 20 iterations`); await s.close();
 }
} finally {await browser.close();}
