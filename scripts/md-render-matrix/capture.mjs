import { chromium } from 'playwright';
import { createServer } from 'node:http';
import { readFile, mkdir, writeFile } from 'node:fs/promises';
import { resolve, extname, join } from 'node:path';
const args = process.argv.slice(2);
const value = key => { const i = args.indexOf(key); if (i < 0 || !args[i+1]) throw Error(`missing ${key}`); return resolve(args[i+1]); };
const web = value('--web-root'), out = value('--out');
const samples = JSON.parse(await readFile('/Users/kaiyu/Claude code/Stand/.stand/tmp/md-render-standard/matrix/viewer.json', 'utf8')).samples;
if (Object.keys(samples).length !== 14) throw Error('expected 14 original samples');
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
  let prompt = '';
  await page.addInitScript(() => localStorage.setItem('nebflow_token', 't'));
  await page.route('**/api/**', r => r.fulfill({json: new URL(r.request().url()).pathname === '/api/agents/spider-test' ? {name:'spider-test',systemPrompt:prompt} : {}}));
  await page.goto(`http://127.0.0.1:${server.address().port}/`);
  await mkdir(join(out, 'dom/agent'), {recursive:true});
  for (const [name, text] of Object.entries(samples)) {
    prompt = text;
    await page.evaluate(async () => (await import('/js/agentManager.js')).openAgentDetail('spider-test'));
    const pane = page.locator('#agent-detail-prompt-render');
    await pane.waitFor();
    await page.waitForFunction(() => document.querySelector('#agent-detail-prompt-render')?.innerHTML.length > 0);
    await page.waitForFunction(() => [...document.querySelectorAll('#agent-detail-prompt-render .nf-math, #agent-detail-prompt-render .nf-mermaid')].every(el => ['done', 'error'].includes(el.getAttribute('data-math-state') || el.getAttribute('data-mermaid-state'))), null, {timeout:30000});
    await writeFile(join(out, 'dom/agent', name + '.html'), await pane.innerHTML());
    await page.reload();
  }
  console.log(`captured agent: ${Object.keys(samples).length} samples`);
} finally { await browser.close(); await new Promise(r => server.close(r)); }
