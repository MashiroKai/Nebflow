# Neblink 恢复期负缓存拦截修复 · 首批（recfix 批）

## ① 读者提要

Neblink 断网恢复后，恢复期半开探测拍被共用负缓存折成零拨号、真拨通也不清账，对端明明回来了执行面仍陪跑满升级窗。本批两处修：半开拍穿透负缓存真拨；半开赢家恒清账。双基线对照：基线复现组 3 红、候选 11/11 绿，守卫 8 例两面同绿。

**候选 SHA**：`de26c59bbc59a0901deb314bfa181728e238a619`（分支 `bug/neblink-recovery-negative-cache`，基 `e452aa529`；分支头 `4ccee7991` 含交付工件入库 `delivery/neblink-recovery-negative-cache/`；未推送、未合入、未操作生产）。MANIFEST：worktree `check-delivery --manifest-only` EXIT=0，delivery 4 件入库；primary checkout 报 SKIP（属正常）；evidence 8 件按仓库 gitignore 设计留 tmp 未入库。

## ② 缺口与证据

**现网取证**（`D:/stand-tmp/neblink-live-connectivity-20261129/neblink-connectivity-forensics__20261129_203615.md`）：19:47–19:53 ≥9 波全 negative-cache hit；19:53 窗剩 ~14min；19:54:25 恢复全靠候选表变更（addressKey 失效）侥幸——**同地址恢复没有这条兜底**。

**缺口两点**（`NeblinkPresenceService.scala`，改动前语义）：

1. `dialGatedRound`：F-D 全候选抑制拍（半开探测拍）先被共用负缓存分支折成**零成本轮**——违反 F-D 契约「抑制窗内绝不零拨号（仍每拍半开探测最优候选）」。后果：对端恢复后，地址集不变 ⇒ `P2pPathDecision.addressKey` 不变 ⇒ 账本不失效，本腿要等满升级窗（封顶 15min，每次全候选失败还续期）才第一次真拨。
2. `noteReachOutcome`：`probeOnly` 拍把成功与失败**一起**跳过——失败面跳过是对的（防半开探测无限续期），成功面被一起跳过是误伤：`noteSuccess` 只清账、零续期效应，而半开赢家是一次真实拨通（真 WS 握手 + 发布）。后果：恢复后首个执行面下发仍读「known unreachable (negative cache)」。

两缺口叠加 = **恢复期负缓存拦截**：恢复的实证被账本拦在门外。

## ③ 修复内容（候选 `de26c59bb`）

| 点 | 位置 | 改法 |
|---|---|---|
| ① | `src/main/scala/nebflow/neblink/relay/NeblinkPresenceService.scala:543` | `dialGatedRound`：`(if probeOnly then IO.pure(None) else reachCacheHitMs(peer, startedAtMs)).flatMap{...}` —— 半开拍跳过共用账本判定直接探测；**非半开拍的零成本轮逐字节保留**（砍探测税面不受影响） |
| ② | 同上 `:683-686` | `noteReachOutcome`：`winner` 臂恒 `ledger.noteSuccess(peer.deviceId)`（probeOnly 含）；失败臂既有跳过口径逐字节不变（probeOnly / truncated / 零拨号仍不写失败 ⇒ 不续期） |

成本口径：半开拍成本仍是 F-D 自己预算过的 1×budget/拍；失败不写账本 ⇒ 窗口不被探测续期；拨通即清账。

## ④ 验收证据（双基线同 spec 对照）

**测试**：`src/test/scala/nebflow/neblink/NeblinkPresenceRecoveryLedgerSpec.scala`（本批新增，11 例）。夹具：`RestartablePeer`（真 TCP + 101 握手，同端口 stop/start 重启 = 同地址恢复）、`SilentPeer`（accept 永不回 = Timeout 轴；本机环回关端口 = refused 轴）；生命周期一律 `.guarantee(IO{close})`；证据走 `NB_RECOVERY_EVIDENCE_ROOT` 落 `recovery-events.jsonl`。合成口径诚实标注：`FastEviction = EvictionPolicy(refusalStrikes=1, timeoutStrikes=1, suppressedTtlMs=120s)`——注入共用账本后账本命中轮不写 F-D 账本，连击只能在窗口 expiry 的真拨轮累加，故压门槛让首败同时毒化两面。

