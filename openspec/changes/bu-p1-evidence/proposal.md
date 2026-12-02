# BU P1 · evidence 接线（截图与下载产物进 stand-evidence）

## Change

浏览器动词产物统一写 stand-evidence 命名空间：`browser_screenshot` 的 PNG 与 `browser_download` / `browser_download_batch` 的下载产物各经一个自足 `EvidenceTemp` 批次落盘（createBatch → 落文件 → finishBatch），manifest.json 随批、无 `.active` ⇒ 7 天 TTL 可清扫（既有契约守卫 fail-closed 零改动接入）。`browser_screenshot` 返回 evidence 绝对路径（取证批次写入失败时如实降级回旧 `screenshots/<session>/` 目录）；下载动词的持久原件留在 `downloads/<session>/`，evidence 里是对账副本，回执/对账记录带 `evidence` 路径字段。

## Identity and honesty

- 契约红线保持：只经 `EvidenceTemp.createBatch` 写命名空间（manifest 必随批）；失败路径同样 finishBatch（删 `.active`），杜绝「无文件批次永不清扫」的滞留缺口。
- 本支顺修两处被接线暴露的基点潜藏缺陷（EvidenceTempSpec 在本机 Windows 原为 7/8 红）：①NTFS `fileKey()` 恒 null ⇒ `createBatch` 全线不可用（身份判据 fileKey 为 null 时以 real-path 兜底，POSIX fileKey 路径行为不变）；②`ownedRoot` 失效缓存命中直接产出 None，此后 createBatch 恒「evidence root unavailable」（改为清缓存重建）。
- 下载产物双路径如实：evidence 副本失败时批记录 detail 注记、单件回执写 `evidence copy failed`，绝不假装取证成功。

## Not done here

- `EvidenceTemp.promote`（显式晋升长期留存）不在浏览器链路——下载原件本就在持久目录。
- 契约守卫脚本（scripts/check-evidence-manifests.mjs）零改动；其 Windows 路径分隔符致豁免表失配的 3 条基点红（本机）照报不修。
- 围观帧（BrowserScreencast）仍只驻内存，不落盘。
