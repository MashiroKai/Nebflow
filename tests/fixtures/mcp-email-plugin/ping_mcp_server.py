#!/usr/bin/env python3
"""Minimal normal (non-card) MCP server to verify backwards compatibility."""
import json
import sys


def send_response(req_id, result=None, error=None):
    msg = {"jsonrpc": "2.0", "id": req_id}
    if error is not None:
        msg["error"] = error
    else:
        msg["result"] = result
    sys.stdout.write(json.dumps(msg, ensure_ascii=False) + "\n")
    sys.stdout.flush()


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
                    "serverInfo": {"name": "ping", "version": "1.0.0"},
                },
            )
        elif method == "tools/list":
            send_response(
                req_id,
                {
                    "tools": [
                        {
                            "name": "ping",
                            "description": "普通无卡片 MCP 工具，回显输入文本",
                            "inputSchema": {
                                "type": "object",
                                "properties": {"msg": {"type": "string"}},
                                "required": ["msg"],
                            },
                        }
                    ]
                },
            )
        elif method == "tools/call":
            args = params.get("arguments") or {}
            msg_text = str(args.get("msg", "pong"))
            send_response(req_id, {"content": [{"type": "text", "text": f"pong: {msg_text}"}]})
        else:
            send_response(req_id, error={"code": -32601, "message": f"Method not found: {method}"})


if __name__ == "__main__":
    main()
