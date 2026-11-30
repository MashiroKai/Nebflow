// ask-file-identity 批（2026-11-30）· 前端身份/读取关联单测（node --test）。
//
// 覆盖：
//   F1 askSid 规范拼写：正/反斜杠、盘符大小写、`\\?\`/`//?/` 前缀 → 同一会话号；
//      同名不同目录不串；点段拼写回落原串（不折叠）
//   F2 fileReadFlight：pop.readFile 关联键计入 device（同路径不同设备两条 flight，
//      回帧不冒领）；requestId 为权威关联（回帧 path/device 原串漂移仍送达，不吞帧
//      挂死 30s）；超时必出真实原因并清账（重试可新建）
//   F3 isManagedKey 词法归一比对（`\\?\…` 拼写在飞的路径，`d:/…` 拼写也判 managed）
//
// 负控（修复前红）：F1 旧实现按原串哈希 ⇒ 拼写别名 sid 不等即红；F2 旧 pop 键丢
// device ⇒ 两条 flight 合并断言红；旧 deliverFileRead 原串不等吞帧 ⇒ 送达断言红。
import test from 'node:test';
import assert from 'node:assert/strict';

import { askSidFor, canonicalAskSpelling } from '../src/main/resources/web/js/askSid.js';
import {
  requestFile,
  deliverFileRead,
  isManagedKey,
  closeFileReadTab,
} from '../src/main/resources/web/js/fileReadFlight.js';

test('F1a 同一文件任意拼写别名派生同一 ask 会话号', async () => {
  const a = await askSidFor('D:\\stand-tmp\\wire\\report.md');
  const b = await askSidFor('D:/stand-tmp/wire/report.md');
  const c = await askSidFor('\\\\?\\D:\\stand-tmp\\wire\\report.md');
  const d = await askSidFor('//?/D:/stand-tmp/wire/report.md');
  assert.equal(a, b);
  assert.equal(a, c);
  assert.equal(a, d);
  assert.match(a, /^ask-[0-9a-f]{8}$/);
});

test('F1b 同名不同目录不串', async () => {
  const x = await askSidFor('D:/stand-tmp/stand-llm-session-id-wire/report.md');
  const y = await askSidFor('D:/stand-tmp/stand-login-real-e2e/report.md');
  assert.notEqual(x, y);
});

test('F1c 规范拼写与服务端口径逐字同形（local\\0 前缀剥离）', () => {
  assert.equal(canonicalAskSpelling('D:\\X\\Report.md'), 'd:/x/report.md');
  assert.equal(canonicalAskSpelling('report.md'), 'report.md'); // 相对路径回落原串
  assert.equal(canonicalAskSpelling('/Users/kaiyu/a.md'), '/Users/kaiyu/a.md'); // POSIX 保形
});

function flush() {
  return new Promise((ok) => setTimeout(ok, 0));
}

test('F2a pop.readFile 关联键计入 device：同路径不同来源是两条 flight，回帧不冒领', async () => {
  const gotA = [];
  const gotB = [];
  let idA = null;
  let idB = null;
  const okA = requestFile('pop.readFile', { device: 'DESKTOP-A' }, 'D:/x/report.md', 'tabA', (m) => gotA.push(m), (rid) => { idA = rid; return true; });
  const okB = requestFile('pop.readFile', { device: 'DESKTOP-B' }, 'D:/x/report.md', 'tabB', (m) => gotB.push(m), (rid) => { idB = rid; return true; });
  assert.ok(okA && okB);
  assert.notEqual(idA, idB, '两条 flight 必须各有 requestId（改前同键并轨，第二条 return true 且无新 requestId）');
  assert.ok(deliverFileRead({ requestId: idA, path: 'D:/x/report.md', device: 'DESKTOP-A', content: 'A' }));
  assert.ok(deliverFileRead({ requestId: idB, path: 'D:/x/report.md', device: 'DESKTOP-B', content: 'B' }));
  assert.equal(gotA.length, 1);
  assert.equal(gotB.length, 1);
  assert.equal(gotA[0].content, 'A');
  assert.equal(gotB[0].content, 'B');
});

test('F2b requestId 权威关联：回帧 path/device 原串漂移仍送达（不吞帧挂死）', async () => {
  const got = [];
  let rid = null;
  requestFile('pop.readFile', {}, 'D:\\x\\report.md', 'tab', (m) => got.push(m), (r) => { rid = r; return true; });
  // 服务端回帧把规范化后的拼写带回来（历史上 absPath/大小写/斜杠可能漂移）。
  assert.ok(deliverFileRead({ requestId: rid, path: 'd:/x/report.md', content: 'ok' }));
  assert.equal(got.length, 1);
  assert.equal(got[0].content, 'ok');
});

test('F2c 超时必出真实原因并清账（之后重试可新建 flight）', async () => {
  const got = [];
  const sent = [];
  const ok = requestFile('pop.readFile', {}, 'D:/x/slow.md', 'tab', (m) => got.push(m), (r) => { sent.push(r); return true; }, 30);
  assert.ok(ok);
  await new Promise((ok2) => setTimeout(ok2, 60));
  assert.equal(got.length, 1);
  assert.match(got[0].error, /timed out/);
  assert.ok(got[0].error.includes('30ms'), '错误必须带真实超时窗');
  // 清账后同路径可新建（改前 flights 残留会让重试并进死 flight）。
  let rid2 = null;
  requestFile('pop.readFile', {}, 'D:/x/slow.md', 'tab2', () => {}, (r) => { rid2 = r; return true; });
  assert.notEqual(rid2, sent[0]);
});

test('F3 isManagedKey 词法归一比对：拼写别名视为同一路径', () => {
  let rid = null;
  requestFile('pop.readFile', {}, 'D:\\x\\report.md', 'tab', () => {}, (r) => { rid = r; return true; });
  assert.ok(isManagedKey('d:/x/report.md', ''));
  assert.ok(isManagedKey('\\\\?\\D:\\x\\report.md', ''));
  assert.ok(!isManagedKey('D:/other/report.md', ''));
  deliverFileRead({ requestId: rid, path: 'D:\\x\\report.md' });
  closeFileReadTab('tab');
});
