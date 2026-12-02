# Design — bu-p1-download

权威依据：vault 审计文档《Stand 与 ZCode 浏览器控制能力审计与追平方案》主线二 P1「批量下载器：清单驱动——任务清单进队列，逐项过 paper-download 状态机（状态集复用），失败重试与断点续传，终局产出对账清单」；现状审计 §五#5 改动范围 `BrowserSessions/BrowserTools`（清单动词），验证方法「清单驱动任务对账 manifest」。

## 核心决策：ref 清单 + 纯编排层 + IO 薄壳

- **纯层 `BrowserDownloadBatch`**（core/browser，无 IO 可单测）：`parseManifest`（数组或 `{"items":[...]}`，id 白名单 `[A-Za-z0-9][A-Za-z0-9._-]{0,79}` 且唯一、ref 形状、url 条目整单拒绝）、`validate`（0 字节 / min / prefix）、`run`（串行编排：续跑 SUCCESS 直接沿用、其余按 shouldRetry 过 execute、按 id 覆盖进 LinkedHashMap 保证每条恰一终态记录且顺序同清单、每尝试后 onProgress 落状态文件）、`saveState/loadState`（缺失/损坏→空表，不吞进度错误）。
- **IO 薄壳 `BrowserSessions.downloadBatch`**：ensure 会话 → 预探针（pageInfoJson.state）→ execute（点击 ref → awaitDownload → validate；落空后再探页面态归 NEEDS_LOGIN / BLOCKED_ANTIBOT / DOWNLOAD_FAILED）→ run → 对账 JSON 字符串。
- **单件共用核心**：`download()` 重构出 `withDownloadStaging`（浏览器级下载行为设置+finally 恢复）与 `awaitDownload`（500ms 轮询、大小两次采样不变、.crdownload 排除）——单件行为逐字节保持。
- **注册面**：`BrowserVerbNames.All` 是单点（EngineToolWhitelist 派生自它）；plugin.json `org.nebflow/engine-tools` 同步加名，越界过滤机制不动。

## 为什么清单不含 url

引擎定位纪律是快照即真相：ref 只对最近一次快照有效，导航即清空 ref 映射。url 条目要么静默用旧 ref（违纪律）要么在引擎内复制种子页爬逻辑（越界）。取「模型按页 snapshot → 提交该页 ref 清单 → 同 batch_id 续跑」的显式流程，把页面发现留给模型与种子技能。

## 测试与负控

`BrowserDownloadBatchSpec` 8 用例：清单两形解析与六类整单拒绝、校验四归位、续传双腿（SUCCESS 跳过 execute 不调＋非 SUCCESS 重跑 attempts 累加）、重试上限（retries=2→3 次执行）与不可自愈态一次终态、对账清单顺序/summary/complete、状态文件往返与损坏容错、注册面（TOOL_MAP/ALL_TOOLS/白名单/可信身份/schema）。负控（定点）：突变 `base.filterNot(needsAttempt)`→`base`（续跑全跳）→ 恰「断点续传」1 条红、其余 7 条绿 → 还原复绿。红两步：E006 编译红（引用不存在 API）→ stub 断言红 3 条 → 绿。
