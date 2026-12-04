import assert from 'node:assert/strict';
import { loadPlaywright, launchBrowser, createSession } from '../scripts/lib/visual-harness.mjs';

const loaded = loadPlaywright();
const { browser } = await launchBrowser(loaded.mod.playwright || loaded.mod);
try {
  const session = await createSession(browser);
  await session.boot({ sessionId: 'branch-merge-ui', messages: [] });
  const posts = [];
  const payload = {
    branches: [
      {
        worktreeId: 'wt-a',
        taskId: '3975',
        branch: 'feat/a',
        status: 'ready_to_merge',
        integrationLine: 'feat/base',
        ahead: 2,
        behind: 1,
        mergeSha: null,
        canMerge: true,
        protected: false,
      },
      {
        worktreeId: 'wt-b',
        taskId: '3976',
        branch: 'bug/b',
        status: 'conflict_pending',
        integrationLine: 'feat/base',
        conflictFiles: ['src/a.scala'],
        canMerge: false,
        protected: false,
      },
      {
        worktreeId: 'wt-c',
        taskId: '3977',
        branch: 'feat/c',
        status: 'needs_approval',
        integrationLine: 'main',
        canMerge: true,
        protected: true,
        history: [{ at: '2026-12-04T09:00:00Z', acceptedBy: 'engine-auto', mergeSha: '1234567890abcdef' }],
      },
    ],
  };
  await session.page.route('**/api/projects/example/branch-merges', async route => {
    if (route.request().method() === 'POST') {
      const reqBody = route.request().postDataJSON();
      posts.push(reqBody);
      if (reqBody.requestApproval) {
        return route.fulfill({ status: 202, json: { status: 'approval_requested', requestId: 'branch-merge-1', target: 'main' } });
      }
      return route.fulfill({ json: { status: 'merged', mergeSha: 'abc123' } });
    }
    return route.fulfill({ json: payload });
  });

  await session.page.setViewportSize({ width: 1280, height: 800 });
  await session.page.evaluate(async () => {
    const { mountBranchMerge } = await import('/js/branchMerge.js');
    const card = document.createElement('section');
    card.id = 'branch-merge-card';
    document.body.append(card);
    window.__confirmCalls = 0;
    window.__showConfirm = (_title, _msg, onConfirm) => {
      window.__confirmCalls += 1;
      onConfirm();
    };
    window.__branchMerge = mountBranchMerge(card, 'example');
  });

  const card = session.page.locator('#branch-merge-card');
  await card.locator('.project-branch-merge-row').first().waitFor();
  const text = await card.textContent();
  assert(text.includes('feat/a'));
  assert(text.includes('src/a.scala'), 'conflict filenames are visible');
  assert(text.includes('123456789'), 'merge history sha is visible');
  assert.equal(await card.locator('.project-branch-merge-action').count(), 1, 'only un-protected mergeable row has merge button');
  assert.equal(await card.locator('.project-branch-merge-approval').count(), 1, 'protected row has approval button');

  await card.locator('.project-branch-merge-action').click();
  const confirmCalls = await session.page.evaluate(() => window.__confirmCalls);
  assert.equal(confirmCalls, 1, 'desktop merge uses __showConfirm');
  assert.equal(posts[0].confirmed, true);
  assert.equal(posts[0].clientType, 'desktop');

  await card.locator('.project-branch-merge-approval').click();
  assert.equal(posts[1].requestApproval, true);

  // Mobile viewport: mergeable non-protected row must only emit confirmation card request, never direct merge
  await session.page.setViewportSize({ width: 390, height: 844 });
  await session.page.evaluate(() => window.__branchMerge.refresh());
  await card.locator('.project-branch-merge-approval').first().waitFor();
  assert.equal(await card.locator('.project-branch-merge-action').count(), 0, 'mobile hides direct merge button');

  await session.close();
} finally {
  await browser.close();
}
