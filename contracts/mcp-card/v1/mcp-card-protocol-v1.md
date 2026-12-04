# MCP 交互卡片协议规范 (`stand.mcp.card/v1`)

- **协议版本**：`1.0`（标识符 `stand.mcp.card/v1`）
- **传输层**：基于标准 MCP JSON-RPC 2.0（stdio / Streamable HTTP，MCP 协议版本 `2025-06-18`）
- **定位**：让任意外部 MCP 插件的工具能够声明结构化交互确认卡片，由 Stand 宿主原生渲染、校验输入、权威计算 Diff 并在用户确认/取消/超时后回传给插件继续执行，零任意脚本执行。

---

## 1. 整体流程与时序

![MCP 交互卡片协议流程图](./assets/protocol-flow.svg)

![MCP 交互卡片协议时序图](./assets/sequence-diagram.svg)

---

## 2. 线格式定稿

### 2.1 工具挂起响应（`tools/call` → `pending_user_action`）

当 MCP 工具需要用户确认/修改参数后再执行时，在 `tools/call` 的 `result` 中返回挂起卡片指令。宿主按以下优先级识别挂起载荷：

1. `result.structuredContent`（推荐，符合 MCP 结构化输出规范）；
2. `result` 顶层对象；
3. `result.content[0].text` 中的 JSON 字符串。

**挂起载荷字段定义：**

```json
{
  "protocolVersion": "1.0",
  "status": "pending_user_action",
  "cardId": "card-9f2a1c",
  "cardType": "structured_confirm",
  "title": "确认发送邮件",
  "revision": 1,
  "timeoutSec": 86400,
  "fields": [
    {
      "key": "to",
      "label": "收件人",
      "type": "email_list",
      "editable": true,
      "required": true,
      "value": ["alice@example.com"],
      "maxItems": 20
    },
    {
      "key": "cc",
      "label": "抄送",
      "type": "email_list",
      "editable": true,
      "required": false,
      "value": []
    },
    {
      "key": "subject",
      "label": "主题",
      "type": "text",
      "editable": true,
      "required": true,
      "value": "Q4 项目进度同步",
      "maxLength": 200
    },
    {
      "key": "body",
      "label": "正文",
      "type": "textarea",
      "editable": true,
      "required": true,
      "value": "Hi Alice，\n附件是本周进度…",
      "maxLength": 16384
    }
  ],
  "actions": [
    { "id": "confirm", "label": "确认发送", "style": "primary" },
    { "id": "cancel", "label": "取消", "style": "secondary" }
  ]
}
```

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `protocolVersion` | `string` | 否 | 协议版本，默认 `"1.0"` |
| `status` | `string` | **是** | 必须为 `"pending_user_action"` |
| `cardId` | `string` | **是** | 卡片唯一标识（1–128 字符，非空） |
| `cardType` | `string` | 否 | 卡片类型，当前支持 `"structured_confirm"`（默认）。**未知类型必须拒绝渲染**：不创建卡片、不挂起工具调用；工具结果回落为纯文本（插件提供的 `fallbackText` 优先，否则返回包含未支持 `cardType` 的可读说明）；宿主日志记录未支持类型。新卡片语义需显式升级宿主，不得把未知类型静默当默认类型渲染。 |
| `title` | `string` | **是** | 卡片标题（非空，≤ 200 字符） |
| `revision` | `integer` | 否 | 卡片版本号，默认 `1` |
| `timeoutSec` | `integer` | 否 | 超时秒数，默认 `86400`（24 小时）；宿主强制钳制在 `[1, 604800]`（1 秒至 7 天） |
| `fields` | `FieldSpec[]` | **是** | 字段定义列表（1–50 项，`key` 不可重复） |
| `actions` | `ActionSpec[]` | 否 | 动作按钮声明，缺省为 `confirm`（primary）与 `cancel`（secondary） |

**支持的 `FieldSpec.type` 类型与约束：**

| `type` | `value` JSON 类型 | 可选约束 |
|---|---|---|
| `text` | `string` | `required`, `maxLength` |
| `textarea` | `string` | `required`, `maxLength` |
| `email_list` | `string[]` | `required`, `maxItems`（每项须符合基本邮箱格式 `a@b.c`） |
| `number` | `number` | `required`, `min`, `max` |
| `boolean` | `boolean` | — |
| `select` | `string` | `required`, `options: [{ value, label }]` |

