import { test, expect, devices } from '@playwright/test';
import { createSession } from '../scripts/lib/visual-harness.mjs';

const out = process.env.OVERFLOW_CONTROL_SHOTS;
const long = 'averylongunbrokenword'.repeat(30);
async function inside(locator, page) {
  await expect(locator).toBeVisible();
  const box = await locator.boundingBox();
  expect(box.x).toBeGreaterThanOrEqual(0);
  expect(box.x + box.width).toBeLessThanOrEqual(391);
  expect(box.y).toBeGreaterThanOrEqual(0);
  expect(box.y + box.height).toBeLessThanOrEqual(845);
}
test('mobile chat controls remain accessible', async ({ browser }) => {
  const s = await createSession(browser, { width:390, height:844, isMobile:true, hasTouch:true, userAgent:devices['iPhone 13'].userAgent, colorScheme:'light' });
  try {
    await s.page.addInitScript(() => { Object.defineProperty(navigator, 'clipboard', { value: { writeText: async text => { window.__copied = text; } } }); });
    await s.boot({ messages:[{ type:'ai', text:'```text\n' + long + '\n```', timestamp:1795673700000 }] });
    const page = s.page;
    const footer = page.locator('#chat .row.ai .duration-badge').last();
    await inside(footer,page);
    if (out) await page.screenshot({ path:`${out}/control-footer.png` });
    const copy = footer.locator('.msg-copy:not(.msg-quote-btn)');
    await inside(copy,page);
    await copy.click();
    await expect.poll(() => page.evaluate(() => window.__copied)).toContain(long);
    const code = page.locator('#chat .code-copy-btn').first();
    await inside(code,page);
    expect(Number(await code.evaluate(el => getComputedStyle(el).opacity))).toBeGreaterThan(0);
    if (out) await page.screenshot({ path:`${out}/control-code-copy.png` });
    await code.click();
    await expect.poll(() => page.evaluate(() => window.__copied)).toContain(long);
  } finally { await s.close(); }
});
test('mobile Mermaid viewer opens and closes', async ({ browser }) => {
  const s = await createSession(browser, { width:390,height:844,isMobile:true,hasTouch:true,userAgent:devices['iPhone 13'].userAgent,colorScheme:'light' });
  try {
    await s.boot({ messages:[{ type:'ai', text:'```mermaid\ngraph LR\nA[First long label] --> B[Second long label] --> C[Third long label]\n```' }] });
    const page=s.page;
    const svg=page.locator('#chat .nf-mermaid[data-mermaid-state="done"] svg');
    await expect(svg).toBeVisible({ timeout:15000 });
    await svg.click();
    const lightbox=page.locator('.nf-lightbox');
    await inside(lightbox,page);
    const close=page.locator('.nf-lightbox-close');
    await inside(close,page);
    const canvas = page.locator('.nf-lightbox-canvas');
    await expect(canvas).toBeVisible();
    const figure = canvas.locator('svg');
    const geometry = await figure.evaluate(el => { const a=el.getBoundingClientRect(), b=el.closest('.nf-lightbox-stage').getBoundingClientRect(); return { left:a.left-b.left, right:b.right-a.right, top:a.top-b.top, bottom:b.bottom-a.bottom }; });
    for (const gap of Object.values(geometry)) expect(gap).toBeGreaterThanOrEqual(-1);
    if (out) await page.screenshot({ path:`${out}/control-mermaid-lightbox.png` });
    const stage = page.locator('.nf-lightbox-stage');
    const box = await stage.boundingBox();
    const before = await canvas.evaluate(el => el.style.transform);
    await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
    await page.mouse.down();
    await page.mouse.move(box.x + box.width / 2 + 70, box.y + box.height / 2 + 30, { steps: 4 });
    await page.mouse.up();
    expect(await canvas.evaluate(el => el.style.transform)).not.toBe(before);
    await close.click();
    await expect(lightbox).toBeHidden();
  } finally { await s.close(); }
});
