// desktop-write-bar.test.mjs — CU 写类管理条「全部放行」DOM 与接口接线规格。
// 直跑：node --test tests/desktop-write-bar.test.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';

/** 最小 DOM 桩（满足 desktopWriteBar.js 挂载/渲染/点击/断言）。 */
function makeDom() {
  const byId = new Map();
  class MiniEl {
    constructor(tag = 'div') {
      this.tagName = tag.toUpperCase();
      this.children = [];
      this.parentNode = null;
      this.attributes = new Map();
      this.dataset = {};
      this._classList = new Set();
      this._listeners = new Map();
      this._text = '';
      this.hidden = false;
      this.disabled = false;
      this.title = '';
      this.type = '';
    }
    set id(v) {
      this._id = v;
      if (v) byId.set(v, this);
    }
    get id() { return this._id || ''; }
    set className(v) {
      this._classList = new Set(String(v).split(/\s+/).filter(Boolean));
    }
    get className() { return [...this._classList].join(' '); }
    get classList() {
      const s = this._classList;
      return {
        add: (...c) => c.forEach((x) => s.add(x)),
        remove: (...c) => c.forEach((x) => s.delete(x)),
        toggle: (x, f) => (f === undefined ? (s.has(x) ? s.delete(x) : s.add(x)) : (f ? s.add(x) : s.delete(x))),
        contains: (x) => s.has(x),
      };
    }
    set textContent(v) { this._text = String(v ?? ''); }
    get textContent() {
      if (this.children.length === 0) return this._text;
      return this._text + this.children.map((c) => c.textContent).join('');
    }
    set innerHTML(v) {
      if (v === '') { this.children = []; this._text = ''; }
    }
    replaceChildren(...nodes) {
      this.children = [];
      this._text = '';
      for (const n of nodes) this.appendChild(n);
    }
    appendChild(child) {
      child.parentNode = this;
      this.children.push(child);
      return child;
    }
    setAttribute(k, v) { this.attributes.set(k, String(v)); }
    getAttribute(k) { return this.attributes.get(k) ?? null; }
    addEventListener(ev, fn) {
      if (!this._listeners.has(ev)) this._listeners.set(ev, []);
      this._listeners.get(ev).push(fn);
    }
    click() {
      for (const fn of this._listeners.get('click') || []) fn({ target: this, stopPropagation() {} });
    }
    querySelector(sel) { return this.querySelectorAll(sel)[0] || null; }
    querySelectorAll(sel) {
      const out = [];
      const cls = sel.startsWith('.') ? sel.slice(1) : null;
      const walk = (n) => {
        for (const c of n.children) {
          if ((cls && c.classList.contains(cls)) || (!cls && c.tagName.toLowerCase() === sel)) out.push(c);
          walk(c);
        }
      };
      walk(this);
      return out;
    }
  }
  const dropdown = new MiniEl('div');
  dropdown.id = 'bg-dropdown';
  return {
    dropdown,
    document: {
      getElementById: (id) => byId.get(id) || null,
      createElement: (tag) => new MiniEl(tag),
      body: new MiniEl('body'),
    },
  };
}

