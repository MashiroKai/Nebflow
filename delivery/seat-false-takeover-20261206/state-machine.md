# 控制台座位判定 · 状态机（座位误判批 2026-12-06）

一个**状态**：`seat.owner`（服务端唯一权威账，`ConsoleTakeover.instancesRef` +
`controlRef.owner`）。一个**输入**：一次接入/续租申报。本批只改「从 owner=X 到
owner=Y 是否发生，以及发生时对谁说话」，不改任何 UI 状态族。

## Before（改前：入站帧静默 = 座位空出/持有者死亡）

```mermaid
stateDiagram-v2
    [*] --> Owner_X: 首次接入（claim）
    Owner_X --> Silenced: 手机切后台（hidden ⇒ 心跳整拍跳过，零入站帧）
    Silenced --> Vacant_90s: 静默 > SeatStaleMs(90s)
    Vacant_90s --> Owner_Y: 新连接无条件接管（零帧，不询问）
    Silenced --> DeadSeat_120s: 静默 > ActivityTtlMs(120s) 或 conns=0
    DeadSeat_120s --> Owner_Y: Undecidable 腿 ⇒ 判「死座位」即位
    Silenced --> HumansGone: prevHumanLive=false（人「不在看」）
    HumansGone --> Owner_Auto: 自动化页按 Conflict 顶位 → 向 X 的补推账记一条卡
    Owner_Y --> CardOnX: X 回前台 ⇒ replayPending 补推「已被挤掉」
    CardOnX --> Retake: 作者只能点【重新接管】（09:10:16 http retake）
    note right of Vacant_90s: 90s < 一次普通后台行程 ⇒ 手机必误判
```

## After（改后：座位归属只认「是否另有 clientId 实际持有」）

```mermaid
stateDiagram-v2
    [*] --> Owner_X: 首次接入（claim）
    Owner_X --> Suspended: 手机切后台（hidden；零心跳 = 正常挂起，不是死亡）
    Suspended --> StillOwner_X: 静默 ≤ SeatSuspendGraceMs(600s) 且身份可证 ⇒ 不回收
    Suspended --> Vacant_Legacy90s: 身份不可证（老缓存/门户腿）⇒ 仍按 90s 残龄
    Suspended --> Vacant_GraceExpired: 静默 > 600s（宽限到期）
    Vacant_Legacy90s --> Owner_Y: 无条件接管（零帧）
    Vacant_GraceExpired --> Owner_Y: 无条件接管（零帧）
    StillOwner_X --> Resumed: 回前台 takeoverIdentify{resume,hiddenMs}
    Resumed --> StillOwner_X: settleResume ⇒ 静默续租 + takeoverClear（撤掉误弹的卡）
    Suspended --> Owner_Other: 另一个 clientId 实际接入（身份判据，非静默）
    Owner_Other --> CardOtherDevice: X 回前台 ⇒ 卡（reason=other-device，带时刻与端类）
    CardOtherDevice --> Retake: 真接管仍要人裁决（负控腿）
    note right of StillOwner_X: 零弹卡、零整页刷新
```

关键差异：`Silenced → Vacant`（改前，静默即空出）与
`Suspended → StillOwner`（改后，静默即挂起）是同一条边上的两种口径；真接管仍由
`Suspended → Owner_Other` 这条**身份**边负责，不依赖任何超时。
