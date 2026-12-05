# 交付说明：账本双库 / Memory 合流 · 片 1c（真建双库）

## What（改了什么）

1. **新建结构化记忆库 `StructuredMemoryStore`**（`src/main/scala/nebflow/core/memory/StructuredMemoryStore.scala`）：
   独立库 `<dataRoot>/structured-memory/structured-memory.db`，与现役检索库 `memory-db/memory.db`
   **物理分离**（独立目录，对齐 `search-index/`、`delegate-index/` 的一服务一目录先例），
   不触碰 `memory.db` 的任何字节、不改其表结构。
   - schema（`SchemaVersion=1`）：`extraction_windows`（窗口水位线 = 幂等/补跑单元）、
     `facts`（append-only 版本链）、`meta`；约束 `ux_facts_active`（部分唯一索引
     `ON facts(logical_key) WHERE status='active'`，把「一个逻辑键至多一个当前版本」变成库级不变量）、
     `ux_facts_idem`（`entry_idem` 唯一）、`ux_facts_key_version`（`logical_key,version_no` 唯一）。
   - 写：`apply(dataRoot, windowKey, entries)` 是**唯一写入口**，整批一个 `BEGIN IMMEDIATE` 事务。
   - 读：`current` / `versionsOf` / `byWindow` / `byFamily` / `byObservedRange` / `volume` /
     `renderVolume` / `volumeJson` / `containsPlaintext`；读连接 `SQLiteConfig.setReadOnly(true)`，
     **物理上写不了**。
2. **条目级幂等键** `idempotencyKeyOf`（sha256(逻辑键·observedAt·sourceMsgId·脱敏正文·
   confidence·staleAfterDays·secretRef·值指纹)，**不含 windowKey**）与**窗口级幂等**
   （`extraction_windows.window_key` 主键 + `batch_hash`；同键同内容 ⇒ `Outcome.Replayed` 零写入，
   同键异内容 ⇒ 显式报错）。
3. **superseded 版本化**：同逻辑键更新时旧行置 `status='superseded'` + `superseded_at` +
   `superseded_by=新行 version_id`，不物理删除；读面默认只看 `status='active'`。
4. **脱敏关卡** `Redaction`（新文件 `src/main/scala/nebflow/core/memory/Redaction.scala`）：
   调用方声明的凭据原值（`Entry.credentialValue`）只换指纹与打码标记、**不入库**；另加形态式打码
   （`sk-…`/`Bearer …`/`password=…`/长 hex/长 base64），打码幂等；`containsPlaintext` 为自检口
   （直接扫库文件原始字节）。
5. **只读体检 CLI** `stand memory-db stats`（新文件 `src/main/scala/nebflow/cli/MemoryDbCommand.scala`）：
   库文件字节数 / 窗口数 / 条目数 / 每族条目数 / 最近 24h 增量；离线归类（`CliRouter.OfflineCommands`）、
   只读（库不存在时零读数且不建库）。`CommandRegistry` 与 `CliRouter` 均为 append-only 单行新增。
6. **回归钉**：`StructuredMemoryStoreSpec`（11 例）与 `MemoryDbCommandSpec`（3 例）。

## Why（为什么）

- 设计件《账本双库与 Memory 地图合流设计》§1.1 把结构化记忆定为**可重算的派生层**，对话历史库才是
  唯一事实源；同库会让 `stand recall --rebuild` 的 DROP 段连带丢派生层、两类写入争同一写锁。
- 审核意见 7（窗口级幂等）与 8（脱敏关卡）要求「写入与水位线同一事务」「凭据值不进库」——本片把它们
  落到库约束与写入器上，而不是留给提炼器自觉。
- 片 1a/1b 已把账本锚点与派发落账收口；片 1c 只补「库与写入面」，**不接检索面**，所以现役
  `stand recall` / `ConversationSearch` 的读数逐字不变（片 1d 才回填与接线）。

## Impact（影响面）

- **零行为变化**：`RecallEngine`、`ConversationSearchTool` 一字未改；新库在独立目录，不在
  `AskLiveSources.recallDbMtime` 监视的 `memory-db/` 下，故连缓存失效行为都不受影响。
- 只增不改：`CommandRegistry`（+1 行 `MemoryDbCommand`）、`CliRouter.OfflineCommands`（+1 项）；
  新增 4 个文件，未改任何既有实现文件的方法体。
- 未覆盖：`HostMigrationPack` 尚未收集 `structured-memory/`（同数据根迁移不会带走它）；
  `unlinked` 队列、`evolutionEvents`、小 LLM 提炼与补水线属后续片。
