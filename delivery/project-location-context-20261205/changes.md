# 交付说明：Agent 系统环境上下文按项目路径与设备调整（#4017）

## What（改了什么）

1. **`# Environment` 改为按会话真实执行设备与项目根确定性渲染**（4a）
   - `PromptSections`：新增内置渲染器 `renderTargetEnvironment`（Device / Platform / OS / Shell /
     Project root / Current directory / Path convention 七字段）、`localMeasuredEnvironment`
     （仅「目标=宿主」时提供实测值）、`UnmeasuredEnvField`（远端事实缺失时的唯一措辞）。
   - `AgentSessionExecution`：`resolveSessionTargetEnv` 按
     `projectBinding → sessionDevice（名册 platform + DeviceProfile 画像）→ 本机实测` 解析；
     远端画像缺失字段保持空串 → 渲染为 `unknown (not measured yet — verify before assuming path syntax)`，
     **不回退宿主事实**。删除已死的 `SystemStableSnapshot.envInfo` 与 `rosterDeviceNames`。
2. **Root `# Mounted Projects` 带绝对路径、设备与平台**（4b）
   - `MountedProjectList.entryFor` + `renderLinesWithLocation`：`- <name> (<device> · <platform>): <workspace> — <desc>`。
   - 本机项目 = 名册本机设备名 + 本机实测平台；远端项目 = 名册名称 + 名册 platform；
     名册缺失时只省略平台片段，**不借宿主平台**。
3. **设备名录事实补全**（4c）：`RemoteExecutor.warmupProfiles` 在 peer 变化事件后异步预热
   `DeviceProfile`（复用 `probeInFlight` 去重 + 20s 超时 + 负条目退避）；`FleetRoster` 对
   「在线且未探测」的 peer 显式输出 `[profile: unprobed]`。
4. **子会话继承与异构重算**（继承规则）：`BlockingSubagent` 继承
   `projectBinding/sessionDevice/projectRoot/sessionCwd`；`NodeStarter` 经
   `NodeStarterBindings.derive` 按节点自身设备/项目根重算绑定；`FlowDagExecutor` 增加
   继承参数透传（默认 None = 现状不变）。
5. **跨 OS 绑定判据修正**：`ProjectBinding.pathProblem` 改语法面判据（POSIX `/…`、UNC、盘符
   均判绝对），修掉「Windows 宿主把 macOS 设备绑定判成非绝对路径而静默降级」的缺陷。

## Why（为什么）

事故链：Root 清单不含项目绝对路径与设备事实 → 模型无从核对 `D:\…` 属于哪台设备；系统提示
`# Environment` 永远是宿主视角，delegate/子会话找不到目标设备事实 → 跨盘路径被投递到 POSIX
设备 → 远端只回 `File does not exist` → 主会话误判「文件不存在/已处理」形成假完成。

本批是**根治**：把「目标设备 + 项目根 + 平台/shell/路径写法」作为会话级事实注入系统提示，
让模型在派发前就能核对归属；兜底链路（`DEVICE_PATH_MISMATCH` 预检、`annotateDeviceError`、
`DelegateExecutionReceipt`）由 `feat/false-done-guard-20261204` 保留。

## Impact（影响面）

- **前缀缓存**：`# Environment` 与 `# Mounted Projects` 都在 `systemStable` 内，仍只在生命周期
  节点重建；普通轮次字节级复用（新增用例钉住两次装配逐字节相同）。每个项目多约 15–25 tokens。
- **行为变化**：数据根 `prompts/sections/environment`（order < 200）在会话带目标环境上下文时
  由内置渲染器接管——本机数据根当前无该目录（渲染原为空），因此本机提示词是净增信息。
- **设备会话**：设备项目的链节点/子代理不再继承宿主路径写法；远端画像缺失时显式标注未测量。
- **绑定判据放宽**：`pathProblem` 不再以宿主平台判定绝对性；相对路径（`app/x`、`C:x`）仍拒绝。

## 验证

- `nebflow.agent.PromptSectionsSpec`（#4017 新增 9 例：4b 三例 / 4a 三例 / 红线三例）全绿；
- `nebflow.core.project.NodeStarterBindingsSpec`（新增 5 例）全绿——先红后绿：修复前 2 例红
  （`device node must derive a binding`），`pathProblem` 语法面修正后转绿；
- `nebflow.core.tools.FleetRosterSpec`（含 `[profile: unprobed]` 红线）全绿；
- 绑定面既有 5 个 spec（Delegate/Recovery/Remote lane/Device leg/S1）全绿；
- `scalafmtCheckAll` 见批次终报。
