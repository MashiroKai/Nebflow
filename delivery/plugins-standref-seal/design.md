# standref 指针换装封口 · 设计记录（#3475 续席）

## 问题

生产切换的最后阻断：插件换装在 Windows 上用两步 rename（新目录就位→删旧→rename），
中间存在旧树已删、新树未就位的缺席窗。并发会话 `open` 命中即报
`PermissionError/FileNotFound`；更糟的是引擎把读失败缓存为显式拒载，
后续新会话直接撞 `PLUGIN_NOT_FOUND`（evidence/iso/logs/engine-branch.log 竞态批实证）。

## 选型：版本化不可变树 + 原子指针（而非共享临界区）

- **共享临界区（CLI/引擎互斥锁）被否**：引擎读侧不参与 CLI 锁；跨进程临界区在
  Windows 上需要命名互斥体+引擎配合，旧引擎没有，等于仍要等引擎升级才生效，
  且锁不解决「目录被外部进程 cwd 占用」这一真实场景。
- **原子指针**：换树 = 一次 `os.replace` 指针翻转（微秒级内核窗），任何时刻指针
  都指向一棵完整旧树或完整新树。引擎读侧只需解析指针→目标树，天然兼容旧引擎
  （读侧有界 IO 重试覆盖微秒窗，内容级失败零重试）。

## 结构

```
plugins/
  kai-research/                    ← 旧真实目录（legacy 路径仍在）
  kai-research.standref            ← sidecar 指针（JSON：target 树相对路径+版本）
  kai-research.shadowed-<stamp>/   ← 迁移后原真实目录影没（占用失败留原地，无害）
plugins-versions/
  kai-research/<20位UTCstamp>-<ver>/kai-research/   ← 版本化不可变树（整树写+校验后入册）
.stand-plugins-protocol.json       ← 引擎写的协议标记 {"protocol":"stand-plugins/1","standref":true}
```

## 关键决策

1. **协议标记协商**：CLI 安装前读标记（只读）。引擎缺标记=旧引擎→走原两步 rename
   （行为逐字节一致，老引擎零风险）；有标记→指针路径。标记由引擎 `ensureProtocolMarker()`
   启动补写，生产 jar（beta.1）不写标记已实测。
2. **引擎读侧解析**（PluginRegistry.snapshot）：sidecar 安全相对路径解析（越界/悬空
   显式拒因），4×15ms IO 层重试（仅 IO 错误；内容级失败零重试，不靠固定重试声称封口）；
   同名真目录影没（strict：指针与真目录并存=双双拒载，防歧义）；stem↔manifest 身份配对
   （跨指针重名结构性不可能）。
3. **写侧**：整树写+逐文件校验→`os.replace` 翻指针→fsync；读侧竞争重试 50×20ms，
   耗尽=显式失败且指针保持旧值（失败不产生半态）。迁移先备份再翻转。
4. **GC 竞态 bug（竞态批实测抓到）**：纯 keep-3 会删引擎在飞全量重扫（digest 全部在册
   包，秒级）仍持有的版本树→digest 失败→拒载缓存→新会话 PLUGIN_NOT_FOUND。
   修复=GC 120s 删除宽限（≈扫描时延上界）+protect 当前指针目标；GC 永不与读者竞争。
5. **回滚/降级**：`rollback` 按 stamp 父目录回翻指针（排除当前叶）；降级恢复=删
   sidecar+还原 legacy 备份，生产 jar 即看旧版（已实测）。审计同表输出。

## 兼容性

- 旧引擎（无标记）：CLI legacy 路径，零行为变化——**已实测**（prod jar 注入 1.1.2 正常）。
- 新引擎 + 旧 CLI：引擎读侧无指针时回落真实目录，兼容。
- 封口生效条件：部署含本分支（123bb84ff+1b7dc614d）的引擎 assembly。无新库依赖；
  Java21 不变；增量文件仅标记+plugins-versions/+sidecar。
