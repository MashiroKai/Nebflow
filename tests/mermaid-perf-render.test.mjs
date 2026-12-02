import test from 'node:test';
import assert from 'node:assert/strict';

// ── 轻量可控 DOM + 假计时器 + 可控 IntersectionObserver 夹具 ─────────────
function createHarness() {
  let now = 0;
  let nextTimerId = 1;
  /** @type {Map<number, { fn: Function, at: number }>} */
  const timers = new Map();

  const fakeSetTimeout = (fn, ms = 0) => {
    const id = nextTimerId++;
    timers.set(id, { fn, at: now + Math.max(0, Number(ms) || 0) });
    return id;
  };
  const fakeClearTimeout = (id) => {
    timers.delete(id);
  };

  async function flushMicrotasks(rounds = 8) {
    for (let i = 0; i < rounds; i++) await Promise.resolve();
  }

  async function advanceTimersBy(ms) {
    const target = now + ms;
    while (timers.size > 0) {
      let earliest = null;
      for (const [id, entry] of timers.entries()) {
        if (entry.at <= target && (!earliest || entry.at < earliest.at)) {
          earliest = { id, ...entry };
        }
      }
      if (!earliest) break;
      timers.delete(earliest.id);
      now = earliest.at;
      earliest.fn();
      await flushMicrotasks();
    }
    now = target;
    await flushMicrotasks();
  }

  // Minimal DOM Element implementation sufficient for fenceKit / mermaidRenderer / svgInk
  class FakeNode {
    constructor(nodeType, tagName = '') {
      this.nodeType = nodeType;
      this.tagName = tagName.toUpperCase();
      this.nodeName = this.tagName;
      this.namespaceURI = 'http://www.w3.org/1999/xhtml';
      this.parentNode = null;
      this.parentElement = null;
      /** @type {FakeNode[]} */
      this.childNodes = [];
      /** @type {Map<string, string>} */
      this._attrs = new Map();
      this._classes = new Set();
      this._text = '';
      this.clientWidth = 640;
      this.scrollTop = 0;
      this.isConnected = false;
      this._listeners = new Map();
      this._computedFill = 'rgb(230, 237, 245)';
      this._computedBg = 'rgb(18, 22, 30)';
      const styleMap = new Map();
      this.style = new Proxy(styleMap, {
        get(t, prop) {
          if (prop === 'setProperty') return (k, v) => t.set(k, String(v));
          if (prop === 'removeProperty') return (k) => t.delete(k);
          if (prop === 'getPropertyValue') return (k) => t.get(k) || '';
          return t.get(String(prop)) || '';
        },
        set(t, prop, val) {
          t.set(String(prop), String(val));
          return true;
        },
      });
      this.classList = {
        add: (...cls) => cls.forEach((c) => this._classes.add(c)),
        remove: (...cls) => cls.forEach((c) => this._classes.delete(c)),
        contains: (c) => this._classes.has(c),
      };
    }

    set className(v) {
      this._classes = new Set(String(v || '').split(/\s+/).filter(Boolean));
    }
    get className() {
      return [...this._classes].join(' ');
    }
    set textContent(v) {
      this._text = String(v ?? '');
      this.childNodes = [];
    }
    get textContent() {
      if (this.childNodes.length === 0) return this._text;
      return this.childNodes.map((c) => c.textContent).join('');
    }
    setAttribute(k, v) {
      if (k === 'class') this.className = v;
      this._attrs.set(k, String(v));
    }
    getAttribute(k) {
      if (k === 'class') return this.className || null;
      return this._attrs.has(k) ? this._attrs.get(k) : null;
    }
    hasAttribute(k) {
      return this._attrs.has(k);
    }
    removeAttribute(k) {
      this._attrs.delete(k);
    }
    get attributes() {
      return [...this._attrs.entries()].map(([name, value]) => ({ name, value }));
    }
    appendChild(child) {
      if (child.parentNode) child.parentNode.removeChild(child);
      child.parentNode = this;
      child.parentElement = this;
      this._propagateConnected(child, this.isConnected);
      this.childNodes.push(child);
      return child;
    }
    removeChild(child) {
      const idx = this.childNodes.indexOf(child);
      if (idx >= 0) this.childNodes.splice(idx, 1);
      child.parentNode = null;
      child.parentElement = null;
      this._propagateConnected(child, false);
      return child;
    }
    remove() {
      if (this.parentNode) this.parentNode.removeChild(this);
    }
    replaceChildren(...nodes) {
      for (const c of [...this.childNodes]) this.removeChild(c);
      for (const n of nodes) this.appendChild(n);
    }
    _propagateConnected(node, connected) {
      node.isConnected = connected;
      for (const c of node.childNodes) this._propagateConnected(c, connected);
    }
    cloneNode(deep = false) {
      const copy = new FakeNode(this.nodeType, this.tagName);
      copy.namespaceURI = this.namespaceURI;
      copy._attrs = new Map(this._attrs);
      copy._classes = new Set(this._classes);
      copy._text = this._text;
      copy._computedFill = this._computedFill;
      if (deep) {
        for (const c of this.childNodes) copy.appendChild(c.cloneNode(true));
      }
      return copy;
    }
    addEventListener(ev, fn) {
      if (!this._listeners.has(ev)) this._listeners.set(ev, []);
      this._listeners.get(ev).push(fn);
    }
    getBoundingClientRect() {
      return { x: 0, y: 0, width: 640, height: 120, top: 0, left: 0, right: 640, bottom: 120 };
    }
    closest(sel) {
      const parts = sel.split(',').map((s) => s.trim().replace(/^\./, ''));
      let cur = this;
      while (cur) {
        for (const cls of parts) {
          if (cur._classes && cur._classes.has(cls)) return cur;
        }
        cur = cur.parentElement;
      }
      return null;
    }
    matches(sel) {
      // Supports ".nf-mermaid:not([data-mermaid-state])" and simple class/attr selectors
      const m = /^\.([a-zA-Z0-9_-]+)(?::not\(\[([a-zA-Z0-9_-]+)\]\))?$/.exec(sel.trim());
      if (m) {
        if (!this._classes.has(m[1])) return false;
        if (m[2] && this.hasAttribute(m[2])) return false;
        return true;
      }
      return false;
    }
    querySelectorAll(sel) {
      const out = [];
      const selectors = sel.split(',').map((s) => s.trim());
      const visit = (node) => {
        for (const child of node.childNodes) {
          if (selectors.some((s) => matchSimple(child, s, node))) out.push(child);
          visit(child);
        }
      };
      visit(this);
      return out;
    }
    querySelector(sel) {
      return this.querySelectorAll(sel)[0] || null;
    }
  }

  function matchSimple(el, sel, scopeRoot) {
    if (!el || el.nodeType !== 1) return false;
    if (sel.startsWith(':scope > ')) {
      if (el.parentNode !== scopeRoot) return false;
      sel = sel.slice(':scope > '.length).trim();
    }
    if (sel === '*') return true;
    if (sel === 'text' || sel === 'tspan' || sel === 'svg' || sel === 'script' || sel === 'foreignObject' || sel === 'parsererror') {
      return el.tagName.toLowerCase() === sel.toLowerCase();
    }
    if (sel.startsWith('.')) {
      const m = /^\.([a-zA-Z0-9_-]+)(?:\[([a-zA-Z0-9_-]+)="([^"]+)"\])?$/.exec(sel);
      if (m) {
        if (!el._classes.has(m[1])) return false;
        if (m[2] && el.getAttribute(m[2]) !== m[3]) return false;
        return true;
      }
      const mNot = /^\.([a-zA-Z0-9_-]+):not\(\[([a-zA-Z0-9_-]+)\]\)$/.exec(sel);
      if (mNot) {
        return el._classes.has(mNot[1]) && !el.hasAttribute(mNot[2]);
      }
    }
    return false;
  }

  const docEl = new FakeNode(1, 'html');
  docEl.isConnected = true;
  docEl.style.setProperty('--sapphire', '91 127 191');
  docEl.style.setProperty('--color-text', 'rgb(230, 237, 245)');

  const headEl = new FakeNode(1, 'head');
  const bodyEl = new FakeNode(1, 'body');
  docEl.appendChild(headEl);
  docEl.appendChild(bodyEl);

  let bodyAppendCount = 0;
  const origBodyAppend = bodyEl.appendChild.bind(bodyEl);
  bodyEl.appendChild = (child) => {
    bodyAppendCount++;
    return origBodyAppend(child);
  };

  const scroller = new FakeNode(1, 'div');
  scroller.className = 'canvas-md-scroll';
  bodyEl.appendChild(scroller);

  // Controllable IntersectionObserver
  const ioInstances = [];
  class FakeIntersectionObserver {
    constructor(cb, opts) {
      this.cb = cb;
      this.opts = opts;
      this.observed = new Set();
      ioInstances.push(this);
    }
    observe(el) { this.observed.add(el); }
    unobserve(el) { this.observed.delete(el); }
    disconnect() { this.observed.clear(); }
    trigger(entries) {
      this.cb(entries.map((e) => ({ target: e.target, isIntersecting: !!e.isIntersecting })));
    }
  }

  class FakeMutationObserver {
    constructor(cb) { this.cb = cb; }
    observe() {}
    disconnect() {}
  }

  class FakeDOMParser {
    parseFromString(str) {
      const doc = new FakeNode(9, '#document');
      const svg = new FakeNode(1, 'svg');
      svg.namespaceURI = 'http://www.w3.org/2000/svg';
      svg.setAttribute('viewBox', '0 0 400 200');
      const text = new FakeNode(1, 'text');
      text.namespaceURI = 'http://www.w3.org/2000/svg';
      text.textContent = str.slice(0, 24);
      svg.appendChild(text);
      doc.documentElement = svg;
      doc.appendChild(svg);
      return doc;
    }
  }

  let renderCalls = 0;
  let initCalls = 0;
  const fakeMermaid = {
    initialize() { initCalls++; },
    async render(id, src) {
      renderCalls++;
      return { svg: `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 400 200"><text>${src}</text></svg>` };
    },
  };

  globalThis.setTimeout = fakeSetTimeout;
  globalThis.clearTimeout = fakeClearTimeout;
  globalThis.requestAnimationFrame = (cb) => fakeSetTimeout(cb, 16);
  globalThis.IntersectionObserver = FakeIntersectionObserver;
  globalThis.MutationObserver = FakeMutationObserver;
  globalThis.DOMParser = FakeDOMParser;
  globalThis.getComputedStyle = (el) => ({
    fill: el._computedFill || 'rgb(230, 237, 245)',
    backgroundColor: el._computedBg || 'rgb(18, 22, 30)',
    color: 'rgb(230, 237, 245)',
    getPropertyValue: (k) => (el === docEl ? (k === '--sapphire' ? '91 127 191' : k === '--color-text' ? 'rgb(230, 237, 245)' : '') : ''),
  });
  globalThis.document = {
    documentElement: docEl,
    head: headEl,
    body: bodyEl,
    hidden: false,
    createElement: (tag) => new FakeNode(1, tag),
    importNode: (node, deep) => node.cloneNode(deep),
    querySelectorAll: (sel) => docEl.querySelectorAll(sel),
  };
  globalThis.localStorage = {
    getItem: () => null,
    setItem: () => {},
    removeItem: () => {},
  };
  globalThis.window = {
    matchMedia: () => ({ matches: true, addEventListener() {}, addListener() {} }),
    mermaid: fakeMermaid,
    MutationObserver: FakeMutationObserver,
    localStorage: globalThis.localStorage,
    scrollY: 0,
  };

  function makeMermaidBlock(src) {
    const el = new FakeNode(1, 'div');
    el.className = 'nf-mermaid';
    el.setAttribute('data-mermaid-src', src);
    const body = new FakeNode(1, 'div');
    body.className = 'nf-mermaid-body';
    const ph = new FakeNode(1, 'div');
    ph.className = 'nf-mermaid-ph';
    body.appendChild(ph);
    el.appendChild(body);
    scroller.appendChild(el);
    return el;
  }

  return {
    scroller,
    ioInstances,
    makeMermaidBlock,
    advanceTimersBy,
    flushMicrotasks,
    getStats: () => ({ renderCalls, initCalls, bodyAppendCount }),
    resetStats: () => { renderCalls = 0; initCalls = 0; bodyAppendCount = 0; },
  };
}

