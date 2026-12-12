# 插件挂载审批收敛到标准权限卡机制 — 交付报告

作者令（2026-12-12）：「这个插件加载改为跟权限卡一样，如果全部放行之后，就应该不弹卡，然后处理
逻辑也要和权限卡保持一致，包括超时等」。本报告给出**原分叉点**（文件:行号）、**收敛方案**、
**验证读数**与**未做项**。

![插件挂载审批：改前分叉 / 改后收敛](figs/approval-chain.png)

## 1. 原分叉点（基于 `437710ecc` 的实测代码位置）

| 面 | 改前实现 | 与标准权限卡的差异 |
| --- | --- | --- |
| 档位判定 | `PresenceRoutes.scala:362`（改前：`effectiveSafetyMode` 后**无条件**进卡腿） | 标准工具卡先过 `ToolReversibility.askReason`，`auto-all` 判 `None` 不出卡；挂载卡没有这一步 ⇒ **全部放行档也弹卡**（作者附图即此现场） |
| 卡帧 | `PresenceRoutes.scala:384-392`（自写 `Json.obj`，`dangerLevel` 写死 `1`，闸名自造 `SessionPluginMounts/dynload.agentLoad.mount`） | 标准卡 `AgentSessionExecution.scala` 的 `askPermission` 帧；`dangerLevel` 出自 `PermissionCardDetail.levelOf`，闸名/规则 id 出自判定闸 |
| 等待 | `PresenceRoutes.scala:409` `deferred.get.timeout(waitSecs.seconds)`，`waitSecs` 来自 `PluginCommand.scala:231`（`--wait-secs`，缺省 240s、夹紧 10-900）与路由 `:2551` 的 `waitSecs` 解析 | 标准卡用 `AgentCore.awaitPermissionDecisionBounded` + `AgentCore.permissionWaitTimeoutMs`（`NEBFLOW_PERMISSION_WAIT_TIMEOUT_SEC`，缺省 600s）⇒ 两条时间轴 |
| 超时撤卡 | `PresenceRoutes.scala:496` `InteractionHubCommand.CloseRequest(rid)` | 标准卡自 permission-card-timeout 批起发 `TimeoutRequest`（标记 timedOut、**槽位保留**、卡可迟到作答）；CloseRequest 会销毁槽位 ⇒ 卡片凭空消失 |
| 超时/拒绝文案 | 改前自造英文句（`confirmation card for 'x' timed out after Ns`、`mount of 'x' was denied ...`） | 标准文案 `AgentCore.permissionWaitTimedOutMessage` / `AgentCore.denialMessage` |
| 拒绝计数/劝停 | 无 | 标准卡走 `permissionDenialsRef` + `#12` 劝停（挂载是一次性 HTTP 请求，无需计数，见 §5） |
| 前端选项 | `chat.js:4341` 之前的梯子只认 `Write/Edit`、`Bash/Curl` | 挂载卡没有任何升级项 ⇒ 无法「一次点全部放行、以后免弹」 |

## 2. 收敛方案（同一套机制，逐点落到单点）

- **判定单点**：`src/main/scala/nebflow/core/permissions.scala:183`（`SessionPluginMountToolName`）、
  `:189`（`AlwaysConfirmTools`）、`:209/:217`（`askReason` 两档分支）、`:225`（`alwaysConfirmReason`）。
  `auto-all` 走既有 `case SafetyMode.AutoAll => None` ⇒ **不弹卡**。
- **卡帧单点**：`src/main/scala/nebflow/core/PermissionCardDetail.scala:65`（`frame`）；
  标准工具卡在 `src/main/scala/nebflow/agent/AgentSessionExecution.scala:3078` 也改用它（两处同形）。
- **等待/超时单点**：`src/main/scala/nebflow/agent/AgentCore.scala:142`（`permissionWaitTimeoutMs`，
  系统属性 `nebflow.permission.wait.timeoutSec` 作测试缝，生产仍读 `NEBFLOW_PERMISSION_WAIT_TIMEOUT_SEC`）、
  `:156`（`permissionWaitTimedOutMessage`，唯一超时文案）。
- **超时撤卡单点**：`src/main/scala/nebflow/agent/InteractionHub.scala:48`（`markWaitTimedOut`，
  `TimeoutRequest`）；标准路径 `AgentSessionExecution.scala:3198` 改为委托同一点。
- **挂载编排**：`src/main/scala/nebflow/gateway/PresenceRoutes.scala:305`（入口）、
  `:386`（`mountAfterCard`：判定 → 不弹卡腿 / 标准卡腿 → 同一有界等待 → `markWaitTimedOut`；
  超时后迟到「允许」在后台补挂）、`:513`（`mountApproved`：唯一的 acquire+记账+通知+审计腿，
  `approval` 字段落审计可归因）、`:2605`（路由：不再解析 `waitSecs`）。
