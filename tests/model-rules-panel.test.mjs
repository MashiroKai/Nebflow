// model-rules-panel.test.mjs — 模型规则面板静态闸的 node 规格。
// 直跑：node --test tests/model-rules-panel.test.mjs（无浏览器、不占 sbt）。
// ① 闸在真树上绿；② 检测力：副本树删去一个三态键 ⇒ 闸红。
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { cpSync, mkdtempSync, readFileSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const repo = fileURLToPath(new URL('../', import.meta.url));
const gate = join(repo, 'scripts', 'check-model-rules-panel.mjs');

// Load the real pure helper without booting browser-only module dependencies.
async function loadToggle() {
  const source = readFileSync(join(repo, 'src/main/resources/web/js/sidebar/modelRulesPanel.js'), 'utf8');
  const match = source.match(/export function toggleRuleReference\(references, node\) \{[\s\S]*?\n\}/);
  assert.ok(match);
  return (await import(`data:text/javascript,${encodeURIComponent(match[0])}`)).toggleRuleReference;
}

test('节点引用按 ruleId 和 nodeId 添加及再次点击取消', async () => {
  const toggle = await loadToggle();
  const node = { id: 'n1', ruleId: 'r1', label: 'priority', srcLine: 3 };
  const added = toggle([], node);
  assert.deepEqual(added.references, [{ ruleId: 'r1', nodeId: 'n1', label: 'priority', srcLine: 3 }]);
  assert.deepEqual(toggle(added.references, node), { references: [], limited: false });
});

test('节点引用上限八张，第九张拒绝且启用可见提示', async () => {
  const toggle = await loadToggle();
  let refs = [];
  for (let i = 0; i < 8; i++) {
    const result = toggle(refs, { id: `n${i}`, ruleId: 'r', label: `node ${i}`, srcLine: i + 1 });
    assert.equal(result.limited, false);
    refs = result.references;
  }
  const rejected = toggle(refs, { id: 'n8', ruleId: 'r', label: 'ninth', srcLine: 9 });
  assert.equal(rejected.limited, true);
  assert.equal(rejected.references.length, 8);
  assert.deepEqual(rejected.references, refs);
  const panel = readFileSync(join(repo, 'src/main/resources/web/js/sidebar/modelRulesPanel.js'), 'utf8');
  assert.match(panel, /result\.limited \? t\('modelRules\.referenceLimit'\)/);
  assert.match(panel, /notice\.setAttribute\('role', 'status'\)/);
});

test('上方空间不足且下方足够时对话框下翻，其他情况保持原位', () => {
  const panel = readFileSync(join(repo, 'src/main/resources/web/js/sidebar/modelRulesPanel.js'), 'utf8');
  const match = panel.match(/const clampInside = [^\n]+\n    const top = [^\n]+/);
  assert.ok(match);
  const place = new Function('y', 'gap', 'height', 'bounds', 'size', `${match[0]}; return top;`);
  const bounds = { top: 166, bottom: 699 };
  assert.equal(place(194, 16, 84, bounds, { height: 40 }), 250);
  assert.equal(place(413, 16, 84, bounds, { height: 40 }), 313);
  assert.equal(place(631, 16, 84, bounds, { height: 40 }), 531);
  assert.equal(place(194, 16, 500, bounds, { height: 40 }), 170);
});

test('三态与服务商共用分段样式，并且保存使用已校验快照', () => {
  const model = readFileSync(join(repo, 'src/main/resources/web/js/modelPanel.js'), 'utf8');
  const css = readFileSync(join(repo, 'src/main/resources/web/css/sidebar.css'), 'utf8');
  const panel = readFileSync(join(repo, 'src/main/resources/web/js/sidebar/modelRulesPanel.js'), 'utf8');
  assert.match(model, /createSegmentedRow\(\)/);
  assert.match(model, /createSegmentedButton\(\)/);
  assert.match(css, /\.nf-ptab\[aria-checked="true"\]/);
  assert.match(panel, /\/api\/model-rules\/validate/);
  assert.match(panel, /revision: staged\.revision/);
  assert.match(panel, /model-rules\/staging/);
  assert.match(panel, /staged === null \|\| validating \|\| errors\.length/);
});

test('静态闸在真树上绿', () => {
  const r = spawnSync(process.execPath, [gate], { encoding: 'utf8' });
  assert.equal(r.status, 0, r.stdout + r.stderr);
});

test('检测力：副本删去 zh-CN 的 modelRules.mode.slots ⇒ 闸红', () => {
  const dir = mkdtempSync(join(tmpdir(), 'mr-panel-neg-'));
  try {
    cpSync(join(repo, 'src'), join(dir, 'src'), { recursive: true });
    const zhPath = join(dir, 'src/main/resources/web/js/locales/zh-CN.js');
    const src = readFileSync(zhPath, 'utf8');
    writeFileSync(zhPath, src.replace(/^.*'modelRules\.mode\.slots'.*\n/m, ''));
    const r = spawnSync(process.execPath, [gate, dir], { encoding: 'utf8' });
    assert.notEqual(r.status, 0, r.stdout);
    assert.match(r.stdout, /FAIL zh-CN 三态键/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
