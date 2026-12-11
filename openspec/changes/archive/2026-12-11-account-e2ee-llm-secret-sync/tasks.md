# 任务清单：LLM 配置与密钥 E2EE 账号同步（M1）

## 1. OpenSpec 规范落盘
- [x] `openspec/changes/account-e2ee-llm-secret-sync/proposal.md`
- [x] `openspec/changes/account-e2ee-llm-secret-sync/design.md`
- [x] `openspec/changes/account-e2ee-llm-secret-sync/tasks.md`

## 2. 后端实现（Scala）
- [x] 新增 `E2eeEnvelopeCrypto`（PBKDF2WithHmacSHA256 ≥ 600k + AES-256-GCM DEK 包裹/解包与条目加解密）
- [x] 扩展 `SecretsCatalog` / `SecretsStore` / `SecretsRoutes` / `SecretsCommand` 支持 `scope`（`account` | `device`）与 `deviceId` / `deviceName`
- [x] 扩展 `AccountSyncStore.Families` 纳入 `llm_config`
- [x] 扩展 `NeblinkClient` 新增云端 DEK 与盲密文 `GET/PUT/DELETE` 调用（`CloudSyncTransport`）
- [x] 新增 `AccountCloudSyncService` + `/api/account/e2ee/*` 控制路由
- [x] 挂钩 `ConfigService.updateConfig`、`ConfigCredentialStore.mint`、`SecretsStore` 写入/删除/改元数据自动推送

## 3. 前端实现（Web UI）
- [x] `providerPanel.js` 新增「API Key 与配置账号同步」区块（未开启 / 未解锁 / 已解锁 / 忘密清空重设）
- [x] `secretsPanel.js` 支持选择与展示密钥设备作用域徽章（账户通用 vs 当前设备名）

## 4. 三级验证
- [x] Scala：`sbt "Test / compile"`（`-Werror`）+ E2EE 加解密、主密码解锁/忘密重置、LLM+Secrets 双向同步、跨设备作用域隔离、LWW 冲突合并单测全绿
- [x] 前端：`npm run build` + `npm run lint:tools` + Playwright 双端（1440×900 亮/暗 + 390×844 亮）截图验证
- [x] Worktree 审计：`python3 -B scripts/stand-wt.py audit feat-account-e2ee-sync-m1-20261210 && npm run check:wt`
