# Proposal — channel-file-card

## Problem

Pop 生成的 md/markdown/html/htm 当前优先进入长图转换；转换不可用时只发 `[未转图]` 文本占位，文件原件没有上传。另，双花括号消息引用牌及其它模板牌会被原样送入飞书/微信纯文本渠道。

## Behavior delta

- 图片仍以图片消息发送；文档及其它在盘普通文件必须先发送原文件（飞书 `im/v1/files` + `msg_type=file`，微信 sidecar `file_path`）。
- 可转换文件的长图只作为原件成功发送后的可选附加预览。预览失败写明失败原因；文件超限或上传失败仍发可读降级文本并记录日志，降级文案必须提供手机可打开的 Stand 控制台会话取件指引，不得只给本机路径。
- 渠道纯文本出站前剔除完整双花括号模板标记（包括 `{{msg:…}}` 引用卡与其它模板占位标记），面板/会话内部内容不改写。

## Acceptance

- Feishu image outbound remains covered by `RichOutboundSpec.R-3` (real upload seam + asserted `msg_type=image` in the current rich adapter leg); WeChat image outbound remains covered by `WeixinOutboundSpec.WO-R1` (`image_path`). Rich file tests assert original upload + `file` message and a refused upload's visible degradation; WeChat file tests assert the `file_path` item. `RichOutboundSpec.R-7a` and `WeixinOutboundSpec.WO-W10` assert mobile console retrieval guidance on refusal. These are offline recording seams, no network/credentials.
- Both real bridge text egress paths receive reference-card-shaped text and emit no `{{msg:…}}` token; negative controls prove ordinary text and unrelated brace content survive. They also assert surrounding text and line breaks are preserved. Known sibling templates named for this review: `{{takeover:…}}`, `{{item}}`, `{{index}}`, `{{len}}`, `{{agent_display_name}}`, `{{collab_sync_line}}`; arbitrary unknown double-brace substrings are not treated as engine templates and remain ordinary content.
- Existing console quote resolution is unchanged. `ConsoleQuoteResolverSpec` includes a real token minted by `MsgTokenRegistry` and resolved through `resolveForConsole`; UI chip rendering tests (`tests/msg-token-chip.spec.mjs`) are also retained. Channel tests do not test token registry lookup or feed a minted card through a model turn; no claim of real-token channel flow.
- Run focused Scala suites and `sbt scalafmtCheckAll`, both `scripts/run-checks.mjs` profiles, manifest check, then commit. No live credentials/network/restart; this batch does not merge or publish.

## Scope

Only social outbound file routing and the shared channel plain-text conversion/output boundary. No changes to token registry or console quote renderer. Real Feishu/WeChat validation deferred until authorized restart and author account verification.
