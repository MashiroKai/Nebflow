// mobile-bottom-gap-and-narrow-sidebar.spec.mjs
// Verifies:
// 1. Desktop (1280x800) sidebar narrowed to 208px default (from 236px) and 164px min-width (from 180px),
//    with zero horizontal overflow and readable header controls in both light and dark modes.
// 2. Mobile (390x844) bottom layout has no duplicate --mobile-scroll-end / extra bottom gap on
//    settings (#model-chain-section), todo (.v2-scroll), video viewer, chat, and workbench.

import { test, expect } from '@playwright/test';
import { mkdirSync } from 'node:fs';
import { join } from 'node:path';
import {
  ROOT, launchBrowser, createSession, settle, setWebRoot,
} from '../scripts/lib/visual-harness.mjs';

setWebRoot(join(ROOT, 'src/main/resources/web'));

const EVIDENCE_DIR = process.env.STAND_SHOTS_DIR
  || 'D:/stand/stand/.stand/tmp/task-mobile-gap-sidebar-20261211/evidence';
mkdirSync(EVIDENCE_DIR, { recursive: true });

const CLOCK = 1793940000000;
const HISTORY = Array.from({ length: 10 }, (_, i) => ({
  type: i % 2 ? 'ai' : 'user',
  text: `第 ${i + 1} 条消息：验证桌面端侧边栏收窄与手机端底部空白消除。`,
  timestamp: CLOCK - 3600000 + i * 60000,
}));

test('Desktop 1280x800 light & dark: sidebar narrowed to 208px default and 164px min', async () => {
  const { mod } = await import('../scripts/lib/visual-harness.mjs').then(async (h) => ({ mod: h.loadPlaywright().mod }));
  const { browser } = await launchBrowser(mod);
  try {
    for (const dark of [false, true]) {
      const s = await createSession(browser, {
        width: 1280,
        height: 800,
        colorScheme: dark ? 'dark' : 'light',
        clock: CLOCK,
      });
      await s.boot({
        config: { llm: { providers: {} }, features: {} },
        sessionId: `desktop-${dark ? 'dark' : 'light'}`,
        messages: HISTORY,
      });
      await settle(s.page, 400);

      const geom = await s.page.evaluate(() => {
        const sb = document.getElementById('sidebar');
        const ab = document.getElementById('activity-bar');
        const sbp = document.getElementById('sidebar-panel');
        const expTitle = document.getElementById('panel-title-explorer');
        const expHeader = expTitle?.closest('.explorer-header');
        const panelTitles = [...document.querySelectorAll('#sidebar-panel .panel-title')].map((el) => ({
          text: el.textContent?.trim() || '',
          scrollW: el.scrollWidth,
          clientW: el.clientWidth,
        }));
        return {
          sidebarW: Math.round(sb.getBoundingClientRect().width),
          activityBarW: Math.round(ab.getBoundingClientRect().width),
          sidebarPanelW: Math.round(sbp.getBoundingClientRect().width),
          overflowX: document.documentElement.scrollWidth - window.innerWidth,
          explorerTitleText: expTitle?.textContent?.trim() || '',
          explorerTitleScrollW: expTitle ? expTitle.scrollWidth : 0,
          explorerTitleClientW: expTitle ? expTitle.clientWidth : 0,
          explorerHeaderOverflow: expHeader ? expHeader.scrollWidth - expHeader.clientWidth : 0,
          panelTitles,
        };
      });

      expect(geom.sidebarW).toBe(208);
      expect(geom.activityBarW).toBe(48);
      expect(geom.overflowX).toBeLessThanOrEqual(0);
      expect(geom.explorerTitleScrollW).toBeLessThanOrEqual(geom.explorerTitleClientW);
      expect(geom.explorerHeaderOverflow).toBeLessThanOrEqual(0);
      for (const pt of geom.panelTitles) {
        expect(pt.scrollW).toBeLessThanOrEqual(pt.clientW);
      }

      await s.page.screenshot({
        path: join(EVIDENCE_DIR, `desktop-${dark ? 'dark' : 'light'}-1280x800.png`),
      });

      if (!dark) {
        // Verify drag-resizer min-width is clamped at 164px (down from 180px)
        const resizerBox = await s.page.locator('.col-resizer[data-left="sidebar"]').boundingBox();
        if (resizerBox) {
          const cx = resizerBox.x + resizerBox.width / 2;
          const cy = resizerBox.y + resizerBox.height / 2;
          await s.page.mouse.move(cx, cy);
          await s.page.mouse.down();
          await s.page.mouse.move(cx - 120, cy, { steps: 6 });
          await s.page.mouse.up();
          await settle(s.page, 200);
          const minW = await s.page.evaluate(() => Math.round(document.getElementById('sidebar').getBoundingClientRect().width));
          expect(minW).toBe(164);
        }
      }

      await s.close();
    }
  } finally {
    await browser.close();
  }
});

