# 变更说明（delegate 项目绑定 + S1 Shell cwd）

## What

本批在 Stand 仓实现「delegate 项目绑定」与 S1「Shell 工作目录推进」，依据
`Agent-shell持久化调研__20261128_215322.md` §四；不做 S2（设备分槽/默认设备切换）、
不做 S3（常驻 shell/PTY）。

1. **项目绑定是真类型、只在引擎侧构造**：新增
   `nebflow.core.project.ProjectBinding`（项目 × 设备 × 该设备上的项目根 + 实测环境
   事实），带结构化失败码（`PROJECT_BINDING_NOT_FOUND` / `NOT_MOUNTED` /
   `DEVICE_UNREACHABLE` / `ROOT_UNAVAILABLE` / `AUTHORIZATION_LOST`）与
   `revalidate` 调用前再校验（挂载表为判据源，零磁盘 IO）。绑定**不携带任何密钥**，
   因此可安全落盘到 delegate 记录里，续聊/复活/保护恢复腿复原同一绑定。
2. **派发腿产出绑定**：`DelegateTool.resolveWorkspace`（本机项目 / 设备项目两条解析
   腿）与 `DeviceDelegate.spawnLocalDelegate`（设备侧腿）构造并校验绑定，
   `DelegateRegistry.Record` 持久化它；`SharedResources.agentActorBehavior` →
   `AgentActor` → `SessionContext` → `ToolContext` 单链透传。
3. **路由门的单一消费点**：`AgentSessionExecution.executeToolInner` 在投递前做绑定
   再校验（失效 ⇒ 显式失败、零执行、零误投、不回退宿主），并让**有效绑定**满足
   `fleet.enforceExplicitDevice`；未显式带 `device` 时目标 = 绑定设备（显式 `device`
   仍压过绑定，`device="local"` 仍是逃生门）。绑定项目根只在该次调用的目标就是
   绑定设备时注入为 `params.cwd`（显式异设备绝不注入设备盘路径，也不污染会话记账）。
4. **子 Agent 环境提示取实测值**：brief 追加 `[environment]` 行（目标设备名 /
   platform / os / shell + 「路径是那台机器的」），未测字段诚实降级为
   `OS/shell not measured yet`，绝不拿宿主 OS/shell 冒充目标设备。
5. **S1 Shell cwd**：`Bash` 新增可选单次 `cwd` 参数；会话工作目录推进改为「同一条
   shell 内 EXIT trap 落侧信道文件后实测回读」，仅在「前台、未被收编为后台、本条
   调用无显式 cwd、退出码 0、实测值是存在的绝对目录」时回写该 delegate 的默认 cwd。
   退出码、stdout/stderr、环境变量语义逐字不变；显式单次 `cwd` 不污染默认；
   后台/wait/cancel/失败不回写；跨会话隔离；跨设备不复用项目 cwd。

## Why

调研稿 §一 实测与源码两面证明两件事：其一，`fleet.enforceExplicitDevice` 把「模型
没写 `device`」与「没人授权过设备」混为一件事——设备项目的 delegate 少了参数就被
整条拒掉，而它其实已被派发方显式绑定到该项目的设备上；其二，改前的「回读 cwd」是
用**旧目录**另起一个 `pwd` 进程（`pb.directory` 就是旧值），结果恒等于旧值，`cd`
跨调用永不生效——「工作目录持久」这条工具契约从未真正成立。

因此本批把两件事收到同一处：绑定成为**可信的授权来源**（而不是放宽全局开关），
cwd 推进成为**同进程实测**（而不是自我确认）。零回退纪律贯穿：项目不存在、设备
不可达、路径不可用、失去授权——四条一律显式失败，既不落回宿主，也不悄悄当成
「未绑定」继续。

## Impact

- **行为面**：无绑定会话的六件工具与旧门逐字一致（开关关 = 零变化；开关开 + 缺
  `device` = 逐字拒绝）；有绑定会话不再被强制门误拒，且默认 cwd = 项目根。
- **模型面**：`Bash` 的 description 明确「前台成功且无显式 `cwd` 才推进会话目录、
  `(cwd: …)` 是实测值、后台/非零退出/取消不回写、环境变量不持久」；子 Agent brief
  多一行目标环境事实。
- **可观测面**：绑定失效的拒绝文案点名失败码与「No host fallback」；远端下发审计
  不变（`RelayExecAudit` 照旧每逻辑下发一行）。
- **交付边界**：不做 S2 设备分槽/默认设备切换，不做 S3 常驻 shell/PTY；`Delegate`
  自身不预分配 worktree（子 Agent 自管）。与 #3321「远端 Bash wait/cancel」重叠面
  只做**判据协调**（控制腿不吃 `cwd`、不读绑定），不改其路由语义。
- **风险与回滚**：绑定是可选字段（记录里缺键 = None ⇒ 旧盘面零迁移、旧行为零变化）；
  回滚 = 撤回本批提交，落盘记录里的多余键对旧代码不可见。
