# 降级正式契约（续）：读者保留——旧路径永不改名或删除

状态：候选（独立续支，基于 `bug/plugins-standref-cutover-seal` tip `a6c89d494`）。
作者令（#3486 剩余缺口）：无读者生命周期凭据时不得删或重命名仍可能被引用的旧路径。

## 契约文本

1. **切换与回滚只退休**：指针模式 install/rollback 在翻转前向退休台账
   `plugins-versions/<name>/.retired.jsonl` 追加 retire 事件（上一目标 stamp 树；
   迁移时含在场的真目录 `plugins/<name>`），此后**不移动、不删除任何旧路径**——
   自动 `.trash-` 降格改名整体移除（`gc_versions` 函数删除），切换路径上不存在
   任何改名。在途按旧路径解析的读者跨任意多轮切换（含回滚轮）仍能完成
   open-and-read，字节逐位一致。
2. **迁移真目录原地影没保留**：首次迁移的备份副本照旧（副本 ≠ 移动）；`.shadowed-*`
   挪移移除，真目录恒以原字节留在 `plugins/<name>`，由引擎/CLI 两侧影没规则使其
   不影响解析面；退休落档。`recover-legacy` 恢复源优先级顺其在场残骸优先——
   「残骸」不再是占用失败产物，而是迁移的常态遗留。
3. **维护清理只预览并拒绝删除**：`purge` 点名删除候选（TRASH_PREFIX 树——自动
   降格移除后只可能来自操作者手动改名；只读复检剔除当前指针目标）与 keep-3 外
   在册树（退休台账时刻或创建年龄来源），然后**显式拒绝删除**并说明理由：CLI
   写锁只约束本进程、删前改名试锁只证明那一瞬无占用句柄、宽限秒数是经验代理，
   三者都不是引擎读者独占的证明；磁盘回收等待受支持的读者生命周期凭据（引擎侧
   握手/读者纪元，属后续引擎批）。零写入（预检拒绝不落审计，与既有约定一致）；
   `--dry-run` 同形状。降格树手工改回原名即恢复解析面资格（可逆）。
4. **不变面**：指针原子翻转与读侧有界重试、悬空/坏指针显式拒载、stem 配对、
   回滚逐候选校验（无效新候选点名跳过）、`recover-legacy` 语义、回滚契约行、
   协议标记只读——全部原样；legacy 无标记路径逐字节不动。

## 为什么不是"加宽限期/试锁更严"

读者窗口 = 引擎全量重扫的起点与时长，活在引擎时钟上；CLI 与引擎读侧无跨进程
握手，任何本地时钟、句柄观测或试改名都只能覆盖本进程或某一瞬间。删除与改名都
对"解析早于动作、打开晚于动作"的读者不可逆地破坏 open-by-path。失败方向安全
原则：不可逆动作要么有真凭据，要么不存在。真凭据（引擎侧读者生命周期信号）是
后续引擎批的交付物，届时磁盘回收才有资格重新进入维护路径。

## 验证（离线 CLI，隔离临时根，零 sbt 占用）

- standref 套件 24 例全绿，含续支核心用例：
  `test_reader_resolved_path_completes_across_switch_rounds`（解析旧路径 → 5 轮
  切换 + 1 轮回滚，退休时刻拨老命中任何残留降格路径 → 按旧路径完成读取，6 棵
  树全在册，台账只 retire 不 trash）；
  `test_switch_rounds_keep_all_trees_and_retire_in_ledger`；
  `test_purge_previews_and_refuses_deletion`（无 --dry-run 也只预览、零审计、
  无 .purge 探测名）；`test_pointer_migration_keeps_real_dir_in_place`；
  `test_recover_legacy_prefers_in_place_remnant`。
- 无效备份跳过（`test_rollback_skips_invalid_newer_candidates`、
  `test_rollback_all_invalid_is_explicit_and_pointer_untouched`）与 recover-legacy
  全矩阵回归原样保持绿色；install 12 + cli 8 回归绿（合计 44）。
- 引擎动态验收（PluginStandrefSpec / PluginRegistrySpec、assembly 重编、隔离
  预演第 8 阶段）留给 Beta 后独占窗口，本批零 sbt 占用。
