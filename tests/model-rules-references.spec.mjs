import { test, expect } from '@playwright/test';
import http from 'node:http';
import { readFile } from 'node:fs/promises';
import { resolve, extname } from 'node:path';

const root = resolve('src/main/resources/web');
let server, base;
test.beforeAll(async () => {
  server = http.createServer(async (req, res) => {
    try {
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
