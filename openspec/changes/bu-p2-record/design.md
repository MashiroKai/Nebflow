# Design — bu-p2-record

权威依据：vault 审计文档《Stand 与 ZCode 浏览器控制能力审计与追平方案》主线三（P2）「录制（可选）：CDP screencast 转 WebM，任务回放存证用；优先级最低，缺了不挡主线一、二」；§三 ZCode 对照「`tab.recording` 起停页签录像，产 WebM」；现状审计 §五#6「BU P2：页签池、录制 | CDP screencast 落 WebM | 任务回放产物」。

## 核心决策：纯策略层 + 录制运行件 + IO 薄壳

- **纯层 `BrowserRecording`**（core/browser，无 IO 或仅存在性探测）：`parseScreencastFrame`（事件参数→帧，缺 data 给 None）、`startScreencastParams`（jpeg/60/1280/1280/everyNth1——与接管画面台同帽）、`ffmpegArgs`（image2pipe mjpeg 入 → libvpx → webm 出，标称 4fps、realtime deadline、120s 进程预算在引擎侧）、`padFrames`（1 帧→补 1 成合法流；0 帧由调用方显式报错）、`ffmpegExecutable`（env NEBFLOW_RECORDER_FFMPEG → PLAYWRIGHT_BROWSERS_PATH/%LOCALAPPDATA%/ms-playwright 的 ffmpeg-*/ glob → PATH 名）、`writeFrame`（base64→JPEG 落盘）、`sweepStale`（崩溃残留惰性清扫）、`receipt`（回执 JSON）。
- **运行件 `RecordingBuffer`/`RecordingSession`**：有界帧缓冲（16，超界=画面流窗口超限显式失败——接管 FramePump 同款纪律）；单线程 executor 排空：写 JPEG → Ack（Ack 在写盘后=流控）；帧帽到达内部发 Page.stopScreencast（有界纪律，回执注记 capped）。
- **IO 薄壳 `BrowserSessions.recordStart/recordStop`**：起录=withVerb → 重复起录显式拒 → ensure → ffmpeg `-version` fail-fast → 帧目录 recordings/<session>-<stamp>/ → 独立 CDP 连接订阅+startScreencast；停录=withVerb → stopScreencast→close→排空等待 5s → 失败态检查（画面流中断显式报错）→ 帧清单（空=显式报错不产空视频）→ ffmpegEncode → evidenceCopy("recording", webm) → 回执；任何失败路径 deleteTree 帧目录。
- **证据落位走 P1 批次**：BrowserEvidence.evidenceCopy（每产物一个自足 EvidenceTemp 批次，失败也 finish 防滞留）零改动复用；副本失败时原件移至 recordings 根留存并注记——不静默消失。
- **注册面**：BrowserVerbNames.All 单点 14→16；plugin.json 同步；四处 14→16 数量断言同步（Verbs/DownloadBatch/LoginRules/TabPool）。

## 为什么编码器走「探测＋显式缺报」而不是引入依赖

审计原文把录制列为「可选、优先级最低，缺了不挡主线一、二」；引入 Jave/JavaCV 等绑定 ffmpeg 的新依赖违背 P0 起的「无新外部依赖」口径。ffmpeg 是 Playwright 生态既有的随行件（浏览器缓存自带），探测链 = 显式 env → Playwright 缓存 → PATH，缺席 fail-fast——与引擎既有「类路径有才启用、缺席如实降级」的 PlaywrightFetcher 同族口径。E2E 产物验证用真实 Chrome＋真实 ffmpeg（门控 NEBFLOW_BROWSER_E2E），产物以 EBML 魔数（1A 45 DF A3）判 WebM。

## 基点缺陷两处（本支顺手修复，照实记录）

1. **`isLive` 的 pidAlive 判据在本机 Edge 158 上恒假**（门控 E2E 实证）：Chromium 系浏览器起动后会自重启换主进程——launcher pid 退出、子进程按原命令行接管同一调试端口；旧判据「pid 活着且端口可达」把活会话误判为死，`ensure` 随即对同一 profile 重起，新进程把参数委托给在跑实例后退出、新端口永不绑定，动词恒「30 秒未就绪」（run-012～015e 系列诊断：双端口 cdpAlive 打印 + jshell 单文件复现钉死）。修复＝**端口即真相**：`isLive = CdpConnection.cdpAlive(rec.port)`；pid 仅保留在 close 的 SIGTERM 防误杀护栏（那里另有命令行核验）。诊断补丁全部还原（ZZEdgeProbeSpec/EdgeProbe.java/打印均已删）。
2. **录制连接须显式 `Page.enable`**：接管/围观的泵挂在 attach 时已 enable 的句柄连接上；录制是独立连接，未 enable 时 screencastFrame 事件不投递（run-016a「录制无帧」→ run-016b 补一行即通）。已在 recordStart 补 `conn.send("Page.enable")`。

另修本支自身两处笔误：requireFfmpeg/ffmpegEncode 曾把 `Option[Path]` 的 toString 当进程命令（"Some(...)" CreateProcess error=2，run-015e 诊断钉死）——统一 `.getOrElse(Paths.get("ffmpeg"))` 解包。

## 测试与负控

`BrowserRecordingSpec` 10 用例＋1 门控 E2E：帧解析、画面流参数、编码参数、补帧、编码器解析（env/缓存 glob/PATH 回退）、帧文件名与有界缓冲保序超界、帧落盘（坏 base64 Left）、惰性清扫、回执字段、注册面。负控（定点）：突变 `padFrames` 恒 0（帽规则所在路径：补帧决策）→ 恰「补帧」1 条红、其余绿 → 还原复绿。红两步：E006 编译红（引用不存在 API）→ stub 断言红 → 绿。
