#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""结构图路线（rich diagram）：graphviz dot 生成「彩色区块 + 引线 + 虚线分组容器」。

这是本插件里唯一能画出那种图的路线，也是**交付文档里禁止 mermaid 之后的替代品**
（条款 R23；mermaid 只留给主会话聊天回复）。输入是一份小 JSON 描述（层/块/连线），
输出是 dot 源 + 真实渲染出的 SVG/PNG——图注、数据来源、渲染记录三者齐全才算交付。

JSON 形状：
  {"title": "...",                       # 写进图注的标题（图内不放解释文字）
   "rankdir": "LR",                      # LR=流程/数据流，TB=分层/拓扑
   "groups": [{"id":"g1","label":"接入层"}],                       # 虚线分组容器
   "nodes":  [{"id":"web","label":"Web UI","group":"g1","kind":"client"}],
   "edges":  [{"from":"web","to":"gw","label":"WS","style":"dashed"}]}

  kind 取 client / core / data / external 四类语义色（core §1 架构图配色表）；
  未给 kind 按 external（虚线边框、白底）画。

用法：
  python3 arch-diagram.py --spec plan.json --out ~/.stand/plots/arch.svg
  python3 arch-diagram.py --demo --out ~/.stand/plots/arch.svg        # 自带三层示例
  python3 arch-diagram.py --demo --print-dot                          # 只打印 dot 源（不需要 graphviz）

