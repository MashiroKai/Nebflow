# 控制台座位判定 · 行为（座位误判批 2026-12-06）

## Before（改前，报障现场）

```mermaid
sequenceDiagram
    participant P as 手机页（clientId 68fb20e7）
    participant E as 引擎（ConsoleTakeover）
    participant A as 另一连接（自动化页/另一入口，clientId 不同）
    P->>E: 心跳（30s 一拍，写 lastActivity）
    P--xE: 切到其他 app：心跳整拍跳过（hidden ⇒ return），定时器被系统掐
    Note over E: 静默 116s（stand.log 08:49:06 实测）
    A->>E: 接入（身份不可证 / 另一 clientId）
    E->>E: seatVacant(90s) ⇒ 座位「空出」→ 无条件接管（不询问 X）
    E->>A: （自动化页）判 prevHumanLive=false ⇒ 按 Conflict 顶位
    E->>E: 给 X 的补推账记一条 takeover（at）
    P->>E: 回前台重连 → migrate 到 c:68fb20e7
    E->>P: replayPending ⇒ 补推 takeover 帧
    P->>P: 弹「您在其他地方登录了控制台…」+ 【重新接管】
    Note over P: 作者逐字：我没有在其他设备上接管，就是手机切了个后台
```

## After（改后）

```mermaid
sequenceDiagram
    participant P as 手机页（同一 clientId）
    participant E as 引擎（ConsoleTakeover）
    participant A as 另一连接
    P--xE: 切后台：零 ping（正常挂起，不是死亡）
    Note over E: 静默 ≤ SeatSuspendGraceMs(600s) 且身份可证 ⇒ 座位不回收
    A->>E: 自动化页接入 ⇒ 观察位（consoleRecovery，不夺位）
    A->>E: 或另一个 clientId 真实接入 ⇒ Conflict（身份判据）→ 给 X 记补推卡
    P->>E: 回前台：takeoverIdentify{clientId 同一, resume:true, hiddenMs}
    E->>P: settleResume ⇒ 静默续租（清本键未确认通知）
    E->>P: takeoverClear{at} ⇒ 撤掉可能已上屏的那张卡
    Note over P: 零弹卡、零整页刷新、输入照常（负控：真接管时仍弹 other-device 卡）
```

## 阈值与文案的分工（改后常量）

| 判据 | 常量 | 取值 | 适用 |
| --- | --- | --- | --- |
| 座位强制残龄（改前唯一判据） | `SeatStaleMs` | 90s（未改） | 身份**不可证**的座位（老缓存页/门户腿丢 id） |
| 后台挂起宽限窗（新增） | `SeatSuspendGraceMs` | 600s | 身份**可证**的座位：静默在窗内不算空出/死亡 |
| 可见活动窗 | `ActivityTtlMs` | 120s（未改）；身份可证时按 max(120s, 600s) 取 | 判断「依托是否还活着」（批 C 观察位） |
| 陈旧账清扫 | `StaleTtlMs` | 600s（未改） | 零连接且超窗 ⇒ 摘账 |

文案两腿（`takeover.msgOther` / `takeover.msgInterrupted`，zh-CN 与 en 成对）分别对应
服务端 `reason=other-device`（可证另一台设备）与 `reason=interrupted`（无法证明另有设备）。
