# BU P2 · 录制 WebM（browser_record_start / browser_record_stop）

## Change

引擎动词面新增两个录制动词（浏览器动词面 14→16 名，经 browser-use 插件 engine-tools 声明挂载）：`browser_record_start`（起录会话活动页签——独立 CDP 连接订阅 Page.screencastFrame（jpeg/60/最长边 1280，与接管画面台同帽），帧只由页面真实绘制驱动；单会话单录制；帧帽 1200 到达即内部停流并注记 capped；崩溃残留帧目录（>1h）起录时惰性清扫）；`browser_record_stop`（停流→单线程排空→ffmpeg image2pipe→libvpx 产 WebM（VP8）→BrowserEvidence.evidenceCopy 落 stand-evidence 批次（manifest 随批、7 天 TTL 可清扫）→回执 JSON {recording, frames, duration_ms, bytes, capped, note}；中间帧目录任何路径都清除）。

## Identity and honesty

- 编码器 fail-fast：起录即 `-version` 探测 ffmpeg（env NEBFLOW_RECORDER_FFMPEG → Playwright 浏览器缓存 glob → PATH），缺席显式报错、不空跑不静默降级。
- 无帧不产空视频：录制期间页面无任何绘制 → 显式报错并清场，绝不回一个 0 帧文件装成功。
- 失败路径不滞留：画面流中断/编码失败/evidence 副本失败——帧目录全清；evidence 批次由 withBatch 保证失败也 finish（P1 纪律）；副本失败时原件移至 recordings 根留存并在回执注记。
- 录制态只在内存（引擎重启即失——同池态/接管口径）；不动接管/围观的 BrowserScreencast 泵（录制是独立连接独立订阅）。
- 回执/错误文案不含页面内容；URL 不出现在回执。

## Not done here

- 面板回放控件（Canvas 播放器 UI）属外观类——两阶段纪律样张先行，本批不做引擎面以外的任何前端。
- 真实站点任务回放验证不做（边界：不碰真实站点）；E2E 走本地夹具页（门控 NEBFLOW_BROWSER_E2E）。
- 声音轨不做（screencast 无声；审计口径仅画面）。
