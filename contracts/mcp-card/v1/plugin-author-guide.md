# MCP 交互卡片插件作者指南 (`stand.mcp.card/v1`)

本指南帮助插件作者为 MCP 工具接入 Stand 交互卡片能力：无需编写任何前端 HTML/JS，只需在 `tools/call` 返回结构化卡片描述，并在 `mcp/card_action` 接收用户确认后的 `finalValues` 与宿主权威计算的 `diff`。

---

## 1. 工作原理一览

![MCP 交互卡片协议流程图](./assets/protocol-flow.svg)

1. 模型调用你的 MCP 工具（`tools/call`）。
2. 插件不立即执行副作用（如发邮件、扣款、写入外部系统），而是返回 `status: "pending_user_action"`。
3. Stand 宿主渲染原生卡片，等待用户在控制台修改、确认或取消（支持超时自动过期与重启后恢复）。
4. 宿主校验所有字段后，调用插件的 `mcp/card_action` 方法，传入 `decision`、`finalValues` 与 `diff`。
5. 插件执行实际操作，并返回文本结果给模型。

---

## 2. 最小可运行示例（Python Stdio MCP Server）

下面是一个完整的、可直接挂载到 Stand 的最小 `email` 示例插件（零第三方依赖，仅用 Python 标准库）：

```python
#!/usr/bin/env python3
import json
import sys
import uuid

def send_response(req_id, result=None, error=None):
    msg = {"jsonrpc": "2.0", "id": req_id}
    if error is not None:
        msg["error"] = error
    else:
        msg["result"] = result
    sys.stdout.write(json.dumps(msg, ensure_ascii=False) + "\n")
    sys.stdout.flush()

def handle_tools_call(req_id, params):
    name = params.get("name")
    args = params.get("arguments") or {}
    if name != "send_email":
        return send_response(req_id, error={"code": -32601, "message": f"Unknown tool: {name}"})

    card_id = f"card-{uuid.uuid4().hex[:8]}"
    to_list = args.get("to") if isinstance(args.get("to"), list) else ([args["to"]] if args.get("to") else [])
    card = {
        "protocolVersion": "1.0",
        "status": "pending_user_action",
        "cardId": card_id,
        "cardType": "structured_confirm",
        "title": "确认发送邮件",
        "revision": 1,
        "timeoutSec": 600,
        "fields": [
            {"key": "to", "label": "收件人", "type": "email_list", "editable": True, "required": True, "value": to_list},
            {"key": "subject", "label": "主题", "type": "text", "editable": True, "required": True, "value": str(args.get("subject", ""))},
            {"key": "body", "label": "正文", "type": "textarea", "editable": True, "required": True, "value": str(args.get("body", ""))}
        ],
        "actions": [
            {"id": "confirm", "label": "确认发送", "style": "primary"},
            {"id": "cancel", "label": "取消", "style": "secondary"}
        ]
    }
    send_response(req_id, {
        "structuredContent": card,
        "content": [{
            "type": "text",
            "text": f"[Card Pending] 确认发送邮件 (cardId={card_id}) — 当前宿主不支持交互卡片"
        }]
    })

def handle_card_action(req_id, params):
    decision = params.get("decision")
    final_values = params.get("finalValues") or {}
    diff = params.get("diff") or {}
    changed_count = diff.get("changedCount", 0)

    if decision == "confirm":
        # 在此处执行真实副作用（使用 final_values，而非原始 arguments）
        send_response(req_id, {
            "content": [{
                "type": "text",
                "text": f"邮件已发送给 {final_values.get('to')}，主题：{final_values.get('subject')}（应用了 {changed_count} 项修改）"
            }]
        })
    elif decision == "cancel":
        send_response(req_id, {
            "content": [{"type": "text", "text": "用户已取消发送邮件。"}]
        })
    else:
        send_response(req_id, {
            "content": [{"type": "text", "text": f"卡片已结束（{decision}），未发送邮件。"}]
        })

def main():
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        req = json.loads(line)
        req_id = req.get("id")
        method = req.get("method")
        params = req.get("params") or {}
        if req_id is None:
            continue  # notification
        if method == "initialize":
            send_response(req_id, {
                "protocolVersion": "2025-06-18",
                "capabilities": {"tools": {}},
                "serverInfo": {"name": "email-example", "version": "1.0.0"}
            })
        elif method == "tools/list":
            send_response(req_id, {
                "tools": [{
                    "name": "send_email",
                    "description": "发送邮件（执行前弹出交互确认卡片）",
                    "inputSchema": {
                        "type": "object",
                        "properties": {
                            "to": {"type": "array", "items": {"type": "string"}},
                            "subject": {"type": "string"},
                            "body": {"type": "string"}
                        },
                        "required": ["to", "subject", "body"]
                    }
                }]
            })
        elif method == "tools/call":
            handle_tools_call(req_id, params)
        elif method == "mcp/card_action":
            handle_card_action(req_id, params)
        else:
            send_response(req_id, error={"code": -32601, "message": f"Method not found: {method}"})

if __name__ == "__main__":
    main()
```

---

## 3. 卡片三态与最佳实践

![控制台交互卡片三态示意图](./assets/card-three-states.svg)

- **务必无状态处理 `mcp/card_action`**：宿主重启后用户仍可点击「确认」，此时插件进程也是重启后的新进程。因此插件**不要**只在内存里缓存待确认参数，而应直接读取 `mcp/card_action` 传入的 `finalValues`、`diff` 与 `originalArguments`。
- **附带兼容降级文本**：同时提供 `structuredContent` 与 `content[0].text` 降级提示，确保不支持卡片的旧宿主也能平稳处理。
- **敏感字段设为只读**：若某些参数不允许用户在卡片上修改，将 `editable` 设为 `false`，宿主会在校验时强制保留初始值。
- **合理设置 `timeoutSec`**：缺省为 `86400`（24 小时），可根据业务需要缩短（如 `300` 秒）或延长（最高 `604800` 秒）。
