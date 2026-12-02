// Real CSS cascade check; NEBFLOW_WEB_ROOT selects an unchanged pre-fix source tree.
// canvas-ask-glass 批 2026-12-01 改判重钉（作者令「……改为，背景毛玻璃，消息不透明，
// 输入框毛玻璃」）：.ask-bub.user = 不透明 surface 实底（bg = --color-surface、零
// backdrop-filter）；#input-bar 参照腿保留 = 唯一玻璃配方（blur(24px) saturate(1.15)、
// α .16 底）—— 气泡不再消费 composer 材质（bubble-side 豁免账本 scripts/
// check-bubble-side.mjs __ask-bub 同批更新）。
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { loadPlaywright, launchBrowser, webRoot } from '../scripts/lib/visual-harness.mjs';
import assert from 'node:assert/strict';
const { mod } = loadPlaywright();
const { browser } = await launchBrowser(mod);
try {
  const page = await browser.newPage({ colorScheme: 'light' });
  const css = ['base.css', 'stand-tokens.css', 'sapphire.css', 'glass.css']
    .map(f => readFileSync(join(webRoot(), 'css', f), 'utf8')).join('\n');
  await page.setContent('<div id="input-bar"></div><div class="ask-dock"><div class="ask-bub user"></div></div><div id="probe-surface" style="background:var(--color-surface)"></div>');
  await page.addStyleTag({ content: css });
  const styles = await page.evaluate(() => {
    const pick = el => { const s = getComputedStyle(el); return { bg: s.backgroundColor, filter: s.backdropFilter }; };
    return {
      reference: pick(document.querySelector('#input-bar')),
      consumer: pick(document.querySelector('.ask-bub.user')),
      surface: pick(document.querySelector('#probe-surface')),
    };
  });
  console.log(JSON.stringify(styles));
  assert.equal(styles.consumer.bg, styles.surface.bg, 'ask user bubble must sit on the opaque surface base (--color-surface), canvas-ask-glass 2026-12-01');
  assert.equal(styles.consumer.filter, 'none', 'ask user bubble carries no backdrop blur (消息不透明)');
  assert.equal(styles.reference.filter, 'blur(24px) saturate(1.15)', 'composer reference keeps the single glass recipe');
  assert.notEqual(styles.reference.bg, styles.consumer.bg, 'bubble no longer consumes the translucent composer glass');
  console.log('PASS ask user bubble is the opaque surface base; composer stays the glass reference');
} finally { await browser.close(); }
