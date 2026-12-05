# 行为：写入面与只读面的可观测行为

## Before（片 1c 之前）

- 结构化记忆**没有存储**：不存在 `structured-memory.db`，没有任何写入面或读面。
- `stand recall` / `ConversationSearch` 只读 `memory-db/memory.db`；本片前后它们的代码与读数不变。
- 没有 `stand memory-db` 命令（`stand --help` 里没有这一行）。

## After（本片）

写入面只有一个入口，三种输入对应三种可观测行为（全部有 spec 逐条钉住）：

```mermaid
flowchart TD
  A["apply(windowKey, entries)"] --> B{"window_key 已存在？"}
  B -->|否| C["BEGIN IMMEDIATE<br/>插入水位线行"]
  C --> D["逐条：校验 → 幂等键查重 → 置旧版本 superseded → 插入新版本"]
  D -->|任一条失败 entry\\[N\\]| E["ROLLBACK：整批回退<br/>（含已写入条目与其 superseded 标记、水位线）"]
  D -->|全部通过| F["回填 batch_hash/entry_count → COMMIT<br/>Outcome.Applied"]
  B -->|是，batch_hash 相同| G["Outcome.Replayed：零写入，返回首次 applied_at"]
  B -->|是，batch_hash 不同| H["StructuredMemoryError：窗口身份与内容不自洽，零写入"]
```

具体行为：

1. **首写**：`Outcome.Applied`，返回 `inserted`/`superseded`/`skippedDuplicateEntries`/`appliedAt`。
2. **重放**（同窗口同内容：崩溃重跑、请求重发、多进程并发）：`Outcome.Replayed`，零写入；
   并发四连接实测只有一次 `Applied`（spec「concurrent writers」例）。
3. **同条目换窗口重来**：条目级幂等键命中 ⇒ `skippedDuplicateEntries` 计数，不产生新版本。
4. **同键新内容**：旧行 `superseded`、新行 `active`（`version_no+1`），两步同事务。
5. **中途失败**：整批原子回滚——库文件的版本数、每键版本号、状态分布、窗口数与调用前逐项一致
   （spec「atomic batch」例注入 `entry[2]` 的 `confidence=1.5`）。
6. **只读面**：`byWindow`/`byFamily`/`byObservedRange`/`current`/`versionsOf`/`volume` 默认只返回
   `active`；读连接以 `setReadOnly(true)` 打开，读一整轮主库字节与 WAL 不变（spec「read surface
   cannot write」例）；库不存在时读返回空且**不建库**。
7. **脱敏**：`Entry.credentialValue` 给出的原值不入库（正文逐处换成
   `[REDACTED:credential:<指纹12>]`，完整 sha256 存 `value_fp`）；`sk-…`/`Bearer …`/`password=…`/
   长 hex/长 base64 由形态式关卡打码；`containsPlaintext` 直扫库文件字节证明值缺席（正/负对照各 3–4 条）。
8. **运维读数**：`stand memory-db stats`（离线、只读、库不存在时零读数且不建库）打印
   库字节（main/wal/shm）、schema 版本、窗口数、条目数（current/superseded/versions）、
   每族条目数、最近 24h 增量；`--json` 同源输出。

## 不接线的证明

`StructuredMemoryStore` 的引用者只有：自身、`StructuredMemoryStoreSpec`、`MemoryDbCommand`、
`MemoryDbCommandSpec`。`RecallEngine`、`ConversationSearchTool`、`MemoryRecallDaemon` 一行未改；
新库目录 `structured-memory/` 不在任何既有目录 mtime 探针的监视范围内
（`AskLiveSources.recallDbMtime` 看的是 `memory-db/`），故现役检索与缓存的读数逐字不变。