缺 graphviz 时：dot 源照常落盘，渲染步骤明确报缺装（不空转、不手画 SVG）。
"""
import argparse
import json
import platform
import shutil
import subprocess
import sys
from pathlib import Path

# 语义色：与 core §1「graphviz 架构图规范」同表（客户端灰 / 核心强调蓝 / 存储暖色 / 外部虚线）
KIND_STYLE = {
    "client":   {"fillcolor": "#e8eaed", "fontcolor": "#1b1e26", "color": "#b9bfca", "style": "rounded,filled"},
    "core":     {"fillcolor": "#5e6ad2", "fontcolor": "#ffffff", "color": "#4a55b8", "style": "rounded,filled"},
    "data":     {"fillcolor": "#f6e3cf", "fontcolor": "#1b1e26", "color": "#d8a970", "style": "rounded,filled"},
    "external": {"fillcolor": "#ffffff", "fontcolor": "#1b1e26", "color": "#8a8f98", "style": "rounded,filled,dashed"},
}
FONT = {"Windows": "Microsoft YaHei", "Darwin": "PingFang SC"}.get(platform.system(), "Noto Sans CJK SC")

DEMO = {
    "title": "三层结构示例（示例数据）",
    "rankdir": "LR",
    "groups": [
        {"id": "client", "label": "接入面"},
        {"id": "core", "label": "服务面"},
        {"id": "store", "label": "存储面"},
    ],
    "nodes": [
        {"id": "web", "label": "Web UI", "group": "client", "kind": "client"},
        {"id": "cli", "label": "CLI", "group": "client", "kind": "client"},
        {"id": "gw", "label": "Gateway", "group": "core", "kind": "core"},
        {"id": "engine", "label": "编排引擎", "group": "core", "kind": "core"},
        {"id": "db", "label": "JSON 文件族", "group": "store", "kind": "data"},
        {"id": "llm", "label": "LLM 适配器", "kind": "external"},
    ],
    "edges": [
        {"from": "web", "to": "gw", "label": "WS"},
        {"from": "cli", "to": "gw", "label": "REST"},
        {"from": "gw", "to": "engine"},
        {"from": "engine", "to": "db", "label": "原子写"},
        {"from": "engine", "to": "llm", "label": "JSON", "style": "dashed"},
    ],
}


def q(text):
    """dot 字符串字面量：双引号内的 backslash / 双引号必须转义。"""
    return '"%s"' % str(text).replace("\\", "\\\\").replace('"', '\\"')


def build_dot(spec):
    lines = [
        "digraph arch {",
        f'  graph [rankdir={spec.get("rankdir", "LR")}, bgcolor="transparent", '
        f'fontname={q(FONT)}, fontsize=13, nodesep=0.35, ranksep=0.55, pad=0.2];',
        f'  node [shape=box, style="rounded,filled", fontname={q(FONT)}, fontsize=12, penwidth=1.2];',
        f'  edge [fontname={q(FONT)}, fontsize=9, color="#8a8f98", arrowsize=0.7];',
    ]
    grouped = {}
    for node in spec.get("nodes", []):
        grouped.setdefault(node.get("group"), []).append(node)
    for group in spec.get("groups", []):
        gid = group["id"]
        lines += [
            f'  subgraph cluster_{gid} {{',
            '    style="rounded,dashed"; color="#8a8f98"; penwidth=1.1;',
            f'    fontname={q(FONT)}; fontsize=11; fontcolor="#8a8f98";',
            f'    label={q(group.get("label", gid))};',
        ]
        for node in grouped.get(gid, []):
            lines.append("  " + node_line(node))
        lines.append("  }")
    for node in grouped.get(None, []):
        lines.append("  " + node_line(node))
    for edge in spec.get("edges", []):
        attrs = [f'label={q(edge["label"])}'] if edge.get("label") else []
        if edge.get("style"):
            attrs.append(f'style={q(edge["style"])}')
        tail = " [" + ", ".join(attrs) + "]" if attrs else ""
        lines.append(f'  {q(edge["from"])} -> {q(edge["to"])}{tail};')
    lines.append("}")
    return "\n".join(lines) + "\n"


def node_line(node):
    style = dict(KIND_STYLE.get(node.get("kind"), KIND_STYLE["external"]))
    extra = []
    if node.get("shape"):
        extra.append(f'shape={q(node["shape"])}')
    return (f'{q(node["id"])} [label={q(node.get("label", node["id"]))}, '
            f'style={q(style["style"])}, fillcolor={q(style["fillcolor"])}, '
            f'color={q(style["color"])}, fontcolor={q(style["fontcolor"])}'
            + ("".join(", " + e for e in extra)) + "];")


def find_dot(explicit):
    if explicit:
        return explicit
    found = shutil.which("dot")
    if found:
        return found
    for cand in (r"C:\Program Files\Graphviz\bin\dot.exe",
                 r"C:\Program Files (x86)\Graphviz\bin\dot.exe",
                 "/opt/homebrew/bin/dot", "/usr/local/bin/dot", "/usr/bin/dot"):
        if Path(cand).is_file():
            return cand
    return None


def main():
    ap = argparse.ArgumentParser(description="graphviz 结构图（彩色区块 + 引线 + 虚线分组容器）")
    ap.add_argument("--spec", help="JSON 描述文件")
    ap.add_argument("--demo", action="store_true", help="用自带三层示例出图")
    ap.add_argument("--out", help="输出文件（.svg / .png；扩展名决定渲染格式）")
    ap.add_argument("--print-dot", action="store_true", help="只打印 dot 源，不渲染")
    ap.add_argument("--dot-bin", default=None, help="dot 可执行文件路径（缺省自动探测）")
    args = ap.parse_args()

    if args.demo:
        spec = DEMO
    elif args.spec:
        spec = json.loads(Path(args.spec).read_text(encoding="utf-8"))
    else:
        ap.error("给 --spec 或 --demo")
    source = build_dot(spec)
    if args.print_dot or not args.out:
        print(source, end="")
        if args.print_dot:
            return 0
    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    dot_src = out.with_suffix(".dot")
    dot_src.write_text(source, encoding="utf-8")
    fmt = out.suffix.lstrip(".").lower() or "svg"
    dot = find_dot(args.dot_bin)
    if not dot:
        print(f"[arch-diagram] dot 源已落盘：{dot_src}\n"
              "  缺 graphviz：装 https://graphviz.org/download/ 后用 `dot -Tsvg -o <out> <dot>` "
              "渲染（或 --dot-bin 指定路径）。不手画 SVG。", file=sys.stderr)
        return 3
    proc = subprocess.run([dot, f"-T{fmt}", "-o", str(out), str(dot_src)],
                          capture_output=True, text=True)
    if proc.returncode != 0:
        print(f"[arch-diagram] 渲染失败：{proc.stderr.strip()}", file=sys.stderr)
        return proc.returncode
    groups = len(spec.get("groups", []))
    print(f"[arch-diagram] {out}（{dot} · {fmt} · {groups} 个虚线分组 / "
          f"{len(spec.get('nodes', []))} 块 / {len(spec.get('edges', []))} 条引线）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
