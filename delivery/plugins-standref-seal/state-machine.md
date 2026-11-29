# 状态机：版本树生命周期（补强批 before/after）

## Before（封口批 123bb84ff + 1b7dc614d）

```mermaid
stateDiagram-v2
    [*] --> staged: copytree + validate
    staged --> current: write_sidecar_atomic 翻转
    current --> deleted_auto: GC（keep-3 外 ∧ 创建年龄>120s）rmtree
    deleted_auto --> [*]
```

Before 语义的缺口（#3480 F2）：`deleted_auto` 的迁移条件只看**创建时钟**；读者窗口（引擎全量重扫的起点与时长）在另一个时钟上且无跨进程握手——固定秒数不能证明在途路径还能读取，删除不可逆。

## After（补强批 25c0c7743）

```mermaid
stateDiagram-v2
    [*] --> staged: copytree + validate
    staged --> current: write_sidecar_atomic 翻转（翻转前上一目标落退休台账）
    current --> retired: 被新翻转顶替（台账 retire 事件 = 退休时钟起点）
    retired --> demoted: GC（keep-3 外 ∧ 退休年龄>120s）原子改名 .trash-*
    retired --> demoted: 操作者手动改名（显式独占判断）
    demoted --> deleted: purge 维护命令（已降格 + 锁内复检非当前 + 改名试锁独占）
    demoted --> current: 手动改回原名（完整在册，可逆）
    deleted --> [*]
```

After 语义：**自动路径到 `demoted` 为止，永不自动删除**——降格是可逆改名，退出全部解析面（扫描候选/回滚候选/GC 资格）但文件恒完整在册；不可逆的 `deleted` 只能由显式 `purge` 触达，且逐树要求独占证据（占用整树跳过，绝不部分删除）。台账无记录的存量树按创建年龄经验规则降格（覆盖半截树与补强批前存量）。

## After2（读者保留续支：`demoted`/`deleted` 整体退出自动与维护路径）

```mermaid
stateDiagram-v2
    [*] --> staged: copytree + validate
    staged --> current: write_sidecar_atomic 翻转（翻转前上一目标落退休台账）
    current --> retired: 被新翻转顶替（台账 retire 事件 = 退休记录）
    retired --> retired: 永不降格、永不删除（仅随树数增长在册保留）
    current --> shadowed_real: 迁移（真目录原地影没保留 + 备份副本）
    shadowed_real --> current: recover-legacy（unlink sidecar 去影没；真目录零触碰）
```

After2 语义：**CLI 上已不存在任何到 `demoted`/`deleted` 的边**——切换/回滚只增树
+ 落退休档；`.trash-` 名只可能来自操作者手动改名（purge 预览点名，删除仍拒绝，
改回原名即恢复解析面资格）；磁盘回收等待引擎侧读者生命周期凭据（后续引擎批）。
补强批 After 图中 `retired → demoted`（GC 改名）与 `demoted → deleted`（purge
rmtree）两条边在此续支后不再存在于代码中。
