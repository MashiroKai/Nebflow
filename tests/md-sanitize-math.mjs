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
      // Compare after the same serialize/parse round trip: MathML in token elements
      // (for example overset's nested <mi>) can be reparsed differently.
      const parsed = document.createElement('div'); parsed.innerHTML = expected.innerHTML;
      const actual = document.createElement('div'); actual.innerHTML = sanitizeMarkdownHtml(renderMarkdownWithMath('$'+formula+'$'));
      const node = actual.querySelector('.katex'); node?.removeAttribute('data-ktx');
      return {formula,expected:parsed.innerHTML,actual:node?.outerHTML};
    });
  });
  const failures = [];
  for(const r of results) { const ok = r.expected===r.actual; console.log(ok?'PASS':'FAIL',r.formula); if (!ok) failures.push(r); }
  assert.deepEqual(failures, []);
  const security = await page.evaluate(async () => {
    const {renderMarkdownWithMath} = await import('/js/utils.js');
    const box = document.createElement('div');
    box.innerHTML = renderMarkdownWithMath('<span class="katex" data-ktx="stale" style="position:fixed;color:red" onclick="alert(1)"><script>alert(1)</script><a href="javascript:alert(1)">x</a></span>');
    const s = box.querySelector('span');
    return {marker:s?.hasAttribute('data-ktx'),position:s?.style.position,handler:s?.hasAttribute('onclick'),script:!!box.querySelector('script'),href:box.querySelector('a')?.getAttribute('href')};
  });
  assert.deepEqual(security,{marker:false,position:'',handler:false,script:false,href:null});
  console.log('PASS fake marker and unsafe descendants');
  const oldKey = await page.evaluate(async () => { const {renderMarkdownWithMath} = await import('/js/utils.js'); const d=document.createElement('div'); d.innerHTML=renderMarkdownWithMath('$x$'); return d.querySelector('[data-ktx]').getAttribute('data-ktx'); });
  await page.reload();
  const other = page;
  const stale = await other.evaluate(async key => { const {renderMarkdownWithMath} = await import('/js/utils.js'); const d=document.createElement('div'); d.innerHTML=renderMarkdownWithMath(`<span data-ktx="${key}" style="position:fixed" onclick="alert(1)">x</span>`); const s=d.querySelector('span'); return {marker:s.hasAttribute('data-ktx'),position:s.style.position,handler:s.hasAttribute('onclick')}; }, oldKey);
  assert.deepEqual(stale,{marker:false,position:'',handler:false});
  console.log('PASS previous-page marker rejected');
  const config = await page.evaluate(async () => {
    const {renderMarkdownWithMath} = await import('/js/utils.js');
    const original = katex.renderToString; const observed = [];
    katex.renderToString = (tex, opts) => { observed.push({trust:opts.trust,strict:opts.strict}); return original(tex,opts); };
    const output = ['\\\\htmlClass{evil}{x}', '\\\\href{javascript:alert(1)}{x}', '\\\\includegraphics{https://example.test/x}'].map(tex => renderMarkdownWithMath('$'+tex+'$'));
    katex.renderToString = original;
    return {observed,output};
  });
  assert.equal(config.observed.length,3);
  assert(config.observed.every(x => x.trust === false && x.strict));
  assert(config.output.every(x => !x.includes('class="evil"') && !x.includes('href="javascript:') && !x.includes('<img')));
  console.log('PASS KaTeX trust false and strict configuration');
  const copy = await page.evaluate(async () => {
    const {renderMarkdownWithMath} = await import('/js/utils.js');
    const host = document.createElement('div'); host.innerHTML = renderMarkdownWithMath('$x$'); document.body.appendChild(host);
    const range = document.createRange(); range.selectNodeContents(host); const selection = getSelection(); selection.removeAllRanges(); selection.addRange(range);
    const clipboard = new DataTransfer(); const event = new ClipboardEvent('copy',{bubbles:true,cancelable:true,clipboardData:clipboard}); host.dispatchEvent(event);
    const text = clipboard.getData('text/plain'), html = clipboard.getData('text/html');
    selection.removeAllRanges(); range.selectNodeContents(document.body); selection.addRange(range); selection.removeAllRanges();
    const plainHost=document.createElement('div'); plainHost.textContent='plain'; document.body.appendChild(plainHost); range.selectNodeContents(plainHost); selection.addRange(range);
    const untouched = new ClipboardEvent('copy',{bubbles:true,cancelable:true,clipboardData:new DataTransfer()}); plainHost.dispatchEvent(untouched);
    return {text, html, prevented:event.defaultPrevented, untouched:untouched.defaultPrevented};
  });
  assert(copy.text.length > 0 && !copy.text.includes('data-ktx'));
  assert(copy.html.includes('katex') && !copy.html.includes('data-ktx'));
  assert.equal(copy.prevented,true); assert.equal(copy.untouched,false);
  console.log('PASS native plain and rich copy; unrelated selection untouched');
} finally { await browser.close(); }
