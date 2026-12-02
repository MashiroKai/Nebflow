# Tasks — bu-p2-record

## Engine

- [x] `BrowserRecording`（纯层）：Frame 解析、startScreencastParams（画面台同帽）、ffmpegArgs、padFrames、ffmpegExecutable（env→playwright 缓存→PATH）、writeFrame、sweepStale、receipt
- [x] `RecordingBuffer`/`RecordingSession`（运行件）：有界缓冲（超界显式失败）、单线程排空（写 JPEG→Ack）、帧帽内部停流
- [x] `BrowserSessions.recordStart/recordStop`：单录制、ffmpeg `-version` fail-fast、帧目录与惰性清扫、独立 CDP 连接订阅、停录排空→编码→evidenceCopy→回执、失败路径全清场
- [x] `BrowserTools`：BrowserRecordStartTool / BrowserRecordStopTool；BrowserVerbNames.All 单点 14→16
- [x] plugin.json `org.nebflow/engine-tools` 增两名；四处数量断言 14→16 同步

## Tests

- [x] `BrowserRecordingSpec` 10 用例＋1 门控 E2E（真实 Chrome＋ffmpeg，EBML 魔数判产物）
- [x] 定点负控：padFrames 恒 0 突变 → 恰「补帧」1 条红 → 还原复绿

## Not in this branch

面板回放控件（样张先行，另批）· 声音轨 · 真实站点任务回放
