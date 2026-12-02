# Design — bu-p1-evidence

权威依据：vault 审计文档主线二 P1「取证链：截图与下载产物统一写 stand-evidence 命名空间，manifest.json 由 scripts/check-evidence-manifests.mjs 契约守卫对账（fail-closed 已实现）；浏览器任务零改造接入既有门禁」；现状审计 §五#5「stand-evidence 写入」。

## 核心决策：每产物一个自足批次 + 段白名单文件名

- `BrowserEvidence`（core/browser，小对象）：`evidencePng(session, bytes)`（task=screenshot，文件名 `<session>-<stamp>.png`）、`evidenceCopy(task, source, name)`（task=download，持久原件复制为副本）、`evidenceName`（清洗为 EvidenceTemp 段白名单 `[A-Za-z0-9][A-Za-z0-9._-]{0,79}`：非法字符→_、≤80、非字母数字首字符加 e_ 前缀）、`withBatch`（createBatch → body → finishBatch；失败路径也 finish）。
- 截图换命名空间不换返回形状：仍返回单一绝对路径（模型侧契约不变，Read 直接可用）；失败兜底旧目录（如实降级，不落「无取证」）。
- 下载双路径：持久原件 `downloads/<session>/` 不动（用户依赖），evidence 是对账副本；批对账 ItemRecord 增 `evidence` 字段（JSON/状态文件往返），副本失败 detail 注记。
- 基点修复收敛在 `EvidenceTemp.ownedRoot`/`identityOf` 两点（Windows 身份兜底＋失效重建），sweep/promote/契约语义零改动；EvidenceTempSpec 由 7/8 红转全绿即回归证明。

## 测试与负控

`BrowserEvidenceSpec` 4 用例（不读 java.io.tmpdir——同 JVM 别套件换置该属性会竞态；断言只看返回路径段形状，清理按祖先回溯进程根）：evidencePng manifest/无 .active/字节/段形状、evidenceCopy 副本契约＋源不动、evidenceName 清洗、批记录 evidence 往返。负控（定点）：突变 `withBatch` 去 finishBatch → 恰 2 条 evidence 用例红（都在验 .active）→ 其余 62 绿 → 还原复绿。红两步：E006 编译红 → stub 断言红 4/4 → 绿。
