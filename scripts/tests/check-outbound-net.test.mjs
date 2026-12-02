// 出站连接静态闸自测（统一出站网络层 阶段 0a，2026-12-01）。
// 全部用临时目录夹具（mkdtemp），不碰真实源码树。七类用例 + 两条回归钉：
//   1 闸外命中 ⇒ 红，点名文件与形态
//   2 nebflow/net/ 内命中 ⇒ 绿（含跨行链形态）
//   3 命中只在注释/字符串 ⇒ 不计数
//   4 豁免清单有、实际未命中 ⇒ 红（陈旧项棘轮）
//   5 入站监听/同名私有方法形态 ⇒ 不计数
//   6 剥字符串正确性（三引号、转义引号；另钉四连引号收尾与插值 ${} 是代码两条回归）
//   7 用法提示退出码 ≠ 违规退出码
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const GATE = fileURLToPath(new URL('../check-outbound-net.mjs', import.meta.url));

function gate(root, extraArgs = []) {
  const result = spawnSync(process.execPath, [GATE, '--root', root, ...extraArgs],
    { encoding: 'utf8', timeout: 60_000 });
  return { code: result.status, output: `${result.stdout ?? ''}${result.stderr ?? ''}` };
}

// 夹具：临时树 + 豁免清单（entries 由用例给）。路径统一仓库相对 POSIX。
function fixture(entries = [], files = {}) {
  const root = mkdtempSync(join(tmpdir(), 'outbound-net-gate-'));
  mkdirSync(join(root, 'scripts'), { recursive: true });
  writeFileSync(join(root, 'scripts', 'check-outbound-net.exemptions.json'),
    JSON.stringify({ _header: 'test fixture', entries }, null, 2));
  for (const [rel, content] of Object.entries(files)) {
    const p = join(root, ...rel.split('/'));
    mkdirSync(join(p, '..'), { recursive: true });
    writeFileSync(p, content);
  }
  return { root, dispose: () => rmSync(root, { recursive: true, force: true }) };
}

const EXEMPT_ENTRY = { path: 'src/main/scala/nebflow/foo/Legacy.scala', phase: '3', reason: 'test exemption' };

test('① 闸外文件命中 ⇒ 红且点名该文件与形态', () => {
  const fx = fixture([], {
    'src/main/scala/nebflow/foo/Tool.scala': 'package nebflow.foo\n\nval c = HttpClient.newBuilder().build()\n',
  });
  try {
    const r = gate(fx.root);
    assert.equal(r.code, 1, r.output);
    assert.match(r.output, /nebflow\/foo\/Tool\.scala:3\u3000HttpClient\.newBuilder/);
    assert.match(r.output, /迁进 nebflow\/net\/，或按清零时点入豁免清单/);
  } finally { fx.dispose(); }
});

