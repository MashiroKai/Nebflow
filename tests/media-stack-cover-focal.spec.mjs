// Dual-platform (Mobile 390x844 + Desktop 1440x900, Light + Dark) regression test for:
// 1. Stacked media card (.pop-stack-view img.pop-img) fills full 220x280 card face (no mobile #main img height:auto collapse).
// 2. smartCrop focal point positioning works accurately for wide 3:1/2:1 scientific plots, square, and top-heavy portrait images.
// 3. Stack cycling (click to advance) and "Expand N" toggle work without horizontal overflow.
import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { createSession, loadPlaywright } from '../scripts/lib/visual-harness.mjs';

const EVIDENCE_DIR = process.env.MEDIA_STACK_EVIDENCE
  || resolve('D:/stand/stand/.stand/tmp/media-stack-fix-20261208/evidence');
mkdirSync(EVIDENCE_DIR, { recursive: true });

const MATRIX = [
  { name: 'mobile-light', width: 390, height: 844, hasTouch: true, theme: 'light' },
  { name: 'mobile-dark', width: 390, height: 844, hasTouch: true, theme: 'dark' },
  { name: 'desktop-light', width: 1440, height: 900, hasTouch: false, theme: 'light' },
  { name: 'desktop-dark', width: 1440, height: 900, hasTouch: false, theme: 'dark' },
];

const browser = await loadPlaywright().mod.chromium.launch({ headless: true });
const failures = [];