const h = createHarness();
const { armMermaidAutoHydrate, hydrateMermaidIn } = await import('../src/main/resources/web/js/mermaidRenderer.js');
armMermaidAutoHydrate();
const io = () => h.ioInstances[0];

test('1. 视口外不渲染：未进入可控视口的块保持 pending 且不调用 mermaid.render', async () => {
  h.resetStats();
  const blocks = [
    h.makeMermaidBlock('flowchart LR\n  V1-->V2'),
    h.makeMermaidBlock('flowchart LR\n  V3-->V4'),
    h.makeMermaidBlock('flowchart LR\n  O1-->O2'),
    h.makeMermaidBlock('flowchart LR\n  O3-->O4'),
    h.makeMermaidBlock('flowchart LR\n  O5-->O6'),
  ];
  hydrateMermaidIn(h.scroller);
  assert.ok(io(), 'IntersectionObserver should be created on first hydrate');
  assert.equal(blocks[0].getAttribute('data-mermaid-state'), 'pending');
  assert.equal(blocks[4].getAttribute('data-mermaid-state'), 'pending');

  io().trigger([
    { target: blocks[0], isIntersecting: true },
    { target: blocks[1], isIntersecting: true },
  ]);
  await h.advanceTimersBy(100);

  assert.equal(blocks[0].getAttribute('data-mermaid-state'), 'done');
  assert.equal(blocks[1].getAttribute('data-mermaid-state'), 'done');
  assert.equal(blocks[2].getAttribute('data-mermaid-state'), 'pending');
  assert.equal(blocks[3].getAttribute('data-mermaid-state'), 'pending');
  assert.equal(blocks[4].getAttribute('data-mermaid-state'), 'pending');
  assert.equal(h.getStats().renderCalls, 2);
});

