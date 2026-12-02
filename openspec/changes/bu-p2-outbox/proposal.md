# BU P2 接管尾巴 · 完成桥迟答 outbox 化

## Change

接管完成桥的迟答通知 outbox 化：`finishTakeover` 超时认领分支（takeover-late-claimed）在同一 journalLock 原子写内嵌迟答载荷（decision 字段）——**认领＝入箱**；投递一律改走排空单点 `AskHostReplyTool.drainOutboxedTakeoverReply`（三判：请求不在→结箱防毒丸；`lateReplyDelivered` 真投递行在场→幂等结箱，去重键对抗与 root 常规迟答并发的双投；未投递→deliverLateReply 成功才结箱，Left 留箱）；`recoverPending` 启动扫补排空腿——认领后投递前崩溃不再丢通知（重启重投）。

## Identity and honesty

- 两处声明局限（BU 接管画布设计稿·完成桥节）闭环对象：①「认领后投递前若崩溃，通知可能丢失」→ 认领行即 outbox 载荷（原子写）＋启动扫重投；②「与 root 常规迟答并发可能产生两条内容幂等的完成通知」→ 去重键＝真投递行（`late-reply`），认领行不冒充投递。
- 留箱不静默：投递未持久化（deliverLateReply Left）不结箱、不假成功——下次启动扫重投；排空返回值如实上抛。
- journal 仍 append-only JSONL 单文件单锁；无新表、无新外部依赖、无定时器（挂在既有 recoverPending 启动腿）。

## Not done here

- root 常规迟答腿（AskHostReplyTool.call→classify）的投递路径不动——outbox 只收完成桥认领后的迟答。
- 极窄并发窗（root mailOnce 已落、recordLateReply 未落时认领排空同时过判）不在本支闭环——落锁重排属投递进程重构，另批；本支把重启丢失闭环、把双投窗从「认领前后」收窄到「排空读态与 root 落行之间」。
- WS 断连语义、面板展示不动（支4 管）。
