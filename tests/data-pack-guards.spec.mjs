import assert from 'node:assert/strict';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  loadPlaywright, launchBrowser, createSession, settle, setWebRoot,
} from '../scripts/lib/visual-harness.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const WEB_ROOT = path.resolve(__dirname, '../src/main/resources/web');
setWebRoot(WEB_ROOT);

const SHOT_DIR = process.env.DATA_PACK_SHOT_DIR || 'D:/stand/stand/.stand/tmp/data-pack-export-import-guards-20261208/evidence';

const STATUS_STUB = {
  sourceAccountDir: 'mashiro',
  selfDeviceId: '5c5118fd-aaaa-bbbb-cccc-000000000001',
  claimableProjects: [],
  claimableProjectsCount: 0,
  sessionStats: {
    residentCount: 6,
    ephemeralIncludedCount: 12,
    ephemeralExcludedCount: 4,
    orphanCount: 0,
    totalSessionBytes: 1024 * 1024 * 18,
    excludedSessionBytes: 1024 * 1024 * 5,
  },
  categories: [
    { category: 'sessions', fileCount: 42, totalBytes: 1024 * 1024 * 18 },
    { category: 'secrets', fileCount: 3, totalBytes: 4096 },
  ],
  inventory: [
    {
      name: 'sessions',
      tier: 'A',
      included: true,
      storageEngine: 'JSON / JSONL',
      snapshotMethod: '原子文件拷贝',
      reasonAndConsequence: '常驻与近 30 天会话必带',
      fileCount: 42,
      totalBytes: 1024 * 1024 * 18,
      rawFileCount: 42,
      rawTotalBytes: 1024 * 1024 * 18,
    },
    {
      name: 'secrets',
      tier: 'A',
      included: true,
      storageEngine: '凭据文件',
      snapshotMethod: 'PBKDF2 + AES-256-GCM',
      reasonAndConsequence: '加密进包',
      fileCount: 3,
      totalBytes: 4096,
      rawFileCount: 3,
      rawTotalBytes: 4096,
    },
  ],
};

function makeApiStubs({ canExport = true, confirmCalls = [] } = {}) {
  return {
    '/api/migration/status': { body: STATUS_STUB },
    '/api/migration/preflight': {
      body: canExport
        ? { ok: true, canExport: true, activeAgents: [], message: '所有运行中任务已停止，可以开始打包导出' }
        : {
            ok: true,
            canExport: false,
            activeAgents: [
              { id: 'delegate-1234', kind: 'Delegate', status: 'Processing', label: 'Delegate (delegate-123)' },
              { id: 'bg-job-1', kind: 'BackgroundJob', status: 'Running', label: '后台任务 (sbt test)' },
            ],
            message: '需要停止所有运行中的 Agent 才可开始数据导出',
          },
    },
    '/api/migration/pack': {
      body: {
        ok: true,
        dryRun: false,
        outputPath: 'C:/Users/admin/Desktop/stand-data-pack-20261208-120000.tar.gz',
        archiveBytes: 1024 * 512,
      },
    },
    '/api/migration/verify': {
      body: {
        ok: true,
        isStandFormat: true,
        bundlePath: 'C:/Users/admin/Desktop/stand-data-pack-20261208-120000.tar.gz',
        fileName: 'stand-data-pack-20261208-120000.tar.gz',
        localDataEmpty: false,
        localDataSummary: ['会话记录（3 项）', '项目配置（1 项）'],
      },
    },
    '/api/config/keep-warm/status': { body: { enabled: false } },
    '/api/secrets': { body: { secrets: [] } },
    '/api/plugins': { body: { plugins: [] } },
  };
}

const pw = loadPlaywright();
const { browser } = await launchBrowser(pw.mod);

