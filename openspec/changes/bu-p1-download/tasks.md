# Tasks — bu-p1-download

## Engine

- [x] `BrowserDownloadBatch`（纯层）：BatchItem / ItemRecord / BatchReport（summary、complete、toJson）、parseManifest（两形＋六类拒绝）、validate（0 字节/min/prefix）、run（串行编排＋续跑跳 SUCCESS＋按 id 单终态＋onProgress）、saveState/loadState（损坏→空）
- [x] `BrowserSessions.downloadBatch`：预探针快速终态（LOGIN/ANTIBOT/CAPTCHA 不点击）、execute（点击→awaitDownload→validate；落空后页面态终判）、逐尝试落批状态文件、终局对账 JSON
- [x] 单件共用核心抽取：`withDownloadStaging` / `awaitDownload`（`browser_download` 行为逐字节保持）
- [x] `BrowserDownloadBatchTool`：manifest / manifest_path（绝对或项目根相对）/ batch_id 白名单 / timeout_ms / retries(0–2)；十动词注册面（BrowserPluginTools.All、BrowserVerbNames.All 单点）
- [x] plugin.json `org.nebflow/engine-tools` 增 `browser_download_batch`

## Tests

- [x] `BrowserDownloadBatchSpec` 8 用例（解析/校验/续传/重试/对账/状态文件/注册面）
- [x] `BrowserVerbsSpec` 动词面契约 9→10（nineNames→verbNames 单点换名，全量绿）
- [x] 定点负控：续跑跳过突变 → 恰 1 条续传用例红 → 还原复绿

## Not in this branch

url 条目 · 种子页爬 PDF 发现引擎化 · 页签池 · 录制 · 真实站点 E2E（审计自留未验证项）
