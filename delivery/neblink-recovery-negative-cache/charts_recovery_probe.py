# -*- coding: utf-8 -*-
"""Neblink 恢复期负缓存拦截修复 · 双基线对照图（本机环回合成数据，非真双机）。

数据源（逐字，终局绿跑）：
  candidate: D:/stand-tmp/neblink-resilience-first-pass/evidence/candidate/recovery-events.jsonl
             仅取终局 11/11 绿跑的 T2-end-to-end 事件（ts=1795962984*）。
  baseline:  D:/stand-tmp/neblink-resilience-first-pass/evidence/baseline/recovery-events.jsonl
             基线 e452aa529（无修复）+ 同一份 spec，复现组 3 红 / 守卫组 8 绿。
"""
import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt

plt.rcParams["font.family"] = "Microsoft YaHei"
plt.rcParams["axes.unicode_minus"] = False

OUT = "D:/stand-tmp/neblink-resilience-first-pass"

# ---- 终局跑逐字读数 ----
cand = {  # candidate（修复后）
    "probe_dial": 1,          # probeAttempted = http://127.0.0.1:65193
    "recovery_dial": 1,       # attempted = http://127.0.0.1:65193
    "ws_up": 1,               # connectedAfterRecovery = true
    "exec_blocked": 0,        # execPlaneBlockedAfterRecovery = false
    "left_outage": 59995,     # leftAfterOutageMs
    "left_probe": 59986,      # leftAfterProbeMs
    "recovery_wall": 12,      # recoveryWallMs
    "outage_wall": 37,        # outageWallMs
}
base = {  # baseline（e452aa529，无修复）
    "probe_dial": 0,          # probeAttempted = ""（空 = 零拨号）
    "recovery_dial": 0,       # attempted = ""
    "ws_up": 0,               # connectedAfterRecovery = false
    "exec_blocked": 1,        # execPlaneBlockedAfterRecovery = true
    "left_outage": 59989,
    "left_probe": 59986,
    "recovery_wall": 5,
    "outage_wall": 46,
}

C_BASE, C_CAND = "#c0504d", "#4f81bd"

# ================= 图 1：恢复拍对照（拨号行为 × 恢复结局） =================
metrics = ["半开探测拍\n真拨候选数", "恢复拍\n真拨候选数", "恢复后\nWS 在册", "恢复后\n执行面仍拦截"]
mv_base = [base["probe_dial"], base["recovery_dial"], base["ws_up"], base["exec_blocked"]]
mv_cand = [cand["probe_dial"], cand["recovery_dial"], cand["ws_up"], cand["exec_blocked"]]

fig, ax = plt.subplots(figsize=(8.6, 4.8), dpi=150)
x = range(len(metrics))
w = 0.36
b1 = ax.bar([i - w / 2 for i in x], mv_base, w, label="基线 e452aa529（无修复）", color=C_BASE)
b2 = ax.bar([i + w / 2 for i in x], mv_cand, w, label="候选修复 bug/neblink-recovery-negative-cache", color=C_CAND)
for bars in (b1, b2):
    for r in bars:
        ax.text(r.get_x() + r.get_width() / 2, r.get_height() + 0.03,
                f"{int(r.get_height())}", ha="center", va="bottom", fontsize=10)
ax.set_xticks(list(x))
ax.set_xticklabels(metrics, fontsize=10)
ax.set_ylim(0, 1.35)
ax.set_yticks([0, 1])
ax.set_ylabel("计数（拦截 = 1 为坏）")
ax.set_title("同地址恢复拍对照：负缓存拦截的有无（终局绿跑逐字值）\n"
             "基线：半开拍零拨号、恢复拍不拨、执行面仍拦截（lastError=ConnectException）", fontsize=11)
ax.legend(fontsize=9, loc="upper center", ncol=2)
ax.spines[["top", "right"]].set_visible(False)
fig.text(0.01, 0.01, "本机环回合成（RestartablePeer 同端口重启）；未证真双机。数据: evidence/*/recovery-events.jsonl T2-end-to-end",
         fontsize=7, color="#666")
fig.tight_layout(rect=[0, 0.03, 1, 1])
fig.savefig(f"{OUT}/fig1-recovery-beat-contrast.png")
plt.close(fig)

# ================= 图 2：账本窗口对照（真拨失败不得续期） =================
beats = ["置窗拍后\n(leftAfterOutageMs)", "半开探测拍后\n(leftAfterProbeMs)"]
base_v = [base["left_outage"], base["left_probe"]]
cand_v = [cand["left_outage"], cand["left_probe"]]

fig, ax = plt.subplots(figsize=(8.6, 4.8), dpi=150)
xb = range(len(beats))
w = 0.36
b1 = ax.bar([i - w / 2 for i in xb], base_v, w, label="基线 e452aa529（半开拍被拦成零拨号）", color=C_BASE)
b2 = ax.bar([i + w / 2 for i in xb], cand_v, w, label="候选修复（半开拍真拨，refused ≈1ms）", color=C_CAND)
for bars, side in ((b1, base), (b2, cand)):
    for r in bars:
        ax.text(r.get_x() + r.get_width() / 2, r.get_height() + 120,
                f"{int(r.get_height())}ms", ha="center", va="bottom", fontsize=9)
# 窗口差值标注（衰减量 = 拍间真实流逝，非续期）——放顶部空带，不压柱
ax.text(0.02, 0.955, f"基线 Δ = {base['left_probe']-base['left_outage']}ms（零拨号，窗口只自然衰减）",
        transform=ax.transAxes, fontsize=9.5, color=C_BASE, va="top")
ax.text(0.02, 0.875, f"候选 Δ = {cand['left_probe']-cand['left_outage']}ms（真拨失败仍不续期 = 修复不变量）",
        transform=ax.transAxes, fontsize=9.5, color=C_CAND, va="top")
ax.text(0.5, 0.79, "Δ<0 = 只衰减未续期；候选侧探测拍 probeAttempted 非空（真拨发生）",
        transform=ax.transAxes, fontsize=8.5, color="#444", va="top")
ax.set_xticks(list(xb))
ax.set_xticklabels(beats, fontsize=10)
ax.set_ylabel("共用账本剩余窗（ms，合成窗 60s）")
ax.set_ylim(59000, 60400)
ax.set_title("负账本窗口对照：半开探测失败不续期（两拍间隔仅数 ms，窗口只衰减）\n"
             "候选侧关键点：探测拍确有真拨（probeAttempted 非空）仍不续期", fontsize=11)
ax.legend(fontsize=9, loc="lower right")
ax.spines[["top", "right"]].set_visible(False)
fig.text(0.01, 0.01, "本机环回合成；60s 窗 = P2pProbePolicy.negativeWindowMs(1)（生产按连击升级，封顶 15min）。数据: T2-end-to-end",
         fontsize=7, color="#666")
fig.tight_layout(rect=[0, 0.03, 1, 1])
fig.savefig(f"{OUT}/fig2-ledger-window-renewal.png")
plt.close(fig)

print("charts written:",
      f"{OUT}/fig1-recovery-beat-contrast.png",
      f"{OUT}/fig2-ledger-window-renewal.png", sep="\n  ")
