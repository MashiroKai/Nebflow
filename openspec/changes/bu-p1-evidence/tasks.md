# Tasks — bu-p1-evidence

## Engine

- [x] `BrowserEvidence`：evidencePng / evidenceCopy / evidenceName / withBatch（失败也 finish）
- [x] `BrowserSessions.screenshot` → evidence 命名空间路径（失败兜底旧目录）；`download` 回执附 evidence 行；`downloadBatch` SUCCESS/INVALID_PDF 记录带 evidence 字段与失败注记
- [x] `BrowserDownloadBatch.ItemRecord` 增 `evidence` 字段（toJson/decode 状态文件往返）
- [x] 基点缺陷修复：`EvidenceTemp.identityOf`（NTFS fileKey null → real-path 兜底）＋`ownedRoot` 失效命中清缓存重建

## Tests

- [x] `BrowserEvidenceSpec` 4 用例（命名空间契约/副本契约/名清洗/批记录往返）
- [x] `EvidenceTempSpec` 回归：7/8 基点红 → 全绿（Windows 修复证明；POSIX 语义不变）
- [x] 定点负控：withBatch 去 finishBatch → 恰 2 条 evidence 用例红 → 还原复绿

## Not in this branch

promote 晋升接线 · 契约守卫脚本改动 · 围观帧落盘 · 契约守卫 Windows 分隔符基点红（照报不修）
