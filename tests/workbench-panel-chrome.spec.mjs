// Mobile workbench secondary-panel chrome and first-content clearance.
import { readFileSync } from 'node:fs';
import { loadPlaywright, launchBrowser, createSession, settle } from '../scripts/lib/visual-harness.mjs';
const cases = {
  projects: '.team-scroll', plugins: '#plugins-content', usage: '.ud-filters',
  graph: '.wiki-canvas', reminder: '.reminder-panel-body', daemon: '.daemon-panel-body',
  background: '.bg-section', settings: '#settings-content .set-card',
  'settings-stt': '.set-row', 'settings-ttl': '.set-row', me: '.mf-me-avatar-frame',
};
const { mod } = loadPlaywright();
const { browser } = await launchBrowser(mod);
let failures = 0;
for (const inset of [0, 47, 59]) for (const [id, selector] of Object.entries(cases)) {
  const session = await createSession(browser, { width: 390, height: 844, colorScheme: 'light', clock: 1793940000000, apiStubs: { '/api/nf-authcheck': { status: 204 }, '/api/plugins': { body: { plugins: [], rejected: [] } }, '/api/neblink/status': { body: { loggedIn: true, device: { name: 'fixture' }, peers: [] } } } });
  try {
    await session.page.route('**/*.css', async (route) => {
      const path = new URL(route.request().url()).pathname;
      const css = readFileSync(new URL(`../src/main/resources/web${path}`, import.meta.url), 'utf8');
      await route.fulfill({ status: 200, contentType: 'text/css', body: css.replace(/env\(safe-area-inset-top(?:\s*,\s*[^)]*)?\)/g, `${inset}px`) });
    });
    await session.boot({ config: { llm: { providers: {} }, features: { friends: true } } });
    await session.page.evaluate(async (pageId) => { const nav = await import('/js/mobile/navController.js'); nav.dockTo('workbench'); if (pageId.startsWith('settings-')) nav.pushPage('settings'); nav.pushPage(pageId); }, id);
    await session.page.locator(`.mobile-page[data-page="${id}"].live`).waitFor({ state: 'visible', timeout: 10000 });
    await settle(session.page, 500);
    const result = await session.page.evaluate(({ pageId, contentSelector }) => {
      const root = document.querySelector(`.mobile-page[data-page="${pageId}"].live`);
      const back = root.querySelector('.mobile-back-btn');
      const content = root.querySelector(contentSelector);
      const capsule = root.querySelector('.mobile-panel-capsule');
      const right = root.querySelector('.mobile-panel-actions');
      if (!back || !content) return { clearance: false, chrome: false, reason: 'missing back or content' };
      const c = content.getBoundingClientRect(), b = back.getBoundingClientRect();
      const hit = document.elementFromPoint(c.left + c.width / 2, c.top + 1);
      const clearance = c.width > 0 && c.height > 0 && c.top >= b.bottom && !!hit && (hit === content || content.contains(hit));
      const p = capsule?.getBoundingClientRect();
      const a = right?.getBoundingClientRect();
      return { clearance, chrome: !!p && !!a && p.width > 0 && p.left >= b.right && p.right <= a.left && right.children.length === 0, top: c.top, backBottom: b.bottom };
    }, { pageId: id, contentSelector: selector });
    for (const key of ['clearance', 'chrome']) { const pass = result[key]; console.log(`${pass ? 'PASS' : 'FAIL'} ${id} safe=${inset} ${key} ${JSON.stringify(result)}`); if (!pass) failures++; }
  } catch (error) { failures++; console.error(`FAIL ${id} setup ${error.message}`); }
  finally { await session.close(); }
}
for (const inset of [0, 47, 59]) {
  const session = await createSession(browser, { width: 390, height: 844, apiStubs: { '/api/neblink/status': { body: { loggedIn: true, device: { name: 'fixture' }, peers: [] } } } });
  try {
    await session.page.route('**/*.css', async (route) => {
      const path = new URL(route.request().url()).pathname;
      const css = readFileSync(new URL(`../src/main/resources/web${path}`, import.meta.url), 'utf8');
      await route.fulfill({ status: 200, contentType: 'text/css', body: css.replace(/env\(safe-area-inset-top(?:\s*,\s*[^)]*)?\)/g, `${inset}px`) });
    });
    await session.boot({ config: { llm: { providers: {} }, features: { friends: true } } });
    await session.page.evaluate(async () => { (await import('/js/friendGroups.js')).openCreateGroupDialog(); });
    await session.page.locator('#fm-group-create-overlay .fm-pick-back').waitFor({ state: 'visible' });
    await settle(session.page, 300);
    const top = await session.page.locator('#fm-group-create-overlay .fm-pick-back').evaluate((e) => e.getBoundingClientRect().top);
    const group = await session.page.evaluate(() => {
      const root = document.querySelector('#fm-group-create-overlay');
      const back = root.querySelector('.fm-pick-back').getBoundingClientRect();
      const title = root.querySelector('.fm-modal-title').getBoundingClientRect();
      const fab = root.querySelector('.fm-pick-fab').getBoundingClientRect();
      const slot = root.querySelector('.fm-pick-actions')?.getBoundingClientRect();
      return { chrome: !!slot && title.left >= back.right && title.right <= slot.left, fab: fab.right > innerWidth / 2 && fab.bottom > innerHeight / 2 };
    });
    const pass = top >= inset && group.chrome && group.fab;
    console.log(`${pass ? 'PASS' : 'FAIL'} group safe ${inset}: back top ${top} ${JSON.stringify(group)}`);
    if (!pass) failures++;
  } catch (error) { failures++; console.error(`FAIL group safe ${inset}: ${error.message}`); }
  finally { await session.close(); }
}
for (const inset of [0, 47, 59]) {
  const session = await createSession(browser, { width: 390, height: 844 });
  try {
    await session.page.route('**/*.css', async (route) => {
      const path = new URL(route.request().url()).pathname;
      const css = readFileSync(new URL(`../src/main/resources/web${path}`, import.meta.url), 'utf8');
      await route.fulfill({ status: 200, contentType: 'text/css', body: css.replace(/env\(safe-area-inset-top(?:\s*,\s*[^)]*)?\)/g, `${inset}px`) });
    });
    await session.boot({ config: { llm: { providers: {} }, features: {} } });
    await session.page.evaluate(async () => { (await import('/js/canvasFavoritesPage.js')).openFavoritesPage(); });
    // 手机面板顶栏单源批（2026-11-30）：收藏页顶栏 = 共享工厂壳（.mobile-back-btn
    // + .mobile-panel-capsule + .mobile-panel-actions），与其它详情页同一组件。
    await session.page.locator('#canvas-fav-page .mobile-back-btn').waitFor({ state: 'visible' });
    await settle(session.page, 300);
    const result = await session.page.evaluate((safe) => {
      const root = document.querySelector('#canvas-fav-page');
      const back = root.querySelector('.mobile-back-btn').getBoundingClientRect();
      const titleEl = root.querySelector('.mobile-panel-capsule');
      const title = titleEl.getBoundingClientRect();
      const search = root.querySelector('.cfp-search').getBoundingClientRect();
      const rightEl = root.querySelector('.mobile-panel-actions');
      const right = rightEl?.getBoundingClientRect();
      const range = document.createRange();
      range.selectNodeContents(titleEl);
      const texts = [...range.getClientRects()];
      const center = texts.length ? (texts[0].left + texts[0].right) / 2 : null;
      const overlap = (a, b) => a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top;
      const textClear = texts.length > 0 && [...(rightEl?.children || [])].every((child) => texts.every((rect) => !overlap(rect, child.getBoundingClientRect())));
      // 共享壳的居中契约 = 胶囊相对页面居中（left:50% + translateX(-50%)），
      // 且整颗胶囊收在返回键与动作槽之间。
      const pageRect = root.getBoundingClientRect();
      const expectedCenter = pageRect.left + pageRect.width / 2;
      return { clearance: back.top >= safe && search.top >= back.bottom, chrome: !!right && title.left >= back.right && title.right <= right.left && textClear && Math.abs(center - expectedCenter) <= 0.5 };
    }, inset);
    for (const key of ['clearance', 'chrome']) { console.log(`${result[key] ? 'PASS' : 'FAIL'} favorites safe=${inset} ${key}`); if (!result[key]) failures++; }
    const longTitleClear = await session.page.evaluate(() => {
      const title = document.querySelector('#canvas-fav-page .mobile-panel-capsule');
      const slot = document.querySelector('#canvas-fav-page .mobile-panel-actions');
      title.textContent = '这是用于检验右侧按钮安全净空的较长标题';
      const child = document.createElement('button');
      child.style.cssText = 'display:block;width:100%;height:100%';
      slot.appendChild(child);
      const range = document.createRange(); range.selectNodeContents(title);
      const b = child.getBoundingClientRect();
      return [...range.getClientRects()].every((r) => !(r.left < b.right && r.right > b.left && r.top < b.bottom && r.bottom > b.top));
    });
    console.log(`${longTitleClear ? 'PASS' : 'FAIL'} favorites safe=${inset} long-title-action`);
    if (!longTitleClear) failures++;
  } catch (error) { failures++; console.error(`FAIL favorites safe=${inset}: ${error.message}`); }
  finally { await session.close(); }
}
await browser.close();
if (failures) process.exitCode = 1;
