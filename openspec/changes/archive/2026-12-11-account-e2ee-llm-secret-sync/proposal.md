# 提案：LLM 配置与密钥账号级端到端加密同步（M1）

## 背景与目标
当前 `stand` 已具备账号级本地隔离目录（`RootLadder`）、纯 JDK `PBKDF2WithHmacSHA256 + AES-256-GCM` 原语（`SecretsCrypto`）、本地 `AccountSyncStore` 与 `SecretsStore` / `ConfigCredentialStore`，但配置与密钥仍停留在单机本地目录。本变更实现 M1 端到端加密（E2EE）账号同步闭环，使 `llm.providers` 与 `secrets/` 凭据库可在多设备间安全跟随账号同步，同时对不同设备的专属密钥提供严格的作用域隔离。

## 核心拍板口径
1. **零知识恢复机制**：采用**独立同步主密码（无恢复码）**。主密码与登录密码解耦，由用户单独设置；客户端使用 `PBKDF2WithHmacSHA256`（≥ 600,000 次迭代）派生 `KEK` 包裹/解包随机 256-bit `DEK`。主密码、`KEK` 与明文 `DEK` 仅驻留内存，永不上行、永不落明文磁盘。忘记主密码时仅提供显式二次确认的「清空云端密文并重设主密码」。
2. **同步范围**：
   - `llm.providers`（模型列表、`baseUrl`、协议、启用状态等结构，family = `llm_config`）；
   - 全部 `secrets/` 凭据库（含 `config-<uuid>` 与具名密钥、`secrets-meta.json` 元数据，family = `secrets`）。
3. **密钥设备标识与作用域隔离**：
   - 每条密钥元数据新增 `scope: "account" | "device"` 与 `deviceId: Option[String]`、`deviceName: Option[String]`。
   - `config-<uuid>`（LLM Provider API Key）默认 `scope = "account"`（跨设备通用），可按需标记为设备专属。
   - 具名密钥（`secrets/<name>`）支持选择「账户通用（跨设备同步）」或「仅当前设备（带 `deviceId`/`deviceName` 标识）」。
   - 同步键按作用域严格隔离（`account:<key>` vs `device:<deviceId>:<key>`）；拉取同步时仅落地 `scope == "account"` 与 `deviceId == 本机 deviceId` 的条目，绝不将 A 设备的专属密钥覆盖到 B 设备。
4. **冲突策略**：沿用 `AccountSyncStore` LWW（`updatedAt` → `deviceId` → `idem`）自动收敛，落败版本保留进 `history`（最多 8 版）。
5. **向后兼容**：未开启同步的设备保持既有本机明文 ACL 行为零变化；旧版 `secrets-meta.json` 缺省视为 `scope = "account"`。
