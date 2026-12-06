# 控制台座位判定 · 座位误判批（2026-12-06）

作者报障（2026-12-06 09:12 逐字）：「我们控制台的被挤掉的 重新接管的这个判断逻辑的
设计应该还有问题 我没有在其他设备上接管 就是在手机浏览器上看 可能我切到其他app了
然后回来就显示 要重新接管」。要点：**没有第二端来抢**，只是一部手机切后台再回前台。

## What（改了什么）

服务端 `src/main/scala/nebflow/gateway/ConsoleTakeover.scala`：

- 新增常量 `SeatSuspendGraceMs = 600_000`（后台挂起宽限窗）与构造参数 `seatSuspendMs`。
- `settle` 的座位空出/死座位判据改为**身份分档**：持有者身份可证（有 clientId）时
  静默窗取 `max(SeatStaleMs, SeatSuspendGraceMs)`，身份不可证（老缓存页/门户腿丢 id）
  仍取 `SeatStaleMs = 90_000`；批 C 的「活人」判据同样按此窗取，自动化页不再因为
  手机切后台就顶位（`stand.log` 09:09:53 的误踢）。
- 新增 `sameClientId`（同一 clientId 的两次入账 = 座位没易主，静默即位、零帧）。
- 新增 `settleResume`：带声明腿收到 `hiddenMs > 0`（回前台续租申报）且座位属本键 ⇒
  清本键未确认的补推通知 + `clearRecovery` + 定向发 `takeoverClear`；座位属别人 ⇒
  什么都不做（该弹的卡照弹）。
- 新增 `takeoverClear` 帧型（进 `GatePassTypes`）与 `takeoverReason/otherUa`
  （`takeover` 帧携带 `reason=other-device|interrupted` + 对方端类），帧文案理由单源。
- `replayPending` 按身份判据给理由；`onIdentifyDeclared` 在 `settleResume` 成立时
  **跳过补推**（这才是「回前台不再收到一张『已被挤掉』」的关键）。

客户端 `src/main/resources/web/js/ws.js` / `takeoverModal.js` / `locales/{zh-CN,en}.js`：

- `visibilitychange`：hidden 记时刻；回前台按**同一 `deviceClientId()`** 上行
  `takeoverIdentify{resume:true, hiddenMs}`（连接已死则随重连的 onopen 帧带上）。
- 消费 `takeoverClear`：只看自己那张卡（`at` 相等）并定向撤掉，零整页刷新。
- 文案按 `reason` 分流：`takeover.msgOther` / `takeover.msgOtherPlain` /
  `takeover.msgInterrupted` / `takeover.deviceMobile` / `takeover.deviceDesktop`，
  zh-CN 与 en 成对；`reason` 缺席（老引擎帧）保持原句零漂移。

判据：`tests/seat-background-resume.spec.mjs`（浏览器，手机 390×844 + 桌面各一档，
正例 + 负对照）与 `src/test/scala/nebflow/gateway/console/ConsoleTakeoverBackgroundResumeSpec.scala`
（服务端 R1–R8）。

## Why（为什么）

`stand.log` 2026-12-06 实测序列（同一台开发机、作者手机经门户腿）：

```
08:49:06 seat takeover: stale=116s — instance 1ywxhv2l took the seat unconditionally
         (owner 68fb20e7 has sent nothing for 116s > 90s)     ← 一次普通「切后台两分钟」
09:09:53 instance c28fb1f2 took over from 68fb20e7 — takeover pushed to 0 known conn(s);
         notice pending until ack                              ← 自动化页顶掉后台挂起的手机
09:10:13 instance 1ywxhv2l claimed from a dead seat (68fb20e7 has no live console: conns=0)
09:10:13 (身份迁移) → replayPending 补推那张 takeover        ← 手机回前台看到「被挤掉」
09:10:16 http retake ok (client=68fb20e7)                     ← 作者点了【重新接管】
```

结构成因两条，都在代码里可指：

1. 服务端把**入站帧静默**当座位证据（`seatVacant` 90s / `incumbentDead` 120s），而手机
   hidden 期本页一个 ping 都不发（`ws.js` 心跳腿 `hidden ⇒ return`，浏览器还会掐定时器）
   ⇒ 两个窗都在一次普通后台行程之内，误判在几何上必然。
2. 回前台的身份**晚到**且没有「我在后台」的申报 ⇒ 服务端按静默判，补推账把那张卡补到
   本人头上；文案又只有一句，用户无法分辨「另一台设备接管」与「连接中断后自愈」。

与 2026-12-05 晚修的「座位互抢」（缓存页握手不带 clientId 导致页与页互踢）**同族不同腿**：
同族 = 两者都源于「座位归属的证据只有入站帧 + clientId 到达时机」；不同腿 = 12-05 那条是
握手丢身份 ⇒ `Undecidable` ⇒ `consoleRecovery` 卡循环；本批是身份可证但存活判据错
（心跳静默）与补推把卡补到本人 ⇒ `Verdict.Conflict`/`pastOwners` ⇒ `takeover` 卡。

## Impact（影响与边界）

- 单实例语义不变：真接管走身份判据（两侧 clientId 都在场且不同）照旧弹卡，且文案带
  「另一台设备（端类）已于 HH:MM」。负控腿两条（浏览器 N1/N2、服务端 R2/R7）在场。
- 阈值口径：`SeatStaleMs=90s` 与 `ActivityTtlMs=120s` **未改**（身份不可证路径照旧）；
  新增 `SeatSuspendGraceMs=600s` 只作用于身份可证的座位，与陈旧账清扫窗同量级。
- 只在座位判定链上改动：无新增样式族、无新 i18n 命名空间、无协议族扩展
  （`takeoverClear` 落既有 GLOBAL 路由白名单；老引擎把未知帧型走既有回退）。
- 回退：`CONSOLE_SINGLE_INSTANCE=off` 仍整体关闭；未识别的 `reason` 走原句。
- 残留风险：宽限窗内若真有第二个 clientId 接入，座位仍会易主（身份判据），只是弹卡
  时刻由「接入即弹」变为「该端下一次出声时弹」——这是作者令（不冤枉窗口）的取舍。
