// tag-input.test.mjs — Unit tests + negative controls for shared TagInput component
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = join(HERE, '..');

// Minimal DOM shim for testing tagInput.js in Node without a browser.
function installDomShim() {
  class FakeElement {
    constructor(tagName) {
      this.tagName = tagName.toUpperCase();
      this.children = [];
      this.parentNode = null;
      this.attributes = new Map();
      this.dataset = {};
      this.listeners = new Map();
      this.className = '';
      this.id = '';
      this.type = '';
      this.value = '';
      this.placeholder = '';
      this.hidden = false;
      this.autocomplete = '';
      this.spellcheck = true;
      this._textContent = '';
    }
    get firstChild() { return this.children[0] || null; }
    get textContent() {
      if (this.children.length === 0) return this._textContent;
      return this.children.map((c) => c.textContent).join('');
    }
    set textContent(v) {
      this._textContent = String(v ?? '');
      this.children = [];
    }
    appendChild(child) {
      child.parentNode = this;
      this.children.push(child);
      return child;
    }
    insertBefore(child, ref) {
      child.parentNode = this;
      const idx = this.children.indexOf(ref);
      if (idx >= 0) this.children.splice(idx, 0, child);
      else this.children.push(child);
      return child;
    }
    removeChild(child) {
      const idx = this.children.indexOf(child);
      if (idx >= 0) {
        this.children.splice(idx, 1);
        child.parentNode = null;
      }
      return child;
    }
    setAttribute(k, v) { this.attributes.set(k, String(v)); }
    getAttribute(k) { return this.attributes.has(k) ? this.attributes.get(k) : null; }
    removeAttribute(k) { this.attributes.delete(k); }
    hasAttribute(k) { return this.attributes.has(k); }
    contains(node) {
      let cur = node;
      while (cur) {
        if (cur === this) return true;
        cur = cur.parentNode;
      }
      return false;
    }
    matches(sel) {
      if (sel.startsWith('.')) {
        const cls = sel.slice(1);
        return this.className.split(/\s+/).includes(cls);
      }
      if (sel.startsWith('[') && sel.endsWith(']')) {
        const inner = sel.slice(1, -1);
        const [k, rawVal] = inner.split('=');
        const attrName = k;
        if (attrName.startsWith('data-')) {
          const camel = attrName.slice(5).replace(/-([a-z])/g, (_, c) => c.toUpperCase());
          if (!(camel in this.dataset)) return false;
          if (rawVal !== undefined) return this.dataset[camel] === rawVal.replace(/^"|"$/g, '');
          return true;
        }
        return this.hasAttribute(attrName);
      }
      return this.tagName === sel.toUpperCase();
    }
    closest(sel) {
      let cur = this;
      while (cur) {
        if (cur.matches(sel)) return cur;
        cur = cur.parentNode;
      }
      return null;
    }
    addEventListener(type, fn) {
      if (!this.listeners.has(type)) this.listeners.set(type, []);
      this.listeners.get(type).push(fn);
    }
    removeEventListener(type, fn) {
      const arr = this.listeners.get(type);
      if (!arr) return;
      const idx = arr.indexOf(fn);
      if (idx >= 0) arr.splice(idx, 1);
    }
    dispatch(type, ev = {}) {
      let stopped = false;
      const event = {
        type,
        target: ev.target || this,
        defaultPrevented: false,
        preventDefault() { this.defaultPrevented = true; },
        stopPropagation() { stopped = true; },
        ...ev,
      };
      let cur = this;
      while (cur && !stopped) {
        const arr = cur.listeners.get(type) || [];
        for (const fn of [...arr]) fn(event);
        cur = cur.parentNode;
      }
      return event;
    }
    focus() { globalThis.document.activeElement = this; }
    getBoundingClientRect() { return { top: 100, bottom: 140, left: 0, right: 300, width: 300, height: 40 }; }
    scrollIntoView() {}
  }

  globalThis.Element = FakeElement;
  globalThis.HTMLElement = FakeElement;
  globalThis.Node = FakeElement;
  globalThis.window = { innerHeight: 800 };
  globalThis.document = {
    activeElement: null,
    createElement: (tag) => new FakeElement(tag),
  };
}

