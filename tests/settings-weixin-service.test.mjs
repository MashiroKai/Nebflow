import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const WEB = path.join(ROOT, 'src', 'main', 'resources', 'web');

test('设置页已移除「停止微信服务」卡片与模块，不留死键', () => {
  const sidebar = fs.readFileSync(path.join(WEB, 'js', 'sidebar.js'), 'utf8');
  assert.doesNotMatch(sidebar, /weixin-service-section/);
  assert.doesNotMatch(sidebar, /wxsvc-stop/);
  assert.doesNotMatch(sidebar, /weixinServiceSettings/);
  assert.equal(fs.existsSync(path.join(WEB, 'js', 'weixinServiceSettings.js')), false);

  for (const locale of ['zh-CN.js', 'en.js']) {
    const src = fs.readFileSync(path.join(WEB, 'js', 'locales', locale), 'utf8');
    assert.doesNotMatch(src, /'wxsvc\./, `${locale} must not retain dead wxsvc.* keys`);
  }
});

test('渠道页保留 weixin-ilink 未登录态提示与扫码绑定入口', () => {
  const socialPanel = fs.readFileSync(path.join(WEB, 'js', 'socialPanel.js'), 'utf8');
  assert.match(socialPanel, /ch\.id === 'weixin-ilink'/);
  assert.match(socialPanel, /scanInlineHTML/);
  assert.match(socialPanel, /\/api\/social\/channels\/.*\/scan-bind\/begin/);
});
