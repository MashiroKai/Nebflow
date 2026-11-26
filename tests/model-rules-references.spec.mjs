import { test, expect } from '@playwright/test';
import http from 'node:http';
import { readFile, mkdir } from 'node:fs/promises';
import { resolve, extname } from 'node:path';

const root = resolve('src/main/resources/web');
let server, base;
test.beforeAll(async () => {
  server = http.createServer(async (req, res) => {
    try {
      if (req.url === '/fixture') {
        res.setHeader('Content-Type', 'text/html');
        return res.end('<!doctype html><html lang="zh-CN"><body><div id="host"></div><script type="module">import {mountModelRulesSection} from "/js/sidebar/modelRulesPanel.js"; mountModelRulesSection(document.getElementById("host"));</script></body></html>');
      }
      const path = resolve(root, '.' + new URL(req.url, 'http://localhost').pathname);
      if (!path.startsWith(root + '/')) throw new Error('invalid path');
      const data = await readFile(path);
      res.setHeader('Content-Type', ({ '.js': 'text/javascript', '.css': 'text/css', '.html': 'text/html' })[extname(path)] || 'application/octet-stream');
      res.end(data);
    } catch { res.writeHead(404).end(); }
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  base = `http://127.0.0.1:${server.address().port}`;
});
test.afterAll(async () => { await new Promise(resolve => server.close(resolve)); });

test('node UI clicks toggle references and visibly reject ninth', async ({ page }) => {
  const nodes = Array.from({ length: 9 }, (_, i) => ({ id: `n${i}`, ruleId: 'r', label: `Node ${i}`, srcLine: i + 1, kind: 'priority' }));
  const source = nodes.map(n => `rule ${n.label}`).join('\n');
  await page.route('**/api/**', route => {
    const path = new URL(route.request().url()).pathname;
    if (path === '/api/model-rules') return route.fulfill({ json: { source, mode: 'rules', diagram: { nodes, edges: [] } } });
    if (path === '/api/model-rules/staging') return route.fulfill({ json: { id: 'test', path: '/tmp/test.md', base: source, candidate: source, revision: 0, hunks: [] } });
    return route.fulfill({ json: { valid: true } });
  });
  await page.goto(base + '/fixture');
  await page.locator('[data-act="stage"]').click();
  await expect(page.locator('[data-act="ask"]')).toBeEnabled();
  await page.locator('[data-act="ask"]').click();
  await expect(page.locator('.ask-dock .mr-references')).toHaveCount(1);
  const clickNode = async i => {
    await page.locator('[data-view="diagram"]').click();
    await page.locator(`[data-node-id="n${i}"]`).click();
  };
  await clickNode(0);
  await expect(page.locator('.mr-reference')).toHaveCount(1);
  await clickNode(0);
  await expect(page.locator('.mr-reference')).toHaveCount(0);
  for (let i = 0; i < 8; i++) await clickNode(i);
  await clickNode(8);
  await expect(page.locator('.mr-reference')).toHaveCount(8);
  await expect(page.locator('.mr-references [role="status"]')).toBeVisible();
  await expect(page.locator('.mr-references [role="status"]')).toContainText('8');
  await page.locator('.mr-reference').first().click();
  await expect(page.locator('.mr-reference')).toHaveCount(7);
});

test('send expands node reference into question and clears chip', async ({ page }) => {
  const node = { id: 'n1', ruleId: 'rule-one', label: 'Priority', srcLine: 2, kind: 'priority' };
  const source = 'rule example\npriority 5';
  await page.route('**/api/**', route => {
    const path = new URL(route.request().url()).pathname;
    if (path === '/api/model-rules') return route.fulfill({ json: { source, mode: 'rules', diagram: { nodes: [node], edges: [] } } });
    if (path === '/api/model-rules/staging') return route.fulfill({ json: { id: 'test', path: '/tmp/test.md', base: source, candidate: source, revision: 0, hunks: [] } });
    return route.fulfill({ json: { valid: true } });
  });
  await page.goto(base + '/fixture');
  await page.evaluate(async () => {
    const state = (await import('/js/state.js')).default;
    window.sentFrames = [];
    state.ws = { readyState: WebSocket.OPEN, send: data => window.sentFrames.push(JSON.parse(data)) };
  });
  await page.locator('[data-act="stage"]').click();
  await expect(page.locator('[data-act="ask"]')).toBeEnabled();
  await page.locator('[data-act="ask"]').click();
  await page.locator('[data-node-id="n1"]').click();
  await page.locator('.ask-input textarea').fill('Explain this');
  await page.locator('.ask-send').click();
  await expect.poll(() => page.evaluate(() => window.sentFrames.find(x => x.type === 'askQuestion')?.content)).toContain('priority 5');
  const content = await page.evaluate(() => window.sentFrames.find(x => x.type === 'askQuestion').content);
  expect(content).toContain('Explain this');
  for (const field of ['ruleId="rule-one"', 'nodeId="n1"', 'label="Priority"', 'srcLine="2"', 'lines="2-2"']) expect(content).toContain(field);
  await expect(page.locator('.mr-reference')).toHaveCount(0);
});

test('missing node remains visible, can be removed, and is marked on send', async ({ page }) => {
  const node = { id: 'n1', ruleId: 'r', label: 'Priority', srcLine: 1, kind: 'priority' };
  const source = 'priority 5';
  let nodes = [node];
  const staging = { id: 'test', path: '/tmp/test.md', base: source, candidate: source, revision: 0, hunks: [{ id: 'h1' }] };
  await page.route('**/api/**', route => {
    const path = new URL(route.request().url()).pathname;
    if (path === '/api/model-rules') return route.fulfill({ json: { source, mode: 'rules', diagram: { nodes, edges: [] } } });
    if (path === '/api/model-rules/staging' || path.endsWith('/resolve')) return route.fulfill({ json: staging });
    return route.fulfill({ json: { valid: true } });
  });
  await page.goto(base + '/fixture');
  await page.evaluate(async () => {
    const state = (await import('/js/state.js')).default;
    window.sentFrames = [];
    state.ws = { readyState: WebSocket.OPEN, send: data => window.sentFrames.push(JSON.parse(data)) };
  });
  await page.locator('[data-act="stage"]').click();
  await expect(page.locator('[data-act="ask"]')).toBeEnabled();
  await page.locator('[data-act="ask"]').click();
  await page.locator('[data-node-id="n1"]').click();
  nodes = [];
  await page.locator('[data-act="accept-hunk"]').click();
  await expect(page.locator('.mr-reference')).toContainText('失效：节点不存在');
  await page.locator('.mr-reference').click();
  await expect(page.locator('.mr-reference')).toHaveCount(0);
  nodes = [node];
  await page.locator('[data-act="accept-hunk"]').click();
  await page.locator('[data-view="diagram"]').click();
  await page.locator('[data-node-id="n1"]').click();
  nodes = [];
  await page.locator('[data-act="accept-hunk"]').click();
  await expect(page.locator('.mr-reference')).toContainText('失效：节点不存在');
  await page.locator('.ask-input textarea').fill('Explain');
  await page.locator('.ask-send').click();
  await expect.poll(() => page.evaluate(() => window.sentFrames.find(x => x.type === 'askQuestion')?.content)).toContain('[引牌失效 · Priority · 失效：节点不存在]');
  await expect(page.locator('.mr-reference')).toHaveCount(0);
});

for (const viewport of [{ width: 1280, height: 800 }, { width: 375, height: 812 }]) {
  test(`reference chips stay inside tray at ${viewport.width}px`, async ({ page }) => {
    await page.setViewportSize(viewport);
    const nodes = Array.from({ length: 8 }, (_, i) => ({ id: `n${i}`, ruleId: 'rule', label: `Node ${i}`, srcLine: i + 1, kind: 'priority' }));
    const source = nodes.map(n => `rule ${n.label}`).join('\n');
    await page.route('**/api/**', route => {
      const path = new URL(route.request().url()).pathname;
      if (path === '/api/model-rules') return route.fulfill({ json: { source, mode: 'rules', diagram: { nodes, edges: [] } } });
      if (path === '/api/model-rules/staging') return route.fulfill({ json: { id: 'test', path: '/tmp/test.md', base: source, candidate: source, revision: 0, hunks: [] } });
      return route.fulfill({ json: { valid: true } });
    });
    await page.goto(base + '/fixture');
    await page.addStyleTag({ url: base + '/css/settingsRows.css' });
    await page.locator('[data-act="stage"]').click();
    await expect(page.locator('[data-act="ask"]')).toBeEnabled();
    await page.locator('[data-act="ask"]').click();
    for (let i = 0; i < 8; i++) {
      await page.locator('[data-view="diagram"]').click();
      await page.locator(`[data-node-id="n${i}"]`).click();
    }
    const boxes = await page.locator('.mr-reference').evaluateAll(els => els.map(el => {
      const r = el.getBoundingClientRect(), parent = el.parentElement.getBoundingClientRect();
      return { left: r.left, right: r.right, top: r.top, bottom: r.bottom, parentLeft: parent.left, parentRight: parent.right, scroll: el.scrollWidth, width: el.clientWidth };
    }));
    expect(boxes).toHaveLength(8);
    for (const b of boxes) {
      expect(b.left).toBeGreaterThanOrEqual(b.parentLeft - 1);
      expect(b.right).toBeLessThanOrEqual(b.parentRight + 1);
      expect(b.scroll).toBeLessThanOrEqual(b.width + 1);
    }
    for (let i = 0; i < boxes.length; i++) for (let j = i + 1; j < boxes.length; j++) {
      const a = boxes[i], b = boxes[j];
      expect(a.right <= b.left + 1 || b.right <= a.left + 1 || a.bottom <= b.top + 1 || b.bottom <= a.top + 1).toBeTruthy();
    }
  });
}

test('clicking a node locates its source line in read-only Monaco', async ({ page }) => {
  const source = 'first line\nsecond line\nthird line';
  await page.route('**/api/**', route => route.fulfill({ json: { source, mode: 'rules', diagram: { nodes: [{ id: 'n', ruleId: 'r', label: 'Third', srcLine: 3, kind: 'priority' }], edges: [] } } }));
  await page.goto(base + '/fixture');
  await page.locator('[data-node-id="n"]').click();
  await expect(page.locator('.monaco-editor')).toBeVisible({ timeout: 20000 });
  await expect.poll(() => page.evaluate(() => {
    const editor = window.monaco?.editor?.getEditors?.()[0];
    return editor && { line: editor.getPosition()?.lineNumber, readOnly: editor.getOption(window.monaco.editor.EditorOption.readOnly) };
  }), { timeout: 20000 }).toEqual({ line: 3, readOnly: true });
});

test('eight example source locations using constructed graph fixtures', async ({ page }) => {
  const specs = await readFile(resolve('src/test/scala/nebflow/llm/rules/ModelRuleDslSpec.scala'), 'utf8');
  const output = resolve('.stand/tmp/rules-panel-design/evidence/model-chain/eight-constructed');
  await mkdir(output, { recursive: true });
  for (let i = 1; i <= 8; i++) {
    const match = specs.match(new RegExp(`private val Ex${i} = """([\\s\\S]*?)"""`));
    expect(match).toBeTruthy();
    const source = match[1];
    const lines = source.split('\n');
    const index = lines.findIndex(line => line.trim().startsWith('rule '));
    const name = lines[index].trim().match(/^rule\s+([^\s{]+)/)[1];
    const node = { id: `constructed-${i}`, ruleId: name, label: name, srcLine: index + 1, kind: 'priority' };
    await page.route('**/api/**', route => route.fulfill({ json: { source, mode: 'rules', diagram: { nodes: [node], edges: [] } } }));
    await page.goto(base + '/fixture');
    await page.locator(`[data-node-id="constructed-${i}"]`).click();
    await expect(page.locator('.monaco-editor')).toBeVisible();
    await expect.poll(() => page.evaluate(() => {
      const editor = window.monaco?.editor?.getEditors?.()[0];
      return editor && { line: editor.getPosition()?.lineNumber, readOnly: editor.getOption(window.monaco.editor.EditorOption.readOnly) };
    })).toEqual({ line: index + 1, readOnly: true });
    await page.screenshot({ path: `${output}/ex${i}.png` });
    console.log(`Ex${i} ${name}: constructed graph, line ${index + 1}, read-only PASS`);
    await page.unrouteAll({ behavior: 'wait' });
  }
});

test('real browser toggle helper preserves identity and limit', async ({ page }) => {
  await page.goto(base + '/js/locales/en.js');
  const result = await page.evaluate(async () => {
    const { toggleRuleReference } = await import('/js/sidebar/modelRulesPanel.js');
    const node = { id: 'one', ruleId: 'r', label: 'One', srcLine: 1 };
    const added = toggleRuleReference([], node);
    const removed = toggleRuleReference(added.references, node);
    let refs = [];
    for (let i = 0; i < 8; i++) refs = toggleRuleReference(refs, { ...node, id: String(i) }).references;
    return { added, removed, rejected: toggleRuleReference(refs, { ...node, id: 'ninth' }) };
  });
  expect(result.added.references).toHaveLength(1);
  expect(result.removed.references).toHaveLength(0);
  expect(result.rejected.limited).toBe(true);
  expect(result.rejected.references).toHaveLength(8);
});