| 套件跑 | 结果 | 时间 |
|---|---|---|
| 候选（`de26c59bb`） | **11/11 绿**（Total 11, Failed 0） | 2026-11-29 22:36:32，21s |
| 基线（`e452aa529`，同 spec） | **复现组 3 红 / 守卫组 8 绿**（Total 11, Failed 3） | 2026-11-29 22:41:22，250s |

基线 3 红断点 = 恰好三个缺口断言：spec `:392`（断网中半开探测拍必须真拨——被拦成零拨号）、`:439`（同，注缝口径）、`:470`（恢复拍真拨最优候选——零拨号）。守卫组两面同绿 = 修复无误伤。

**逐字读数**（终局跑 `T2-end-to-end`，evidence jsonl）：

| 指标 | 基线 | 候选 |
|---|---|---|
| 半开探测拍真拨候选数（probeAttempted） | `""`（零拨号） | `http://127.0.0.1:65193` |
| 恢复拍真拨候选数（attempted） | `""` | `http://127.0.0.1:65193` |
| 恢复后 WS 在册（connectedAfterRecovery） | `false` | `true` |
| 恢复后执行面拦截（execPlaneBlockedAfterRecovery） | `true` | `false` |
| 恢复拍 lastError | `ConnectException` | `(none)` |
| 置窗后剩余窗 / 探测拍后剩余窗（ms） | `59989` / `59986`（Δ=-3，零拨号只衰减） | `59995` / `59986`（Δ=-9，**真拨失败仍不续期**） |
| outageWallMs / recoveryWallMs（ms） | `46` / `5` | `37` / `12` |
| 并发回连单飞（T8 sampled-new-dial-rounds legs） | `1` | `1` |

图：`fig1-recovery-beat-contrast.png`（恢复拍对照：拨号行为 × 恢复结局）、`fig2-ledger-window-renewal.png`（账本窗口：真拨失败不续期）。复现组候选侧 `leftAfterProbeMs=59986 < leftAfterOutageMs=59995` 是本批关键不变量的直接读数：**探测拍确有真拨仍不续期**（基线的「不续期」是零拨号下的平凡成立）。

**断言覆盖面**（任务书要求逐项）：断网恢复（复现组①）；单路径失败不误伤（守卫③一死一活 ⇒ 首胜放行）；双路径失败恢复（复现组① + 守卫② refused/timeout 双轴分层）；切网（守卫④地址集变更 ⇒ 负证据即时失效）；睡醒/并发回连（守卫⑤并发 close 单飞 legs=1）；退避预算上限（守卫⑧梯子/排水/探测预算封顶，`roundBudgetMs=12s < 同步拍 45s`）；授权不弱化、不自动重放未知写入（守卫⑪夹具只收到过 WS upgrade GET，零命令/写入重放）；失败不清账（复现组③ + 守卫⑩负证据只让位于真成功）。

## ⑤ 边界、未做与后续

- **口径**：本批全部验收为本机环回真 TCP **合成**复现；未证真双机。合成窗 60s = `P2pProbePolicy.negativeWindowMs(1)`；生产按连击升级封顶 15min，升级曲线数值未在本批裁定。
- **#3452 映射**：本批 = 该设计 **M2/M4 的设备侧恢复路径基础** + **M10 同断言双基线法**的首个设备侧切片。roster 三态 UI 归其 M4；**M11 部署 BUILD_SHA 校验是后续上线验收项**（现网 99635901a 不含本批，上线时须核对部署 SHA=`de26c59bb`）。relay 背压修复（#3271 `3be822b7b` / #3274 `59343629e`）不重做，勿混淆。
- **留白（不在本批）**：负缓存 15s 数值裁定（M8）；relay 服务端日志侧取证；exec-plane pong-fresh bypass 与文件腿的映射；串行化缺失是否单独致故障的同版行为重放（#3452 已证 relay 背压与报障前 portal 短连，本批不裁决）。
- **构建口径**：sbt 需 `.jvmopts -Xmx4g`（默认 1G OOM）与独立 boot 目录（多会话撞锁）；两者为本地构建辅助，未入库。

*证据与产物：`evidence/{candidate,baseline}/recovery-events.jsonl`、`fig1-recovery-beat-contrast.png`、`fig2-ledger-window-renewal.png`、`charts_recovery_probe.py`（本目录）。*