test('全部放行控件：默认关 → 点击打开直发 POST /api/desktop-write/allow-all → 状态灯/文案切换 → 关闭恢复 → 重启回落', async () => {
  const { dropdown, document } = makeDom();
  let serverState = {
    enabled: true,
    killAll: false,
    allowAll: false,
    stoppedSessions: [],
    allowedSessions: ['sess-alpha'],
    sessions: [],
  };
  const calls = [];
  const fakeFetch = async (url, init = {}) => {
    const method = (init.method || 'GET').toUpperCase();
    const body = init.body ? JSON.parse(init.body) : null;
    calls.push({ url, method, body });
    if (url === '/api/desktop-write/allow-all' && method === 'POST') {
      if (body.scope === 'all') serverState.allowAll = !!body.enabled;
      if (body.scope === 'session') {
        serverState.allowedSessions = body.enabled
          ? [...new Set([...serverState.allowedSessions, body.session])]
          : serverState.allowedSessions.filter((s) => s !== body.session);
      }
      return { ok: true, status: 200, json: async () => ({ ok: true }) };
    }
    if (url === '/api/desktop-write/status') {
      return { ok: true, status: 200, json: async () => ({ ...serverState }) };
    }
    return { ok: false, status: 404, json: async () => ({}) };
  };

  globalThis.document = document;
  globalThis.fetch = fakeFetch;
  let confirmCalled = false;
  globalThis.confirm = () => { confirmCalled = true; return true; };

  const mod = await import('../src/main/resources/web/js/desktopWriteBar.js');
  mod.mountDesktopWriteBar(dropdown);
  await mod.refreshDesktopWriteStatus();

  const bar = dropdown.querySelector('.bg-section-desktop-write');
  assert.ok(bar, '写类管理条必须挂载进 #bg-dropdown');
  assert.match(bar.querySelector('.dw-allow-state').textContent, /逐条确认|未放行/);
  assert.match(bar.querySelector('.dw-note').textContent, /逐条弹出确认卡/);
  assert.equal(bar.querySelectorAll('.dw-allowed-session-row').length, 1, '有会话档需逐行显示');

  // 点击打开全部放行（无二次确认弹窗）
  bar.querySelector('.dw-allow-btn').click();
  await new Promise((r) => setTimeout(r, 20));
  assert.equal(confirmCalled, false, '打开全部放行不得弹出二次确认弹窗');
  const postOn = calls.find((c) => c.url === '/api/desktop-write/allow-all' && c.body?.scope === 'all');
  assert.ok(postOn && postOn.body.enabled === true, '必须直发 POST /api/desktop-write/allow-all {scope:"all",enabled:true}');
  assert.match(bar.querySelector('.dw-allow-state').textContent, /全部放行已打开/);
  assert.match(bar.querySelector('.dw-allow-btn').textContent, /关闭全部放行/);
  assert.match(bar.querySelector('.dw-note').textContent, /全部放行已打开：免确认卡直行，急停／宿主／审计照常生效/);

  // 点击关闭全部放行
  bar.querySelector('.dw-allow-btn').click();
  await new Promise((r) => setTimeout(r, 20));
  const postOff = calls.filter((c) => c.url === '/api/desktop-write/allow-all' && c.body?.scope === 'all').pop();
  assert.equal(postOff.body.enabled, false);
  assert.match(bar.querySelector('.dw-allow-state').textContent, /逐条确认|未放行/);
  assert.match(bar.querySelector('.dw-note').textContent, /逐条弹出确认卡/);

  // 模拟后端重启后 allowAll 回到 false
  serverState.allowAll = false;
  serverState.allowedSessions = [];
  await mod.refreshDesktopWriteStatus();
  assert.match(bar.querySelector('.dw-allow-state').textContent, /逐条确认|未放行/);
  assert.equal(bar.querySelectorAll('.dw-allowed-session-row').length, 0);
});

test('定点负控：断开开关与接口的接线（POST 返回 404 / 未接线）⇒ 状态灯不得翻开，对应断言必红', async () => {
  const { dropdown, document } = makeDom();
  globalThis.document = document;
  globalThis.fetch = async (url) => {
    if (url === '/api/desktop-write/status') {
      return {
        ok: true,
        status: 200,
        json: async () => ({ enabled: true, killAll: false, allowAll: false, stoppedSessions: [], allowedSessions: [], sessions: [] }),
      };
    }
    return { ok: false, status: 404, json: async () => ({}) };
  };
  const mod = await import('../src/main/resources/web/js/desktopWriteBar.js');
  mod.mountDesktopWriteBar(dropdown);
  await mod.refreshDesktopWriteStatus();
  const bar = dropdown.querySelector('.bg-section-desktop-write');
  bar.querySelector('.dw-allow-btn').click();
  await new Promise((r) => setTimeout(r, 20));
  assert.doesNotMatch(bar.querySelector('.dw-allow-state').textContent, /全部放行已打开/, '接口断开时不得假装打开');
});
