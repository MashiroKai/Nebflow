import assert from 'node:assert/strict';
import {
  loadPlaywright, launchBrowser, createSession, settle, setWebRoot,
} from '../scripts/lib/visual-harness.mjs';

setWebRoot('D:/stand/stand/.stand/worktrees/host-migration-preview-only/src/main/resources/web');

const STATUS_STUB = {
  hostName: 'DESKTOP-SPE3UDA',
  sourceAccountDir: 'mashiro',
  selfDeviceId: '5c5118fd-aaaa-bbbb-cccc-000000000001',
  claimableProjects: [],
  sessionStats: {
    residentCount: 14,
    ephemeralIncludedCount: 28,
    ephemeralExcludedCount: 19,
    orphanCount: 0,
    totalSessionBytes: 10022786417,
    excludedSessionBytes: 4294967296,
  },
  categories: [
    { category: 'sessions', fileCount: 27985, totalBytes: 10022786417 },
    { category: 'memory-db', fileCount: 2, totalBytes: 59943205 },
    { category: 'secrets', fileCount: 94, totalBytes: 90087 },
  ],
  inventory: [
    { name: 'sessions', tier: 'A', included: true, fileCount: 27985, totalBytes: 10022786417, rawTotalBytes: 10022786417, storageEngine: 'JSONL / Meta', snapshotMethod: '硬链/流式归档', reasonAndConsequence: '常驻与近30天对话，迁移后直接恢复' },
    { name: 'memory-db', tier: 'A', included: true, fileCount: 2, totalBytes: 59943205, rawTotalBytes: 59943205, storageEngine: 'SQLite (WAL)', snapshotMethod: 'VACUUM INTO', reasonAndConsequence: '长期记忆与召回索引，一致性快照' },
    { name: 'secrets', tier: 'A', included: true, fileCount: 94, totalBytes: 90087, rawTotalBytes: 90087, storageEngine: 'AES-GCM', snapshotMethod: '口令派生加密', reasonAndConsequence: '凭据密文随包迁移，零明文落盘' },
    { name: 'delegates', tier: 'B', included: false, fileCount: 0, totalBytes: 0, rawTotalBytes: 7652410800, storageEngine: 'JSONL', snapshotMethod: '开关控制', reasonAndConsequence: '历史委托附件，默认不打包' },
    { name: 'logs', tier: 'C', included: false, fileCount: 312, totalBytes: 184320000, rawTotalBytes: 184320000, storageEngine: 'Text', snapshotMethod: '排除', reasonAndConsequence: '仅本机运行日志，新机自动重建' },
  ],
};

const apiStubs = {
  '/api/migration/status': { body: STATUS_STUB },
  '/api/migration/pack': {
    body: {
      ok: true,
      dryRun: true,
      categories: STATUS_STUB.categories,
      inventory: STATUS_STUB.inventory,
      sessionStats: STATUS_STUB.sessionStats,
    },
  },
  '/api/secrets': { body: { secrets: [] } },
  '/api/plugins': { body: { plugins: [] } },
};

const pw = loadPlaywright();
const { browser } = await launchBrowser(pw.mod);
try {
  const s = await createSession(browser, { width: 1280, height: 860, colorScheme: 'light', locale: 'zh-CN', apiStubs });
  const { page } = s;
  await s.boot();
  await page.evaluate(async () => {
    const m = await import('/js/sidebar.js');
    m.openSettingsPanel();
  });
  await settle(page, 400);

  // 1. Default toggle OFF: Tier A shown, Tier B hidden, Tier C hidden, top summary shown
  await page.click('#btn-migration-preview');
  await page.waitForSelector('#migration-preview-overlay.on #mig-preview-body table');
  await settle(page, 200);
  const offText = await page.locator('#mig-preview-body').innerText();
  assert.ok(offText.includes('默认开关下迁移包大小'), 'default size hint present');
  assert.ok(offText.includes('打开「包含全部历史」后'), 'all-history size hint present');
  assert.ok(offText.includes('甲 · 必进包'), 'Tier A present when toggle OFF');
  assert.ok(!offText.includes('乙 · 随'), 'Tier B hidden when toggle OFF');
  assert.ok(!offText.includes('delegates/'), 'Tier B row hidden when toggle OFF');
  assert.ok(!offText.includes('丙 · 不进包'), 'Tier C hidden');
  assert.ok(!offText.includes('logs/'), 'Tier C row hidden');
  await page.click('#mig-preview-ok');
  await settle(page, 150);

  // 2. Toggle ON: Tier A shown, Tier B shown, Tier C still hidden
  await page.click('#toggle-migration-all-sessions');
  await settle(page, 150);
  await page.click('#btn-migration-preview');
  await page.waitForSelector('#migration-preview-overlay.on #mig-preview-body table');
  await settle(page, 200);
  const onText = await page.locator('#mig-preview-body').innerText();
  assert.ok(onText.includes('甲 · 必进包'), 'Tier A present when toggle ON');
  assert.ok(onText.includes('乙 · 随'), 'Tier B present when toggle ON');
  assert.ok(onText.includes('delegates/'), 'Tier B row present when toggle ON');
  assert.ok(!onText.includes('丙 · 不进包'), 'Tier C still hidden when toggle ON');
  assert.ok(!onText.includes('logs/'), 'Tier C row still hidden when toggle ON');
  console.log('PASS: migration-preview-only (toggle OFF hides Tier B/C; toggle ON shows Tier A+B only)');
  await s.close();
} finally {
  await browser.close();
}
