# 状态机：`# Environment` 事实来源（before / after）

## Before（基线 `feat/base` @ 518e8093a）

```mermaid
stateDiagram-v2
  [*] --> FileSection: 会话装配（systemStable 生命周期重建）
  FileSection: 数据根 prompts/sections/environment（order < 200, data.sh 以宿主 cwd 运行）
  FileSection --> HostFacts: 恒为宿主 OS/shell/PID/宽度
  HostFacts --> Prompt: 写入 systemStable
  Prompt --> DelegateSession: delegate 子会话继承同一宿主视角环境段
  Prompt --> NodeSession: 链节点同样继承宿主视角
  DelegateSession --> WrongDevice: 目标设备=macOS/Linux 时仍显示宿主 Windows 事实
  NodeSession --> WrongDevice
  WrongDevice --> [*]
```

问题：目标是设备会话时，环境段仍然只描述宿主——`D:\…` 与 `/Users/…` 处在同一段文本里，无判据。

## After（本批）

```mermaid
stateDiagram-v2
  [*] --> ResolveTarget: 会话装配（仅生命周期节点）
  ResolveTarget --> BindingEnv: 会话带 projectBinding.environment（实测值）
  ResolveTarget --> RosterProfile: sessionDevice → 名册 platform + DeviceProfile(kernel/bash)
  ResolveTarget --> LocalMeasured: 目标=本机 ⇒ 本机实测（唯一允许的宿主事实来源）
  BindingEnv --> Render: 确定性 # Environment 渲染
  RosterProfile --> Missing: 画像缺失字段
  Missing --> Unmeasured: unknown (not measured yet — verify before assuming path syntax)
  LocalMeasured --> Render
  Unmeasured --> Render
  Render --> Prompt: 写入 systemStable（普通轮次字节级复用）
  Prompt --> ChildSame: 同设备同项目子会话 ⇒ 与父会话逐字节一致
  Prompt --> ChildOther: 异构（跨设备/跨项目根）子会话 ⇒ 按自身绑定重算
  ChildSame --> [*]
  ChildOther --> [*]
```

不变式：
- 远端目标的字段只来自「绑定实测值 / 名册 / 画像」，缺失即 `unknown (not measured yet …)`；
- 宿主事实只服务「目标=本机」；
- 会话内不因单次 `device=<other>` 调用重建系统提示（保前缀缓存），由 `RemoteExecutor` 盘符预检兜底。
