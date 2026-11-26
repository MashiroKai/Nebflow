import { readFileSync } from 'node:fs';
import assert from 'node:assert/strict';
const viewer = readFileSync(new URL('../src/main/resources/web/js/viewers/browserTakeover.js', import.meta.url), 'utf8');
const chat = readFileSync(new URL('../src/main/resources/web/js/chat.js', import.meta.url), 'utf8');
assert.match(chat, /renderTakeoverCards/);
assert.match(viewer, /insertText/);
assert.match(viewer, /takeover-keyboard/);
assert.match(viewer, /takeover-zoom-in/);
console.log('browser takeover UX source checks passed');
