# Design — bu-p2-outbox

权威依据：vault《BU 接管画布》完成桥节——「超时分支在锁内写一次性认领标记并释放租约，锁外使用现有迟答路由。已声明局限：认领后投递前若崩溃，通知可能丢失；与 root 常规迟答并发可能产生两条内容幂等的完成通知。**迟答 outbox 化另批处理**」。本支即「另批」。

## 现状机制（勘明）

`AskHostLedger.finishTakeover`（AskHostTools.scala:116-155）journalLock 内：持租约且在途→append `answered`（Answered，waiter 补完）；已超时且无迟回复→append `takeover-late-claimed`（LateClaimed，一次性认领）。锁外 WebSocketRoutes 完成桥回调对 LateClaimed 调 `AskHostReplyTool.deliverLateReply`（mailbox mailOnce 身份 `askhost-late-reply-<id>` / continuation 两腿，Right 前 recordLateReply 落真投递行）。缺口：①认领行与投递之间无持久待办——崩溃即丢，重启无人重投；②认领判据 `lateReplies.isEmpty` 与 root 迟答腿 `classify` 的判据互不感知对方飞行中状态。

## 核心决策：认领行即 outbox（同一原子写），排空单点三判，启动扫重投

- **入箱原子**：认领行内嵌 `"decision" -> TakeoverDecision`（同一 appendSync、同一 journalLock）——不存在「已认领未入箱」中间态；旧行（无 decision 字段）由启动扫同款排空兼容（str 缺省 ""→内容仍取 TakeoverDecision 常量，语义不变）。
- **箱面读数**：`takeoverOutboxPending()` = 有认领行 ∧ 无 `takeover-outbox-done` 行的 id 集（journalLock 内扫，纯读）。
- **排空单点 `drainOutboxedTakeoverReply(resources, ctx, id)`**（AskHostReplyTool）：①`requestState` None→结箱（无可路由物，防毒丸）；②`lateReplyDelivered`（新增 RequestState 字段＝存在 `late-reply` 真投递行）→幂等结箱——**认领行不计入**（requestStateSync 只对 `late-reply` 置位；takeover-late-claimed 仍进 lateReplies 维持旧幂等面）；③未投递→`deliverLateReply`，Right（mailbox 持久化/continuation 送达）才结箱，Left 留箱。
- **调用面收敛**：WebSocketRoutes 完成桥回调删「requestState→current.traverse_→deliverLateReply」直调块，改排空单点（drain 自读态，顺带删掉一次多余 requestState）。
- **启动扫**：`recoverPending` 尾部接排空腿（既有启动腿，零新定时器/装配）——重启后认领未结箱的重投，返回值并入计数如实上抛。
- **不变面**：Answered 腿（waiter 补完）不经 outbox；finishTakeover 认领判据、classify 幂等/冲突面、recordLateReplyConflict 逐字节不动。

## 测试与负控

`AskHostToolsSpec` 增 3 用例（真 journal＋真 mailbox 挂具同族）：①认领行内嵌载荷＋排空投递 worker 邮箱一次＋结箱＋启动扫幂等（late-reply 行恒 1）；②root 常规迟答先到（recordLateReply 预置）→排空零二次投递、幂等结箱；③`lateReplyDelivered` 键定真投递行——认领后仍 false、真投递后 true。负控（定点）：突变排空去重判据（`lateReplyDelivered` 恒假）→恰「dedupes」1 条红→还原复绿。红两步：E006 编译红（run-019 恰 4 处新 API）→绿（run-020a 45 项）。
