// clientVersionGate.test.mjs — 客户端版本握手判定面（js/clientVersionGate.js）单测。
// 覆盖验收②④的前端半边：服务端一旦判 upgrade，才可能出提示；本机已读档位挡住
// 第二次；老引擎/老服务端/不可解析/无本端版本一律静默。
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

import {
  COMPAT_KEY,
  DISMISSED_KEY,
  evaluateUpgradeHint,
} from '../../src/main/resources/web/js/clientVersionGate.js';

const OWN = '2026.11.28-beta.1';

test('版本号单一真源：前端两个新模块里没有手写版本串', () => {
  // 版本只许来自引擎注入的 window.__NF_CLIENT_VERSION__（serve 时取 VERSION）；
  // 这里钉「本批新增的前端文件不含版本字面量」——两处都不许出现 `数字.数字` 形态
  // 的常量（注释里举例子用反引号包住，同样会被这条挡住，所以注释也不写数字版本）。
  for (const rel of ['clientVersionGate.js', 'clientHandshake.js']) {
    const src = readFileSync(
      new URL(`../../src/main/resources/web/js/${rel}`, import.meta.url),
      'utf8'
    );
    // 去掉注释再判：注释里可以举 `2026.11.28` 这种例子，代码里不许。
    const code = src.replace(/\/\*[\s\S]*?\*\//g, '').replace(/\/\/[^\n]*/g, '');
    assert.doesNotMatch(code, /\b\d+\.\d+/, `${rel} 不得手写版本串（只读注入值）`);
  }
});

test('protocol literals match the engine side (single-source spelling)', () => {
  assert.equal(COMPAT_KEY, 'clientCompat');
  assert.equal(DISMISSED_KEY, 'nf.clientUpgrade.dismissed');
});

test('compatible client: no hint (upgrade=false)', () => {
  const payload = { [COMPAT_KEY]: { min: OWN, latest: OWN, reported: OWN, upgrade: false } };
  assert.deepEqual(evaluateUpgradeHint(payload, OWN, null), { show: false, min: '', reported: '' });
});

test('outdated client: one hint with both versions', () => {
  const payload = { [COMPAT_KEY]: { min: OWN, latest: OWN, reported: '2020.1.1', upgrade: true } };
  assert.deepEqual(evaluateUpgradeHint(payload, '2020.1.1', null), {
    show: true,
    min: OWN,
    reported: '2020.1.1',
  });
});

test('dismissed tier: the same min never shows again; a NEW tier does (一次性 + 换档可再提示)', () => {
  const payload = { [COMPAT_KEY]: { min: OWN, latest: OWN, reported: '2020.1.1', upgrade: true } };
  assert.equal(evaluateUpgradeHint(payload, '2020.1.1', OWN).show, false, '已读档位 = 同档不再出现');
  assert.equal(evaluateUpgradeHint(payload, '2020.1.1', '2026.01.01').show, true, '新的最低版本是新的提示');
});

test('old engine (no readout) / old server: silent', () => {
  assert.equal(evaluateUpgradeHint({}, OWN, null).show, false);
  assert.equal(evaluateUpgradeHint({ status: 'ok', version: OWN }, OWN, null).show, false);
  assert.equal(evaluateUpgradeHint(null, OWN, null).show, false);
  assert.equal(evaluateUpgradeHint(undefined, OWN, null).show, false);
  assert.equal(evaluateUpgradeHint({ [COMPAT_KEY]: 'nope' }, OWN, null).show, false);
});

test('no own version (page served by an engine that injects none): never sends / never hints', () => {
  const payload = { [COMPAT_KEY]: { min: OWN, latest: OWN, reported: OWN, upgrade: true } };
  assert.equal(evaluateUpgradeHint(payload, undefined, null).show, false);
  assert.equal(evaluateUpgradeHint(payload, '', null).show, false);
  assert.equal(evaluateUpgradeHint(payload, '   ', null).show, false);
});

test('defensive: upgrade=true without a min cannot be remembered ⇒ silent (no unclosable banner)', () => {
  assert.equal(evaluateUpgradeHint({ [COMPAT_KEY]: { upgrade: true } }, OWN, null).show, false);
});

test('只认服务端判定：upgrade 非 true（缺键/字符串）都不提示', () => {
  assert.equal(evaluateUpgradeHint({ [COMPAT_KEY]: { min: OWN } }, OWN, null).show, false);
  assert.equal(evaluateUpgradeHint({ [COMPAT_KEY]: { min: OWN, upgrade: 'true' } }, OWN, null).show, false);
});
