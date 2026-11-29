# 变更说明

## What

插件安装换用「版本化不可变树 + 原子指针」封口：`tools/stand-plugins` 安装时把完整插件树写入 `plugins-versions/<name>/<UTCstamp>-<ver>/<name>/`，校验通过后用一次 `os.replace` 原子翻转 sidecar 指针 `plugins/<name>.standref`（fsync 落盘）；引擎侧 `PluginRegistry.snapshot()` 读取该指针解析到目标树，并配合 `.stand-plugins-protocol.json` 协议标记协商——旧引擎（不写标记）下 CLI 自动走原两步 rename 路径，行为逐字节不变。附 GC 删除宽限（120s）与审计/回滚/降级恢复命令。

## Why

Windows 上旧两步 rename 存在换树缺席窗：并发会话 open 可能命中 `PermissionError/FileNotFound`，被缓存为显式拒载后新会话撞 `PLUGIN_NOT_FOUND`。原子指针把「换目录」收敛为一次内核级指针翻转，缺席窗结构性消除；隔离预演实测 6 装换×8 并发会话 0 拒绝、20 次 SIGKILL 中途装 20/20 coherent。竞态批另暴露纯 keep-3 GC 会删引擎在飞全量重扫仍持有的版本树——加 120s 宽限后复测全绿。

## Impact

部署含本分支的引擎构建后安装/换装无缺席窗；旧引擎零行为变化（legacy 路径保持）。增量产物仅协议标记文件、`plugins-versions/` 版本树与 sidecar 指针，无新依赖（Scala/Java21 不变）。`PluginRegistry` 读侧增加有界 IO 重试（4×15ms）与 strict stem↔manifest 配对；真实目录被外部进程占用时迁移仍可完成（残骸影没或留原地无害）。回滚/降级恢复路径已验证；生产合入与发布节奏由作者裁定。

## Remediation（2026-11-30 补强批，#3480 复验 F2/F3/F4 最低风险方案）

**What**：`tools/stand-plugins` 三项补强——GC 撤回自动删除改为退休降格（`.trash-` 改名，退出全部解析面，退休台账 `.retired.jsonl` 记录「停止作为指针目标」时刻）；新增 `purge` 显式维护命令（唯一删除入口，逐树独占证据）；回滚源逐候选整包校验取首个有效；新增 `recover-legacy` 受支持恢复命令并在指针回滚成功后输出降级契约行。测试 14→27，install 12 + cli 8 回归绿。

**Why**：独立复验实证固定秒数与先改名都不能证明在途路径还能读取（读者窗口在引擎时钟上，CLI 无握手），不可逆删除整体移出自动路径；回滚首个候选即弃让垃圾残骸单点阻塞可用性；降级恢复原为人工两步、非契约。详见 `remediation.md` 的降级正式契约。

**Impact**：部署单元不变（引擎 assembly 重编，CLI 随仓走）；磁盘回收语义变化（自动删除停止，增长由 purge 显式回收）；F1 影没性质与首次迁移旧/新版可见性保持；sbt 门与 assembly 属 Beta 独占时段待办。提交：25c0c7743（实现）+ d516feacd（交付文档）+ 本批文档补齐。

## Reader-retention（读者保留续支，2026-11-30，候选 a6c89d494 之上）

**What**：`tools/stand-plugins` 三处移动面拆除——switch/rollback 的自动 `.trash-` 降格改名整体移除（`gc_versions` 删除，切换只写 retire 台账事件）；迁移真目录 `.shadowed-` 挪移移除（原地影没保留，退休落档）；`purge` 降格为预览 + 拒绝删除（点名候选与 keep-3 外在册树，零写入，`--dry-run` 同形状，降格树可手工改回恢复解析面资格）。测试改写后续支核心用例全绿，无效备份跳过与 recover-legacy 回归保持，44/44（standref 24 + install 12 + cli 8）。

**Why**：补强批残留三处移动/删除面——`.trash-` 改名保字节但仍破坏在途按旧路径的 open；CLI 写锁、锁内复检、删前改名试锁与宽限秒数都只覆盖本进程或某一瞬间，不构成引擎读者独占证明（读者窗口在引擎时钟上，CLI 与引擎读侧无握手）。原约束（#3486）落地：无读者生命周期凭据时旧路径既不删也不改名。正式契约见 `retire-only.md`。

**Impact**：部署单元不变（CLI 随仓走，引擎零触碰）；磁盘回收语义进一步收紧（自动降格停，purge 只预览，回收等引擎侧读者生命周期凭据）；首次迁移真目录从"尽力挪走"改为"恒原地影没"（recover-legacy 恢复源顺其残骸优先，语义更简）。openspec delta：`openspec/changes/stand-plugins-standref-reader-retention/`。