installDomShim();
const { createTagInput, getTagInput, splitTagText } = await import('../src/main/resources/web/js/components/tagInput.js');

const normalizeSecretTag = (raw) =>
  raw.trim().toLowerCase().replace(/[^a-z0-9._-]/g, '-').slice(0, 32).replace(/^-+/, '').replace(/-+$/, '');

test('Enter commits pending tag and clears input', () => {
  const changes = [];
  const ti = createTagInput({
    normalize: normalizeSecretTag,
    onChange: (t) => changes.push(t),
  });
  ti.input.value = '  Cloud  ';
  const ev = ti.input.dispatch('keydown', { key: 'Enter' });
  assert.equal(ev.defaultPrevented, true);
  assert.deepEqual(ti.getTags(), ['cloud']);
  assert.equal(ti.input.value, '');
  assert.deepEqual(changes.at(-1), ['cloud']);
});

test('Comma and blur commit tags; delimiter during typing splits immediately', () => {
  const ti = createTagInput({ normalize: normalizeSecretTag });
  ti.input.value = 'alpha,beta,';
  ti.input.dispatch('input');
  assert.deepEqual(ti.getTags(), ['alpha', 'beta']);
  assert.equal(ti.input.value, '');

  ti.input.value = 'gamma';
  ti.input.dispatch('blur', { relatedTarget: null });
  assert.deepEqual(ti.getTags(), ['alpha', 'beta', 'gamma']);
  assert.equal(ti.input.value, '');
});

test('Paste splits comma, Chinese comma, semicolon, whitespace, and newlines', () => {
  const ti = createTagInput({ normalize: normalizeSecretTag });
  const ev = ti.input.dispatch('paste', {
    clipboardData: { getData: () => 'oss, deploy；prod\nstage\tcdn，edge' },
  });
  assert.equal(ev.defaultPrevented, true);
  assert.deepEqual(ti.getTags(), ['oss', 'deploy', 'prod', 'stage', 'cdn', 'edge']);
  assert.equal(ti.input.value, '');
});

test('Backspace on empty input removes last tag; click × removes specific tag', () => {
  const ti = createTagInput({ tags: ['one', 'two', 'three'], normalize: normalizeSecretTag });
  // Non-empty input: Backspace does NOT remove tag
  ti.input.value = 'x';
  const ev1 = ti.input.dispatch('keydown', { key: 'Backspace' });
  assert.equal(ev1.defaultPrevented, false);
  assert.deepEqual(ti.getTags(), ['one', 'two', 'three']);

  // Empty input: Backspace removes last tag
  ti.input.value = '';
  const ev2 = ti.input.dispatch('keydown', { key: 'Backspace' });
  assert.equal(ev2.defaultPrevented, true);
  assert.deepEqual(ti.getTags(), ['one', 'two']);

  // Click × on first chip removes 'one'
  const firstChip = ti.el.children[0].children[0];
  const rmBtn = firstChip.children[1];
  assert.equal(rmBtn.dataset.tagRemove, '0');
  rmBtn.dispatch('click', { target: rmBtn });
  assert.deepEqual(ti.getTags(), ['two']);
});

test('Suggestions filter existing tags, support ArrowDown/Enter selection, and Escape closes', () => {
  const ti = createTagInput({
    tags: ['cloud'],
    suggestions: ['cloud', 'deploy', 'docs', 'oss'],
    normalize: normalizeSecretTag,
  });
  ti.input.value = 'd';
  ti.input.dispatch('input');
  assert.equal(ti.isSuggestOpen(), true);

  // 'cloud' is already selected, so only 'deploy' and 'docs' match 'd'
  ti.input.dispatch('keydown', { key: 'ArrowDown' });
  ti.input.dispatch('keydown', { key: 'ArrowDown' }); // highlights 'docs' (index 1)
  ti.input.dispatch('keydown', { key: 'Enter' });
  assert.deepEqual(ti.getTags(), ['cloud', 'docs']);
  assert.equal(ti.isSuggestOpen(), false);

  // Open again and press Escape
  ti.input.dispatch('focus');
  assert.equal(ti.isSuggestOpen(), true);
  const escEv = ti.input.dispatch('keydown', { key: 'Escape' });
  assert.equal(escEv.defaultPrevented, true);
  assert.equal(ti.isSuggestOpen(), false);
  assert.deepEqual(ti.getTags(), ['cloud', 'docs']);
});

