# 设计草案：生命周期后端

## 权威边界与可用范围

本提案是待批准设计，不声称已有原子能力。现有任务存储是按父会话分文件、JVM 内锁；actor registry 为进程内，展示来自多个投影，均不能单独证明后代完整或跨面原子性。引入生命周期协调器，只有全部执行入口、恢复入口、后代边变更接入同一权威事务/序列化协议且完整性可证明的范围，才能颁发有效 subtreeVersion 和开放 dismiss；迁移缺失、跨进程/跨设备写入未受同一 fencing 保护、读损坏或不完整均返回不可用，禁止退化为拼接快照。初期进程内单实例可用性也必须由启动配置及所有写入口证明，不能假设。实现阶段先盘点覆盖并证明；证明不了则保持功能禁用，不伪造保证。

协调器维护持久记录：sessionId、用户 gate（none/requested/paused）、requestId、请求及确认代次、执行 incarnation/fencing token、watchdog 基准、隐藏标志、命令幂等记录；每个权威子树有不透明 subtreeVersion，任一执行租约、状态或后代边影响资格的变化使相关祖先版本变化。状态修改与版本推进同一原子提交，崩溃恢复不得将部分写入当成功。层级边要能发现所有来源（delegate、任务及 flow 归属），不能证明闭包完整则拒绝。事务机制、实际覆盖清单和数据迁移须在实现中验证，不可仅用单文件锁或 hash 快照冒充。

## API 草案

均需现有授权；JSON body 含 `expectedVersion`（不透明服务端版本）；请求头 `Idempotency-Key`（非空）。相同主体、端点、目标和键及同一 body 重放原结果；同键不同 body 为 409 `idempotency_conflict`。版本从权威生命周期读取取得，不是展示行状态；版本读取不得在快照不完整时返回可用令牌。

| 方法和路径 | 请求 | 成功响应 |
|---|---|---|
| GET /api/delegates/{id}/lifecycle | 无 | 200 `{id, version, userPause: {state, requestId}, executionState, canPause, canResume, canDismiss, unavailableReason}`；未知时禁用并附原因 |
| POST /api/delegates/{id}/pause | `{expectedVersion}` | 202 `{id, version, userPause: {state: "requested", requestId}}`；不代表已停 |
| POST /api/delegates/{id}/resume | `{expectedVersion}` | 200 `{id, version, userPause: {state: "none"}, executionState}`；只解除用户 gate，不承诺故障 gate 已解除或任务已运行 |
| POST /api/delegates/{id}/dismiss | `{expectedVersion}` | 200 `{id, version, hidden: true}`；仅面板隐藏 |

错误统一 `{code, message, version?}`：400 `invalid_request`，401 `unauthenticated`，403 `forbidden`，404 `not_found`，409 `version_conflict` / `idempotency_conflict` / `active_or_starting` / `invalid_state` / `recovery_protected`，503 `authority_unavailable`（缺覆盖、未知、无法证明完整性或存储失败）。无论任何失败均不更改用户可见状态；持久事务提交后的响应丢失通过幂等键恢复结果。保护执行不得因新 API 获得旧接口未授权的能力。

## 状态与安全边界

```mermaid
stateDiagram-v2
    [*] --> None
    None --> Requested: pause 持久接收
    Requested --> Paused: 安全边界确认并持久化
    Requested --> None: resume 撤销尚未确认的请求
    Paused --> None: resume 解除用户 gate
    Requested --> Requested: 在飞调用未完成/确认失败
    Paused --> Paused: 独立故障 gate、重启或 Mail 不解除
```

`None/Requested/Paused` 是用户 gate，与运行/故障/终态正交；请求期间按活跃处理和正常 watchdog 计时。终结/取消与恢复资格独立裁定，不凭 gate 宣称执行存在。执行在新模型调用或新工具调用启动前、上一模型调用结果或全部已启动工具调用及其必要结果提交完成后检查 gate；多个并行工具全部结束且提交完才可确认。已在飞的模型/工具不取消、不回滚；挂起无界时保持 requested，可见原因并由现有 watchdog 升级，不能伪报 paused。等待输入/idle 时仅在无在飞动作且下一动作被拦截的安全停靠点确认；无法证明时保持 requested。actor receive 不等待 IO，确认及 gate 等待放受管动作，结果带 incarnation/代次并丢弃迟到回执。恢复与确认并发时按同一序列化边界决定胜负，过时代次不得复活暂停。持久化失败不确认；重启先读取 gate 再允许动作，paused 不因重启消失。暂停后 watchdog 豁免，恢复重置基准。

## 恢复与旧接口

`PresenceRoutes.scala:846-955` protected exact-ref 恢复保留 principal、If-Match、幂等和审查，`957-999` legacy restore 保留分类及 lease；新增 resume 只操纵用户 gate，与故障恢复并列。Mail/manual gate 和旧 restore、启动 sweep、protected 恢复均必须遵守用户 gate：可进行既有安全资格判定，但不得在用户暂停仍有效时启动新动作；不得伪造 Mail 或消耗重启预算。受保护的特定恢复必须仍通过原端点的安全检查，不能由本端点绕过。

## 清除线性化

在同一权威序列化边界：验证 expectedVersion；递归取得完整后代闭包；检查全部自身和后代没有活跃执行、正在启动/恢复租约及未知；提交隐藏标志与版本。启动、恢复、注册后代均先持同一协议所需的租约/事务并更新祖先版本；抢先获得启动租约则 dismiss 冲突，dismiss 抢先后新执行启动原子撤销隐藏。对 paused 仅在确认无执行动作及后代符合条件时允许隐藏；后续 resume 获租约即重新显示。冲突均不取消任何任务。此协议若不能覆盖现有多来源、多进程，就返回 503 而非部分开放。
