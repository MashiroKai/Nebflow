import { chromium } from 'playwright';
import { readFile } from 'node:fs/promises';
import path from 'node:path';
import assert from 'node:assert/strict';
const web = path.resolve('src/main/resources/web');
const browser = await chromium.launch({headless:true});
try {
  const page = await browser.newPage();
  await page.route('http://md.test/**', async route => {
    const u = new URL(route.request().url());
    if (u.pathname === '/') return route.fulfill({contentType:'text/html',body:'<script src="/vendor/marked.min.js"></script>'});
    const file = path.resolve(web,'.'+decodeURIComponent(u.pathname));
    if (!file.startsWith(web+path.sep)) return route.fulfill({status:403});
    try { return await route.fulfill({body:await readFile(file),contentType:'text/javascript'}); }
    catch { return route.fulfill({status:404}); }
  });
  await page.goto('http://md.test/');
  const result = await page.evaluate(async () => {
    const {renderMarkdownWithMath} = await import('/js/utils.js');
    const box = document.createElement('div');
    const cjk = document.createElement('div'); cjk.innerHTML = renderMarkdownWithMath('**结论：**正文');
    if (!cjk.querySelector('strong') || cjk.textContent.includes('**')) throw new Error('CJK emphasis regression');
    box.innerHTML = renderMarkdownWithMath('**粗体**\n\n<span style="color:#d93025">强调</span>\n\n<details><summary>摘要</summary>内容</details>\n\n| a | b |\n|---|---|\n| 1 | 2 |\n\n```js\nconst x = 1;\n```');
    return {bold:box.querySelector('strong')?.textContent, color:box.querySelector('span[style]')?.style.color, details:box.querySelector('details summary')?.textContent, table:box.querySelectorAll('table td').length, code:box.querySelector('pre code')?.textContent};
  });
  assert.deepEqual(result,{bold:'粗体',color:'rgb(217, 48, 37)',details:'摘要',table:2,code:'const x = 1;\n'});
  console.log('PASS 5 functional assertions');
} finally { await browser.close(); }
