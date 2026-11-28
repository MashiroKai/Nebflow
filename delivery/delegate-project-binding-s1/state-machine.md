# 工具调用目标与工作目录状态

## Before

改前：六件远端工具缺 `device` 一律被 fleet 强制门拒（即使派发方已把工作绑定到项目
设备）；`cd` 不推进会话目录——「回读」用的是旧目录另起的 `pwd` 进程，读数恒等于旧值。

```mermaid
stateDiagram-v2
    [*] --> CallIssued
    CallIssued --> ExplicitDevicePresent
    ExplicitDevicePresent --> Routed: 有显式 device
    ExplicitDevicePresent --> FleetRefused: 无 device（即使有项目上下文）
    FleetRefused --> [*]
    Routed --> Ran
    Ran --> CwdStaleRead: 另起 pwd 进程，pb.directory = 旧目录
    CwdStaleRead --> CwdStaleWrite: 恒写回旧值（cd 永不生效）
    CwdStaleWrite --> [*]
```

## After

改后：派发腿构造并校验绑定；每次六件调用先做绑定再校验（卸载/换设备/换根 ⇒ 显式
失败、零执行、零误投），有效绑定满足强制门且目标 = 绑定设备；cwd 由同一条 shell
的 EXIT trap 侧信道实测，按「前台 + 未收编后台 + 无显式 cwd + 退出码 0 + 实测值是
存在的绝对目录」五条判据决定是否推进会话记账。

```mermaid
stateDiagram-v2
    [*] --> BindingConstructed: 派发腿（本机/设备）解析并校验
    BindingConstructed --> CallIssued
    BindingConstructed --> NoBinding: 一般 workspace 派发（旧门）
    CallIssued --> Revalidate
    Revalidate --> Refused: 卸载/换设备/换根（显式失败，零执行）
    Revalidate --> TargetResolved: 绑定仍有效
    TargetResolved --> DispatchedBound: 无显式 device ⇒ 绑定设备（注入绑定根作 cwd）
    TargetResolved --> DispatchedExplicit: 显式 device（压过绑定，不注入绑定根）
    TargetResolved --> RanLocal: 目标是本机
    DispatchedBound --> Completed
    DispatchedExplicit --> Completed
    RanLocal --> Probed: 前台成功且无显式 cwd
    RanLocal --> NoWriteBack: 后台/非零退出/取消/显式 cwd
    Probed --> CwdAdvanced: 实测值为存在的绝对目录
    Probed --> NoWriteBack: 观测失败（保持原值，不假成功）
    Completed --> [*]
    CwdAdvanced --> [*]
    NoWriteBack --> [*]
    NoBinding --> FleetRefused: 缺 device（开关开，逐字旧门）
    NoBinding --> RanLocal: 有显式 device/local
    FleetRefused --> [*]
```