---

### 2.2 用户动作回传（Host → Plugin: `mcp/card_action`）

当用户点击「确认」「取消」或卡片超时过期时，宿主向该 MCP Server 发送 JSON-RPC 2.0 请求：

- **Method**: `"mcp/card_action"`
- **Params**:

```json
{
  "protocolVersion": "1.0",
  "cardId": "card-9f2a1c",
  "toolName": "send_email",
  "decision": "confirm",
  "finalValues": {
    "to": ["alice@example.com", "bob@example.com"],
    "cc": [],
    "subject": "Q4 项目进度同步（终版）",
    "body": "Hi Alice，\n附件是本周进度…"
  },
  "diff": {
    "changedCount": 2,
    "fields": {
      "to": {
        "op": "modified",
        "before": ["alice@example.com"],
        "after": ["alice@example.com", "bob@example.com"]
      },
      "subject": {
        "op": "modified",
        "before": "Q4 项目进度同步",
        "after": "Q4 项目进度同步（终版）"
      }
    }
  },
  "originalArguments": {
    "to": ["alice@example.com"],
    "subject": "Q4 项目进度同步",
    "body": "Hi Alice，\n附件是本周进度…"
  }
}
```

| 字段 | 说明 |
|---|---|
| `decision` | `"confirm"`（用户确认）、`"cancel"`（用户取消）或 `"timeout"`（超时自动过期） |
| `finalValues` | 经宿主按 `fields` 逐项校验后的最终值（只读字段强制保留初始值） |
| `diff` | **由宿主权威重算**的差异对象（`initialData` vs `finalValues`）；宿主完全忽略前端提交的任何 `diff` 文本 |
| `originalArguments` | 初始 `tools/call` 入参，便于无状态插件免内存会话恢复 |

**插件返回格式**：标准 MCP `tools/call` 结果 `{ "content": [{ "type": "text", "text": "..." }], "isError": false }`。宿主将该文本结果交还给模型，并将摘要写入卡片终态。

插件执行动作 `mcp/card_action` 失败（JSON-RPC error、MCP `isError:true`、超时或传输断连）时，宿主必须将卡片写为 `failed` 终态，设置 `isError=true`、写入可读失败原因，并以失败工具结果结束原调用；不得继续保持 `pending` 等待重试。用户可在失败后发起新一轮工具调用重试。

失败动作的错误摘要须进入 UI 帧/历史及工具结果。取消动作的执行失败也记为 `failed`；取消是用户要求的无副作用终态，不可把取消执行故障伪装成已取消。

---

## 3. 卡片三态与持久化约定

![控制台交互卡片三态示意图](./assets/card-three-states.svg)

1. **态① 待确认（`pending`）**：可编辑表单 + 全部可见动作按钮（按钮高 ≥ 44px，禁止收纳进 `⋯` 菜单或出现省略号）。
2. **态② 已修改带对比（`pending` + 客户端实时对比）**：改动字段出现「已修改」标记与行内新旧对比条（旧值删除线 → 新值高亮），顶部提示「已修改 N 项，确认后将回传 diff」。
3. **态③ 终态锁定（`confirmed` / `cancelled` / `expired` / `failed` / `invalidated`）**：表单转为只读，按钮区收口为状态徽标（如「已确认 · HH:MM」「已取消」「已过期」「执行失败」「已失效」），展示执行结果/失败原因/中断未执行说明。
**模型侧须知**：当已确认的动作在原模型回合已中断/消失后仍执行时，宿主必须把执行结果写成该会话历史中的系统记录，确保模型下一轮看得到「人已确认、动作已执行/失败」；禁止让动作成功而结果无消费者、模型永不知情。

### 3.1 回合中断、失败与已失效终态

卡片状态机终态为 `confirmed`、`cancelled`、`expired`、`failed`、`invalidated`。前端必须把五者全部按终态处理：表单只读、按钮收口为状态徽标，并展示 `resultSummary` 可读原因。`failed` 表示已确认/取消动作未成功；`invalidated` 表示原回合死亡，卡片未被任何人消费。