test('2. 同一图只渲染一次：同源码新块与幂等重水合命中内容哈希缓存', async () => {
  h.resetStats();
  const first = h.makeMermaidBlock('flowchart LR\n  DUP1-->DUP2');
  hydrateMermaidIn(h.scroller);
  io().trigger([{ target: first, isIntersecting: true }]);
  await h.advanceTimersBy(50);
  assert.equal(first.getAttribute('data-mermaid-state'), 'done');
  assert.equal(h.getStats().renderCalls, 1);

  const second = h.makeMermaidBlock('flowchart LR\n  DUP1-->DUP2');
  hydrateMermaidIn(h.scroller);
  io().trigger([{ target: second, isIntersecting: true }]);
  await h.advanceTimersBy(50);
  assert.equal(second.getAttribute('data-mermaid-state'), 'done');
  assert.ok(second.querySelector('svg'), 'cached hit must still mount SVG');
  assert.equal(h.getStats().renderCalls, 1, 'same diagram source must render only once');

  hydrateMermaidIn(h.scroller);
  await h.advanceTimersBy(50);
  assert.equal(h.getStats().renderCalls, 1, 'idempotent re-hydration must not re-render');
});

test('3. 大文档缓存容量：渲染 30 张图后早先图仍命中缓存不重渲', async () => {
  const anchor = h.makeMermaidBlock('flowchart LR\n  CAP0-->CAP1');
  hydrateMermaidIn(h.scroller);
  io().trigger([{ target: anchor, isIntersecting: true }]);
  await h.advanceTimersBy(50);

  for (let i = 0; i < 30; i++) {
    const b = h.makeMermaidBlock(`flowchart TD\n  N${i}-->M${i}`);
    hydrateMermaidIn(h.scroller);
    io().trigger([{ target: b, isIntersecting: true }]);
  }
  await h.advanceTimersBy(500);

  h.resetStats();
  const anchorAgain = h.makeMermaidBlock('flowchart LR\n  CAP0-->CAP1');
  hydrateMermaidIn(h.scroller);
  io().trigger([{ target: anchorAgain, isIntersecting: true }]);
  await h.advanceTimersBy(50);
  assert.equal(h.getStats().renderCalls, 0, 'cache capacity must exceed 24 diagrams');
});

