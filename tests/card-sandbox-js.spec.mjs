#!/usr/bin/env node
// card-sandbox-js.spec.mjs — Card 卡片沙箱「document 级 JS 是否执行」实证件
// （缺陷 3，作者 2026-12-11 令）。
//
// 作者报告：`Card` 工具文档承诺 HTML + CSS + JS，实测「document 级 JS 不执行」，
// 交互卡片按钮死掉。本 spec 用**真隔离实例 + 真浏览器**（page 由
// tests/harness/isolated-browser.mjs 起，零宿主接触）把这条读成二值判据：
// 直接走产品的真渲染入口 `cardRegistry.renderWithRegistry(container, {html,title})`
// —— 就是 Card 工具载荷落地的那条路（cardRegistry.js:855-859），没有任何 stub：
//
//   C1 载荷落地：`iframe[data-nf-card-id]` 在场（沙箱面真的建起来了）
//   C2 沙箱属性：`sandbox="allow-scripts allow-same-origin"`（脚本 + 同源，逐字）
//   C3 内联 `<script>` 解析期执行：`contentWindow.__nfProbe.docBound === true`
//   C4 document 级监听可用：卡片内点击按钮 ⇒ `document` 上的委托监听累加计数
//   C5 DOMContentLoaded 腿：文档 load 完成后 `__nfProbe.ready === true`
//   C6 交互结果回写真实 DOM：#n 文本随点击变化（按钮不是死的）
//   C7 无沙箱违例：页面 console 里没有 CSP / sandbox 相关报错
//
// Run: node tests/card-sandbox-js.spec.mjs          （退出码 0 = 全绿）
//      node tests/card-sandbox-js.spec.mjs --json

import { withIsolatedBrowser } from './harness/isolated-browser.mjs';

