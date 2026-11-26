import { chromium } from 'playwright';
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { resolve, extname } from 'node:path';
import assert from 'node:assert/strict';

const root = resolve(import.meta.dirname, '..');
const server = createServer(async (req, res) => {
  try {
    const name = resolve(root, '.' + new URL(req.url, 'http://local').pathname);
    if (!name.startsWith(root + '/')) throw Error('path');
    const type = { '.js': 'text/javascript', '.html': 'text/html', '.css': 'text/css' }[extname(name)] || 'application/octet-stream';
    const data = await readFile(name);
    res.writeHead(200, { 'Content-Type': type }); res.end(data);
  } catch { res.writeHead(404); res.end(); }
});
await new Promise(r => server.listen(0, '127.0.0.1', r));
let browser;
try {
  browser = await chromium.launch({ headless: true });
  for (const [label, viewport] of [['desktop', {width:1440,height:900}], ['mobile', {width:390,height:844}]]) {
    const page = await browser.newPage({ viewport, hasTouch: label === 'mobile' });
    await page.goto(`http://127.0.0.1:${server.address().port}/tests/fixtures/main-stream-render/harness.html`);
    await page.waitForFunction(() => window.__ready);
    await page.evaluate(async () => {
      const web = '/src/main/resources/web/js';
      const state = (await import(`${web}/state.js`)).default;
      window.sent = [];
      state.ws = { readyState: WebSocket.OPEN, send: s => window.sent.push(JSON.parse(s)) };
      const chat = await import(`${web}/chat.js`);
      chat.appendAiText('<report>请点击 {{takeover:abc-123}}</report>', {isRoot:true});
      chat.finishAi();
    });
    const card = page.locator('.takeover-card');
    assert.equal(await card.count(), 1, `${label}: live card`);
    if (process.env.BU_NEGATIVE !== 'elements') assert.equal(await card.locator('.fc-name').count(), 1, 'Pop card structure');
    const globe = card.locator('.fc-icon svg');
    assert.equal(await globe.count(), 1, 'browser SVG icon');
    const globeBox = await globe.boundingBox();
    assert(globeBox && globeBox.width > 0 && globeBox.height > 0, 'browser icon is visible');
    const icons = await page.evaluate(async () => { const {buildFileCard} = await import('/src/main/resources/web/js/popArtifacts.js'); return [document.querySelector('.takeover-card .fwd-btn').innerHTML, buildFileCard({name:'test.html',ext:'html'}).querySelector('.fwd-btn').innerHTML]; });
    assert.equal(icons[0], icons[1], 'same Pop forward button');
    const shots = process.env.BU_SHOTS;
    if (shots) await page.screenshot({ path: `${shots}/${label}-card.png` });
    await card.click();
    assert.deepEqual(await page.evaluate(() => window.sent[0]), {type:'browserTakeoverTicket',correlationId:'abc-123'});
    console.log(`${label}: live card and ticket request PASS`);
    await page.reload();
    await page.waitForFunction(() => window.__ready);
    await page.evaluate(async () => {
      const state = (await import('/src/main/resources/web/js/state.js')).default;
      window.sent = [];
      state.ws = { readyState: WebSocket.OPEN, send: s => window.sent.push(JSON.parse(s)) };
      document.querySelector('#chat').replaceChildren();
      const { restoreFromBackendHistory } = await import('/src/main/resources/web/js/persistence.js');
      restoreFromBackendHistory([{type:'ai', isRoot:true, text:'<report>历史 {{takeover:history-456}}</report>'}], {scrollToBottom:false});
    });
    await page.waitForSelector('.takeover-card');
    assert.equal(await page.locator('.takeover-card').count(), 1, `${label}: history card`);
    await page.locator('.takeover-card').click();
    assert.deepEqual(await page.evaluate(() => window.sent[0]), {type:'browserTakeoverTicket',correlationId:'history-456'});
    console.log(`${label}: history card and independent ticket PASS`);
    await page.evaluate(async () => {
      window.viewerSent = [];
      window.WebSocket = class {
        static OPEN = 1;
        readyState = 1;
        constructor() { window.viewerSocket = this; queueMicrotask(() => this.onopen?.()); }
        send(s) { window.viewerSent.push(JSON.parse(s)); }
        close() {}
      };
      const pane = document.createElement('div');
      const css = document.createElement('link'); css.rel = 'stylesheet'; css.href = '/src/main/resources/web/css/split.css'; document.head.append(css);
      pane.id = 'takeover-fixture';
      pane.style.cssText = 'position:fixed;inset:0;background:white;z-index:9999;padding:20px';
      document.body.append(pane);
      const { mountBrowserTakeover } = await import('/src/main/resources/web/js/viewers/browserTakeover.js');
      mountBrowserTakeover(pane, 'temporary-ticket', 'abc-123');
      window.viewerSocket.onmessage({data:JSON.stringify({type:'frame',frame:{metadata:{deviceWidth:800,deviceHeight:600},data:'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+tmfoAAAAASUVORK5CYII='}})});
      const img = pane.querySelector('img');
      img.style.width = 'min(100%, 800px)'; img.style.height = '400px';
    });
    assert.equal((await page.evaluate(() => window.viewerSent[0])).type, 'start');
    assert.equal(await page.locator('.takeover-select').count(), 1, 'element selection control');
    await page.locator('.takeover-select').click();
    assert(await page.evaluate(() => window.viewerSent.some(x => x.type === 'elements')));
    await page.evaluate(() => window.viewerSocket.onmessage({data:JSON.stringify({type:'elements',list:[{x:100,y:120,w:80,h:40,label:'目标',role:'button'}]})}));
    await page.getByRole('button', {name:'目标',exact:true}).click();
    assert(await page.evaluate(() => window.viewerSent.some(x => x.event?.type === 'mousePressed' && x.event.x === 140 && x.event.y === 140)));
    await page.locator('.takeover-select').click();
    if (shots) await page.screenshot({ path: `${shots}/${label}-viewer.png` });
    const img = page.locator('#takeover-fixture img');
    const before = await img.boundingBox();
    if (label === 'desktop') {
      await page.mouse.click(before.x + before.width / 2, before.y + before.height / 2);
      const pressed = await page.evaluate(() => window.viewerSent.filter(x => x.event?.type === 'mousePressed').at(-1)?.event);
      assert(Math.abs(pressed.x - 400) < 2 && Math.abs(pressed.y - 300) < 2, 'desktop mouse coordinates');
    } else {
      const cdp = await page.context().newCDPSession(page);
      const x = before.x + before.width / 2, y = before.y + before.height / 2;
      await cdp.send('Input.dispatchTouchEvent', {type:'touchStart',touchPoints:[{x,y,id:1}]});
      await cdp.send('Input.dispatchTouchEvent', {type:'touchMove',touchPoints:[{x,y:y-30,id:1}]});
      await cdp.send('Input.dispatchTouchEvent', {type:'touchEnd',touchPoints:[]});
      assert(await page.evaluate(() => window.viewerSent.some(x => x.event?.type === 'mouseWheel' && x.event.deltaY > 0)), 'touch drag scroll');
    }
    await page.locator('.takeover-zoom-in').click();
    if (label === 'mobile') {
      await page.locator('.takeover-more').click();
      await page.getByRole('button', {name:'平移画面'}).click();
      const rect = await img.boundingBox();
      const cdp = await page.context().newCDPSession(page);
      const x = 300, y = rect.y + Math.min(100, rect.height / 2);
      await cdp.send('Input.dispatchTouchEvent', {type:'touchStart',touchPoints:[{x,y,id:2}]});
      await cdp.send('Input.dispatchTouchEvent', {type:'touchMove',touchPoints:[{x:x-100,y,id:2}]});
      await cdp.send('Input.dispatchTouchEvent', {type:'touchEnd',touchPoints:[]});
      assert(await page.evaluate(() => document.querySelector('#takeover-fixture .takeover-viewport').scrollLeft > 0), 'touch pan scrolls viewport');
      await page.getByRole('button', {name:'平移画面'}).click();
      const moved = await img.boundingBox();
      await page.touchscreen.tap(180, y);
      const pressed = await page.evaluate(() => window.viewerSent.filter(x => x.event?.type === 'mousePressed').at(-1)?.event);
      assert(Math.abs(pressed.x - ((180 - moved.x) * 800 / moved.width)) < 2, 'pan and zoom coordinate mapping');
    }
    if (shots) await page.screenshot({ path: `${shots}/${label}-zoom.png` });
    if (label !== 'mobile') await page.locator('.takeover-more').click();
    await page.locator('.takeover-keyboard').click();
    await page.locator('#takeover-fixture textarea').fill('测试');
    await page.locator('#takeover-fixture textarea').press('Enter');
    assert(await page.evaluate(() => window.viewerSent.some(x => x.event?.type === 'insertText' && x.event.text === '测试')));
    assert(await page.evaluate(() => window.viewerSent.some(x => x.event?.type === 'keyDown' && x.event.key === 'Enter')));
    if (shots) await page.screenshot({ path: `${shots}/${label}-input.png` });
    console.log(`${label}: viewer input and zoom controls PASS`);
    await page.close();
  }
} finally { await browser?.close(); await new Promise(r => server.close(r)); }
