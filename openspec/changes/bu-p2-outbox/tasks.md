# Tasks — bu-p2-outbox

## Engine

- [x] `finishTakeover` 认领行内嵌 `decision` 载荷（同一 appendSync 原子写——认领＝入箱）
- [x] `RequestState.lateReplyDelivered`（真投递行 `late-reply` 才置位；认领行不算）
- [x] `AskHostLedger.takeoverOutboxPending` / `markTakeoverOutboxDone`（箱面读数＋结箱行）
- [x] `AskHostReplyTool.drainOutboxedTakeoverReply` 排空单点（三判：无请求结箱 / 已投递幂等结箱 / 投递成功才结箱）
- [x] WebSocketRoutes 完成桥回调改走排空单点（删 deliverLateReply 直调块）
- [x] `recoverPending` 启动扫排空腿（重启重投，零新定时器）

## Tests

- [x] `AskHostToolsSpec` 增 3 用例：认领行载荷原子＋排空一次投递＋结箱＋扫幂等；root 迟答先到去重；`lateReplyDelivered` 键定真投递行
- [x] 定点负控：排空去重判据突变 → 恰「dedupes」1 条红 → 还原复绿

## Not in this branch

root 常规迟答腿投递路径 · 极窄双投并发窗的落锁重排（另批）· WS 断连与面板展示（支4）