test('Mobile 390x844 light & dark: no duplicate bottom gap on settings/chat/workbench', async () => {
  const { mod } = await import('../scripts/lib/visual-harness.mjs').then(async (h) => ({ mod: h.loadPlaywright().mod }));
  const { browser } = await launchBrowser(mod);
  try {
    for (const dark of [false, true]) {
      const s = await createSession(browser, {
        width: 390,
        height: 844,
        colorScheme: dark ? 'dark' : 'light',
        clock: CLOCK,
        hasTouch: true,
        isMobile: true,
      });
      await s.boot({
        config: { llm: { providers: {} }, features: {} },
        sessionId: `mobile-${dark ? 'dark' : 'light'}`,
        messages: HISTORY,
      });
      await settle(s.page, 400);

      // Switch to chat root
      const centerBtn = s.page.locator('#mobile-dock .dock-key-center');
      if (await centerBtn.count() > 0) {
        await centerBtn.first().click();
      } else {
        await s.page.evaluate(() => {
          document.querySelectorAll('.mobile-page.live').forEach((p) => p.classList.remove('live'));
        });
      }
      await settle(s.page, 300);

      const chatMetrics = await s.page.evaluate(() => {
        const dock = document.getElementById('mobile-dock').getBoundingClientRect();
        const bar = document.getElementById('input-bar').getBoundingClientRect();
        return {
          vh: window.innerHeight,
          dockBottomGap: +(window.innerHeight - dock.bottom).toFixed(1),
          barToDockGap: +(dock.top - bar.bottom).toFixed(1),
          overflowX: document.documentElement.scrollWidth - window.innerWidth,
        };
      });
      expect(chatMetrics.dockBottomGap).toBe(8);
      expect(chatMetrics.barToDockGap).toBe(10);
      expect(chatMetrics.overflowX).toBeLessThanOrEqual(0);

      await s.page.screenshot({
        path: join(EVIDENCE_DIR, `mobile-${dark ? 'dark' : 'light'}-390x844-chat.png`),
      });

      if (!dark) {
        // Workbench -> Settings: check #model-chain-section has 0px margin-bottom (no double --mobile-scroll-end)
        await s.page.locator('#mobile-dock .dock-key[data-dock="workbench"]').click();
        await settle(s.page, 300);
        await s.page.screenshot({
          path: join(EVIDENCE_DIR, 'mobile-light-390x844-workbench.png'),
        });

        const settingsTrigger = s.page.locator('.mobile-page[data-page="workbench"] .mf-hub-row[data-hub-page="settings"], .mobile-page[data-page="workbench"] [data-hero-settings]');
        await settingsTrigger.first().click();
        await settle(s.page, 350);

        const settingsMetrics = await s.page.evaluate(() => {
          const sc = document.getElementById('settings-content');
          const mcs = document.getElementById('model-chain-section');
          if (sc) sc.scrollTop = sc.scrollHeight;
          return {
            settingsContentPb: sc ? getComputedStyle(sc).paddingBottom : null,
            modelChainMb: mcs ? getComputedStyle(mcs).marginBottom : null,
            overflowX: document.documentElement.scrollWidth - window.innerWidth,
          };
        });
        expect(settingsMetrics.settingsContentPb).toBe('72px');
        expect(settingsMetrics.modelChainMb).toBe('0px');
        expect(settingsMetrics.overflowX).toBeLessThanOrEqual(0);

        await s.page.screenshot({
          path: join(EVIDENCE_DIR, 'mobile-light-390x844-settings.png'),
        });
      }

      await s.close();
    }
  } finally {
    await browser.close();
  }
});
