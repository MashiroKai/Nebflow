#!/usr/bin/env node
// mock-llm.mjs — OpenAI 兼容流式 mock（ask-code-copy 批专用变体）。
//
// 目的：让真引擎在无外部 LLM 的前提下跑出一个真 ask 回合，使 canvas ask 气泡里
// 经 renderMarkdown 真管线长出带 .code-block-wrap/.code-copy-btn 的代码块。
//
// 状态机（按 messages 最后一条 user 文本判定）：
//   含「给我一个代码块」→ 助手回复：说明 + ```python 围栏（内含唯一标记
//     ASK_CODE_COPY_MARKER_88，供剪贴板读回验源）；
//   其他 → 纯文本 "ok"。
//
// 端口取 argv[2]（缺省 18991）。仅监听 127.0.0.1。stdin 'quit' ⇒ 优雅关闭。
import http from 'node:http';

const PORT = Number(process.argv[2] || 18991);

function msgText(m) {
  const c = m?.content;
  if (typeof c === 'string') return c;
  if (Array.isArray(c)) return c.map((p) => (p && typeof p.text === 'string' ? p.text : '')).join('\n');
  return '';
}

const CODE_REPLY = [
  '下面是一段示例代码：',
  '',
  '```python',
  '# ASK_CODE_COPY_MARKER_88',
  'def greet():',
  '    print("hello ask-code-copy")',
  '',
  'greet()',
  '```',
  '',
  '代码块右上角有复制按钮。',
].join('\n');

function decideReply(text) {
  if (!text.includes('给我一个代码块')) return 'ok';
  // 格间唯一化（绿相位定案）：spec 触发词带格 id（「给我一个代码块（<label>）」），
  // 把 id 原样嵌进代码注释行——A1 按「标记 + 本格 id」双含校验，负控归因不串格。
  // 取**最后一个**匹配（绿四跑铁证：会话按文件跨格恢复 ⇒ 全消息文本同时含第 1 格
  // 与本格触发词，match() 首个匹配恒回第 1 格 id ⇒ 各格回复全嵌同一旧 id）。
  const matches = [...text.matchAll(/给我一个代码块[（(]([^）)]+)[）)]/g)];
  const cellId = matches.length ? matches[matches.length - 1][1] : null;
  if (!cellId) return CODE_REPLY;
  return CODE_REPLY.replace('# ASK_CODE_COPY_MARKER_88', '# ASK_CODE_COPY_MARKER_88\n# cell: ' + cellId);
}

// ask-code-copy harness fix (2026-12-01)：canvas ask 管线会把问题绑文件改写，
// 触发词不一定落在「最后一条 user 消息」里（首跑实捕：回复恒为 "ok"）。判定面
// 改为扫描**全部消息**的文本（含 system 上下文块）——fixture 匹配就该稳健。
function allMessagesText(messages) {
  return (messages || []).map((m) => msgText(m)).join('\n');
}

const server = http.createServer((req, res) => {
  if (req.method !== 'POST' || !req.url.includes('/chat/completions')) {
    res.writeHead(404).end();
    return;
  }
  let body = '';
  req.on('data', (d) => { body += d; });
  req.on('end', () => {
    let reply = 'ok';
    try {
      const j = JSON.parse(body || '{}');
      reply = decideReply(allMessagesText(j.messages || []));
    } catch { /* keep ok */ }
    res.writeHead(200, {
      'content-type': 'text/event-stream; charset=utf-8',
      'cache-control': 'no-cache',
      connection: 'keep-alive',
    });
    const chunk = (delta, finish) => res.write(
      'data: ' + JSON.stringify({
        id: 'chatcmpl-askcodecopy', object: 'chat.completion.chunk', model: 'mock-1',
        choices: [{ index: 0, delta, finish_reason: finish ?? null }],
      }) + '\n\n',
    );
    chunk({ role: 'assistant' });
    const parts = reply.match(/[\s\S]{1,120}/g) || [];
    for (const p of parts) chunk({ content: p });
    chunk({}, 'stop');
    res.write('data: [DONE]\n\n');
    res.end();
  });
});

server.listen(PORT, '127.0.0.1', () => {
  console.log(`[mock-llm] listening on 127.0.0.1:${PORT}`);
});
process.stdin.resume();
process.stdin.on('data', (d) => {
  if (String(d).trim() === 'quit') { server.close(); process.exit(0); }
});
