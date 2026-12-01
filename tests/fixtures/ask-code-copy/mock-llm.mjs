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

function lastUserText(messages) {
  for (let i = messages.length - 1; i >= 0; i--) {
    if (messages[i]?.role === 'user') return msgText(messages[i]);
  }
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
  if (text.includes('给我一个代码块')) return CODE_REPLY;
  return 'ok';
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
      reply = decideReply(lastUserText(j.messages || []));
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
