import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { runBotIdentityPillAudit } from '../check-bot-identity-pill.mjs';

function makeTempFixture(overrides = {}) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'bot-pill-audit-'));
  const writeRel = (rel, content) => {
    const full = path.join(dir, rel);
    fs.mkdirSync(path.dirname(full), { recursive: true });
    fs.writeFileSync(full, content, 'utf8');
  };

  writeRel('design-language/references/frontend/bot-identity-pill-spec.md', '# spec\n');
  writeRel('src/main/resources/web/css/botMode.css', '.bot-identity-pill{} .bot-identity-pill-av{} .bot-identity-pill-name{}\n');
  writeRel(
    'src/main/resources/web/js/components/botIdentityPill.js',
    [
      'export function resolveBotIdentity() {}',
      'export function resolveBotDisplayName() {}',
      'export function renderBotAvatar() {}',
      'export function createBotIdentityPill() {}',
      'export function botIdentityPillHtml() {}',
      'export function hydrateBotIdentityPills() {}',
      'export function syncAllBotIdentityPills() {}',
      'export function subscribeBotIdentityUpdates() {}',
      'const evs = [EVENTS.BOT_CACHE_UPDATED, EVENTS.BOT_LIST_CHANGED];',
    ].join('\n'),
  );
  writeRel(
    'src/main/resources/web/js/botMode.js',
    'export function syncUpdatedBotCache(u) {\n  emit(window, EVENTS.BOT_LIST_CHANGED);\n  emit(window, EVENTS.BOT_CACHE_UPDATED);\n}\n',
  );
  writeRel(
    'src/main/resources/web/js/projectTab.js',
    "import { botIdentityPillHtml, hydrateBotIdentityPills } from './components/botIdentityPill.js';\nbotIdentityPillHtml({}); hydrateBotIdentityPills();\n",
  );
  writeRel(
    'src/main/resources/web/js/main/bgAgents.js',
    "import { botIdentityPillHtml, hydrateBotIdentityPills } from '../components/botIdentityPill.js';\nbotIdentityPillHtml({}); hydrateBotIdentityPills();\n",
  );
  writeRel(
    'src/main/resources/web/js/documentTermCard.js',
    "import { createBotIdentityPill } from './components/botIdentityPill.js';\ncreateBotIdentityPill({});\n",
  );
  writeRel(
    'src/main/resources/web/js/mentionComplete.js',
    "import { resolveBotDisplayName } from './components/botIdentityPill.js';\nresolveBotDisplayName('b1');\n",
  );
  writeRel(
    'src/main/resources/web/js/handoffCards.js',
    "import { createBotIdentityPill } from './components/botIdentityPill.js';\ncreateBotIdentityPill({});\n",
  );

  for (const [rel, content] of Object.entries(overrides)) {
    writeRel(rel, content);
  }
  return dir;
}

test('check-bot-identity-pill: real repository passes 100%', () => {
  const res = runBotIdentityPillAudit();
  assert.equal(res.ok, true, `Expected real repo to pass, got: ${res.errors.join('; ')}`);
  assert.ok(res.checkedFiles > 10);
});

test('check-bot-identity-pill: compliant fixture passes', () => {
  const dir = makeTempFixture();
  try {
    const res = runBotIdentityPillAudit(dir);
    assert.equal(res.ok, true, `Unexpected errors: ${res.errors.join('; ')}`);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('check-bot-identity-pill: blocks hand-rolled project-bot-badge & bg-task-bot-av/dot & renderLeafBotAvatar', () => {
  const dir = makeTempFixture({
    'src/main/resources/web/js/projectTab.js': 'const html = `<span class="project-bot-badge">${bn}</span>`;',
    'src/main/resources/web/js/main/bgAgents.js': 'const html = `<img class="bg-task-bot-av"><span class="bg-task-bot-dot"></span>`;',
    'src/main/resources/web/js/customCard.js': 'function renderLeafBotAvatar() { return null; }',
  });
  try {
    const res = runBotIdentityPillAudit(dir);
    assert.equal(res.ok, false);
    assert.ok(res.errors.some((e) => e.includes('project-bot-badge')));
    assert.ok(res.errors.some((e) => e.includes('bg-task-bot-av')));
    assert.ok(res.errors.some((e) => e.includes('renderLeafBotAvatar')));
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});