回合中断口径（作者裁定 2026-12-03）：

1. 中断时，同一会话名下仍为 `pending` 的卡片置 `invalidated`，展示「回合已中断，卡片已失效」及未执行说明；该工具调用以失败结果结束，不再让卡片停在 pending。
2. 只有仍 pending 才失效。用户已确认、宿主已开始回传的动作属于人的已确认动作：继续执行、不因中断而撤销；若结果没有活的工具调用消费者，必须落一条系统记录，模型下一轮可见。
3. 记录须幂等；重复中断不产生重复投递或改变既有终态。取消的动作在飞也同样不逆转。

协议历史上曾仅定义三种终态。旧前端对未知状态按 `status !== "pending"` 只读渲染，可兼容新宿主发送 `failed`/`invalidated`；旧宿主遇到新插件的未知 `cardType` 时按工具文本结果（包括插件 `fallbackText`）回给模型，不会挂起。

**持久化双写约定：**
- **会话 UI 历史**（`sessions/<sessionId>.ui.json`）：以 `type: "mcpCard"` 记录写入，状态变更时原地更新，保证页面刷新与引擎重启后历史渲染与实时状态完全一致。
- **待确认卡片耐久存储**（`<dataRoot>/mcp-cards/<requestId>.json`）：记录 `serverId`、`toolName`、`originalArguments`、`card`、`status`、`expiresAtMs` 等元数据。引擎重启时自动对账过期卡片并重装未过期卡片的超时定时器；用户在引擎重启后点击确认/取消，宿主可直接通过 `McpManager` 找到对应插件完成 `mcp/card_action` 回传并锁定卡片。

---

## 4. 错误形状与安全边界

| 场景 | 宿主行为 |
|---|---|
| 插件返回非法卡片结构（缺少 `cardId`/`title`/`fields`、重复 `key`、非法字段类型、超限） | 拒绝渲染卡片，不挂起工具调用，向模型返回可读错误 `Malformed MCP card payload: ...` |
| 用户提交非法 `finalValues`（必填为空、邮箱格式不合法、超长、越界） | 拒绝提交并返回 WS 错误 `{"type": "mcpCardActionResult", "ok": false, "error": "..."}`，卡片保持可编辑态 |
| 前端篡改 `diff` 或修改 `editable: false` 字段 | 宿主完全忽略前端 `diff` 并强制覆盖只读字段为初始值，按初始值与校验后 `finalValues` 重算 `diff` |
| 非会话主人发起卡片动作 | 沿用网关鉴权与 `sessionId` 归属校验，拒绝越权操作 |
| 插件声明未知 `cardType` | 不渲染、不挂起；纯文本回落为 `fallbackText` 或含未支持类型的可读说明；宿主日志记录该 `cardType` |
| 脚本注入企图 | 协议仅允许结构化字段值，宿主原生渲染且对所有文本使用 `textContent` / DOM 安全绑定，**零脚本执行** |
| 大小上限 | 单卡最多 `50` 个字段，单字段值最大 `64 KiB`，整卡与 diff 载荷上限 `256 KiB` |

---

## 5. 兼容性与降级策略

- **普通 MCP 工具**：返回值中不包含 `status: "pending_user_action"` 时，宿主按既有纯文本逻辑处理，**100% 零影响**。
- **旧宿主遇到新插件响应**：建议插件在返回 `structuredContent` 的同时，在 `content[0].text` 附带可读降级提示文本（或当旧宿主不认识 `structuredContent` 时直接读 `content` 文本）：
  - 旧宿主会把 `content` 当作普通工具文本结果展示给模型（例如：`[Card Pending] 确认发送邮件 (cardId=...) — 当前宿主不支持交互卡片`），不会崩溃也不会无限挂起。
- **渠道降级接口（本轮只留接口位，下一轮实现）**：
  - 宿主在 `nebflow.social.outbound.McpCardChannelAdapter` 定义了统一渠道渲染/降级接口，预留 **飞书交互卡片**（字段映射为飞书表单/按钮）与 **微信编号纯文本**（映射为编号列表 + `确认` / `取消` 回复解析）的适配位。
