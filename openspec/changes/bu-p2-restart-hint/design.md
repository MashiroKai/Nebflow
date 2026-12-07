# Design — bu-p2-restart-hint

权威依据：vault《围观入口设计稿》§八失败路径表「引擎重启」行——「内存里的票、归属、围观订阅全失；围观签状态行如实提示画面断开；回面板钮重开（重开＝新的会话归属登记后才有钮）」。另：接管画布设计稿同口径（外部脚本/重启前会话缺本进程可信归属，不能接管）。

## 现状缺陷（勘明）

`browserTakeover.js` 的 `mountBrowserViewer` 只挂 `onopen/onmessage/onerror`——**无 `onclose`**。引擎重启杀网关 ⇒ 围观/接管 WS 异断 ⇒ 状态行停在最后一次 `msg.type==='status'` 或快照行读数（「围观中/接管中」），画面台停在最后帧——帧停了、字还说活着，谎。主 ws（应用级）独立存活：`activeAgents` 快照行照常广播（重启后该 agent 行的 `browserWatch` 读数缺席），但旧旗面在快照缺席时**不翻状态行**，谎言持续。

## 核心决策：onclose 分流＋终局旗

- **分流键 = CloseEvent.code**：引擎 settle 后 `finishNormally` 收帧流完 ⇒ http4s 正常收尾 = **1000**（不翻空窗——那是任务完成，不是故障）；引擎重启 = 连接无 close 帧即断 ⇒ 浏览器 **1006**（非 1000 一律翻空窗；3000-4999 测试缝同分支）。用户主动关签（disposer）先置 `closed` 旗再 `socket.close()`（1000），同被守卫。
- **翻面**：围观签 = i18n `browserWatch.statusRestartGap`（zh-CN/en 两键）；接管签 = 硬编码接管语态（与「画面流启动失败…」等现役接管面文案同口径，不进 i18n——接管面从来自中文单语）。桥 `hidden=true`：pendingRequest 是内存读数，随重启清空，桥挂着就是假钮。
- **终局旗 `restartGap`**：`applyRow`（快照行 → 状态行/桥的唯一写手）入口旗卫——主 ws 后到的任何快照不得覆写空窗文案。`onmessage` 的 status 腿不卫（socket 已死，物理到不了）。
- **不自动重连**：重开 = 新的会话归属登记（票语义不可复活）；重连只会把用户钉在永黑画面上。

## 样张先行（外观件纪律）

四态样张落 `D:/stand/stand/.stand/tmp/bu-p2/delivery/支4-跨重启空窗状态行样张.html`（红点脉冲＋文案，与现役 `.nf-watch-status` 面形同族）；实现按样张②③文案逐字落。

## 测试与负控

`tests/bu-restart-gap.spec.mjs`（@playwright/test，routeWebSocket 双路由＋真静态资产，零后端）：G1 异断翻面（zh-CN 逐字）＋桥隐藏；G2 旗卫（空窗后快照 takingOver:true 不覆写）；G3 正常关断不翻面／异断翻接管语态。红两步：挂具三修（socket 记录时机、静态三前缀映射、`/`→index 归一）后恰在断言面红（run-024b：G1 仍「围观中」＝无 onclose 处理，G3 异断不翻）→ 绿（run-024c 2/2＋bu-watchviewer 回归 3/3）。负控（定点）：突变 1000 守卫恒假 → 恰「正常关断不翻空窗」1 红（run-025）→ 还原复绿（run-025a 5/5）。
