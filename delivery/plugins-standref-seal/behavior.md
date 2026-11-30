# 行为：回滚候选循环与受支持恢复（补强批 before/after）

## Before

```mermaid
flowchart LR
    A[rollback] --> B["pick_pointer_rollback_source<br/>取首个非当前版本叶"]
    B --> C{整包校验}
    C -- 失败 --> D[整体拒绝 rc=1<br/>垃圾残骸单点阻塞]
    C -- 通过 --> E[原子翻转指针]
```

Before 缺口（#3480 F3）：最新位的崩溃残骸/半删旧树让 rollback 整体拒绝，不回退更老的有效候选。降级（F4）无命令面：恢复 = 人工删 sidecar + 手工还原备份，靠预演记录发现而非契约。

## After

```mermaid
flowchart TD
    A[rollback] --> B["pointer_rollback_candidates<br/>新→旧: 非当前版本叶 → 迁移备份"]
    B --> C1{候选 1 整包校验}
    C1 -- 无效 --> S1[stderr 点名跳过]
    S1 --> C2{候选 2 整包校验}
    C2 -- 无效 --> S2[stderr 点名跳过]
    S2 --> C3{…… 取首个有效}
    C3 -- 有 --> E[write_sidecar_atomic<br/>验证后原子切换]
    C3 -- 全无效 --> X[显式拒绝 rc=1<br/>指针不动]
    E --> N["契约行：协议标记只写不删、无新鲜度信号<br/>运行旧 jar 前执行 recover-legacy"]

    R["recover-legacy（运行旧 jar 前）"] --> P{预检: 恢复源整包校验<br/>残骸真目录 → 迁移备份 → 指针目标叶}
    P -- 无源/已 legacy/双缺席 --> XR[显式拒绝或幂等空操作<br/>零写入]
    P -- 有源 --> M[真目录就位<br/>sidecar 仍影没 = 零可见变化]
    M --> U["unlink sidecar（单文件原子）<br/>可见性一次性切换"]
    U --> D["降级契约：旧 jar 可启动；降级期间避免安装<br/>版本树/备份/残骸零删除"]
```

After 语义：逐候选校验恢复回滚可用性且失败方向仍安全（拒绝而非滚到坏树上）；`recover-legacy` 把检查全部放在任何可见变化之前（失败 = 拒绝，无半态），物化与去影没之间崩溃 = 残骸被影没的原状（重跑自愈），首次迁移旧/新版完整可见性原样保留。
