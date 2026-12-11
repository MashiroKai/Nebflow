# 提案：LLM 配置与密钥账号级托管自动同步（Managed Mode）

## 背景与决策变更
原 `account-e2ee-llm-secret-sync` 提案曾规划独立同步主密码、客户端 `PBKDF2` + `KEK`/`DEK` 盲密文信封及前端同步控制面板。在后续工程落地中（提交 `7ecf32b5b`），团队推翻了独立主密码与前端同步 UI 方案，移除 `E2eeEnvelopeCrypto.scala`、`accountSyncSection.js` 与 `providerPanel.js` 同步区块，切换为**免主密码、无感自动静默同步的托管模式（`mode: "managed"`）**。

本变更单用于将 OpenSpec 规范、设计与追溯记录对齐至当前实际运行代码并完成归档。

## 核心拍板口径
1. **免主密码与托管加密**：沿用既有账号登录态 `Authorization: Bearer <token>` 鉴权，零独立同步主密码、零客户端 `KEK`/`DEK` 管理。客户端通过 `/api/v1/account/sync?mode=managed` 传输结构化 JSON，由服务端负责传输后静态 AES-GCM 加密托管落库；客户端严禁在日志、错误或测试输出中打印 `payload` 明文。
2. **无感自动同步（无同步 UI）**：
   - 登录就绪（`NeblinkService.setRelayClient` → `AccountCloudSyncHooks.notifyAccountSessionReady`）后非阻塞触发自动拉取与合并（`triggerLoginSync`）。
   - 本地 `llm.providers`（`ConfigService.updateConfig`）或 `secrets/`（`SecretsStore.create`/`delete`/`setMetadata`、`ConfigCredentialStore.mint`）变更后，防抖（默认 800 ms）自动合并推送（`triggerBackgroundPush`）；登出时取消待推送任务。
   - 不提供独立同步开关或解锁 UI（`status().enabled` 恒为 `true`），仅保留 `secretsPanel.js` 中单条密钥的 `scope` 选择/角标。
3. **同步范围与设备作用域隔离**：
   - 同步 `llm.providers`（family = `llm_config`）与 `secrets/`（family = `secrets`，含 `config-<uuid>` 与具名密钥，排除 `social-*`、`daemon-*`、归档备份及 > 64 KiB 条目）。
   - `SecretsCatalog.Meta` 携带 `scope: "account" | "device"`、`deviceId`、`deviceName`；旧版缺省视为 `account`。
   - 同步键严格隔离（`account:<name>` vs `device:<deviceId>:<name>` vs `llm:provider:<providerId>`）；拉取与墓碑清理仅作用于 `account` 与匹配本机 `deviceId` 的 `device` 条目。
4. **冲突策略**：沿用 LWW（`updatedAt` → `deviceId` → `idem`）自动收敛，落败版本保留进 `history`（最多 8 版）。