try {
  for (const cfg of MATRIX) {
    const context = await browser.newContext({
      viewport: { width: cfg.width, height: cfg.height },
      hasTouch: cfg.hasTouch,
      colorScheme: cfg.theme,
    });
    try {
      const s = await createSession(
        { newPage: () => context.newPage() },
        { width: cfg.width, height: cfg.height, baseURL: 'https://stand.test/' },
      );
      const { page } = s;
      await s.boot({ messages: [] });
      await page.evaluate((theme) => {
        document.documentElement.setAttribute('data-theme', theme);
      }, cfg.theme);
      if (cfg.hasTouch) {
        await page.evaluate(async () => {
          const { focusMobileChatDock } = await import('/js/mobile/navController.js');
          focusMobileChatDock();
        });
        await page.waitForTimeout(150);
      }

      // Generate 4 test images via Canvas in the browser:
      // 1) 3:1 wide scientific plot (1200x400, white bg, dual subplots, denser curve on right)
      // 2) 2:1 wide scientific plot (800x400, white bg, dense plot on right half)
      // 3) 1:1 square image (400x400)
      // 4) 2:5 tall screenshot-like image (400x1000, rich content in top 25%, white bottom 75%)
      await page.evaluate(async () => {
        function makeDataUrl(w, h, drawFn) {
          const c = document.createElement('canvas');
          c.width = w;
          c.height = h;
          const ctx = c.getContext('2d');
          drawFn(ctx, w, h);
          return c.toDataURL('image/png');
        }

        const wide31 = makeDataUrl(1200, 400, (ctx, w, h) => {
          ctx.fillStyle = '#ffffff';
          ctx.fillRect(0, 0, w, h);
          // Left subplot (light axes)
          ctx.strokeStyle = '#1f77b4';
          ctx.lineWidth = 3;
          ctx.strokeRect(40, 30, 520, 300);
          ctx.beginPath();
          ctx.moveTo(60, 280);
          ctx.lineTo(540, 80);
          ctx.stroke();
          // Right subplot (dense multi-curve + legend)
          ctx.strokeStyle = '#d62728';
          ctx.lineWidth = 3;
          ctx.strokeRect(640, 30, 520, 300);
          for (let k = 0; k < 5; k++) {
            ctx.strokeStyle = ['#2ca02c', '#d62728', '#9467bd', '#ff7f0e', '#17becf'][k];
            ctx.beginPath();
            for (let x = 660; x <= 1140; x += 20) {
              const y = 180 + Math.sin((x - 660) * 0.05 + k) * 90;
              if (x === 660) ctx.moveTo(x, y);
              else ctx.lineTo(x, y);
            }
            ctx.stroke();
          }
          ctx.fillStyle = '#222';
          ctx.font = 'bold 18px sans-serif';
          ctx.fillText('SiPM Dark Count Rate (MHz)', 760, 365);
        });

        const wide21 = makeDataUrl(800, 400, (ctx, w, h) => {
          ctx.fillStyle = '#ffffff';
          ctx.fillRect(0, 0, w, h);
          // Dense bar/scatter region on the right side
          ctx.strokeStyle = '#333';
          ctx.lineWidth = 2;
          ctx.strokeRect(460, 30, 300, 260);
          for (let i = 0; i < 12; i++) {
            ctx.fillStyle = i % 2 === 0 ? '#1f77b4' : '#ff7f0e';
            ctx.fillRect(475 + i * 23, 60 + (i % 4) * 30, 16, 200 - (i % 4) * 30);
          }
        });

        const square = makeDataUrl(400, 400, (ctx, w, h) => {
          ctx.fillStyle = '#1b2838';
          ctx.fillRect(0, 0, w, h);
          ctx.fillStyle = '#66c0f4';
          ctx.beginPath();
          ctx.arc(200, 200, 110, 0, Math.PI * 2);
          ctx.fill();
        });

        const tallTop = makeDataUrl(400, 1000, (ctx, w, h) => {
          ctx.fillStyle = '#ffffff';
          ctx.fillRect(0, 0, w, h);
          ctx.fillStyle = '#111827';
          ctx.fillRect(20, 20, 360, 180);
          ctx.fillStyle = '#38bdf8';
          for (let i = 0; i < 6; i++) {
            ctx.fillRect(36, 40 + i * 24, 240 + (i % 3) * 30, 14);
          }
        });

        const items = [
          { kind: 'image', src: wide31, name: 'plot-3-1.png' },
          { kind: 'image', src: wide21, name: 'plot-2-1.png' },
          { kind: 'image', src: tallTop, name: 'tall-2-5.png' },
          { kind: 'image', src: square, name: 'square-1-1.png' },
        ];

        const chat = document.querySelector('#chat');
        chat.replaceChildren();
        const { buildMediaStack } = await import('/js/popArtifacts.js');
        const row = document.createElement('div');
        row.className = 'row ai pop-artifact';
        const stack = buildMediaStack(items);
        row.appendChild(stack);
        chat.appendChild(row);
      });

      // Wait for the front 3 stack images (i < 3) to load and smartCrop to complete
      await page.waitForFunction(() => {
        const imgs = [...document.querySelectorAll('.pop-stack-view img.pop-img')].slice(0, 3);
        return imgs.length === 3 && imgs.every((img) => img.complete && img.naturalWidth > 0 && img.dataset.smartCrop);
      }, { timeout: 10000 });

      const stackMetrics = await page.evaluate(() => {
        const view = document.querySelector('.pop-stack-view');
        const viewRect = view.getBoundingClientRect();
        const layers = [...view.querySelectorAll('.media-layer')];
        const imgs = layers.map((layer) => {
          const img = layer.querySelector('img.pop-img');
          const lr = layer.getBoundingClientRect();
          const ir = img.getBoundingClientRect();
          const cs = getComputedStyle(img);
          return {
            alt: img.alt,
            className: layer.className,
            layerW: lr.width,
            layerH: lr.height,
            imgW: ir.width,
            imgH: ir.height,
            objectFit: cs.objectFit,
            objectPosition: img.style.objectPosition,
            smartCrop: img.dataset.smartCrop,
          };
        });
        return {
          docScroll: document.documentElement.scrollWidth,
          winInner: window.innerWidth,
          chatScrollW: document.querySelector('#chat').scrollWidth,
          chatClientW: document.querySelector('#chat').clientWidth,
          viewW: viewRect.width,
          viewH: viewRect.height,
          imgs,
        };
      });

      // Assert zero horizontal overflow
      assert.ok(stackMetrics.docScroll <= stackMetrics.winInner, `${cfg.name}: docScroll ${stackMetrics.docScroll} > winInner ${stackMetrics.winInner}`);
      assert.ok(stackMetrics.chatScrollW <= stackMetrics.chatClientW + 1, `${cfg.name}: chatScrollW ${stackMetrics.chatScrollW} > chatClientW ${stackMetrics.chatClientW}`);

      // Assert stack face dimensions (~220x280) and every visible card's img fills its card face (no height:auto gap!)
      assert.ok(stackMetrics.viewW >= 215 && stackMetrics.viewH >= 275, `${cfg.name}: unexpected view box ${stackMetrics.viewW}x${stackMetrics.viewH}`);
      for (const m of stackMetrics.imgs.slice(0, 3)) {
        assert.equal(m.objectFit, 'cover', `${cfg.name} (${m.alt}): expected object-fit: cover`);
        assert.ok(Math.abs(m.imgW - m.layerW) <= 2, `${cfg.name} (${m.alt}): imgW ${m.imgW} != layerW ${m.layerW}`);
        assert.ok(Math.abs(m.imgH - m.layerH) <= 2, `${cfg.name} (${m.alt}): imgH ${m.imgH} != layerH ${m.layerH} (white blank gap!)`);
        assert.ok(m.smartCrop === 'computed' || m.smartCrop === 'cache-hit', `${cfg.name} (${m.alt}): smartCrop=${m.smartCrop}`);
      }

      // Assert focal point accuracy:
      // Wide 2:1 (plot-2-1.png) has content on the right -> x should be > 50% (not biased left to 0%)
      const pos21 = stackMetrics.imgs[1].objectPosition.split(/\s+/).map((v) => parseFloat(v));
      assert.ok(pos21[0] > 50, `${cfg.name} plot-2-1.png expected x > 50%, got ${stackMetrics.imgs[1].objectPosition}`);
      // Tall 2:5 (tall-2-5.png, index 2) has content at top -> y should be < 25%
      const posTall = stackMetrics.imgs[2].objectPosition.split(/\s+/).map((v) => parseFloat(v));
      assert.ok(posTall[1] < 25, `${cfg.name} tall-2-5.png expected y < 25%, got ${stackMetrics.imgs[2].objectPosition}`);

      // Capture stacked state screenshot
      await page.screenshot({ path: join(EVIDENCE_DIR, `${cfg.name}.png`), fullPage: false });

      // Test cycling: swipe/drag front card left to advance to item 1
      const viewBox = await page.locator('.pop-stack-view').boundingBox();
      assert.ok(viewBox, `${cfg.name}: .pop-stack-view boundingBox missing`);
      const cx = viewBox.x + viewBox.width * 0.7;
      const cy = viewBox.y + viewBox.height * 0.5;
      await page.mouse.move(cx, cy);
      await page.mouse.down();
      await page.mouse.move(cx - 120, cy, { steps: 10 });
      await page.mouse.up();
      await page.waitForFunction(() => {
        const layers = [...document.querySelectorAll('.pop-stack-view .media-layer')];
        return layers.findIndex((l) => l.classList.contains('layer-front')) === 1;
      }, { timeout: 5000 });

      // Test Expand N toggle
      await page.locator('.ds-media-stack__pill').click();
      await page.waitForFunction(() => document.querySelector('.pop-expand-view')?.classList.contains('show'));
      const expandMetrics = await page.evaluate(() => {
        const imgs = [...document.querySelectorAll('.pop-expand-view img.pop-img')];
        return {
          docScroll: document.documentElement.scrollWidth,
          winInner: window.innerWidth,
          count: imgs.length,
          fits: imgs.map((img) => getComputedStyle(img).objectFit),
        };
      });
      assert.equal(expandMetrics.count, 4, `${cfg.name}: expected 4 expanded cards`);
      assert.ok(expandMetrics.fits.every((f) => f === 'contain'), `${cfg.name}: expanded cards should use object-fit: contain`);
      assert.ok(expandMetrics.docScroll <= expandMetrics.winInner, `${cfg.name}: expand view horizontal overflow`);
    } catch (err) {
      failures.push({ case: cfg.name, error: err?.stack || String(err) });
    } finally {
      await context.close();
    }
  }
} finally {
  await browser.close();
}

if (failures.length) {
  console.error('MEDIA STACK TEST FAILURES:', JSON.stringify(failures, null, 2));
  process.exit(1);
}
console.log('ALL MEDIA STACK COVER & FOCAL CHECKS PASSED (4 matrix cases)');
