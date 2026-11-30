// askSid.js — ask 会话号派生**单点**（ask-file-identity 批 2026-11-30）。
//
// 根因（作者 2026-11-30 22:13 报障「askQuestion: no file binding for this session」，
// 现场 ask-6fc30924 不在服务端绑定表、同文件另有反斜杠身份 ask-0ac18fd0）：
// 改前客户端对 `absPath` **拼写原串**求 sha256 前 4 字节当会话号，服务端也按帧内
// 原串哈希落绑定 —— 同一文件的 `D:/…`、`D:\…`、`\\?\D:\…`、`C:\Users\admin\.stand\…`
// （数据根 Junction 别名）各生一个会话号，问句带的 id 与绑定表里的 id 必然分裂。
//
// 修法：派生入参先过 `canvasPath.js` 的 `canonicalFileKey` 词法归一（正/反斜杠、
// 盘符大小写、`\\?\` / `//?/` 扩展前缀折叠；点段拼写不折叠——与标签身份层同一份
// 实现，**禁再写第二套**），对归一后的规范拼写求哈希 —— 与服务端
// `AskSessions.canonicalSpelling → sessionIdFor` 逐字同口径。词法折叠不了的
// Junction 别名由服务端「实盘同文件复用 + 旧 id 别名表」兜底，askState 回帧的
// 服务端权威 sid 照旧回填（askDock consumeFrame），本模块只是把**抢跑问句**的
// 命中率从「同拼写才中」提到「同文件即中」。
//
// 模块纪律：叶子模块（只 import canvasPath），Node 测试直连；禁 DOM/WS 依赖。

import { canonicalFileKey } from './canvasPath.js';

/**
 * 服务端 `AskSessions.canonicalSpelling` 同口径的规范拼写：`canonicalFileKey`
 * 返回 `local\0<norm>`（device 空）——取 `\0` 之后的路径段。无法归一（相对路径 /
 * 含 `.` `..` 点段）⇒ 原串返回（改前行为，不猜）。
 */
export function canonicalAskSpelling(absPath) {
  const key = canonicalFileKey(absPath, '');
  if (!key) return String(absPath || '');
  return key.slice(key.indexOf('\0') + 1);
}

/** ask-<sha256(规范拼写) 前 4 字节 hex>；crypto 不可用 ⇒ ''（调用方按未派生处理）。 */
export async function askSidFor(absPath) {
  const norm = canonicalAskSpelling(absPath);
  try {
    const buf = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(norm));
    const hex = Array.from(new Uint8Array(buf).slice(0, 4))
      .map((b) => b.toString(16).padStart(2, '0'))
      .join('');
    return 'ask-' + hex;
  } catch {
    return '';
  }
}
