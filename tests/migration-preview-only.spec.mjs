import assert from 'node:assert/strict';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  loadPlaywright, launchBrowser, createSession, settle, setWebRoot,
} from '../scripts/lib/visual-harness.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const WEB_ROOT = process.env.MIGRATION_WEB_ROOT || path.resolve(__dirname, '../src/main/resources/web');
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
    excludedSessionBytes: 11950746501,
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
  '/api/config/keep-warm/status': {
    body: { enabled: false, sessionLockouts: 0, globalReason: null, sessionReason: null, retryAtMs: null, pricingCalibrated: false },
  },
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

const SHOT_DIR = process.env.MIGRATION_SHOT_DIR || 'D:/stand-tmp/stand-host-migration-r3-20261204';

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

  // Keep-warm: concise fact lines, retry button hidden when not locked out
  assert.ok(await page.locator('#keep-warm-retry').isHidden(), 'keep-warm retry hidden when not locked out');
  const settingsText = await page.locator('#settings-content').innerText();
  assert.ok(!settingsText.includes('立即重试'), 'no legacy retry label');
  assert.ok(!settingsText.includes('公开标价'), 'no verbose pricing essay');

  // Migration disclosure: uses settingsRows .set-nav.set-nav-expand inside .set-card, collapsed by default
  const disclosure = page.locator('#migration-disclosure-toggle');
  const cls = await disclosure.getAttribute('class');
  assert.ok(cls && cls.includes('set-nav') && cls.includes('set-nav-expand'), 'uses standard set-nav-expand row');
  assert.equal(await disclosure.getAttribute('aria-expanded'), 'false');
  assert.ok(await page.locator('#migration-disclosure-body').isHidden());

  await disclosure.focus();
  await page.keyboard.press('Enter');
  assert.equal(await disclosure.getAttribute('aria-expanded'), 'true');
  assert.ok(await page.locator('#btn-migration-export').isVisible());
  await page.keyboard.press('Enter');
  assert.equal(await disclosure.getAttribute('aria-expanded'), 'false');
  assert.ok(await page.locator('#migration-disclosure-body').isHidden());

  // Re-expand and blur focus so screenshot reflects resting state without focus ring
  await disclosure.focus();
  await page.keyboard.press('Enter');
  await page.evaluate(() => {
    if (document.activeElement instanceof HTMLElement) document.activeElement.blur();
  });
  await settle(page, 250);

  const exportCls = await page.locator('#btn-migration-export').getAttribute('class');
  assert.ok(exportCls && exportCls.includes('cfg-btn') && exportCls.includes('set-btn') && !exportCls.includes('cfg-btn-primary'), 'uses uniform settings action button');

  await page.evaluate(() => {
    const el = document.querySelector('[data-panel-group="migration"]');
    if (el) el.scrollIntoView({ block: 'center' });
  });
  await settle(page, 200);
  await page.screenshot({ path: process.env.MIGRATION_DESKTOP_SHOT || `${SHOT_DIR}/after-desktop-light.png`, fullPage: true });

  const fullPanelText = await page.locator('#migration-disclosure-body').innerText();
  assert.ok(fullPanelText.includes('导出迁移包') && fullPanelText.includes('导入迁移包') && fullPanelText.includes('预览导出清单'));
  assert.ok(!/[甲乙丙]/.test(fullPanelText), 'visible migration panel has no tier labels');

  await page.click('#btn-migration-preview');
  const offText = await page.locator('#mig-preview-body').innerText();
  assert.ok(!/[甲乙丙]/.test(offText), 'preview with toggle OFF has no tier labels');
  await page.click('#mig-preview-ok');

  for (const [name, width, height, colorScheme] of [
    ['after-desktop-dark', 1280, 860, 'dark'],
    ['after-mobile-light', 390, 844, 'light'],
    ['after-mobile-dark', 390, 844, 'dark'],
  ]) {
    const sv = await createSession(browser, { width, height, colorScheme, locale: 'zh-CN', apiStubs });
    await sv.boot();
    await sv.page.evaluate(async () => {
      const m = await import('/js/sidebar.js');
      m.openSettingsPanel();
    });
    await settle(sv.page, 400);
    await sv.page.locator('#migration-disclosure-toggle').focus();
    await sv.page.keyboard.press('Enter');
    await sv.page.evaluate(() => {
      if (document.activeElement instanceof HTMLElement) document.activeElement.blur();
    });
    await settle(sv.page, 250);
    assert.ok(await sv.page.locator('#btn-migration-export').isVisible(), `${name} expanded body visible`);
    await sv.page.evaluate(() => {
      const el = document.querySelector('[data-panel-group="migration"]');
      if (el) el.scrollIntoView({ block: 'center' });
    });
    await settle(sv.page, 200);
    await sv.page.screenshot({ path: `${SHOT_DIR}/${name}.png`, fullPage: true });
    await sv.page.close();
  }

  console.log('PASS: migration-preview-only (settings-row style; keep-warm concise; 4-viewport screenshots)');
} finally {
  await browser.close();
}