test('4. 快速滚动经过（队列堆积 >3 且已滚离视口 >200px）跳过视口外积压', async () => {
  h.resetStats();
  const scrollBlocks = Array.from({ length: 6 }, (_, i) => h.makeMermaidBlock(`flowchart LR\n  S${i}-->E${i}`));
  hydrateMermaidIn(h.scroller);
  h.scroller.scrollTop = 0;
  io().trigger(scrollBlocks.map((target) => ({ target, isIntersecting: true })));
  h.scroller.scrollTop = 1200;
  io().trigger(scrollBlocks.slice(0, 5).map((target) => ({ target, isIntersecting: false })));
  await h.advanceTimersBy(200);

  assert.equal(scrollBlocks[5].getAttribute('data-mermaid-state'), 'done');
  const skipped = scrollBlocks.slice(0, 5).filter((b) => b.getAttribute('data-mermaid-state') === 'pending').length;
  assert.ok(skipped >= 1, 'diagrams scrolled past during backlog should stay pending');
});

test('5. 主题不变跳过重复 initialize 且 svgInk 快路径零 DOM 探针回流', async () => {
  h.resetStats();
  const b1 = h.makeMermaidBlock('flowchart LR\n  INIT1-->INIT2');
  const b2 = h.makeMermaidBlock('flowchart LR\n  INIT3-->INIT4');
  hydrateMermaidIn(h.scroller);
  io().trigger([
    { target: b1, isIntersecting: true },
    { target: b2, isIntersecting: true },
  ]);
  await h.advanceTimersBy(100);

  assert.equal(h.getStats().initCalls, 0, 'same theme must not call mermaid.initialize again');
  assert.equal(h.getStats().bodyAppendCount, 0, 'svgInk rgb fast-path must not append probe elements to body');
});
