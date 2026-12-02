#!/usr/bin/env node
// mock-llm.mjs — OpenAI 兼容流式 mock（diff-ui-real-host 取证批专用，
// 2026-12-02；tests/fixtures/diff-canvas-native/mock-llm.mjs 的批内变体）。
//
// 与共享版的唯一差异：ask 触发判定**扫全部 user 消息**而不是只看最后一条 ——
// 现役 ask 提示词组合会把「当前文件绝对路径：…」绑定提示排在用户文本之后，
// 「只看最后一条」会漏配触发词 → 回 "ok"（真引擎照常收答、ask_edit 永不发生）。
// 其余状态机（tool → 终答 MOCK_DONE；delegate → 真派发）与共享版逐字一致。
//
// 端口取 argv[2]（缺省 18991）。仅监听 127.0.0.1。stdin 'quit' ⇒ 优雅关闭。
import http from 'node:http';

const PORT = Number(process.argv[2] || 18991);
const EDITS = [{
  old: 'beta\ngamma\ndelta\nepsilon\nzeta\neta\ntheta\niota\nkappa\nlambda\nmu\nnu\nxi\nomicron\npi',
  new: 'BETA-REVIEWED\ngamma\ndelta\nepsilon\nzeta\neta\ntheta\nIOTA-REVIEWED\nkappa\nlambda\nmu\nnu\nxi\nomicron\nPI-REVIEWED',
}];
// 同一文件的第二轮起（历史里已有 ask_edit 工具往返）改打**必命中**的单行编辑
//（omega 行首变 + 毫秒后缀保唯一）——第一轮已把 beta/pi 行改掉，第二轮原样重放
// 会被引擎拒（old_str not found），桌面层回合就长不出新 applied。
function editsForRound(messages) {
  const hadAskEdit = messages.some((m) => m?.role === 'assistant'
    && Array.isArray(m.tool_calls) && m.tool_calls.some((c) => c?.function?.name === 'ask_edit'));
  if (!hadAskEdit) return EDITS;
  return [{ old: 'omega', new: 'OMEGA-REVIEWED-' + Date.now() }];
}

function msgText(m) {
  const c = m?.content;
  if (typeof c === 'string') return c;
  if (Array.isArray(c)) return c.map((p) => (p && p.text === 'string' ? p.text : (typeof p?.text === 'string' ? p.text : ''))).join('\n');
  return '';
}

function anyUserText(messages) {
  return messages.filter((m) => m?.role === 'user').map((m) => msgText(m)).join('\n');
}

function boundPath(messages) {
  for (const m of messages) {
    const t = msgText(m);
    const hit = t.match(/当前文件绝对路径[：:]\s*(\S+)/);
    if (hit) return hit[1];
  }
  return process.env.MOCK_ASK_PATH || '';
}

function decide(messages) {
  let lastToolIdx = -1;
  for (let i = messages.length - 1; i >= 0; i--) {
    if (messages[i]?.role === 'tool') { lastToolIdx = i; break; }
  }
  if (lastToolIdx >= 0) {
    const answered = messages.slice(lastToolIdx + 1).some((m) => m?.role === 'assistant');
    if (!answered) return { kind: 'final', text: 'MOCK_DONE(' + msgText(messages[lastToolIdx]).slice(0, 60) + ')' };
  }
  const u = anyUserText(messages);
  if (u.includes('do ask edit now')) return { kind: 'ask-edit', path: boundPath(messages), edits: editsForRound(messages) };
  return { kind: 'ok' };
}

function chunk(delta, finish) {
  return 'data: ' + JSON.stringify({
    id: 'chatcmpl-mock', object: 'chat.completion.chunk', created: Math.floor(Date.now() / 1000),
    model: 'mock-1', choices: [{ index: 0, delta, finish_reason: finish ?? null }],
  }) + '\n\n';
}

function streamFor(decision) {
  if (decision.kind === 'ask-edit') {
    const calls = decision.edits.map((e, i) => ({
      index: i, id: 'call_mock_edit_' + i, type: 'function',
      function: { name: 'ask_edit', arguments: JSON.stringify({ path: decision.path || '', old_str: e.old, new_str: e.new, replace_all: false }) },
    }));
    return [
      chunk({ role: 'assistant' }),
      chunk({ tool_calls: calls }),
      chunk({}, 'tool_calls'),
      'data: [DONE]\n\n',
    ].join('');
  }
  const text = decision.kind === 'final' ? decision.text : 'ok';
  return [chunk({ role: 'assistant', content: '' }), chunk({ content: text }), chunk({}, 'stop'), 'data: [DONE]\n\n'].join('');
}

const server = http.createServer((req, res) => {
  if (req.method !== 'POST') { res.writeHead(404); res.end(); return; }
  let body = '';
  req.on('data', (d) => { body += d; });
  req.on('end', () => {
    try {
      const j = JSON.parse(body || '{}');
      const messages = Array.isArray(j.messages) ? j.messages : [];
      res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache', Connection: 'keep-alive' });
      res.end(streamFor(decide(messages)));
    } catch { res.writeHead(400); res.end('bad request'); }
  });
});
server.listen(PORT, '127.0.0.1', () => console.log('mock-llm-ui on ' + PORT));
server.on('error', (e) => { console.error('mock-llm-ui err', e.message); process.exit(1); });
process.stdin.resume();
process.stdin.on('data', (d) => { if (String(d).includes('quit')) { server.close(() => process.exit(0)); } });
