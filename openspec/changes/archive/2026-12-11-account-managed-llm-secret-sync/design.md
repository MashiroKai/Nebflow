# 设计：LLM 配置与密钥账号级托管自动同步（Managed Mode）

## 1. 传输契约与托管加密（`CloudSyncTransport` / `NeblinkClient`）
- **端点与鉴权**：`NeblinkClient` 混入 `CloudSyncTransport`，通过 `withSession { token => ... }` 附带 `Authorization: Bearer <token>` 请求头（无登录态则不发请求）：
  - 拉取：`GET /api/v1/account/sync?mode=managed[&since=<cursor>][&family=<family>]`，支持 `If-None-Match: <etag>`（`304` 返回 `notModified = true`），`200` 解码 `{mode, etag, serverTime, items}`。
  - 推送：`PUT /api/v1/account/sync`，请求体 `{mode: "managed", items: [{family, itemKey, mode: "managed", payload, deleted, updatedAt, deviceId, idem}]}`；空列表直接短路返回而不发起网络请求。
- **Family 白名单**：`CloudSyncCodec.AllowedFamilies = Set("llm_config", "secrets", "favorites", "panel")`。
- **安全边界**：客户端不持有主密码/KEK/DEK，也不在本地执行信封加密；服务端负责传输后静态 AES-GCM 加密托管落库。客户端日志与异常仅记录类名或原因，严禁输出 `payload` 明文。

## 2. 自动同步引擎、钩子与状态（`AccountCloudSyncService` / `AccountCloudSyncHooks`）
- **本地状态文件**：`<dataRoot>/account-cloud-sync.json`，通过 `AtomicJson.writeSyncRestricted` 原子受限写入，记录 `lastSyncAt`、`lastEtag`、`lastCursor`、`lastError`、`entries`（含 `contentHash` 与最多 8 条 `history`）。
- **同步闭环（`syncNow`）**：先 `syncPull`；成功则在锁内依次 `applyPulledItems` 与 `collectLocalDelta`，若存在待推送变更再 `syncPush`，随后持久化新 `lastSyncAt` 与 `lastEtag` 并清除 `lastError`。
- **自动触发与防抖**：
  - `NeblinkService.setRelayClient` 在会话就绪时调用 `AccountCloudSyncHooks.notifyAccountSessionReady()` → `triggerLoginSync()`；登出时调用 `notifyAccountSessionCleared()` → `cancelPendingPush()`。
  - `ConfigService.updateConfig`、`ConfigCredentialStore.mint`、`SecretsStore.create`/`delete`/`setMetadata` 触发 `triggerBackgroundPush()`，以 `DefaultDebounceMs = 800 ms` 合并突发写入。
  - `AccountCloudSyncHooks.withSuppressed`（`ThreadLocal` 抑制标志）确保拉取落盘写回本地时不触发回声推送。

## 3. 设备作用域隔离与 LWW 冲突收敛（`SecretsCatalog` / `AccountCloudSyncService`）
- **元数据扩展**：`SecretsCatalog.Meta` 携带 `scope`（`"account"` | `"device"`，缺省 `"account"`）、`deviceId`、`deviceName`；旧版 `secrets-meta.json` 无 `scope` 字段时向后兼容解码为 `"account"`。
- **键空间隔离**：`llm:provider:<providerId>`、`account:<name>`、`device:<deviceId>:<name>`。拉取合并与墓碑收集（`collectLocalDelta`）严格跳过 `deviceId != localDeviceId` 的设备专属条目，确保不覆盖或误删其他设备的专属密钥。
- **过滤边界**：`readLocalSecrets` 排除 `.` 开头文件、归档备份、`social-*`、`daemon-*` 及超过 `SecretsStore.MaxValueBytes`（64 KiB）的条目；落盘通过临时文件 + `CredentialFileAcl.restrict` + `ATOMIC_MOVE` 完成。
- **LWW 排序**：按 `updatedAt` → `deviceId` 字典序 → `idem` 比较版本，胜出者生效，落败版本记入 `history`（上限 `MaxHistory = 8`）。

## 4. 本地诊断路由与 UI 边界（`AccountCloudSyncRoutes` / `secretsPanel.js`）
- **本地 REST 路由**：`RestApiRoutes` 挂载 `AccountCloudSyncRoutes`（`withAuth` + `Cache-Control: no-store`）：
  - `GET /api/account/sync/status`：返回 `{ok, enabled: true, mode: "managed", connected, deviceId, deviceName, lastSyncAt, lastError, syncedLlmCount, syncedSecretCount}`。
  - `POST /api/account/sync/now`：手动触发 `syncNow()`，失败返回 `400 {error: "sync_failed", message}`。
- **无同步 UI**：已移除前端同步开关、主密码解锁/重设面板及侧边栏同步状态块（原 `accountSyncSection.js` 与 `providerPanel.js` 区块）；仅 `secretsPanel.js` 保留单条密钥的 `scope` 选择与展示。
