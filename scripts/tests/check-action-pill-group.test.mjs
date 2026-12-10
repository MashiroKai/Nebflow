import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { runActionPillGroupAudit } from '../check-action-pill-group.mjs';

function makeTempFixture(overrides = {}) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'action-pill-group-'));
  const files = {
    'design-language/references/frontend/action-pill-group-spec.md': '# Action Pill Group Spec\n',
    'src/main/resources/web/css/ui-kit.css': `
      .ui-pill-group { display: inline-flex; overflow: visible; border-radius: var(--ds-radius-pill, 999px); }
      .ui-pill-group--compact { height: 28px; }
      .ui-pill-btn { position: relative; overflow: visible; border: 0; border-radius: var(--ds-radius-pill, 999px); }
    `,
    'src/main/resources/web/css/glass.css': `
      .ui-pill-group, .action-pill-group, .bot-topbar-pill, .header-actions-pill, .stand-fab-group.is-pill { background: var(--fab-glass-bg); }
    `,
    'src/main/resources/web/css/botMode.css': `
      .bot-topbar-pill { display: inline-flex; overflow: visible; }
      .bot-pill-btn { position: relative; overflow: visible; }
    `,
    'src/main/resources/web/js/uiKit.js': 'export function createUiPillGroup() {}\n',
    'src/main/resources/web/index.html': `
      <div id="bot-topbar-pill" class="bot-topbar-pill"></div>
      <div id="header-actions-pill" class="header-actions-pill"></div>
      <div class="explorer-actions ui-pill-group ui-pill-group--compact">
        <button class="explorer-action-btn ui-pill-btn"></button>
        <button class="explorer-folder-btn ui-pill-btn"></button>
      </div>
    `,
    'src/main/resources/web/js/projectTab.js': `
      const html = \`<div class="project-card-actions ui-pill-group ui-pill-group--compact">
        <button class="project-gitviz-btn ui-pill-btn"></button>
        <button class="project-unmount-btn ui-pill-btn"></button>
      </div>\`;
    `,
    'src/main/resources/web/js/canvas.js': `
      const html = '<div class="deck-card-actions ui-pill-group"><button class="deck-card-x canvas-button ui-pill-btn"></button></div>';
      pop.className = 'deck-card-pop canvas-button ui-pill-btn';
    `,
    'src/main/resources/web/js/todoTilesPanel.js': `
      const html = \`<div class="td-header-actions ui-pill-group ui-pill-group--compact">
        <button class="td-hdr-btn ui-pill-btn"></button>
        <button class="td-hdr-btn ui-pill-btn"></button>
      </div>\`;
    `,
    'src/main/resources/web/js/mobile/chatChrome.js': `
      const pill = document.createElement('div');
      pill.className = 'bot-topbar-pill bot-mobile-topbar-pill';
    `,
    ...overrides,
  };
  for (const [rel, content] of Object.entries(files)) {
    const abs = path.join(dir, rel);
    fs.mkdirSync(path.dirname(abs), { recursive: true });
    fs.writeFileSync(abs, content, 'utf8');
  }
  return dir;
}

test('runActionPillGroupAudit passes on the real repository', () => {
  const res = runActionPillGroupAudit();
  assert.equal(res.ok, true, `Expected 0 errors, got:\n${res.errors.join('\n')}`);
  assert.ok(res.checkedFiles > 10);
});

test('runActionPillGroupAudit passes on a minimal compliant fixture', () => {
  const dir = makeTempFixture();
  try {
    const res = runActionPillGroupAudit(dir);
    assert.equal(res.ok, true, `Expected pass, got:\n${res.errors.join('\n')}`);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('runActionPillGroupAudit rejects ungrouped multi-button toolbars and missing badge overflow', () => {
  const dir = makeTempFixture({
    'src/main/resources/web/css/ui-kit.css': `
      .ui-pill-group { display: inline-flex; overflow: hidden; }
      .ui-pill-group--compact { height: 28px; }
      .ui-pill-btn { border: 1px solid #ccc; }
    `,
    'src/main/resources/web/index.html': `
      <div id="bot-topbar-pill" class="bot-topbar-pill"></div>
      <div id="header-actions-pill" class="header-actions-pill"></div>
      <div class="explorer-actions">
        <button class="explorer-action-btn"></button>
        <button class="explorer-folder-btn"></button>
      </div>
    `,
    'src/main/resources/web/js/projectTab.js': `
      const html = \`<button class="project-gitviz-btn"></button><button class="project-unmount-btn"></button>\`;
    `,
    'src/main/resources/web/js/todoTilesPanel.js': `
      const html = \`<div class="td-header-actions"><button class="td-hdr-btn"></button><button class="td-hdr-btn"></button></div>\`;
    `,
    'src/main/resources/web/js/customPanel.js': `
      const html = \`<div class="panel-actions"><button></button><button></button></div>\`;
    `,
  });
  try {
    const res = runActionPillGroupAudit(dir);
    assert.equal(res.ok, false);
    assert.ok(res.errors.some((e) => e.includes('overflow: visible')));
    assert.ok(res.errors.some((e) => e.includes('border: 0')));
    assert.ok(res.errors.some((e) => e.includes('.explorer-actions')));
    assert.ok(res.errors.some((e) => e.includes('projectTab.js')));
    assert.ok(res.errors.some((e) => e.includes('todoTilesPanel.js')));
    assert.ok(res.errors.some((e) => e.includes('customPanel.js')));
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});
