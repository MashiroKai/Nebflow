import { test, expect } from '@playwright/test';
import { bootChat, historyFixture } from './_chat-face-harness.mjs';
import { mkdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

const out=process.env.MOBILE_AUDIT_EVIDENCE;
// footer-capsule-all 批（2026-12-01 22:22 作者令「灰色的框去掉，好丑」）：
// #chat 是滚动容器不是控件——容器聚焦环（原 .nf-chat-focus-frame 兄弟框，已连
// 元素带 CSS 删除；手机档直环同步豁免）不得再出现；焦点仍锚 #chat（焦点即模式），
// 输入条与 footer 按钮的键盘可达性与聚焦环保留。

test('desktop: sending and ] nav never paint a chat container ring; buttons stay ringed', async ({page}) => {
  await page.setViewportSize({width:1280,height:800});
  await bootChat(page,{history:historyFixture(40)});
  // 发送：焦点留输入框；无兄弟框元素、无 #chat 焦点
  await page.locator('#input').fill('No ring probe'); await page.locator('#input').press('Enter');
  await expect(page.locator('#input')).toBeFocused();
  await expect(page.locator('.nf-chat-focus-frame')).toHaveCount(0);
  expect(await page.locator('#chat').evaluate(el=>document.activeElement===el)).toBe(false);
  // ] 导航：焦点照旧锚 #chat（焦点即模式不变式），但容器 outline 为 none
  await page.locator('#input').blur();
  await page.keyboard.press(']');
  if (!(await page.locator('#chat').evaluate(el=>el===document.activeElement))) await page.keyboard.press(']');
  await expect(page.locator('#chat')).toBeFocused();
  await expect(page.locator('.nf-chat-focus-frame')).toHaveCount(0);
  // 容器无环判据 = outlineStyle none（width 是残留声明值，style none 即不画）
  expect(await page.locator('#chat').evaluate(el=>getComputedStyle(el).outlineStyle)).toBe('none');
  // Space 回 edit：焦点回输入框
  await page.keyboard.press('Space'); await expect(page.locator('#input')).toBeFocused();
  // Tab：输入条 footer 按钮全部可达且聚焦环仍在（outlineStyle solid）
  const reached=[];
  for (let i=0;i<12;i++){
    await page.keyboard.press('Tab');
    const cur=await page.evaluate(()=>{const ae=document.activeElement;const area=document.getElementById('input-area');
      if(!(ae instanceof HTMLElement&&area&&area.contains(ae))||ae.id==='input') return null;
      const s=getComputedStyle(ae);return {id:ae.id||ae.className, outline:`${s.outlineStyle}/${s.outlineWidth}`};});
    if(!cur) break; reached.push(cur);
  }
  expect(reached.length).toBeGreaterThan(0);
  for(const r of reached){ expect(r.outline.startsWith('solid/')).toBe(true); }
});

test('mobile: sending and ] nav never paint a chat container ring', async ({page})=>{
  await page.setViewportSize({width:375,height:812}); await bootChat(page,{history:historyFixture(20)});
  await page.locator('#input').fill('mobile guard'); await page.locator('#input').press('Enter');
  await expect(page.locator('#input')).toBeFocused();
  await expect(page.locator('.nf-chat-focus-frame')).toHaveCount(0);
  await page.locator('#input').blur(); await page.keyboard.press(']');
  if (!(await page.locator('#chat').evaluate(el=>el===document.activeElement))) await page.keyboard.press(']');
  await expect(page.locator('#chat')).toBeFocused();
  expect(await page.locator('#chat').evaluate(el=>getComputedStyle(el).outlineStyle)).toBe('none');
});

test('baseline and fixed fixture geometry evidence', async ({page})=>{
  const phase=process.env.FOCUS_PHASE; if(!phase) test.skip();
  const mobile=process.env.FOCUS_MOBILE==='1'; await page.setViewportSize(mobile?{width:375,height:812}:{width:1280,height:800});
  await bootChat(page,{history:historyFixture(40)}); await page.locator('#input').fill('Keyboard focus probe'); await page.locator('#input').press('Enter'); await expect(page.locator('#input')).toBeFocused();
  await page.locator('#input').blur(); await page.keyboard.press(']'); await expect(page.locator('#chat')).toBeFocused();
  const results={};
  for(const [name,f] of [['top',0],['bottom',1]]) {
    await page.locator('#chat').evaluate((el,x)=>{el.style.scrollBehavior='auto';el.scrollTop=(el.scrollHeight-el.clientHeight)*x},f); await page.waitForTimeout(400);
    results[name]=await page.evaluate(()=>{const rect=el=>{const r=el.getBoundingClientRect();return [r.x,r.y,r.width,r.height]};const rows=[...document.querySelectorAll('#chat .row')];return {rows:[rows[0],rows[Math.floor(rows.length/2)],rows[rows.length-1]].map(rect),chat:rect(document.querySelector('#chat')),header:rect(document.querySelector('#header')),input:rect(document.querySelector('#input-area'))}});
    if(out){mkdirSync(out,{recursive:true});await page.screenshot({path:join(out,`compare-${mobile?'mobile':'desktop'}-${phase}-${name}.png`),animations:'disabled'});}
  }
  if(out) writeFileSync(join(out,`compare-${mobile?'mobile':'desktop'}-${phase}.json`),JSON.stringify(results,null,2));
});
