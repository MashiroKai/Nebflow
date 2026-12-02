# BU P1 · 批量下载清单驱动（browser_download_batch）

## Change

引擎动词面新增第十浏览器动词 `browser_download_batch`：清单驱动的批量下载。清单是 **ref 清单**——条目 `{id, ref, expect_min_bytes?, expect_prefix?}`，`ref` 必须来自该会话最近一次 `browser_snapshot`（快照即真相；导航即杀 ref，故多页任务按页分批提交）。逐条串行「点击→等待完成文件→校验（0 字节拒 / expect_min_bytes / expect_prefix）」；每次尝试后落批状态文件 `downloads/<session>/batch-<batchId>.state.json`，同 `batch_id` 重跑跳过已 SUCCESS 条目（断点续传）；开跑先探页面状态，LOGIN / ANTIBOT / CAPTCHA 时未完成条目直接终态（不可自愈，不点击）；终局产出对账清单 JSON（summary 计数、逐条 status/file/size/attempts、`complete` 旗）。

## Identity and honesty

- 状态集复用 seed paper-download 六态中的五态：SUCCESS / NEEDS_LOGIN / BLOCKED_ANTIBOT / INVALID_PDF / DOWNLOAD_FAILED；**NO_PDF 不在本动词产态**（那是种子页爬路径「页面上找不到 PDF 目标」的终态，引擎 ref 驱动流不产生，文档如实注明）。
- 重试只给可重试态（DOWNLOAD_FAILED 等），retries 0–2；登录墙与反爬拦截不可自愈、一次即终态、绝不假装成功——延续 browser_state 既有纪律。
- 下载行为仍走既有浏览器级设置（Browser.setDownloadBehavior，finally 恢复 default）；凭据红线、快照即真相、URL 脱敏等既有纪律零改动。
- 单件动词 `browser_download` 行为逐字节保持（重构仅抽出 withDownloadStaging / awaitDownload 两个共用核心）。

## Not done here

- url 条目不做（导航即杀 ref——清单必须 ref 驱动；模型侧流程：每页 snapshot 后提交该页清单）。
- 种子 paper-download.mjs 的页爬 PDF 发现（citation_pdf_url / 链接打分 / cookie 上下文请求）不复制进引擎——深 PDF 工作流仍归该 seed 技能。
- 页签池、录制、真实站点 E2E（120s 预算对真实站点验证仍属审计自留未验证项）不在本支。
