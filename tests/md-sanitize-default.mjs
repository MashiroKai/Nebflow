import { chromium } from 'playwright';
import { readFile } from 'node:fs/promises';
import path from 'node:path';
import assert from 'node:assert/strict';

const web = path.resolve('src/main/resources/web');
const browser = await chromium.launch({headless: true});
try {
  const page = await browser.newPage();
  await page.route('http://md.test/**', async route => {
    const url = new URL(route.request().url());
    if (url.pathname === '/') return route.fulfill({contentType:'text/html',body:'<script src="/vendor/marked.min.js"></script>'});
    const file = path.resolve(web, '.' + decodeURIComponent(url.pathname));
    if (!file.startsWith(web + path.sep)) return route.fulfill({status:403});
    try { return await route.fulfill({body:await readFile(file),contentType:'text/javascript'}); }
    catch { return route.fulfill({status:404}); }
  });
  await page.goto('http://md.test/');
  const results = await page.evaluate(async () => {
    const {renderMarkdownWithMath} = await import('/js/utils.js');
    const cases = [
      '<script>window.BAD=1</script>', '<img src=x OnErRoR="window.BAD=1">',
      '<svg onload="window.BAD=1"></svg>', '<a href="JaVaScRiPt:alert(1)">x</a>',
      '<a href="&#106;avascript:alert(1)">x</a>', '<a href=" \n javascript:alert(1)">x</a>',
      '<iframe src="https://example.com"></iframe>', '<object data="https://example.com"></object>',
      '<embed src="https://example.com">', '<a href="data:text/html,hi">x</a>'
    ];
    return cases.map(input => {
      const template = document.createElement('template');
      template.innerHTML = renderMarkdownWithMath(input);
      const all = [...template.content.querySelectorAll('*')];
      const unsafe = all.some(el => ['SCRIPT','IFRAME','OBJECT','EMBED'].includes(el.tagName) || [...el.attributes].some(a => a.name.toLowerCase().startsWith('on') || (['href','src','data'].includes(a.name) && /^(?:javascript:|data:text\/html)/i.test(a.value.replace(/[\u0000-\u0020]/g,'')))));
      return {input, unsafe};
    });
  });
  for (const r of results) console.log(r.unsafe ? 'FAIL' : 'PASS',r.input);
  console.log(`RESULT ${results.filter(x=>!x.unsafe).length}/${results.length}`);
  assert.equal(results.filter(x=>x.unsafe).length,0);
  const style = await page.evaluate(async () => {
    const {renderMarkdownWithMath} = await import('/js/utils.js');
    const box = document.createElement('div');
    box.innerHTML = renderMarkdownWithMath('<span style="color:#d93025;position:fixed;background:url(https://evil.test/x);font-weight:bold">x</span>');
    return box.querySelector('span')?.getAttribute('style');
  });
  assert(style?.includes('color:') && style.includes('font-weight:') && !style.includes('position') && !style.includes('url('));
  console.log('PASS span style allowlist');
  const copied = await page.evaluate(async () => {
    const {renderMarkdownWithMath} = await import('/js/utils.js');
    let value = '';
    Object.defineProperty(navigator, 'clipboard', {configurable:true,value:{writeText: async text => { value = text; }}});
    const box = document.createElement('div');
    box.innerHTML = renderMarkdownWithMath('```js\nconst x = 1;\n```');
    document.body.appendChild(box);
    box.querySelector('.code-copy-btn').click();
    await Promise.resolve();
    return {value, inline: box.querySelector('.code-copy-btn').hasAttribute('onclick')};
  });
  assert.deepEqual(copied, {value:'const x = 1;\n',inline:false});
  console.log('PASS delegated code copy');
} finally { await browser.close(); }
