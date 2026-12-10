# 设计：LLM 配置与密钥 E2EE 账号同步（M1）

## 1. 加密信封与零知识模型（`E2eeEnvelopeCrypto`）
- **密钥层级**：
  - `DEK`（Data Encryption Key）：每个账号首次开启同步时在客户端本地通过 `SecureRandom` 生成随机 256-bit（32 字节）`AES-256-GCM` 密钥。
  - `KEK`（Key Encryption Key）：由用户独立同步主密码通过 `PBKDF2WithHmacSHA256`（`iterations >= 600_000`，16 字节随机 `salt`）派生 256-bit 密钥。
  - `wrappedDek`：`AES-256-GCM(KEK, DEK, iv = 12B, AAD = "stand-e2ee:dek:v" + kekVersion)`。
- **条目加解密**：
  - 业务条目（`llm_config` / `secrets`）均使用 `AES-256-GCM(DEK, plaintext, iv = 12B, AAD = "<accountScope>|<family>|<itemKey>")` 加密。
  - 密文与 12B nonce 以 Base64 编码为 `ciphertextB64`、`nonceB64`（GCM 128-bit auth tag 附于 `ciphertextB64` 尾部）。
- **内存与落盘红线**：
  - 主密码（`Array[Char]`）、`KEK`（`Array[Byte]`）与明文 `DEK`（`Array[Byte]`）仅驻留内存，使用后/锁定/关闭时立即 `Arrays.fill(..., 0)` 清零。
  - `<dataRoot>/account-e2ee-sync.json` 仅存非敏感同步状态（`enabled`、`lastSyncAt`、`lastEtag`、`lastCursor`、`kekVersion`、`localEntries`），绝不落盘任何密码、KEK 或明文 DEK。

## 2. 设备标识与作用域隔离
- **元数据扩展（`SecretsCatalog.Meta` / `secrets-meta.json`）**：
  - 新增 `scope: "account" | "device"`（默认 `"account"`）、`deviceId: Option[String]`、`deviceName: Option[String]`。
  - 旧版 `secrets-meta.json`（无 `scope` 字段）自动兼容解码为 `scope = "account"`。
- **同步键隔离（`itemKey`）**：
  - `secrets` 族：
    - `scope == "account"` → `account:<secretName>`（`config-<uuid>` 默认为此类）
    - `scope == "device"` → `device:<deviceId>:<secretName>`
  - `llm_config` 族：
    - `llm:provider:<providerId>`
- **拉取过滤规则**：
  - 解密与落地前先解析 `itemKey`：若前缀为 `device:<targetDeviceId>:` 且 `targetDeviceId != 本机 deviceId`，直接跳过不解密、不写入本机 `secrets/` 与 `secrets-meta.json`，确保 A 设备专属密钥绝不覆盖或污染 B 设备。

## 3. 与 `neblink-server` 对齐的 HTTP 契约
- `GET /api/account/sync/dek` → `{ initialized, meta: { kdfSalt, kdfIterations, kekVersion, wrappedDekB64, dekNonceB64, updatedAt } | null }`
- `PUT /api/account/sync/dek` → `{ kdfSalt, kdfIterations, kekVersion, wrappedDekB64, dekNonceB64 }`
- `DELETE /api/account/sync/dek` → 忘密重设时原子清空云端 `meta` 与全部 `blobs`
- `GET /api/account/sync`（可选 `?since=&family=`，`ETag`/`If-None-Match` 304）→ `{ etag, serverTime, items: [{ family, itemKey, ciphertextB64, nonceB64, deleted, updatedAt, deviceId, idem, revision }] }`
- `PUT /api/account/sync` → `{ items: [...] }`（`family` 白名单：`llm_config` / `secrets` / `favorites` / `panel`；严禁发送 `kek` / `masterPassword` / `plaintext`）

## 4. 冲突策略与自动触发
- **LWW 合并**：`updatedAt`（大者胜）→ `deviceId`（字典序大者胜）→ `idem`；落败版本保留进 `history`（最多 8 版）。
- **本地控制路由（`/api/account/e2ee/*`）**：
  - `GET /api/account/e2ee/status`
  - `POST /api/account/e2ee/enable`
  - `POST /api/account/e2ee/unlock`
  - `POST /api/account/e2ee/lock`
  - `POST /api/account/e2ee/sync`
  - `POST /api/account/e2ee/disable`
  - `POST /api/account/e2ee/reset`
- **自动挂钩**：`ConfigService.updateConfig`、`ConfigCredentialStore.mint`、`SecretsStore` 写/删/改元数据在已开启且已解锁时异步触发增量推送；拉取落地期间通过重入抑制标记避免回声推送。
