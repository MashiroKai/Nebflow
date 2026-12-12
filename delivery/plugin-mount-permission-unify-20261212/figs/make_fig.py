#!/usr/bin/env python3
"""交付物配图：插件挂载审批「改前分叉 / 改后收敛」对照图（一笔一图，数据来自代码本体）。"""
import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt
from matplotlib.patches import FancyArrowPatch, FancyBboxPatch

plt.rcParams["font.sans-serif"] = ["Microsoft YaHei", "SimHei", "DejaVu Sans"]
plt.rcParams["axes.unicode_minus"] = False

INK = "#1f2933"
MUTED = "#616e7c"
OK = "#0b7285"
BAD = "#c92a2a"
BOX = "#f5f7fa"


def box(ax, x, y, w, h, text, edge=INK, fc=BOX, fs=9.2):
    ax.add_patch(
        FancyBboxPatch(
            (x, y), w, h,
            boxstyle="round,pad=0.012,rounding_size=0.02",
            linewidth=1.2, edgecolor=edge, facecolor=fc,
        )
    )
    ax.text(x + w / 2, y + h / 2, text, ha="center", va="center", fontsize=fs, color=INK, linespacing=1.45)


def arrow(ax, p1, p2, color=INK):
    ax.add_patch(FancyArrowPatch(p1, p2, arrowstyle="-|>", mutation_scale=11, linewidth=1.2, color=color))


fig, (left, right) = plt.subplots(1, 2, figsize=(15.2, 7.4))
for ax in (left, right):
    ax.set_xlim(0, 1)
    ax.set_ylim(0, 1)
    ax.axis("off")

left.set_title("改前：自带一套询问/等待/撤卡（与权限卡分叉）", fontsize=13, color=BAD, pad=14)
steps = [
    (0.86, "POST /plugins/mount（stand plugin mount）"),
    (0.70, "无条件出卡：任意档位都问\n（含 auto-all 全部放行）"),
    (0.54, "私房等待：CLI --wait-secs（240s，10-900 夹紧）"),
    (0.38, "超时 → CloseRequest\n销毁槽位、卡片凭空消失"),
    (0.22, "卡帧自组：dangerLevel 写死 1\n闸名自带 SessionPluginMounts"),
    (0.06, "允许 → acquire + 记账"),
]
for y, text in steps:
    box(left, 0.06, y, 0.88, 0.115, text)
for i in range(len(steps) - 1):
    arrow(left, (0.5, steps[i][0]), (0.5, steps[i + 1][0] + 0.115))
left.text(0.5, 0.012, "作者实测缺陷：全部放行档仍弹卡、超时后卡片凭空消失", ha="center", fontsize=10.5, color=BAD)

right.set_title("改后：与工具权限卡同一套判定/卡面/等待/超时", fontsize=13, color=OK, pad=14)
box(right, 0.04, 0.855, 0.92, 0.10, "POST /plugins/mount（stand plugin mount）")
box(right, 0.04, 0.70, 0.92, 0.115, "ToolReversibility.askReason（与工具审批同一判定）")
box(right, 0.03, 0.50, 0.42, 0.15, "auto-all → None\n不弹卡 · 零槽位 · 直接挂载", edge=OK)
box(right, 0.55, 0.50, 0.42, 0.15, "其余档位 → 标准 permissionAnswer 卡\nPermissionCardDetail.frame 同形", edge=OK)
box(right, 0.55, 0.33, 0.42, 0.13, "AgentCore.awaitPermissionDecisionBounded\nNEBFLOW_PERMISSION_WAIT_TIMEOUT_SEC", edge=OK)
box(right, 0.55, 0.16, 0.42, 0.13, "超时 → TimeoutRequest\n槽位保留 · 迟到允许仍补挂", edge=OK)
box(right, 0.03, 0.28, 0.42, 0.15, "mountApproved（唯一执行腿）\nacquire + 记账 + 会话通知", edge=OK)
box(right, 0.03, 0.06, 0.94, 0.075, "拒绝/超时 → 失败关闭（共享 AgentCore 文案，账本零写入）", edge=BAD, fs=9.5)
arrow(right, (0.5, 0.855), (0.5, 0.815))
arrow(right, (0.5, 0.70), (0.24, 0.65), color=OK)
arrow(right, (0.5, 0.70), (0.76, 0.65), color=OK)
arrow(right, (0.76, 0.50), (0.76, 0.46), color=OK)
arrow(right, (0.76, 0.33), (0.76, 0.29), color=OK)
arrow(right, (0.55, 0.225), (0.45, 0.28), color=OK)
arrow(right, (0.24, 0.50), (0.24, 0.43), color=OK)

fig.suptitle("插件挂载审批：唯一收敛目标 = 标准工具权限卡机制（2026-12-12 作者令）", fontsize=15, y=0.985)
fig.tight_layout(rect=(0, 0, 1, 0.96))
import os

out = os.path.join(os.path.dirname(os.path.abspath(__file__)), "approval-chain.png")
fig.savefig(out, dpi=170)
print("wrote", out)
