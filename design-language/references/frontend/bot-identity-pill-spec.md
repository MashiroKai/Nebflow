---
type: spec
status: active
---

# Bot 身份展示单点标准（头像 + 名字胶囊）

> 生效批次：`feat-bot-identity-pill-standard-20261210`
> 组件真源：`src/main/resources/web/js/components/botIdentityPill.js` + `src/main/resources/web/css/botMode.css`（`.bot-identity-pill`）
> 自动化门禁：`node scripts/check-bot-identity-pill.mjs`（`npm run check:bot-identity-pill`，已接入 `npm run check:static` 与 `npm run check:frontend`）

## 1. 核心铁律

1. **按 `botId` 实时引用（禁止历史快照）**：
   - 前端所有展示 Bot 名称、Bot 头像或归属 Bot 标签的位置（项目面板 `projectTab.js`、后台智能体面板 `bgAgents.js`、文档词条卡 `documentTermCard.js`、`#` 提及补全 `mentionComplete.js`、交接/选择卡 `handoffCards.js`、会话列表与群聊发送者 `messages.js` 等），**必须通过 `botId` 从统一 Bot store（`botMode.js` `cachedBots`）实时解析最新 `name` 与 `avatarUrl` / `avatar`**。
   - **严禁**把后端接口附带的 `botNames` 历史快照当做主显示源（`botNames` 仅可在 store 尚未完成加载且无 `botIds` 时作冷启动兜底）。
2. **统一「头像 + 名字胶囊」单点组件**：
   - 所有行内/卡片内 Bot 身份胶囊统一调用 `src/main/resources/web/js/components/botIdentityPill.js` 导出的：
     - `createBotIdentityPill(opts)`（DOM 构造）
     - `botIdentityPillHtml(opts)` + `hydrateBotIdentityPills(root)`（模板字符串构造 + 挂载）
     - `resolveBotIdentity(botId, fallback)` / `resolveBotDisplayName(botId, fallbackName)` / `renderBotAvatar(botIdOrObj, size, fallback)`
   - **严禁**在业务模块中私自拼装 `.project-bot-badge`、`<img class="bg-task-bot-av">`、`<span class="bg-task-bot-dot">` 或复制 `renderLeafBotAvatar` 等第二套像素 SVG 渲染器。
3. **全局零刷新联动**：
   - 统一组件自动订阅 `EVENTS.BOT_CACHE_UPDATED`、`EVENTS.BOT_LIST_CHANGED`、`EVENTS.BOT_DELETED`（及 WebSocket `botUpdated` 广播），任意 Bot 改名、换头像或列表更新时，页面上所有已挂载的 `[data-bot-identity-pill="1"]` 胶囊**无需刷新页面即同步更新**。
   - `botMode.js` 的 `syncUpdatedBotCache` 与 `syncBotModelInCache` 必须同时触发 `BOT_LIST_CHANGED` 与 `BOT_CACHE_UPDATED`，`botOnboardingCard.js` 保存后必须调用 `syncUpdatedBotCache`。

## 2. 自动化检查边界

`scripts/check-bot-identity-pill.mjs` 静态扫描 `src/main/resources/web/js/`，对以下违规模式直接阻断（exit 1）：
- 在 `botIdentityPill.js` 之外手写 `project-bot-badge`、`bg-task-bot-av` 或 `bg-task-bot-dot`；
- 在业务模块中复制 `renderLeafBotAvatar` 等私有 Bot 像素头像渲染器；
- 在 `projectTab.js`、`documentTermCard.js`、`mentionComplete.js` 中绕过 `botIdentityPill.js` 直接把 `botNames` 作为主渲染源。