test('② nebflow/net/ 内命中 ⇒ 绿（含接收者换行的跨行链形态）', () => {
  const fx = fixture([], {
    'src/main/scala/nebflow/net/Layer.scala':
      'package nebflow.net\n\nval c = HttpClient\n  .newBuilder()\n  .build()\n',
  });
  try {
    const r = gate(fx.root);
    assert.equal(r.code, 0, r.output);
    assert.match(r.output, /1 in nebflow\/net\//);
    assert.match(r.output, /PASS/);
  } finally { fx.dispose(); }
});

test('③ 命中只出现在注释与字符串里 ⇒ 不计数', () => {
  // 零命中 ⇒ 零豁免需求：这里不给任何豁免条目（给条目反而是 ④ 的陈旧红）。
  const fx = fixture([], {
    'src/main/scala/nebflow/foo/Docs.scala': [
      'package nebflow.foo',
      '',
      '// HttpClient.newBuilder —— 行注释不计数',
      '/* new Socket(host, port) —— 块注释不计数 */',
      'val s = "URL.openConnection —— 普通字符串不计数"',
      'val doc = """SharedBackend.instance —— 三引号不计数"""',
      'val doc2 =',
      '  """',
      '  多行三引号：HttpClient.newHttpClient 也不计数',
      '  """',
      'def f(x: Int): Int = x + 1',
      '',
    ].join('\n'),
  });
  try {
    const r = gate(fx.root);
    assert.equal(r.code, 0, r.output);
    assert.match(r.output, /0 outbound construction hit\(s\)/);
  } finally { fx.dispose(); }
});

test('④ 豁免清单里有、实际未命中 ⇒ 红（陈旧项棘轮）', () => {
  const fx = fixture([EXEMPT_ENTRY], {
    // Legacy.scala 存在但已无任何出站构造（迁移完成的形态）⇒ 条目陈旧
    'src/main/scala/nebflow/foo/Legacy.scala': 'package nebflow.foo\n\ndef legacy(): Unit = ()\n',
  });
  try {
    const r = gate(fx.root);
    assert.equal(r.code, 1, r.output);
    assert.match(r.output, /陈旧豁免项 src\/main\/scala\/nebflow\/foo\/Legacy\.scala（phase 3）/);
    assert.match(r.output, /棘轮只减不增/);
  } finally { fx.dispose(); }
});

test('④b 豁免清单条目指向已删除文件 ⇒ 同样陈旧红', () => {
  // 源树必须在（其它文件在场），仅被豁免的文件缺席。
  const fx = fixture([{ path: 'src/main/scala/nebflow/foo/Gone.scala', phase: '2', reason: '已删' }], {
    'src/main/scala/nebflow/foo/Other.scala': 'package nebflow.foo\n\ndef other(): Unit = ()\n',
  });
  try {
    const r = gate(fx.root);
    assert.equal(r.code, 1, r.output);
    assert.match(r.output, /陈旧豁免项 src\/main\/scala\/nebflow\/foo\/Gone\.scala（phase 2）/);
  } finally { fx.dispose(); }
});

test('⑤ 入站监听与同名私有方法形态 ⇒ 不计数', () => {
  // ServerSocket / ServerSocketChannel / AsynchronousServerSocketChannel 是入站监听：
  // 词边界保证 raw-Socket 与 SocketChannel.open 模式不误吞它们；InetSocketAddress
  // 不是 socket 构造；neblink 式私有 openConnection（无点调用）不是 URL.openConnection。
  const fx = fixture([], {
    'src/main/scala/nebflow/foo/Server.scala': [
      'package nebflow.foo',
      'import java.net.{ServerSocket, InetSocketAddress}',
      'import java.nio.channels.{ServerSocketChannel, AsynchronousServerSocketChannel}',
      '',
      'val listener = new ServerSocket(0)',
      'val channel = ServerSocketChannel.open().bind(new InetSocketAddress(0))',
      'val asyncListener = AsynchronousServerSocketChannel.open()',
      'def openConnection(peer: String): String = peer',
      'val dial = openConnection("peer")',
      '',
    ].join('\n'),
  });
  try {
    const r = gate(fx.root);
    assert.equal(r.code, 0, r.output);
    assert.match(r.output, /0 outbound construction hit\(s\)/);
  } finally { fx.dispose(); }
});

test('⑥ 剥字符串正确性：三引号内命中、转义引号串内命中 ⇒ 不计数', () => {
  const fx = fixture([], {
    'src/main/scala/nebflow/foo/Strings.scala': [
      'package nebflow.foo',
      '',
      'val usage = """运行时形如 new Socket(host, port) 的提示文案"""',
      'val quoted = "他说：\\"HttpClient.newBuilder 是构造器\\"——转义引号不计数"',
      'def f(): Int = 1',
      '',
    ].join('\n'),
  });
  try {
    const r = gate(fx.root);
    assert.equal(r.code, 0, r.output);
    assert.match(r.output, /0 outbound construction hit\(s\)/);
  } finally { fx.dispose(); }
});

// 回归钉（2026-12-01 真树盘点抓到的剥串器缺陷形态）：
// WebFetchTool.scala 的 metaDesc 正则 `"""<meta…content="([^"]+)""""` 以**四连引号**
// 收尾（内容引号 + 终止符）。旧剥串法 indexOf('"""') 漏掉第 4 个引号 → 相位翻转 →
// 其后的真实构造被当字符串吞掉 → 假绿。钉：四连引号串之后的真实命中必须照红。
test('⑥b 回归钉：四连引号收尾的三引号串之后的真实构造 ⇒ 照红', () => {
  const fx = fixture([], {
    'src/main/scala/nebflow/foo/Regex.scala': [
      'package nebflow.foo',
      '',
      'val metaDesc = """<meta[^>]+name="description"[^>]+content="([^"]+)"""".r',
      '  .findFirstMatchIn(html)',
      'val c = HttpClient.newBuilder().build()',
      '',
    ].join('\n'),
  });
  try {
    const r = gate(fx.root);
    assert.equal(r.code, 1, r.output);
    assert.match(r.output, /Regex\.scala:5\u3000HttpClient\.newBuilder/);
    assert.doesNotMatch(r.output, /Regex\.scala:3/); // 三引号串本身不产生命中
  } finally { fx.dispose(); }
});

// 插值字符串的 ${...} 是代码：串内字面命中不计数，${} 内的真实构造要计数。
test('⑥c 插值串：字面不计数、${} 内构造计数', () => {
  const fx = fixture([], {
    'src/main/scala/nebflow/foo/Interp.scala': [
      'package nebflow.foo',
      '',
      'val hint = s"先 HttpClient.newBuilder 再 build —— 文案不计数"',
      'val client = s"${HttpClient.newBuilder().build()}"',
      '',
    ].join('\n'),
  });
  try {
    const r = gate(fx.root);
    assert.equal(r.code, 1, r.output);
    assert.match(r.output, /Interp\.scala:4\u3000HttpClient\.newBuilder/);
    assert.doesNotMatch(r.output, /Interp\.scala:3/);
  } finally { fx.dispose(); }
});

test('⑦ 用法提示退出码 ≠ 违规退出码（2 ≠ 1，--help 为 0）', () => {
  const fx = fixture([], {
    'src/main/scala/nebflow/foo/Tool.scala': 'val c = HttpClient.newBuilder().build()\n',
  });
  try {
    const violation = gate(fx.root);
    assert.equal(violation.code, 1, violation.output);
    const unknownArg = gate(fx.root, ['--bogus']);
    assert.equal(unknownArg.code, 2, unknownArg.output);
    const missingValue = gate(fx.root, ['--root']);
    assert.equal(missingValue.code, 2, missingValue.output);
    const help = gate(fx.root, ['--help']);
    assert.equal(help.code, 0, help.output);
    assert.notEqual(unknownArg.code, violation.code);
  } finally { fx.dispose(); }
});

test('⑧ --strict-empty 下非空豁免清单直接判红（阶段 4 零豁免）', () => {
  const fx = fixture([EXEMPT_ENTRY], {
    'src/main/scala/nebflow/foo/Legacy.scala': 'package nebflow.foo\nval c = HttpClient.newBuilder().build()\n',
  });
  try {
    const r = gate(fx.root, ['--strict-empty']);
    assert.equal(r.code, 1, r.output);
    assert.match(r.output, /豁免清单非空/);
  } finally { fx.dispose(); }
});

test('⑨ Scala import 别名重命名绕过同样被拦截', () => {
  const fx = fixture([], {
    'src/main/scala/nebflow/foo/Aliased.scala': [
      'package nebflow.foo',
      'import java.net.http.HttpClient as HC',
      'import java.net.{Socket => RawSock}',
      'val c = HC.newBuilder().build()',
      'val s = new RawSock("127.0.0.1", 80)',
      '',
    ].join('\n'),
  });
  try {
    const r = gate(fx.root);
    assert.equal(r.code, 1, r.output);
    assert.match(r.output, /Aliased\.scala:4\u3000HttpClient\(aliased\)/);
    assert.match(r.output, /Aliased\.scala:5\u3000raw Socket\(aliased\)/);
  } finally { fx.dispose(); }
});
