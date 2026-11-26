import assert from 'node:assert/strict';
import { chromium } from 'playwright';
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { resolve, extname } from 'node:path';
const web = resolve(process.env.WEB_ROOT || 'src/main/resources/web');
const server = createServer(async (req, res) => {
  try {
    const path = new URL(req.url, 'http://localhost').pathname;
    const file = resolve(web, '.' + (path === '/' ? '/index.html' : path));
    if (!file.startsWith(web + '/')) throw Error('invalid path');
    res.setHeader('Content-Type', ({'.js':'text/javascript','.html':'text/html','.css':'text/css'})[extname(file)] || 'application/octet-stream');
    res.end(await readFile(file));
  } catch { res.statusCode = 404; res.end(); }
});
await new Promise(r => server.listen(0, '127.0.0.1', r));
const browser = await chromium.launch({headless:true});
try {
  const page = await browser.newPage();
  await page.addInitScript(() => {
    let fn;
    window.mdCalls = 0;
    Object.defineProperty(window, 'renderMarkdown', { configurable:true, get: () => fn, set: value => { fn = (...args) => { window.mdCalls++; return value(...args); }; } });
    localStorage.setItem('nebflow_token', 't');
  });
  await page.route('**/api/**', r => {
    const path = new URL(r.request().url()).pathname;
    return r.fulfill({json: path === '/api/agents/spider-test' ? {name:'spider-test', systemPrompt:'**prompt**'} : {}});
  });
  await page.goto(`http://127.0.0.1:${server.address().port}/`);
  await page.evaluate(async () => (await import('/js/agentManager.js')).openAgentDetail('spider-test'));
  await page.waitForSelector('#agent-detail-prompt-render strong');
  assert.equal(await page.locator('#agent-detail-prompt-render strong').textContent(), 'prompt');
  assert.ok(await page.evaluate(() => window.mdCalls) >= 1, 'Agent prompt must invoke the unified entry');
  console.log('PASS Agent prompt unified entry');
} finally { await browser.close(); await new Promise(r => server.close(r)); }
