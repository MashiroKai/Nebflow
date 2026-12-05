# 行为对比：子会话环境上下文与设备名录事实（before / after）

## Before（基线 `feat/base` @ 518e8093a）

```mermaid
sequenceDiagram
  participant Root as Root 会话
  participant Del as Delegate/子会话
  participant Node as 链节点
  participant Remote as 远端设备
  Root->>Root: # Mounted Projects 只有 name/desc（无路径、无平台）
  Root->>Del: brief 带 [environment] 行；系统提示 # Environment 仍是宿主视角
  Del->>Node: 子会话只透传 projectRoot/sessionCwd（无 projectBinding/sessionDevice）
  Node->>Remote: 目标设备=macOS，但环境段写着宿主 Windows 的盘符与 MINGW
  Remote-->>Root: File does not exist（不带设备名/platform）
  Note over Remote,Root: 模型无从核对 D:\… 属于哪台设备 ⇒ 假完成风险
  Note over Root: # Devices 中未派发过工具的对端无画像，且无 unprobed 标注
```

## After（本批）

```mermaid
sequenceDiagram
  participant Root as Root 会话
  participant Del as Delegate/子会话
  participant Node as 链节点
  participant Remote as 远端设备
  Root->>Root: # Mounted Projects：- name (device · platform): 绝对路径 — 描述
  Root->>Root: # Devices：在线未探测 peer 标 [profile: unprobed]，上线即异步预热画像
  Root->>Del: 派发时绑定 projectBinding(设备, 设备盘根, 实测环境)
  Del->>Node: 继承 projectBinding/sessionDevice/projectRoot/sessionCwd
  Node->>Node: NodeStarterBindings.derive 按节点自身设备/根重算（异构不继承宿主路径）
  Del->>Del: # Environment 按绑定渲染（macOS：platform/os/shell + POSIX 路径约定）
  Node->>Remote: 画像缺失字段标 unknown (not measured yet — verify before assuming path syntax)
  Remote-->>Root: 兜底仍在（DEVICE_PATH_MISMATCH 预检 / 设备+platform 标注 / 执行回执）
  Note over Root: 前缀缓存：普通轮次 systemStable 逐字节不变（新用例钉住）
```

## 关键不变量（before → after）

| 不变量 | Before | After |
|---|---|---|
| Root 清单可见项目物理位置 | 否 | 是（绝对路径 + 设备 + 平台） |
| 系统提示环境栏与执行设备一致 | 否（恒宿主） | 是（按绑定/名册/画像渲染） |
| 远端事实缺失时的表达 | 无（静默沿用宿主） | 显式 `not measured yet` |
| 同设备同项目子会话环境栏 | 宿主视角 | 与父会话逐字节一致 |
| 异构子会话环境栏 | 宿主视角 | 按子会话自身绑定重算 |
| 普通轮次前缀缓存 | 命中 | 命中（未改动缓存生命周期） |
| 未探测在线设备 | 静默无画像 | 标 `[profile: unprobed]` + 上线预热 |
