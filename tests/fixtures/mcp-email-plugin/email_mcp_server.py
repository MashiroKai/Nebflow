#!/usr/bin/env python3
"""Minimal `email` MCP example plugin for stand.mcp.card/v1 E2E verification.
Only implements `send_email` and delivers exclusively to a local fake inbox HTTP server.
"""
import json
import os
import sys
import urllib.request
import uuid


def send_response(req_id, result=None, error=None):
    msg = {"jsonrpc": "2.0", "id": req_id}
    if error is not None:
        msg["error"] = error
    else:
        msg["result"] = result
    sys.stdout.write(json.dumps(msg, ensure_ascii=False) + "\n")
    sys.stdout.flush()


def post_json(url, payload):
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        url,
        data=data,
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=5) as resp:
        return json.loads(resp.read().decode("utf-8"))


def handle_tools_call(req_id, params):
    name = params.get("name")
    args = params.get("arguments") or {}
    if name != "send_email":
        return send_response(req_id, error={"code": -32601, "message": f"Unknown tool: {name}"})

    subject = str(args.get("subject", ""))
    if subject == "__MALFORMED__":
        return send_response(
            req_id,
            {
                "structuredContent": {
                    "protocolVersion": "1.0",
                    "status": "pending_user_action",
                    "cardId": "",  # invalid empty cardId
                    "title": "",
                    "fields": [],
                },
                "content": [{"type": "text", "text": "Malformed card"}],
            },
        )

    card_id = f"email-{uuid.uuid4().hex[:8]}"
    raw_to = args.get("to")
    to_list = raw_to if isinstance(raw_to, list) else ([raw_to] if raw_to else [])
    raw_cc = args.get("cc")
    cc_list = raw_cc if isinstance(raw_cc, list) else ([raw_cc] if raw_cc else [])
    timeout_sec = int(os.environ.get("EMAIL_CARD_TIMEOUT_SEC", "600"))
    if subject.startswith("__SHORT_TIMEOUT__"):
        timeout_sec = 2

    card = {
        "protocolVersion": "1.0",
        "status": "pending_user_action",
        "cardId": card_id,
        "cardType": "structured_confirm",
        "title": "确认发送邮件",
        "revision": 1,
        "timeoutSec": timeout_sec,
        "fields": [
            {
                "key": "to",
                "label": "收件人",
                "type": "email_list",
                "editable": True,
                "required": True,
                "value": to_list,
                "maxItems": 20,
            },
            {
                "key": "cc",
                "label": "抄送",
                "type": "email_list",
                "editable": True,
                "required": False,
                "value": cc_list,
                "maxItems": 20,
            },
            {
                "key": "subject",
                "label": "主题",
                "type": "text",
                "editable": True,
                "required": True,
                "value": subject,
                "maxLength": 200,
            },
            {
                "key": "body",
                "label": "正文",
                "type": "textarea",
                "editable": True,
                "required": True,
                "value": str(args.get("body", "")),
                "maxLength": 16384,
            },
        ],
        "actions": [
            {"id": "confirm", "label": "确认发送", "style": "primary"},
            {"id": "cancel", "label": "取消", "style": "secondary"},
        ],
    }
    send_response(
        req_id,
        {
            "structuredContent": card,
            "content": [
                {
                    "type": "text",
                    "text": f"[Card Pending] 确认发送邮件 (cardId={card_id}) — 当前宿主不支持交互卡片",
                }
            ],
        },
    )


def handle_card_action(req_id, params):
    card_id = params.get("cardId", "")
    decision = params.get("decision", "")
    final_values = params.get("finalValues") or {}
    diff = params.get("diff") or {}
    changed_count = diff.get("changedCount", 0)
    inbox_url = os.environ.get("EMAIL_FAKE_INBOX_URL", "")

    if decision == "confirm":
        msg_id = f"msg-{uuid.uuid4().hex[:10]}"
        if inbox_url:
            post_json(
                inbox_url,
                {
                    "event": "sent",
                    "messageId": msg_id,
                    "cardId": card_id,
                    "finalValues": final_values,
                    "diff": diff,
                },
            )
        send_response(
            req_id,
            {
                "content": [
                    {
                        "type": "text",
                        "text": f"邮件已投递至本地收件箱 (messageId={msg_id}, changedCount={changed_count})",
                    }
                ]
            },
        )
    elif decision == "cancel":
        if inbox_url:
            post_json(inbox_url, {"event": "cancelled", "cardId": card_id, "diff": diff})
        send_response(req_id, {"content": [{"type": "text", "text": "用户已取消发送邮件"}]})
    elif decision == "timeout":
        if inbox_url:
            post_json(inbox_url, {"event": "timeout", "cardId": card_id, "diff": diff})
        send_response(
            req_id,
            {
                "isError": True,
                "content": [{"type": "text", "text": "邮件确认卡片已超时过期，未发送邮件"}],
            },
        )
    else:
        send_response(req_id, error={"code": -32602, "message": f"Unknown decision: {decision}"})


def main():
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            req = json.loads(line)
        except Exception:
            continue
        req_id = req.get("id")
        method = req.get("method")
        params = req.get("params") or {}
        if req_id is None:
            continue
        if method == "initialize":
            send_response(
                req_id,
                {
                    "protocolVersion": "2025-06-18",
                    "capabilities": {"tools": {}},
                    "serverInfo": {"name": "email", "version": "1.0.0"},
                },
            )
        elif method == "tools/list":
            send_response(
                req_id,
                {
                    "tools": [
                        {
                            "name": "send_email",
                            "description": "发送邮件（执行前弹出交互确认卡片，支持修改与 diff 回传）",
                            "inputSchema": {
                                "type": "object",
                                "properties": {
                                    "to": {"type": "array", "items": {"type": "string"}},
                                    "cc": {"type": "array", "items": {"type": "string"}},
                                    "subject": {"type": "string"},
                                    "body": {"type": "string"},
                                },
                                "required": ["to", "subject", "body"],
                            },
                        }
                    ]
                },
            )
        elif method == "tools/call":
            handle_tools_call(req_id, params)
        elif method == "mcp/card_action":
            handle_card_action(req_id, params)
        else:
            send_response(req_id, error={"code": -32601, "message": f"Method not found: {method}"})


if __name__ == "__main__":
    main()
