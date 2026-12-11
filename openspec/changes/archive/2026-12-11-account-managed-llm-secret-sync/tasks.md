# Tasks

- [x] 将已推翻的 E2EE 主密码/KEK/DEK 规格归档并修订为实际落地的托管自动同步模式（`mode: "managed"`，免主密码、登录后自动拉取合并、本地变更防抖自动推送、无同步 UI、服务端静态 AES-GCM 托管加密）。
- [x] 对齐 `CloudSyncTransport.scala` 与 `NeblinkClient.scala` 的 `/api/v1/account/sync?mode=managed` 协议与 Bearer 鉴权传输契约。
- [x] 对齐 `AccountCloudSyncService.scala`、`AccountCloudSyncRoutes.scala`、`AccountCloudSyncHooks.scala` 的登录同步、防抖推送、回声抑制、LWW+history(8) 与设备作用域隔离实现。
- [x] 关联 `AccountCloudSyncSpec.scala` 全部 5 项具名测试并更新 `openspec/specs/account-e2ee-llm-secret-sync/spec.md` 与 `trace.json`（覆盖 `E2EE-SCN-001`..`005`）。
