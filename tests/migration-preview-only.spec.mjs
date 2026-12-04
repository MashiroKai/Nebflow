import assert from 'node:assert/strict';
import {
  loadPlaywright, launchBrowser, createSession, settle, setWebRoot,
} from '../scripts/lib/visual-harness.mjs';

const WEB_ROOT = process.env.MIGRATION_WEB_ROOT || 'D:/stand/stand/.stand/worktrees/host-migration-r2-20261204/src/main/resources/web';
setWebRoot(WEB_ROOT);

const STATUS_STUB = {
  hostName: 'DESKTOP-SPE3UDA',
  sourceAccountDir: 'mashiro',
  selfDeviceId: '5c5118fd-aaaa-bbbb-cccc-000000000001',
  claimableProjects: [],
  claimableProjectsCount: 0,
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

  const disclosure = page.locator('#migration-disclosure-toggle');
  if (WEB_ROOT.includes('before')) {
    await page.screenshot({ path: process.env.MIGRATION_DESKTOP_SHOT || 'D:/stand-tmp/stand-host-migration-r2-20261204/before-desktop.png', fullPage: true });
    await page.setViewportSize({ width: 390, height: 844 });
    await page.screenshot({ path: process.env.MIGRATION_MOBILE_SHOT || 'D:/stand-tmp/stand-host-migration-r2-20261204/before-mobile.png', fullPage: true });
    console.log('PASS: migration-before screenshots');
  } else {
    assert.ok(await page.locator('#migration-disclosure-body').isHidden());
    await disclosure.focus();
    await page.keyboard.press('Enter');
    assert.equal(await disclosure.getAttribute('aria-expanded'), 'true');
    assert.ok(await page.locator('#btn-migration-export').isVisible());
    await page.screenshot({ path: process.env.MIGRATION_DESKTOP_SHOT || 'D:/stand-tmp/stand-host-migration-r2-20261204/after-desktop.png', fullPage: true });
    await page.setViewportSize({ width: 390, height: 844 });
    await page.screenshot({ path: process.env.MIGRATION_MOBILE_SHOT || 'D:/stand-tmp/stand-host-migration-r2-20261204/after-mobile.png', fullPage: true });
    const fullPanelText = await page.locator('#migration-disclosure-body').innerText();
    assert.ok(fullPanelText.includes('导出迁移包') && fullPanelText.includes('导入迁移包') && fullPanelText.includes('预览导出清单'));
    assert.ok(!/[甲乙丙]/.test(fullPanelText), 'visible migration panel has no tier labels');
    await page.keyboard.press('Enter');
    assert.ok(await page.locator('#migration-disclosure-body').isHidden());
    await page.keyboard.press('Enter');
    await page.setViewportSize({ width: 1280, height: 860 });
    await page.click('#btn-migration-preview');
    const offText = await page.locator('#mig-preview-body').innerText();
    assert.ok(!/[甲乙丙]/.test(offText), 'preview with toggle OFF has no tier labels');
    await page.click('#mig-preview-ok');
    console.log('PASS: migration-preview-only (collapsed default; keyboard expand; required/optional copy; no tier labels)');
  }
} finally {
  await browser.close();
}