try {
  // 1. Light mode: Settings position + de-hosted text + Export modal + Unified Path Picker
  {
    const s = await createSession(browser, {
      width: 1280,
      height: 860,
      deviceScaleFactor: 1,
      colorScheme: 'light',
      locale: 'zh-CN',
      apiStubs: makeApiStubs({ canExport: true }),
    });
    const { page } = s;
    await s.boot();
    await page.evaluate(async () => {
      const m = await import('/js/sidebar.js');
      m.openSettingsPanel();
    });
    await settle(page, 400);

    // Verify section order (migration is below general, models, advanced)
    const groupOrder = await page.evaluate(() =>
      Array.from(document.querySelectorAll('#settings-content .sp-panel-group')).map(el => el.getAttribute('data-panel-group'))
    );
    assert.deepEqual(groupOrder, ['general', 'models', 'advanced', 'migration', 'about']);

    // Verify no "主机" wording in migration section
    const migGroup = page.locator('#settings-content [data-panel-group="migration"]');
    const migText = await migGroup.innerText();
    assert.equal(await migGroup.locator(':scope > h2').count(), 0, 'no external section h2 heading');
    assert.ok(migText.includes('打包数据'), 'has 打包数据 row');
    assert.ok(!migText.includes('主机'), 'no 主机 wording in migration section');

    // Expand migration disclosure and scroll into view
    assert.ok(migText.includes('18.0 MB'), `expected non-0 B summary, got: ${migText}`);
    assert.ok(!migText.includes('· 0 B'), `must not show 0 B when status loaded, got: ${migText}`);
    await page.locator('#migration-disclosure-toggle').click();
    await migGroup.scrollIntoViewIfNeeded();
    await settle(page, 250);
    await page.screenshot({ path: path.join(SHOT_DIR, '01-settings-lower-position.png') });

    // Click "预览打包清单" -> opens preview modal with real categories & inventory table (non-empty, non-0 B)
    await page.route('**/api/migration/pack', (route) => {
      let body = {};
      try { body = JSON.parse(route.request().postData() || '{}'); } catch {}
      if (body.dryRun) {
        return route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({
            ok: true,
            dryRun: true,
            archiveBytes: 0,
            categories: STATUS_STUB.categories,
            inventory: STATUS_STUB.inventory,
            sessionStats: STATUS_STUB.sessionStats,
          }),
        });
      }
      return route.continue();
    });
    await page.locator('#btn-migration-preview').click();
    await settle(page, 300);
    assert.ok(await page.locator('#migration-preview-overlay').evaluate(el => el.classList.contains('on')), 'preview modal opens');
    const previewText = await page.locator('#mig-preview-body').innerText();
    assert.ok(previewText.includes('18.0 MB'), `preview should show 18.0 MB, got: ${previewText}`);
    assert.ok(previewText.includes('sessions'), `preview should list sessions category, got: ${previewText}`);
    assert.ok(previewText.includes('secrets'), `preview should list secrets category, got: ${previewText}`);
    await page.locator('#mig-preview-ok').click();
    await settle(page, 150);

    // Open Export modal and verify unified path picker + sapphire primary button
    await page.locator('#btn-migration-export').click();
    await settle(page, 250);
    const submitBtn = page.locator('#mig-export-submit');
    assert.ok(await submitBtn.isVisible());
    const btnBg = await submitBtn.evaluate((el) => getComputedStyle(el).backgroundColor);
    const btnColor = await submitBtn.evaluate((el) => getComputedStyle(el).color);
    assert.ok(btnBg && btnBg !== 'rgba(0, 0, 0, 0)' && btnBg !== 'rgb(255, 255, 255)' && btnBg !== 'rgb(17, 17, 17)', `primary btn bg should be sapphire, got ${btnBg}`);
    assert.equal(btnColor, 'rgb(255, 255, 255)', `primary btn ink should be white, got ${btnColor}`);

    await page.screenshot({ path: path.join(SHOT_DIR, '02-export-modal-and-picker.png') });

    // Click choose path -> opens unified workspacePicker (.wsp-overlay)
    await page.locator('#mig-export-choose-dir').click();
    await settle(page, 250);
    assert.ok(await page.locator('.wsp-overlay .wsp-panel').isVisible(), 'unified workspacePicker opens');
    await page.locator('.wsp-overlay .wsp-cancel').click();
    await settle(page, 150);
    await s.close();
  }

  // 2. Export blocked when running agents exist
  {
    const s = await createSession(browser, {
      width: 1280,
      height: 860,
      deviceScaleFactor: 1,
      colorScheme: 'light',
      locale: 'zh-CN',
      apiStubs: makeApiStubs({ canExport: false }),
    });
    const { page } = s;
    await s.boot();
    await page.evaluate(async () => {
      const m = await import('/js/migrationPanel.js');
      await m.openExportModal();
    });
    await settle(page, 300);
    const blockedText = await page.locator('#mig-active-blocked-box').innerText();
    assert.ok(blockedText.includes('需要停止所有运行中的 Agent 才可开始数据导出'), 'shows running agent block message');
    assert.ok(blockedText.includes('Delegate (delegate-123)'), 'lists running agent');
    await page.screenshot({ path: path.join(SHOT_DIR, '03-export-blocked-running-agent.png') });
    await s.close();
  }

  // 3. Import with existing local data: confirm dialog in Light & Dark modes, Cancel vs Continue
  for (const scheme of ['light', 'dark']) {
    const confirmCalls = [];
    const s = await createSession(browser, {
      width: 1280,
      height: 860,
      deviceScaleFactor: 1,
      colorScheme: scheme,
      locale: 'zh-CN',
      apiStubs: makeApiStubs({ canExport: true, confirmCalls }),
    });
    const { page } = s;
    await s.boot();
    await page.route('**/api/migration/import', (route) => {
      const parsed = JSON.parse(route.request().postData() || '{}');
      confirmCalls.push(!!parsed.confirmBackupAndOverwrite);
      if (!parsed.confirmBackupAndOverwrite) {
        return route.fulfill({
          status: 409,
          contentType: 'application/json',
          body: JSON.stringify({
            ok: false,
            error: 'LOCAL_DATA_EXISTS',
            requiresConfirmation: true,
            localDataSummary: ['会话记录（3 项）', '项目配置（1 项）'],
            message: '检测到本机已存在数据，继续导入将先完整备份当前本地数据，再执行导入',
          }),
        });
      }
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          ok: true,
          backupCreated: true,
          backupPath: 'C:/Users/admin/.stand.bak-20261208-120500',
          createdCount: 5,
          overwrittenCount: 2,
          skippedIdempotentCount: 0,
          secretsRestoredCount: 1,
        }),
      });
    });
    await page.evaluate(() => {
      const origSend = window.__wsMock.send.bind(window.__wsMock);
      window.__wsMock.send = (data) => {
        origSend(data);
        try {
          const f = JSON.parse(data);
          if (f && f.type === 'wsBrowse.list') {
            setTimeout(() => {
              window.__wsMock.onmessage?.({
                data: JSON.stringify({
                  type: 'wsBrowseList',
                  path: 'C:/Users/admin/Desktop',
                  home: 'C:/Users/admin',
                  entries: ['Projects'],
                  files: f.includeFiles ? ['stand-data-pack-20261208-120000.tar.gz', 'notes.txt'] : [],
                }),
              });
            }, 10);
          }
        } catch { /* ignore */ }
      };
    });
    await page.evaluate(async () => {
      const m = await import('/js/migrationPanel.js');
      m.openImportModal();
    });
    await settle(page, 250);

    // Pick file via unified workspacePicker in file mode
    await page.locator('#mig-import-choose-file').click();
    await settle(page, 250);
    const fileRows = page.locator('.wsp-overlay .wsp-file');
    assert.equal(await fileRows.count(), 1, 'only .tar.gz/.tgz file shown');
    await fileRows.first().click();
    await page.locator('.wsp-overlay .wsp-pick').click();
    await settle(page, 200);

    // Submit verify & import -> triggers local data confirmation dialog
    await page.locator('#mig-import-submit').click();
    await settle(page, 300);

    const confirmBox = page.locator('#mig-local-data-confirm-box');
    assert.ok(await confirmBox.isVisible(), 'local data confirmation dialog visible');
    const confirmText = await confirmBox.innerText();
    assert.ok(confirmText.includes('检测到本机已存在数据'), 'mentions local data exists');
    assert.ok(confirmText.includes('备份'), 'mentions backup before import');

    await page.screenshot({ path: path.join(SHOT_DIR, `04-import-confirm-backup-${scheme}.png`) });

    // Cancel path: click Cancel -> modal closes, confirmBackupAndOverwrite=true was NOT called
    await page.locator('#mig-import-confirm-cancel').click();
    await settle(page, 200);
    assert.ok(!(await page.locator('#migration-import-overlay').evaluate(el => el.classList.contains('on'))), 'cancel closes import overlay');
    assert.deepEqual(confirmCalls, [false], 'cancel must not trigger confirmBackupAndOverwrite=true');

    // Re-open & Continue Import -> triggers confirmBackupAndOverwrite=true and shows backupPath
    await page.evaluate(async () => {
      const m = await import('/js/migrationPanel.js');
      m.openImportModal();
    });
    await settle(page, 200);
    await page.locator('#mig-import-choose-file').click();
    await settle(page, 200);
    await page.locator('.wsp-overlay .wsp-file').first().click();
    await page.locator('.wsp-overlay .wsp-pick').click();
    await settle(page, 150);
    await page.locator('#mig-import-submit').click();
    await settle(page, 250);
    await page.locator('#mig-import-confirm-go').click();
    await settle(page, 300);

    const backupPathText = await page.locator('#mig-backup-path').innerText();
    assert.ok(backupPathText.includes('.stand.bak-20261208-120500'), `backup path shown: ${backupPathText}`);
    await s.close();
  }

  // 4. Preview error surfacing (never silently render 0 B or empty "…" on backend failure)
  {
    const stubs = makeApiStubs({ canExport: true });
    stubs['/api/migration/pack'] = { status: 400, body: { ok: false, error: 'pack_failed', message: '模拟扫描失败' } };
    const s = await createSession(browser, {
      width: 1280,
      height: 860,
      deviceScaleFactor: 1,
      colorScheme: 'light',
      locale: 'zh-CN',
      apiStubs: stubs,
    });
    const { page } = s;
    await s.boot();
    await page.evaluate(async () => {
      const m = await import('/js/migrationPanel.js');
      await m.openPreviewModal();
    });
    await settle(page, 250);
    const errText = await page.locator('#mig-preview-error').innerText();
    assert.ok(errText.includes('模拟扫描失败'), `preview error must surface backend message, got: ${errText}`);
    await s.close();
  }

  console.log('PASS: data-pack-guards (de-host, lower settings pos, unified picker, running-agent guard, backup confirm light/dark, preview non-0B & error)');
} finally {
  await browser.close();
}