test('Negative controls: empty Enter, duplicates, IME composition, and static wiring', () => {
  const ti = createTagInput({ tags: ['cloud'], normalize: normalizeSecretTag, maxTags: 3 });

  // 1. Empty Enter does not add empty tag and does not preventDefault (lets form submit)
  ti.input.value = '   ';
  const emptyEv = ti.input.dispatch('keydown', { key: 'Enter' });
  assert.equal(emptyEv.defaultPrevented, false);
  assert.deepEqual(ti.getTags(), ['cloud']);

  // 2. Duplicate tag (different case/whitespace) is ignored
  ti.addTags('  CLOUD , cloud ');
  assert.deepEqual(ti.getTags(), ['cloud']);

  // 3. IME composition guards Enter/comma
  ti.input.dispatch('compositionstart');
  ti.input.value = 'zhongwen';
  ti.input.dispatch('keydown', { key: 'Enter' });
  assert.deepEqual(ti.getTags(), ['cloud']);
  ti.input.dispatch('compositionend');
  ti.input.dispatch('keydown', { key: 'Enter' });
  assert.deepEqual(ti.getTags(), ['cloud', 'zhongwen']);

  // 4. getTagInput lookup works from both wrapper and inner input
  assert.equal(getTagInput(ti.el), ti);
  assert.equal(getTagInput(ti.input), ti);
  assert.deepEqual(splitTagText('a, b；c\nd'), ['a', 'b', 'c', 'd']);

  // 5. Static wiring check: secretsPanel.js & perception.js use TagInput; tagInput.css keeps surface out
  const secretsJs = readFileSync(join(ROOT, 'src/main/resources/web/js/secretsPanel.js'), 'utf8');
  const perceptionJs = readFileSync(join(ROOT, 'src/main/resources/web/js/perception.js'), 'utf8');
  const tagInputJs = readFileSync(join(ROOT, 'src/main/resources/web/js/components/tagInput.js'), 'utf8');
  const tagInputCss = readFileSync(join(ROOT, 'src/main/resources/web/css/tagInput.css'), 'utf8');
  assert.match(secretsJs, /createTagInput/);
  assert.match(perceptionJs, /createTagInput/);
  assert.doesNotMatch(tagInputCss, /\.nf-tag-input\s*\{[^}]*\b(border|background|box-shadow)\b/);

  // 6. Negative control 1 (filter out already-selected tags):
  //    Selected tags must never appear in suggestions; when all tags are selected, suggest stays closed.
  const tiAll = createTagInput({
    tags: ['cloud', 'deploy'],
    suggestions: ['cloud', 'deploy'],
    normalize: normalizeSecretTag,
  });
  tiAll.input.dispatch('focus');
  assert.equal(tiAll.isSuggestOpen(), false);
  assert.equal(tiAll.el.children[1].hidden, true);
  assert.match(tagInputJs, /readAllSuggestions\(\)\.filter\(\(t\)\s*=>\s*!tags\.includes\(t\)\)/);

  // 7. Negative control 2 (inline flow suggestion list — never overlays buttons below):
  //    .nf-tag-suggest must stay position: static (not absolute/fixed).
  const suggestRule = tagInputCss.match(/\.nf-tag-suggest\s*\{([^}]*)\}/);
  assert.ok(suggestRule, '.nf-tag-suggest rule must exist');
  assert.match(suggestRule[1], /position:\s*static\b/);
  assert.doesNotMatch(suggestRule[1], /position:\s*(absolute|fixed)\b/);
});