const JSON_OUT = process.argv.includes('--json');
let checks = 0;
let failures = 0;
const rows = [];
const ok = (name, cond, extra = '') => {
  checks++;
  if (!cond) failures++;
  rows.push({ name, pass: Boolean(cond), extra });
  if (!JSON_OUT) console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${extra ? `  — ${extra}` : ''}`);
};

// 载荷：内联脚本在解析期就绑 document 级委托监听，同时留可读探针。
const CARD_HTML = `
<h3 id="t">CARD-JS-PROBE</h3>
<button id="b" type="button">+1</button>
<span id="n">0</span>
<script>
  window.__nfProbe = { docBound: false, clicks: 0, ready: false };
  document.addEventListener('click', function (e) {
    var t = e.target;
    if (t && t.id === 'b') {
      window.__nfProbe.clicks += 1;
      document.getElementById('n').textContent = String(window.__nfProbe.clicks);
    }
  });
  window.__nfProbe.docBound = true;
  document.addEventListener('DOMContentLoaded', function () { window.__nfProbe.ready = true; });
</script>`;

await withIsolatedBrowser(async ({ inst, browser }) => {
  const page = await browser.newPage({ login: true });
  const pageErrors = [];
  // 卡片归属的报错面：**只认 srcdoc 文档自己发出的** console 报错（location = about:srcdoc）。
  // 页面级噪音（例如 `/api/nf-reach` 打到 LAN 地址违反 CSP connect-src —— 与卡片无关的
  // 既存面）不算到卡片头上，否则判据会把别人的红记在 Card 上。
  const cardDocErrors = [];
  page.on('pageerror', (e) => pageErrors.push(String(e.message || e).slice(0, 200)));
  page.on('console', (m) => {
    if (m.type() !== 'error') return;
    const line = m.text().slice(0, 200);
    pageErrors.push('console: ' + line);
    const url = (m.location() && m.location().url) || '';
    if (url.startsWith('about:srcdoc') || url.includes('srcdoc')) cardDocErrors.push(line);
  });
  await page.waitForSelector('#activity-bar', { state: 'attached', timeout: 30_000 });

  // 真渲染入口（Card 工具载荷的落地路径）；容器挂真实文档、留出可视面积，
  // 因该渲染器用 IntersectionObserver 懒挂 srcdoc（不可见 = 永不挂载）。
  await page.evaluate(async (html) => {
    const mod = await import('/js/cardRegistry.js');
    document.getElementById('__nf_card_probe')?.remove();
    const host = document.createElement('div');
    host.id = '__nf_card_probe';
    host.style.cssText = 'position:fixed;left:0;top:120px;width:420px;min-height:200px;z-index:99999;background:var(--color-bg);';
    document.body.appendChild(host);
    mod.resetCardAccumulator?.();
    window.__nfRendered = mod.renderWithRegistry(host, { html, title: 'CARD-JS-PROBE' });
  }, CARD_HTML);

  await page.waitForSelector('#__nf_card_probe iframe[data-nf-card-id]', { state: 'attached', timeout: 20_000 })
    .catch(() => {});
  const iframeInfo = await page.evaluate(() => {
    const f = document.querySelector('#__nf_card_probe iframe[data-nf-card-id]');
    if (!f) return null;
    return { sandbox: f.getAttribute('sandbox'), hasSrcdoc: Boolean(f.getAttribute('srcdoc')), rect: (({ width, height }) => ({ w: Math.round(width), h: Math.round(height) }))(f.getBoundingClientRect()) };
  });
  ok('C1 卡片沙箱 iframe 在场', Boolean(iframeInfo), iframeInfo ? `rect=${JSON.stringify(iframeInfo.rect)}` : 'iframe 未出现');
  ok('C2 沙箱属性 = allow-scripts allow-same-origin', iframeInfo?.sandbox === 'allow-scripts allow-same-origin',
    `sandbox=${iframeInfo?.sandbox}`);
  ok('C2b srcdoc 已挂载（懒挂载真的发生）', Boolean(iframeInfo?.hasSrcdoc));

  // 等文档 load（srcdoc 文档解析 + 脚本执行完毕）
  const probe = await page.evaluate(async () => {
    const f = document.querySelector('#__nf_card_probe iframe[data-nf-card-id]');
    if (!f) return { error: 'no-iframe' };
    const d = f.contentDocument;
    if (!d) return { error: 'no-contentDocument（非同源 ⇒ 沙箱缺 allow-same-origin）' };
    const deadline = Date.now() + 10_000;
    while (Date.now() < deadline) {
      if (d.readyState === 'complete' && f.contentWindow.__nfProbe) break;
      await new Promise((r) => setTimeout(r, 100));
    }
    const p = f.contentWindow.__nfProbe || null;
    return {
      readyState: d.readyState,
      probe: p ? { docBound: p.docBound, clicks: p.clicks, ready: p.ready } : null,
      n: d.getElementById('n')?.textContent ?? null,
      scriptsRan: d.querySelectorAll('script').length,
    };
  });
  ok('C3 内联 script 解析期执行（document 级监听已绑）', probe.probe?.docBound === true, JSON.stringify(probe.probe ?? probe.error));
  ok('C5 DOMContentLoaded 腿执行', probe.probe?.ready === true, `readyState=${probe.readyState} ready=${probe.probe?.ready}`);

  // 真点击（跨 iframe 边框）：按钮 → document 委托监听 → DOM 回写
  const frame = page.frameLocator('#__nf_card_probe iframe[data-nf-card-id]');
  let clickErr = '';
  try {
    await frame.locator('#b').click({ timeout: 8000 });
    await frame.locator('#b').click({ timeout: 8000 });
  } catch (e) { clickErr = String(e).slice(0, 200); }
  const after = await page.evaluate(() => {
    const f = document.querySelector('#__nf_card_probe iframe[data-nf-card-id]');
    const w = f && f.contentWindow;
    return { clicks: w?.__nfProbe?.clicks ?? null, n: w?.document?.getElementById('n')?.textContent ?? null };
  });
  ok('C4 document 级委托监听收到点击', after.clicks === 2, `clicks=${after.clicks}${clickErr ? ' clickErr=' + clickErr : ''}`);
  ok('C6 交互回写真实 DOM（按钮非死件）', after.n === '2', `#n=${after.n}`);

  // C7 的判据面：**卡片文档自身**的报错（location = about:srcdoc）。页面既存噪音
  // （如 `/api/nf-reach` 的 LAN CSP 面）不计入；另把「页面级增量」当信息打印出来。
  ok('C7 卡片文档自身无 CSP / 脚本 / 沙箱报错', cardDocErrors.length === 0,
    cardDocErrors.slice(0, 2).join(' | ') || `页面级报错 ${pageErrors.length} 条（含既存噪音，非卡片归属）`);
}, { quiet: JSON_OUT });

if (JSON_OUT) console.log(JSON.stringify({ checks, failures, rows }, null, 2));
else console.log(`\n${failures === 0 ? 'GREEN' : 'RED'}  checks=${checks} failures=${failures}`);
process.exit(failures === 0 ? 0 : 1);
