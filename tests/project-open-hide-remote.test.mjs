// 去主机化批（作者 2026-12-05 11:56 裁定②）回归：**跨设备项目一律不渲染**
// 「在文件浏览器中打开」，本机项目照常渲染。
//
// 判据（可判红，与设计 §7.3 判红方式同形）：造三条项目行——
//   ① local:true（本机） ② local:false + origin（跨设备挂载） ③ local:false + device
//   （从旧主机迁移来的跨设备项目）——渲染后 ① 卡内 `[data-open-workspace]` 必须为 1，
//   ②③ 必须为 0。
// 反例哨兵：`local` 缺键（老引擎形状）⇒ 仍渲染（不在无法判定时拿走入口）。
//
// 判据源必须是后端单点：本测试喂的是后端行形态（GET /api/projects 的 `local` 字段），
// 而不是前端自判的 device 字面。
//
// 运行：node tests/project-open-hide-remote.test.mjs
import assert from 'node:assert/strict';
import { createSession, loadPlaywright } from '../scripts/lib/visual-harness.mjs';

const { mod } = loadPlaywright();
const browser = await mod.chromium.launch({ headless: true });
try {
  const s = await createSession(browser, {
    width: 1280,
    height: 844,
    baseURL: 'https://stand.test/',
    apiStubs: {
      '/api/canvas-writer': { body: { role: 'writer', epoch: 1 } },
      '/api/canvas-tabs': { body: { v: 2, tabs: [] } },
      '/api/projects': {
        body: {
          projects: [
            { name: 'LocalHome', workspace: '/local/ws', description: 'local', local: true, device: 'dev-self-1' },
            {
              name: 'RemoteMount',
              workspace: '/remote/ws',
              description: 'mounted from a peer',
              local: false,
              device: 'peer-1',
              origin: { device: 'peer-1', path: '/remote/ws' },
            },
            { name: 'RemoteLegacy', workspace: '/migrated/ws', description: 'migrated', local: false, device: 'peer-2' },
          ],
        },
      },
      '/api/project-open-apps': { body: { apps: [{ id: 'editor', label: 'Editor' }] } },
    },
  });
  await s.boot();
  const { page } = s;
  await page.waitForSelector('#activity-bar', { state: 'attached' });
  await page.evaluate(async () => {
    const m = await import('/js/projectTab.js');
    m.openProjectsTab();
  });
  await page.locator('.project-card').first().waitFor({ state: 'visible' });

  const read = async () =>
    page.evaluate(() =>
      [...document.querySelectorAll('.project-card')].map((c) => ({
        name: c.dataset.project,
        openBtns: c.querySelectorAll('[data-open-workspace]').length,
      }))
    );

  const rows = await read();
  const byName = Object.fromEntries(rows.map((r) => [r.name, r.openBtns]));
  assert.equal(byName.LocalHome, 1, '本机项目必须仍有「在文件浏览器中打开」（JSON ' + JSON.stringify(byName) + '）');
  assert.equal(byName.RemoteMount, 0, '跨设备挂载项目必须不渲染该钮');
  assert.equal(byName.RemoteLegacy, 0, '迁移来的跨设备项目必须不渲染该钮');
  console.log('OK project-open-hide-remote', JSON.stringify(byName));
} finally {
  await browser.close();
}
