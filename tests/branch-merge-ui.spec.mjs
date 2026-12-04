import assert from 'node:assert/strict';
import { loadPlaywright, launchBrowser, createSession } from '../scripts/lib/visual-harness.mjs';
const loaded = loadPlaywright();
const { browser } = await launchBrowser(loaded.mod.playwright || loaded.mod);
try {
  const session = await createSession(browser);
  await session.boot({ sessionId: 'branch-merge-ui', messages: [] });
  let payload = { branches: [
    { worktreeId: 'wt-a', taskId: '3975', branch: 'feat/a', status: 'ready_to_merge', integrationLine: 'feat/base', ahead: 2, behind: 1, mergeSha: null, canMerge: true, protected: false },
    { worktreeId: 'wt-b', taskId: '3976', branch: 'bug/b', status: 'conflict_pending', integrationLine: 'feat/base', conflictFiles: ['src/a.scala'], canMerge: false, protected: false },
    { worktreeId: 'wt-c', taskId: '3977', branch: 'feat/c', status: 'needs_approval', integrationLine: 'main', canMerge: false, protected: true },
  ] };
  await session.page.route('**/api/projects/example/branch-merges', async route => {
    if (route.request().method() === 'POST') return route.fulfill({ json: { status: 'merged', mergeSha: 'abc123' } });
    return route.fulfill({ json: payload });
  });
  await session.page.evaluate(async () => {
    const { mountBranchMerge } = await import('/js/branchMerge.js');
    const card = document.createElement('section'); card.id = 'branch-merge-card'; document.body.append(card);
    window.__branchMerge = mountBranchMerge(card, 'example');
  });
  const card = session.page.locator('#branch-merge-card');
  await card.locator('.project-branch-merge-row').first().waitFor();
  assert((await card.textContent()).includes('feat/a'));
  assert((await card.textContent()).includes('src/a.scala'), 'conflict filenames are visible');
  assert((await card.textContent()).includes('needs_approval'));
  assert(await card.locator('.project-branch-merge-action').count() === 1, 'only mergeable row has action');
  session.page.once('dialog', dialog => dialog.accept());
  await card.locator('.project-branch-merge-action').click();
  assert(await card.locator('.project-branch-merge-approval').count() >= 1);
  await session.close();
} finally { await browser.close(); }