- **CLI**：`src/main/scala/nebflow/cli/PluginCommand.scala:222` —— `--wait-secs` 参数删除，
  等待上限归 `NEBFLOW_PERMISSION_WAIT_TIMEOUT_SEC`。
- **前端**：`src/main/resources/web/js/chat.js:4341` —— 标准递进梯子为本卡补一档
  「允许并切换到全部放行」(`chat.permUpgradeAutoAll`)；作答经既有 `permissionAnswer{upgradeMode}`
  → `WebSocketRoutes.applyPermissionUpgrade` 落全局 `auto-all` ⇒ 后续挂载走「不弹卡」腿。
  帧形状、卡面渲染、超时锁卡、重放/历史腿全部复用既有权限卡实现，未新增帧字段。

## 3. 验证读数（可复跑）

| 命令 | 结果 |
| --- | --- |
| `sbt -batch Test/compile` | success（1103 主源 + 1560 测试源全量编译） |
| `sbt -batch "testOnly nebflow.gateway.PluginMountPermissionUnifySpec"` | **4/4 通过**（auto-all 零卡帧零槽位；confirm-edits 标准卡帧 + 允许；auto-edits 拒绝 400 + 账本零写入；超时 1011ms + 槽位保留 timedOut + 迟到允许补挂） |
| `sbt -batch "testOnly nebflow.core.ToolReversibilitySpec nebflow.core.PermissionCardDetailSpec nebflow.core.PermissionUpgradeSpec nebflow.agent.PermissionWaitBoundedSpec nebflow.agent.PermissionDenialMessageSpec nebflow.core.SafetyModeGlobalOnlySpec nebflow.core.plugin.PluginMountRequestSpec nebflow.core.plugin.SessionPluginMountsSpec nebflow.agent.InteractionHubSpec nebflow.agent.InteractionHubReplaySpec nebflow.agent.InteractionHubCancelSpec nebflow.agent.McpPermissionReplaySpec nebflow.gateway.AgentLoadMountE2ESpec"` | **126 项：0 失败 / 0 错误 / 125 通过 / 1 跳过**（跳过 = GLM 真腿，缺 `ZHIPU_KEY_FILE`） |
| 合并后复跑（scalafmt 落盘后的最终字节）：同一 spec + E2E + ToolReversibility + PermissionWaitBounded + SessionPluginMounts | **54 项：0 失败 / 0 错误 / 53 通过 / 1 跳过** |
| `sbt -batch scalafmtCheckAll` | 改动落盘后复跑 **success**（首轮红的两文件已 scalafmt 规范） |
| `npm run build` | **OK**（384 源 / 294 懒块 / 0 orphan） |
| `npm run check:static` | 本批**未新增任何红**：与基线 `437710ecc` 干净工作树同跑，红集逐条同名 **60 条，完全相同**（`js-types` 缺 TypeScript、design-language 家族、`sdd` 指旧 change 等均基线既有） |

## 4. 交付物与分支

- 分支：`fix/plugin-mount-permission-unify-20261212`（自 `refs/heads/feat/base` @ `437710ecc` 切出）
- 代码提交：`04d0d4be4` `fix(plugin): converge plugin mount approval onto the permission card`
- 意图/设计/验收链：`openspec/changes/plugin-mount-permission-unify/{proposal,design,tasks}.md` +
  `specs/plugin-mount-approval/spec.md` + `trace.json`（`PMU-REQ/SCN` ↔ 实现与用例）。
- 测试：`src/test/scala/nebflow/gateway/PluginMountPermissionUnifySpec.scala`（新增）；
  `AgentLoadMountE2ESpec` 钉 `safety.defaultMode=confirm-edits`（该 spec 验的就是卡腿，
  而启动默认档是 auto-all ⇒ 改后正确地不再出卡）。
- **未合入 `feat/base`**（任务红线），未 push，未动主目录 / `stash` / `D:\stand-data` / `:6138`。

## 5. 未做与边界

1. **不复制 `WaitingForUser` 状态标记**：标准卡标记的是「暂停的 turn」，挂载暂停的是一条 HTTP
   请求；事后置 `Processing` 会把空闲会话报成在跑。挂载完成由 `ImmediateInput` 唤醒会话。
2. **迟到允许是后台补挂**：HTTP 回执已按失败关闭收口（标准语义），用户之后点「允许」由一条
   与 hub 槽位同寿的 fiber 补做挂载并通知会话；迟到的「拒绝」= 无动作。
3. **`--wait-secs` 删除**是接口变更：等待上限只剩 `NEBFLOW_PERMISSION_WAIT_TIMEOUT_SEC`；
   缺省 600s 长于 Bash 前台预算时，CLI 调用会自动转后台（既有通用行为）。
4. **`request_plugin_mount` 工具语义未改**：仍是「登记一次请求、不批准不挂载」；本次统一的是
   真正出卡并落账的 `stand plugin mount` 面。
5. 前端静态门禁整体为**基线红**（60 条与基线同名同数），本批只保证不新增；未逐条偿还历史红。
