# 状态机：结构化记忆条目的版本生命周期

## Before（片 1c 之前）

不存在结构化记忆库：`<dataRoot>` 下只有 `memory-db/memory.db`（词法/向量检索库）。
「记忆条目」这一实体、它的版本、它的「当前/过时」两态**都不存在**——没有状态可谈，
任何历史结论只能靠检索原话重建。

## After（本片）

条目（`facts` 行）只有两态，转移**只能**经 `StructuredMemoryStore.apply`，且与窗口水位线
（`extraction_windows` 行）在同一事务内提交或回滚：

- `active`：当前版本，唯一。
- `superseded`：被同逻辑键的新版本取代；保留原文与 `superseded_by`/`superseded_at`，永不物理删除。
- 「处理中」不存在持久态：崩溃/校验失败/冲突一律整批 `ROLLBACK`，回到批前态（不留半条、不推进水位线）。

```mermaid
stateDiagram-v2
  [*] --> Absent
  Absent --> Active: apply(windowKey, entries) 首次写入（新 entry_idem）
  Absent --> Absent: 校验失败 entry[N] / 窗口内容冲突 → 整批 ROLLBACK（零状态）
  Active --> Active: 同窗口重放 Replayed，或同 entry_idem 幂等命中（零写入）
  Active --> Superseded: 同逻辑键新版本落库（superseded_by=新行 version_id）
  Superseded --> Superseded: 终态（历史不可改、不可删）
  Superseded --> [*]
  note right of Active
    唯一当前版本：部分唯一索引 ux_facts_active
    (logical_key) WHERE status='active'
    使同一逻辑键不可能有两行 active
  end note
  note right of Absent
    版本链前进时，同一条 apply 内先置旧行 superseded
    再插入新 active 行（version_no+1），两步同事务
  end note
```

## 当前版本判定（唯一规则）

**当前版本 = `status='active'` 的那一行。** 不是「最大时间戳」、不是「最大 version_no」，
不需要排序、不存在并列：`CREATE UNIQUE INDEX ux_facts_active ON facts(logical_key) WHERE status='active'`
让同一逻辑键最多只有一行 active，两行 active 在 COMMIT 时由 SQLite 直接拒绝。所有读接口默认只看
active（`includeSuperseded=false`），历史版本必须显式索取（`versionsOf` / `includeSuperseded=true`）。
