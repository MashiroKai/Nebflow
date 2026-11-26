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
    if (u.pathname === '/') return route.fulfill({contentType:'text/html',body:'<script src="/vendor/marked.min.js"></script><script src="/vendor/katex.min.js"></script>'});
    const file = path.resolve(web,'.'+decodeURIComponent(u.pathname));
    if (!file.startsWith(web+path.sep)) return route.fulfill({status:403});
    try { return await route.fulfill({body:await readFile(file),contentType:'text/javascript'}); } catch { return route.fulfill({status:404}); }
  });
  await page.goto('http://md.test/');
  const results = await page.evaluate(async () => {
    const {renderMarkdownWithMath} = await import('/js/utils.js');
    const {sanitizeMarkdownHtml} = await import('/js/mdSanitize.js');
    const formulas = ['\\frac{a}{b}','\\sqrt{x}','\\begin{matrix}a&b\\\\c&d\\end{matrix}','x_1^2','\\overset{a}{b}','\\rule{1em}{2em}'];
    return formulas.map(formula => {
      const expected = document.createElement('div'); expected.innerHTML = katex.renderToString(formula,{displayMode:false,throwOnError:false,strict:'ignore',trust:false});
      const actual = document.createElement('div'); actual.innerHTML = sanitizeMarkdownHtml(renderMarkdownWithMath('$'+formula+'$'));
      const node = actual.querySelector('.katex'); node?.removeAttribute('data-ktx');
      return {formula,expected:expected.innerHTML,actual:node?.outerHTML};
    });
  });
  for(const r of results) { console.log(r.expected===r.actual?'PASS':'FAIL',r.formula); assert.equal(r.actual,r.expected); }
} finally { await browser.close(); }
