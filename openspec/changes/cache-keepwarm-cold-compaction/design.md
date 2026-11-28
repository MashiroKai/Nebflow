---
type: design
status: draft
summary: 面向 Stand 主会话、持久 Bot 及等待态 Kernel 与 Dispatcher 的上下文缓存保温及冷态小模型预压缩架构设计。给出分 Provider 盈亏平衡公式、无副作用保活机制、复用 FastMicroCompact 与 SmallLlmModel 的三级冷态降级链路及分阶段验收方案。
---

# 上下文缓存保温与冷态小 LLM 压缩机制架构设计

> **核心结论**：并非所有缓存都值得主动保温，但也不能对同一厂商一刀切。结合 2026-11-28 核价口径下的真实费率与滑窗续租语义：**Anthropic 5 分钟缓存（写 1.25×、读 0.025×–0.10×）在等待活跃子任务时可盈利续租 7–25 次（约 36–117 分钟），超窗且预计等待 $\le 1\text{h}$ 时可切换 1h 缓存写（2.0×）**；**OpenAI 仅 50% 折扣旧款（如 GPT-4o，$k_{\max}=0$）禁止保活，而 75%（GPT-4.1/o3，$k_{\max}=1$）、90%（GPT-5.4/GPT-6-sol，$k_{\max}=5$）及 95%（GPT-6.1-sol，$k_{\max}=11$）折扣模型在大上下文等待时可盈利保活 9–54 分钟**；**Google Gemini 区分无保活价值的高不确定性 Implicit 缓存与按 `$/MTok/hour` 计费的 Explicit `cachedContent` 存储模型**；**DeepSeek（命中低至 0.02×–0.033×、多小时至数天磁盘 LRU TTL）无需主动保活**；**通义千问 Qwen 显式缓存（1.25× 写、0.10× 读、5m 滑窗）与 Anthropic 同构可保活 7 次**。当缓存确认变冷时，通过 **L0 零成本微压缩（复用 `FastMicroCompact`）→ L1 小模型预压缩（复用 `SmallLlmModel`）→ L2 热态主模型内联压缩（保留 `startDirectCompaction`）** 三级分流；真实算账表明 L1 必须搭配足够廉价的小模型（如 `GPT-6-luna` / `GPT-4o-mini` / `DeepSeek-V4.1-Flash`），若小模型单价接近主模型（如 `Gemini 3.8 Flash` 压缩 `Gemini 4 Hydrogen`）会触发经济门自动跳过，避免负优化。

**关键代码依据与现状限制**：
- 现有 `CacheWarming`（`src/main/scala/nebflow/agent/CacheWarming.scala:41-246`）仅处于 **shadow 模式**（无调度器、无发送器），且其 `warmCostUsd`（`:175-182`）误将保活输入按 `cacheWritePerMTok` 计费，对 Anthropic 高估了约 $12.5\times$。
- `ModelRegistry`（`src/main/scala/nebflow/llm/ModelRegistry.scala:26-136`）与 `UsageRecordStore`（`src/main/scala/nebflow/core/UsageRecordStore.scala:30-82,290`）尚无按模型配置的 `$/1M tokens` 单价表与 Provider 缓存生存时间（TTL）表；未知价格/TTL 时必须保持 shadow，禁止盲目发送保活请求。
- `OpenAiAdapter`（`src/main/scala/nebflow/llm/providers/OpenAiAdapter.scala:489-505,592,723-733`）已解析 `cached_tokens`，但尚未发送 `prompt_cache_key` 提升路由粘性；Gemini 原生 `cachedContent` 显式缓存尚未接入 `ProviderRegistry`（`src/main/scala/nebflow/llm/registry.scala:82-121`）。

---

## 1. 总体架构与覆盖对象

**本架构将「热态键值（KV）缓存续租」与「冷态小 LLM 预压缩」统一进同一套会话生命周期治理面，仅对等待可预测回报的执行体按收益门保活，其余静默统一走冷态降级。**

```mermaid
flowchart TB
    subgraph Sessions["覆盖对象与唤醒入口"]
        Root["Nebula Root 主会话<br/>(AgentIdle / UserInput)"]
        Bot["持久 Bot 与定时会话<br/>(SocialChannels / ScheduledTaskActor)"]
        Kernel["等待态 Kernel<br/>(BackoffSupervisor / BgInboxBackstop)"]
        Disp["等待态 Dispatcher<br/>(ProjectActor dispatcher-uuid8)"]
    end

    subgraph KeepWarm["热态保活决策面 (KeepWarmScheduler)"]
        Gate["角色x状态硬闸<br/>(CacheWarming.hardGate)"]
        Econ["经济学收益门<br/>(TTL / P_in / P_read / P_write)"]
        Timer["进程内易失定时器<br/>(到达即取消 / 重启清零)"]
        WarmTx["无副作用 WarmupTransport<br/>(GatedAdapter 低优先级槽)"]
    end

    subgraph ColdPath["冷态降级与压缩管线 (唤醒前预处理)"]
        L0["L0: FastMicroCompact<br/>(零 LLM 剥离旧 tool_result)"]
        L1["L1: ColdPreCompact<br/>(SmallLlmModel 结构化摘要)"]
        L2["L2: startDirectCompaction<br/>(热态触限走主模型内联压缩)"]
    end

    MainLLM["主大模型业务推理<br/>(AnthropicAdapter / OpenAiAdapter)"]

    Root & Bot & Kernel & Disp -->|"进入等待/空闲态"| Gate
    Gate -->|"WaitingChildReturn / LongWait / KeepWarmBot"| Econ
    Econ -->|"正期望且未达 k_max"| Timer
    Timer -->|"到期且未被业务事件取消"| WarmTx
    WarmTx -->|"仅续租 KV, 不写历史/UI"| MainLLM

    Root & Bot & Kernel & Disp -->|"UserInput / ExternalEvent / MailboxArrived"| Cancel["立即取消定时器"]
    Cancel --> CheckHot{"缓存是否仍热?<br/>(idleMs < tau_eff)"}
    CheckHot -->|"热态未触限"| MainLLM
    CheckHot -->|"热态触及 compactThreshold"| L2 --> MainLLM
    CheckHot -->|"已变冷"| L0
    L0 -->|"仍超冷态阈值且划算"| L1 --> MainLLM
    L0 -->|"已足够紧凑"| MainLLM
```

### 1.1 覆盖对象与触发策略矩阵

> **本机实配渠道与模型基线（2026-11-28 只读核对 `stand.json` 与 `agents/*/agent.json`，不含任何密钥）**：
> - **Nebula 主会话**（及 `llm.fallback`）：`IricalGemini/gemini-4-neon`（`openai` 协议中转通道 `IricalGemini`）。
> - **等待态 Kernel / Dispatcher / Node / Subagent**：`IricalGemini/gemini-4-hydrogen`。
> - **通用小 LLM（`small-llm` 槽）**：`IricalGpt/gpt-6-luna`（`openai` 协议中转通道 `IricalGpt`）。
> - **其他已配通道**：`IricalClaude`（`anthropic`：`claude-sonnet-5-5`、`claude-haiku-5-5`）、`Irical`（`openai`：`DeepSeek-V4.1-Flash-1017`）、`zhipu` / `Zai` / `UTSC`（`glm-5.3-flash`、`glm-5.4`）。
> - **中转/自定义渠道定价口径**：`Irical*`、`UTSC`、`zhipu`、`Zai` 等中转或自定义渠道可能存在与官方直连不同的折率或币种换算，**必须以 `ModelPricing` 配置单价或实账校准值作为参数化输入**；未配置时一律保持 `WarmShadow`。

| 覆盖对象 | 代码锚点 | 等待/静默典型场景 | 保活资格与默认策略 | 冷态唤醒处理 |
|---|---|---|---|---|
| **Nebula Root 主会话** | `AgentIdle.scala:168-1392` | 用户阅读/思考（`IdleUser`）；或主会话挂起等待后台任务/Delegate | **纯空闲禁止自动花钱保活**（`idle-main-default-zero`）；仅当挂起等待可预测回报的活跃后台任务且通过收益门时允许保活 | 用户长时间后回归或任务超时唤醒时，先走 L0 `FastMicroCompact` + L1 `SmallLlmModel` 预压缩 |
| **持久 Bot（渠道/定时）** | `SocialChannels.scala:646-674`、`FeishuBridgePlugin.scala:29,79-80`、`WeixinIlinkBridgePlugin.scala:470`、`ScheduledTaskActor.scala:257-293,479-502` | Feishu / Weixin iLink 常驻会话；`ScheduledTaskActor` 周期性唤醒 | 渠道长静默默认 **不保活**（夜间/数小时静默不划算）；**高频定时任务**（如间隔 $\Delta t \in (5\text{m}, 30\text{m})$ 且上下文 $T \ge T_{\min}$）可按配置开启显式保活 | 每次长静默后由渠道消息或 `scheduled-task` `ExternalEvent` 唤醒前，强制检查冷态并触发 L0+L1 预压缩 |
| **等待态 Kernel** | `BackoffSupervisor.scala:1084-1199`、`AgentIdle.scala:64-74,792-804`、`BgInboxBackstop.scala:22-52` | 父节点/Delegate 等待 `background-task` 或子节点 `AgentEvent.Completed`/`Failed` 返回 | **核心高价值保活对象**：状态为 `WaitingChildReturn` / `LongWaitExpectedResume`，结合子节点预计剩余耗时 $\Delta t$ 过收益门 | 若子节点耗时超出 $\Delta t_{\max}$ 导致保活停止，在 `ExternalEvent` 注入 `AgentIdle` 执行推理前先执行 L0+L1 预压缩 |
| **等待态 Dispatcher** | `ProjectActor.scala:1184-1185,1699-1843`、`Defaults.scala:732-733,794-798` | `dispatcher-<uuid8>` 派发链后等待节点完成（`DispatcherIdleWindowMs = 4h` / `task-terminal` 锚点） | **核心高价值保活对象**：仅当任务未终态、存在运行中节点且未触发 `sweepTaskTerminalDispatchers` 时，基于关键路径估算 $\Delta t$ 并过收益门 | 节点汇报密集汇聚或长耗时节点返回时若已变冷，先 L0+L1 压缩上下文再做链式调度决策 |

---

## 2. 经济性量化模型（结合真实路由与计费结构）

**保活仅在预期冷读惩罚高于安全余量后的累计保活成本且价格与 TTL 已知时发送。**

### 2.1 代码现状与计费校准

1. **双协议路由现状**：`ProviderRegistry.createAdapter`（`src/main/scala/nebflow/llm/registry.scala:82-121`）仅按 `LlmProtocol.OpenAI` 与 `LlmProtocol.Anthropic` 分发到 `OpenAiAdapter` 和 `AnthropicAdapter`，无独立 Gemini/DeepSeek/Qwen 适配器分支；不同供应商的物理缓存语义通过 `ProviderConfig` / `ModelPricing` 注入策略层。
2. **缓存观测字段现状**：
   - `AnthropicAdapter`（`AnthropicAdapter.scala:244-379,884-895,1031-1165`）在 `tools`、`system`、`messages.last` 注入 `{"type": "ephemeral"}` 断点，并通过 `appendRequestContext`（`:323-332,699`）把每次变化的内容后置在断点之后；解析 `cache_read_input_tokens` 与 `cache_creation_input_tokens`。
   - `OpenAiAdapter`（`OpenAiAdapter.scala:489-505,592,723-733`）开启 `stream_options.include_usage` 并解析 `prompt_tokens_details.cached_tokens`（`cacheWriteTokens = None`），但**尚未发送 `prompt_cache_key`**，多副本路由下命中稳定性受限。
   - `UsageRecordStore`（`UsageRecordStore.scala:74-82,290`）当前仅计算粗略的 `costEquivalent = (totalInput - totalCacheRead) + (totalCacheRead * 0.1).toLong`，未区分各模型实际费率与写入溢价。
3. **对现有 `CacheWarming.warmCostUsd` 的关键修正**：
   `CacheWarming.scala:175-182` 原公式将保活输入按 `cacheWritePerMTok` 计费。但在**未过期窗口内提前续租**时，前缀命中现有缓存，实际按 **`cacheReadPerMTok`** 计费，仅极短的保活追加探针 $\Delta_{\text{ping}}$ 按 `inputPerMTok` 计费。只有首次建缓存或已过期后的冷重建才支付 `cacheWritePerMTok`。

### 2.2 主流 Provider Prompt Cache 机制与真实费率对照表（2026-11-28 核价口径）

> **核价口径与参数化原则**：
> - **DeepSeek** 与 **通义千问 Qwen（DashScope）** 单价于 `2026-11-28` 直接核自官方定价页；**Anthropic / OpenAI / Google Gemini** 官方定价页在当前网络环境下分别受地区限制或连接超时，采用 `2026-06` 至 `2026-11` 期间已核对官方页的公开追踪口径，标注核价日期。
> - **中转 / 自定义渠道**：如本机配置的 `Irical*`、`UTSC`、`zhipu`、`Zai` 等通道，实际折率与币种以渠道配置或实账为准，**全部通过 `ModelPricing` 参数化注入，禁止硬编码**；**任何未知价格或未知 TTL 的模型，策略引擎一律降级为 `WarmShadow`，绝不盲目发送保活请求**。

| Provider / 代表型号 | 缓存触发与 TTL ($\tau$) | Base Input ($P_{\text{in}}$) | Cache Write ($P_{\text{write}}$) | Cache Read ($P_{\text{read}}$) | Output ($P_{\text{out}}$) | 主动保活经济性结论 |
|---|---|---|---|---|---|---|
| **Anthropic Claude**<br/>`Opus 5.5` (2026-10) | 显式 `ephemeral`<br/>**5m 滑窗** / **1h 扩展** | `$4.00` | `$5.00` (5m, 1.25×)<br/>`$8.00` (1h, 2.0×) | `$0.20` (**0.05×**) | `$20.00` | **极适合保活**：5m 滑窗 $k_{\max}=14$（~67.5m） |
| `Sonnet 4.6` / `Sonnet 5` (2026-06/10) | 显式 `ephemeral`<br/>**5m 滑窗** / **1h 扩展** | `$3.00` / `$2.00` | `$3.75` / `$2.50` (1.25×)<br/>`$6.00` / `$4.00` (2.0×) | `$0.30` / `$0.20` (**0.10×**) | `$15.00` / `$10.00` | **适合保活**：5m 滑窗 $k_{\max}=7$（~36m）；超 36m 且 $\le 1\text{h}$ 用 1h 写 |
| `Haiku 4.5` (2026-10) | 显式 `ephemeral`<br/>**5m 滑窗** / **1h 扩展** | `$1.00` | `$1.25` (5m, 1.25×)<br/>`$2.00` (1h, 2.0×) | `$0.10` (**0.10×**) | `$5.00` | **适合保活**：同比例 $k_{\max}=7$（~36m），单次极低 |
| **OpenAI (50% 折扣旧款)**<br/>`GPT-4o` / `GPT-4o-mini` | 自动前缀匹配<br/>**5–10m** 非活跃期 | `$2.50` / `$0.15` | `$2.50` / `$0.15` (1.0×) | `$1.25` / `$0.075` (**0.50×**) | `$10.00` / `$0.60` | **禁止保活 ($k_{\max}=0$)**：$T_{\min}=+\infty$，直接走冷态压缩 |
| **OpenAI (75% 折扣)**<br/>`GPT-4.1` / `o3` / `o4-mini` | 自动前缀匹配<br/>**5–10m**（配 `prompt_cache_key`） | `$2.00` / `$2.00` / `$1.10` | `1.0×` | `$0.50` / `$0.50` / `$0.275` (**0.25×**) | `$8.00` / `$8.00` / `$4.40` | **边际可保 1 次 ($k_{\max}=1$)**：仅覆盖 ~9m 短等待 |
| **OpenAI (90%–95% 折扣)**<br/>`GPT-5.4` / `GPT-6-sol` / `GPT-6.1-sol` / `GPT-6-luna` | 自动前缀匹配（5–10m）；GPT-5.6+ Responses API 支持 30m(1.25×)/12h(2.5×) 显式断点 | `$2.50` / `$2.00` / `$2.00` / `$0.10` | `1.0×`（自动） | `$0.25` / `$0.20` (0.10×)<br/>`$0.10` (**0.05×** for 6.1-sol)<br/>`$0.01` (0.10× for 6-luna) | `$15.00` / `$10.00` / `$10.00` / `$0.50` | **值得保活**：90% 档 $k_{\max}=5$（~27m）；95% 档 $k_{\max}=11$（~54m） |
| **Google Gemini**<br/>`Gemini 3.8 Flash` / `Gemini 4 Hydrogen` / `Gemini 4 Carbon` | Implicit 自动（TTL 短且不保证）；Explicit `cachedContent` 按存储小时计费 | `$0.75` / `$1.50` / `$2.00`(优惠至11-30, 后`$4.00`) | `1.0×` | `3.8 Flash`: `$0.075` (**0.10×**)<br/>存储费 `$0.50/MTok/h` | `$3.75` / `$7.50` / `$10.00`(`$20.00`) | Implicit **默认不保活**；Explicit 无需 ping，按存储盈亏小时 $H_{\max}$ 判定 |
| **DeepSeek** (2026-11-28 官方)<br/>`DeepSeek-V4.1-Flash` / `DeepSeek-V4-Pro` | 自动硬盘前缀缓存<br/>**数小时至数天** 最近最少使用（LRU） | 闲时 `$0.15` / `$0.66`<br/>忙时 `$0.30` / `$1.32` | `1.0×` | 闲时 `$0.003` / `$0.022`<br/>忙时 `$0.006` / `$0.044` (**0.02×–0.033×**) | 闲时 `$0.60` / `$1.98`<br/>忙时 `$1.20` / `$3.96` | **无需主动保活 ($k_{\max}=0$)**：长 TTL 天然保热 |
| **通义千问 Qwen** (2026-11-28 官方)<br/>`qwen4-max` / `qwen3.8-max` / `qwen3.8-flash` | 显式 `ephemeral`（**5m 滑窗**）<br/>隐式自动（TTL 不确定） | 新加坡（SG）: `$1.50` / `$2.00` / `$0.15`<br/>北京（BJ）: `$1.413` / `$1.65` / `$0.113` | 显式 `1.25×`<br/>隐式 `1.0×` | 显式 `0.10×`<br/>隐式 `0.20×` | 新加坡（SG）: `$4.50` / `$6.00` / `$0.47`<br/>北京（BJ）: `$4.24` / `$4.951` / `$0.382` | 显式缓存 **$k_{\max}=7$（~36m）**；隐式因 TTL 不确定默认不保活 |

### 2.3 显式盈亏平衡公式与分厂商边界推导

设会话可复用前缀长度为 $T$（tokens），预计下一次业务调用/回调延迟为 $\Delta t$（秒），Provider 缓存 TTL 为 $\tau$（秒），安全提前量 $\delta_{\text{guard}}$（秒，建议 $\max(30, 0.1\tau)$），有效续租周期 $\tau_{\text{eff}} = \tau - \delta_{\text{guard}}$。单价（$/1M tokens）分别为 $P_{\text{in}}$（未命中）、$P_{\text{read}}$（缓存读）、$P_{\text{write}}$（缓存写）、$P_{\text{out}}$（输出）。

1. **单次保活 ping 真实成本 $C_{\text{ping}}(T)$**：
   $$C_{\text{ping}}(T) = \frac{T}{10^6} \cdot P_{\text{read}} + \frac{\Delta_{\text{ping}}}{10^6} \cdot P_{\text{in}} + \frac{O_{\text{ping}}}{10^6} \cdot P_{\text{out}}$$
   其中 $\Delta_{\text{ping}}$ 为最小无害探针输入（约 10–20 tokens，计算取 15），$O_{\text{ping}}$ 为最小安全输出预算（兼容 `thinking` 预算与各厂商 `max_tokens` 下限，保守取 `64` 或能力声明下限）。

2. **不保活导致的单次冷态额外损失 $\Delta C_{\text{cold}}(T)$**：
   - 有写入溢价（如 Anthropic / Qwen 显式）：下次业务请求不仅失去 $P_{\text{read}}$ 折扣，还需重新支付 $P_{\text{write}}$：
     $$\Delta C_{\text{cold}}(T) = \frac{T}{10^6} \cdot (P_{\text{write}} - P_{\text{read}})$$
   - 无写入溢价（如 OpenAI 自动 / DeepSeek / Gemini Implicit / Qwen 隐式）：
     $$\Delta C_{\text{cold}}(T) = \frac{T}{10^6} \cdot (P_{\text{in}} - P_{\text{read}})$$

3. **预计等待 $\Delta t$ 所需的保活次数 $k(\Delta t)$**：
   $$k(\Delta t) = \left\lfloor \frac{\Delta t}{\tau_{\text{eff}}} \right\rfloor$$
   当 $\Delta t < \tau_{\text{eff}}$ 时，$k = 0$，无需保活，自然命中。

4. **盈亏平衡判据（含唤醒概率 $p_{\text{wake}} \in [0, 1]$ 与安全余量 $m = 0.5$）**：
   $$p_{\text{wake}} \cdot \Delta C_{\text{cold}}(T) > k(\Delta t) \cdot C_{\text{ping}}(T) \cdot (1 + m)$$

5. **两个核心工程边界（用于静态剪枝与预算封顶）**：
   - **最大划算保活次数 $k_{\max}$ 与最大划算等待时长 $\Delta t_{\max}$**：
     $$k_{\max} = \left\lfloor \frac{p_{\text{wake}} \cdot \Delta C_{\text{cold}}(T)}{C_{\text{ping}}(T) \cdot (1 + m)} \right\rfloor, \qquad \Delta t_{\max} = (k_{\max} + 1) \cdot \tau_{\text{eff}}$$
     一旦 `k >= k_max` 或预计等待 $\Delta t > \Delta t_{\max}$，**立即放弃保活让其自然变冷**，后续唤醒时转入冷态压缩链路。
   - **最小可保活上下文阈值 $T_{\min}$**（令 $k = 1$ 且 $T$ 项与固定输出项平衡）：
     $$T_{\min} = \frac{(1 + m) \cdot (\Delta_{\text{ping}} P_{\text{in}} + O_{\text{ping}} P_{\text{out}})}{p_{\text{wake}} (P_{\text{write}} - P_{\text{read}}) - (1 + m) P_{\text{read}}}$$
     当分母 $\le 0$（即 $r_{\text{read}} = \frac{P_{\text{read}}}{P_{\text{in}}} \ge \frac{p_{\text{wake}} \cdot P_{\text{write}}/P_{\text{in}}}{p_{\text{wake}} + 1 + m}$；对无写入溢价模型且 $p_{\text{wake}}=1, m=0.5$ 时为 $r_{\text{read}} \ge 0.40$，例如 OpenAI 50% 折扣模型 $r_{\text{read}}=0.50$）时，$T_{\min} = +\infty$，直接判为 **数学上永不划算保活**。

6. **Anthropic 5m 滑窗 ping vs 1h 缓存写 (`2.0×`) 决策边界**：
   若在进入长等待前已知预计等待时长 $\Delta t$，可选择「维持 5m 缓存 (`1.25×`) + $k$ 次 ping」或「预先切为 1h 缓存写 (`2.0×`) 免 ping 续租」：
   - 1h 写相对 5m 写的额外写入溢价为 $(2.0 - 1.25) P_{\text{in}} = 0.75 P_{\text{in}}$（$/1\text{M}$）。
   - 两者盈亏平衡点：$k_{\text{5m-vs-1h}} = \left\lfloor \frac{0.75 \cdot P_{\text{in}}}{P_{\text{read}}} \right\rfloor$。
   - **三段式决策阈值**（以 $\tau_{\text{eff}} = 270\text{s}$ 计）：
     - **$0.10\times$ 读取档（Sonnet 4.6 / Sonnet 5 / Opus 5 / Haiku 4.5）**：$k_{\text{5m-vs-1h}} = 7$（约 `36 min`）。$\Delta t \le 36\text{ min}$ 用 **5m 滑窗 ping**；$36\text{ min} < \Delta t \le 60\text{ min}$ 且可预判长等待时直接用 **1h 缓存写**（溢价 `0.75×` 低于冷重建惩罚 `1.15×`）；$\Delta t > 60\text{ min}$ **放弃保活**，转冷态预压缩。
     - **$0.05\times$ 读取档（Opus 5.5）**：$k_{\text{5m-vs-1h}} = 15$（约 `72 min` $> 60\text{ min}$），$k_{\max} = 14$（约 `67.5 min`）。全程优先 **5m 滑窗 ping**，超 `67.5 min` 放弃。
     - **$0.025\times$ 读取档（Fable 5.1）**：$k_{\text{5m-vs-1h}} = 30$（约 `139.5 min`），$k_{\max} = 25$（约 `117 min`）。全程优先 **5m 滑窗 ping**，超 `117 min` 放弃。

7. **Google Gemini Explicit `cachedContent` 存储费模型**：
   Gemini 显式缓存无需发送 ping，但按缓存体积与时长计收存储费 $P_{\text{store}}$（`$/MTok/hour`，如 `Gemini 3.8 Flash` 为 `$0.50/MTok/h`）。设持有时间为 $H$ 小时，盈亏平衡最大持有时长为：
   $$H_{\max} = \frac{p_{\text{wake}} \cdot (P_{\text{in}} - P_{\text{read}})}{P_{\text{store}} \cdot (1 + m)}$$
   以 `Gemini 3.8 Flash`（$P_{\text{in}}=0.75, P_{\text{read}}=0.075, P_{\text{store}}=0.50, m=0.5, p_{\text{wake}}=1.0$）为例：$H_{\max} = \frac{0.675}{0.50 \times 1.5} = 0.90\text{ 小时}$（约 `54 分钟`）；超出该时长即应释放显式缓存，唤醒时走冷态预压缩。

### 2.4 分档算例验证（基于 $T = 50{,}000$ tokens，$p_{\text{wake}} = 1.0$，$m = 0.5$，$\tau_{\text{eff}} = 270\text{s}$）

| 模型与缓存档位（真实 $/1\text{M}$ 单价） | $C_{\text{ping}}$ (单次) | $\Delta C_{\text{cold}}$ (冷态惩罚) | $T_{\min}$ (最小上下文) | $k_{\max}$ (最大保活次数) | $\Delta t_{\max}$ | 策略结论 |
|---|---|---|---|---|---|---|
| **Anthropic Fable 5.1** ($P_{\text{in}}=10, P_{\text{write}}=12.5, P_{\text{read}}=0.25, P_{\text{out}}=50$) | `$0.01585` | `$0.6125` | `423` | **25 次** | **~117.0 分钟** | 极高性价比 5m 滑窗保活 |
| **Anthropic Opus 5.5** ($P_{\text{in}}=4, P_{\text{write}}=5, P_{\text{read}}=0.2, P_{\text{out}}=20$) | `$0.01134` | `$0.2400` | `447` | **14 次** | **~67.5 分钟** | 5m 滑窗优于 1h 写，覆盖 1 小时+等待 |
| **Anthropic Sonnet 4.6** ($P_{\text{in}}=3, P_{\text{write}}=3.75, P_{\text{read}}=0.3, P_{\text{out}}=15$) | `$0.01600` | `$0.1725` | `502` | **7 次** | **~36.0 分钟** | $\le 36\text{m}$ 用 5m ping；$36\text{–}60\text{m}$ 用 1h 写 |
| **Anthropic Haiku 4.5** ($P_{\text{in}}=1, P_{\text{write}}=1.25, P_{\text{read}}=0.1, P_{\text{out}}=5$) | `$0.00534` | `$0.0575` | `503` | **7 次** | **~36.0 分钟** | 单次成本仅半美分，逻辑同 Sonnet |
| **OpenAI 50% 档 (GPT-4o)** ($P_{\text{in}}=2.5, P_{\text{read}}=1.25, P_{\text{out}}=10$) | `$0.06318` | `$0.0625` | $+\infty$ | **0 次** | **0 分钟** | **禁止保活**，超时直接走冷态压缩 |
| **OpenAI 75% 档 (GPT-4.1/o3)** ($P_{\text{in}}=2, P_{\text{read}}=0.5, P_{\text{out}}=8$) | `$0.02554` | `$0.0750` | `1,084` | **1 次** | **~9.0 分钟** | 仅允许 9m 内短等待保活 1 次 |
| **OpenAI 90% 档 (GPT-5.4)** ($P_{\text{in}}=2.5, P_{\text{read}}=0.25, P_{\text{out}}=15$) | `$0.01350` | `$0.1125` | `798` | **5 次** | **~27.0 分钟** | 推翻一刀切结论：可盈利保活至 27m |
| **OpenAI 95% 档 (GPT-6.1-sol)** ($P_{\text{in}}=2, P_{\text{read}}=0.1, P_{\text{out}}=10$) | `$0.00567` | `$0.0950` | `574` | **11 次** | **~54.0 分钟** | 高折扣新系列接近 Anthropic 保活收益 |
| **Qwen 显式 (qwen3.8-max)** ($P_{\text{in}}=2, P_{\text{write}}=2.5, P_{\text{read}}=0.2, P_{\text{out}}=6$) | `$0.01041` | `$0.1150` | `311` | **7 次** | **~36.0 分钟** | 显式 5m 滑窗同 Anthropic，可保 7 次 |
| **DeepSeek-V4-Pro / V4.1-Flash** ($\tau \gg 1\text{h}, P_{\text{read}} \approx 0.02\text{–}0.033 P_{\text{in}}$) | — | — | — | **0 次 (免 ping)** | **无需续租** | 磁盘 LRU 长 TTL 天然保热，零保活请求 |

---

## 3. 冷态降级与小 LLM 预压缩链路

**缓存确认失效后优先走零成本微压缩与小模型摘要，热态触限仍保留主模型内联压缩。**

冷态小 LLM 预压缩 — 缓存确认失效且经济门通过时，先经 FastMicroCompact 与 SmallLlmModel 压缩历史再送入主模型。 #proj/stand #topic/cache-keepwarm ^term-cold-precompact

```mermaid
stateDiagram-v2
    [*] --> HotIdle: 业务Turn结束
    HotIdle --> ActiveTurn: 收到新输入/事件 (idleMs < tau_eff)
    HotIdle --> KeepWarmScheduled: 满足硬闸与收益门 (k < k_max)
    HotIdle --> ColdWait: 不满足保活条件或超出 k_max

    KeepWarmScheduled --> KeepWarmScheduled: 定时器到期且未被取消 -> 发无副作用Ping (k+1)
    KeepWarmScheduled --> ActiveTurn: 提前收到 UserInput / ExternalEvent -> 立即Cancel
    KeepWarmScheduled --> ColdWait: 达到 k_max / 预算触顶 / 业务限流让位
    KeepWarmScheduled --> Closed: 会话进入 Terminal / BlockedOrFrozen -> 立即Cancel

    ColdWait --> ColdWakeup: 收到 UserInput / ExternalEvent / MailboxArrived
    ColdWakeup --> L0_MicroCompact: 执行 FastMicroCompact (零LLM)
    L0_MicroCompact --> L1_SmallLlmCompact: 仍超 coldPreCompactThreshold 且经济门通过
    L0_MicroCompact --> ActiveTurn: 上下文已足够紧凑
    L1_SmallLlmCompact --> ActiveTurn: SmallLlmModel 生成结构化摘要后送主模型

    ActiveTurn --> L2_DirectCompact: 热态触及 compactThresholdTokens / hardLimit
    L2_DirectCompact --> ActiveTurn: 主模型内联压缩 (复用热 KV Cache)
    ActiveTurn --> HotIdle: Turn 完成
    ActiveTurn --> Closed: Terminal
```

### 3.1 与 Stand 现有 Compaction 机制的复用与分工

| 层级 | 触发时机 | 执行模型与代码复用点 | 为何这样分工 |
|---|---|---|---|
| **L0: 零 LLM 微压缩** | 唤醒时判定 `idleMs >= coldAfterMs`（与 Provider $\tau$ 保持一致，默认沿用 `FastMicroCompact.DefaultColdAfterMs` 或读 `ModelPricing.ttlSec`） | 直接复用 `FastMicroCompact.apply`（`FastMicroCompact.scala:59-118`），保留最近 `KeepRecent = 5` 个结果，剥离更早的 `CompactableTools` 输出 | 零 API 成本、毫秒级完成；先挤出 40%+ 冗余工具输出后再评估是否需要调用小 LLM |
| **L1: 冷态小 LLM 预压缩 (`ColdPreCompact`)** | L0 后估算 token 仍超过 `coldPreCompactThresholdTokens`（默认如 `20_000`），且满足经济门：<br/>$\frac{T - T'}{10^6} \cdot P_{\text{main\_in}} > \frac{T}{10^6} \cdot P_{\text{small\_in}} + \frac{T'}{10^6} \cdot P_{\text{small\_out}}$ | 通过 `ModelDecision` 的 `CandidateSource.SmallLlmModel`（`ModelDecision.scala:58-59,154-165`）解析 `SchemePolicy.smallLlmModel()`（`SchemePolicy.scala:105-111`）；输入裁剪复用 `CompactUtils.prepareCompactionInput`；Prompt 复用 `CompactService.buildCompactReminder`（`CompactService.scala:35-47`）的分角色 `CompactionProfile` | 缓存已冷时主模型需全价重算全部历史 $T$；用廉价小模型先将 $T$ 压为紧凑摘要 $T'$（典型压缩比 5:1–10:1），主模型仅需重算 $T'$ + 新输入，同时避免污染主模型缓存前缀 |
| **L2: 热态主模型内联压缩** | 缓存**仍热**，但上下文触及 `state.compactThresholdTokens` 或 `hardLimit = contextWindow * 0.95`（`AgentSessionExecution.scala:40-150`） | 保留现有 `AgentSessionExecution.startDirectCompaction`（`AgentSessionExecution.scala:398-443`） | 缓存热态下主模型读取历史享受 90% 折扣（$0.10 P_{\text{in}}$），比把全量历史冷喂给小模型更省钱且摘要质量更高 |

> **安全回退**：若 `SchemePolicy.smallLlmModel()` 未配置而回退到 `NebulaChain` 主模型本身（`SchemePolicy.scala:109-110`），则 `ColdPreCompact` 经济门自动判定 $P_{\text{small}} = P_{\text{main}}$（不省钱），自动跳过 L1 直接进入主模型或仅在超 `compactThresholdTokens` 时执行 L2，防止「用主模型给自己做冷态预压缩」的负优化。

### 3.2 冷态小 LLM 预压缩的真实算账与触发门槛 $T_{\text{compact,min}}$

设 L0 剥离旧 `tool_result` 后剩余冷态历史为 $T$（tokens），小 LLM 压缩比 $\eta = T' / T$（典型取 `0.15`，即约 `6.7:1`），压缩系统提示词固定开销 $T_{\text{sys}} \approx 1{,}000$ tokens，最小摘要输出 $O_{\min} \approx 500$ tokens，压缩后摘要长度 $T' = \max(\eta T, O_{\min})$。**冷态预压缩净节省 $\Delta C_{\text{compact}}(T)$** 为：
$$\Delta C_{\text{compact}}(T) = \underbrace{\frac{T}{10^6} P_{\text{main\_in}}}_{\text{主模型冷读原价}} - \left( \underbrace{\frac{T + T_{\text{sys}}}{10^6} P_{\text{small\_in}} + \frac{T'}{10^6} P_{\text{small\_out}}}_{\text{小模型预压缩成本 } C_{\text{small}}} + \underbrace{\frac{T'}{10^6} P_{\text{main\_in}}}_{\text{主模型重算摘要}} \right)$$

要求净节省率 $\frac{\Delta C_{\text{compact}}(T)}{(T / 10^6) P_{\text{main\_in}}} \ge r_{\min}$（默认 `minSavingsRatio = 0.30`），解得**最小划算触发门槛 $T_{\text{compact,min}}$**：
$$T_{\text{compact,min}} = \frac{T_{\text{sys}} P_{\text{small\_in}} + O_{\min} (P_{\text{small\_out}} + P_{\text{main\_in}})}{(1 - \eta - r_{\min}) P_{\text{main\_in}} - P_{\text{small\_in}} - \eta P_{\text{small\_out}}}$$
若分母 $\le 0$（即小模型相对主模型不够便宜），$T_{\text{compact,min}} = +\infty$，表示该「主模型 × 小模型」组合**在数学上无法达到 30% 净节省**，经济门直接**跳过 L1**。

**真实单价对比表**（以 $\eta = 0.15$、$r_{\min} = 0.30$ 计；$T \in \{20\text{K}, 50\text{K}, 100\text{K}, 200\text{K}\}$ 展示「不压缩主模型冷读 / 小模型估算开销 / 净节省（省钱率）」）：

| 主模型 ($P_{\text{main\_in}}$) × 小模型 ($P_{\text{small\_in}} / P_{\text{small\_out}}$) | $T_{\text{compact,min}}$ ($\eta=0.15 / 0.10$) | $T = 20\text{K} \to 3\text{K}$ | $T = 50\text{K} \to 7.5\text{K}$ | $T = 100\text{K} \to 15\text{K}$ | $T = 200\text{K} \to 30\text{K}$ | 策略结论 |
|---|---|---|---|---|---|---|
| **Claude Opus 5.5** (`$4.00/M`) × **GPT-6-luna** (`$0.10 / $0.50`) *(本机实配 `small-llm`)* | `1,160` / `1,044` | `$0.080 / $0.0035`<br/>净省 **`$0.0645` (80.6%)** | `$0.200 / $0.0088`<br/>净省 **`$0.1613` (80.6%)** | `$0.400 / $0.0175`<br/>净省 **`$0.3225` (80.6%)** | `$0.800 / $0.0350`<br/>净省 **`$0.6450` (80.6%)** | **极高收益**：全区间强制推荐 L1 |
| **Claude Sonnet 4.6** (`$3.00/M`) × **GPT-6-luna** (`$0.10 / $0.50`) | `1,254` / `1,121` | `$0.060 / $0.0035`<br/>净省 **`$0.0475` (79.2%)** | `$0.150 / $0.0088`<br/>净省 **`$0.1188` (79.2%)** | `$0.300 / $0.0175`<br/>净省 **`$0.2375` (79.2%)** | `$0.600 / $0.0350`<br/>净省 **`$0.4750` (79.2%)** | **极高收益**：单次省 ~79% |
| **GPT-5.4** (`$2.50/M`) × **GPT-4o-mini** (`$0.15 / $0.60`) | `1,498` / `1,318` | `$0.050 / $0.0048`<br/>净省 **`$0.0377` (75.4%)** | `$0.125 / $0.0120`<br/>净省 **`$0.0943` (75.4%)** | `$0.250 / $0.0240`<br/>净省 **`$0.1885` (75.4%)** | `$0.500 / $0.0480`<br/>净省 **`$0.3770` (75.4%)** | **推荐**：75%+ 稳定净节省 |
| **Gemini 4 Hydrogen** (`$1.50/M`, 本机 Kernel) × **GPT-6-luna** (`$0.10 / $0.50`, 本机实配) | `1,692` / `1,467` | `$0.030 / $0.0035`<br/>净省 **`$0.0220` (73.3%)** | `$0.075 / $0.0088`<br/>净省 **`$0.0550` (73.3%)** | `$0.150 / $0.0175`<br/>净省 **`$0.1100` (73.3%)** | `$0.300 / $0.0350`<br/>净省 **`$0.2200` (73.3%)** | **本机实配最优组合**：20K 以上净省 73.3% |
| **DeepSeek-V4-Pro** (忙时 `$1.32/M`) × **V4.1-Flash** (忙时 `$0.30 / $1.20`) | `6,341` / `4,194` | `$0.0264 / $0.0096`<br/>净省 **`$0.0128` (48.6%)** | `$0.0660 / $0.0240`<br/>净省 **`$0.0321` (48.6%)** | `$0.1320 / $0.0480`<br/>净省 **`$0.0642` (48.6%)** | `$0.2640 / $0.0960`<br/>净省 **`$0.1284` (48.6%)** | **推荐**：仅在磁盘 LRU 缓存确认淘汰后触发 |
| **Claude Sonnet 4.6** (`$3.00/M`) × **Claude Haiku 4.5** (`$1.00 / $5.00`) | $+\infty$ / `16,667` | `$0.060 / $0.0350`<br/>净省 `$0.0160` (26.7%) | `$0.150 / $0.0875`<br/>净省 `$0.0400` (26.7%) | `$0.300 / $0.1750`<br/>净省 `$0.0800` (26.7%) | `$0.600 / $0.3500`<br/>净省 `$0.1600` (26.7%) | **边际不足**：$\eta=0.15$ 时低于 30% 门槛，需 $\eta \le 10\%$ 或换用更廉价小模型 |
| **Gemini 4 Hydrogen** (`$1.50/M`) × **Gemini 3.8 Flash** (`$0.75 / $3.75`) | $+\infty$ / $+\infty$ | `$0.030 / $0.0262`<br/>净亏 **`-$0.0008` (-2.5%)** | `$0.075 / $0.0656`<br/>净亏 **`-$0.0019` (-2.5%)** | `$0.150 / $0.1313`<br/>净亏 **`-$0.0037` (-2.5%)** | `$0.300 / $0.2625`<br/>净亏 **`-$0.0075` (-2.5%)** | **禁止触发 L1**：高输出单价导致倒亏，经济门自动拦截 |

> **工程默认门槛**：虽然超廉价小模型（`$0.10/$0.50`）在 $T \approx 1{,}200\text{–}1{,}700$ tokens 时即可回本，但小上下文下绝对节省仅数厘美元且存在摘要信息损失风险，因此 `coldPreCompact.thresholdTokens` 默认保持 **`20,000` tokens**（单次净省 $\ge \$0.02\text{–}\$0.06$）。

### 3.3 全角色真实美元单价决策速查表（基于 $T = 50{,}000$ tokens）

| 覆盖对象 | 典型上下文与等待场景 | 主模型档位（$/MTok 典型值） | 保活策略与次数上限 ($p_{\text{wake}}=1.0, m=0.5$) | 临界时间窗 | 冷态唤醒动作（`small-llm = GPT-6-luna`） |
|---|---|---|---|---|---|
| **Nebula Root 主会话** | 用户纯空闲（`IdleUser`） | 任意模型（如 `Gemini 4 Neon` / `Sonnet 4.6`） | **禁止主动保活 ($k=0$)**（`idle-main-default-zero`） | — | 唤醒超 TTL 时先 L0；若 $T > 20\text{K}$ 且 $\text{Net} \ge 30\%$ 走 L1 |
| **Nebula Root 主会话** | 挂起等待可控后台任务/Delegate（`WaitingChildReturn`） | `Sonnet 4.6` (`$3 / $3.75 / $0.3`)<br/>`Opus 5.5` (`$4 / $5 / $0.2`)<br/>`GPT-6.1-sol` (`$2 / $2 / $0.1`) | 5m 滑窗保活：Sonnet `$0.016/次` ($k_{\max}=7$)、Opus `$0.0113/次` ($k_{\max}=14$)、6.1-sol `$0.0057/次` ($k_{\max}=11$)；`GPT-4o` 等 50% 档 **$k_{\max}=0$** | `36m` / `67.5m` / `54m`（Sonnet 超 `36m` 且 $\le 1\text{h}$ 可切 1h 写） | 超窗停止 ping 后，唤醒时 L0 + L1 净省 `$0.1188`–`$0.1613` |
| **持久 Bot（渠道/定时）** | 夜间/数小时长静默（$\Delta t > 1\text{h}$） | 任意模型 | **禁止保活**（超出全部厂商 $\Delta t_{\max}$） | — | 唤醒必冷，先 L0 剥离旧工具输出再按需 L1 |
| **持久 Bot（高频定时）** | 显式加入 `botAllowlist` 且 $\Delta t \in (5\text{m}, 30\text{m}]$ | `Anthropic` / `Qwen 显式` / `OpenAI 90%+` | 允许保活（如 Haiku `$0.0053/次`，受 `sessionBudgetUsd` 封顶） | $\le \Delta t_{\max}$ | 超出预算或 $\Delta t_{\max}$ 后自然变冷走 L0 + L1 |
| **等待态 Kernel** | `WaitingChildReturn` / `LongWaitExpectedResume` | 本机 `IricalGemini/gemini-4-hydrogen` (`$1.5`)<br/>或 `Anthropic` / `OpenAI 90%+` | Implicit 或未配单价时保持 `WarmShadow`（$k=0$）；Explicit 存储计 $H_{\max}$（如 `54m`）；`Sonnet/Opus` 5m ping | `36m–67.5m` | 子任务超窗返回时 L0 + L1 净省 `$0.0550`（73.3%）–`$0.1613`（80.6%） |
| **等待态 Dispatcher** | 派发链等待节点汇报（`DispatcherIdleWindowMs=4h`） | `Gemini 4 Hydrogen` / `Sonnet 5` / `DeepSeek-V4-Pro` | `DeepSeek` **免 ping ($0)**（磁盘 LRU 长 TTL）；`Sonnet 5` $k_{\max}=7$；`GPT-4.1` $k_{\max}=1$ | `Sonnet 5`: `36m`<br/>`GPT-4.1`: `9m` | 长耗时节点汇聚变冷后，先 L0 + L1 压缩再做链式调度决策 |

---

## 4. 工程落地架构

**工程实现以「进程内易失定时器 + 零污染 `WarmupTransport` + `GatedAdapter` 业务让位」为边界，确保保活绝不污染对话历史、前端 UI 与业务吞吐。**

### 4.1 定时器与即时取消（Zero-Waste Cancellation）

1. **易失性单会话定时器**：`KeepWarmScheduler` 为每个活跃会话最多持有一个 Cats Effect `Fiber[IO, Throwable, Unit]`（或 Pekko `Timers` 单例 key）。状态与 `CacheWarming.Ledger` 均**仅驻留进程内存**，引擎重启即清零，绝不复活过期保活任务。
2. **全路径即时取消点**：以下任一信号到达时，Actor 必须**同步取消**该会话的保活 Fiber：
   - `AgentIdle` 收到 `UserInput`（`AgentIdle.scala:220`）
   - `AgentIdle` 收到 `ExternalEvent`（`AgentIdle.scala:610`，覆盖 `background-task`、`supervision-check`、`scheduled-task` 与渠道消息）
   - `AgentIdle` 收到 `MailboxArrived` 且允许自动注入（`AgentIdle.scala:1108-1116`）
   - 会话进入 `Terminal` / `BlockedOrFrozen`（如 `DelegateFreeze` 冻结，`BackoffSupervisor.scala:1170-1184`）
   - `ProjectActor` 触发 `sweepTaskTerminalDispatchers` 或 `sweepIdleDispatchers` 回收 Dispatcher（`ProjectActor.scala:1778-1843`）

### 4.2 最小无副作用 Ping 形态（`WarmupTransport`）

为彻底消除对业务状态、UI 与缓存域的污染，保活请求不走 `AgentProcessing`，而走专用 `WarmupTransport`：
1. **前缀 100% 一致**：复用 `CacheWarming.buildWarmingPlan`（`CacheWarming.scala:223-244`），保持 `tools` 顺序与 schema、`system` 稳定块、`persisted messages`、`thinkingBudgetTokens`、`tool_choice` 原样不变；仅通过 `requestOnlyContext` 追加极短探针（如 `"keepalive"`），使 `AnthropicAdapter.appendRequestContext` 将其置于 `cache_control` 断点之后。
2. **四重零污染保证**：
   - **不写消息历史**：响应丢弃，不追加到 `state.messages` 或 transcript。
   - **不推前端流**：不发射 `AgentStreamEvent`，UI 无感知。
   - **不执行工具**：若模型意外返回 `tool_use`，直接丢弃且将该会话标记为 `warmup-tool-call-anomaly` 并中止后续保活。
   - **观测域隔离**：通过 `CacheAttribution` 记入 `warmup` 域（与 `business` 域分离），并触发 `HookPoints.CostWarm.CacheWarmingDecision`（`HookPoints.scala:490-494`）允许外部钩子一票否决。

### 4.3 并发让位与限流边界

- `WarmupTransport` 通过 `GatedAdapter`（`AdaptiveThrottle`，`registry.scala:132-136`）的**低优先级/非抢占许可**发送请求。
- 若当前 Provider 存在排队中的业务请求、或 `AdaptiveThrottle` 处于 429 退避窗口内，**立即跳过本次 ping 并取消剩余保活计划**，绝不让保活请求挤占业务吞吐或触发健康表降级。

### 4.4 `ModelPricing` 补齐、动态校准与配置 Schema

1. **三层单价解析与未知降级**：
   - `ModelPricing` 优先级：`nebflow.cacheGovernance.pricingByModel`（HOCON 显式覆盖，支持中转渠道折率/汇率换算）> `models.json`（`ModelRegistry` 按 `providerId/modelId` 持久化）> 内置基线表（仅作参考注释，默认不启用）。
   - **未配置单价或未知 `ttlSec` 的模型（如未校准的 `Irical*`、`UTSC`、`zhipu`、`Zai` 通道）一律保持 `WarmShadow`**，禁止主动发送保活请求。
2. **基于实账的动态校准**：
   - `UsageRecordStore` 记录每次业务请求的 `inputTokens`、`cacheReadTokens`、`cacheWriteTokens`、`outputTokens` 及中转通道返回的账单/折率元数据，并与 `CacheStats` 中的 `idleMs` 对齐，反推各中转通道的实际有效 TTL（$\tau_{\text{observed}}$）与命中折扣率，定期校准 `models.json` 中的 `ModelPricing` 与 `ttlSec`。
   - 对 Gemini `cachedContent` 等按存储小时计费的模型，扩展 `storagePerMTokPerHour` 字段以支撑 $H_{\max}$ 判定；对 Anthropic 1h 扩展缓存，增加 `cacheWrite1hPerMTok` 字段以支撑 `5m vs 1h` 边界切换。

```hocon
nebflow.cacheGovernance {
  # 1. 模型费率与缓存 TTL 注册表（未配置的模型默认按未知处理 -> shadow）
  pricingByModel {
    # "anthropic/claude-sonnet-4-6" = { inputPerMTok = 3.0, cacheWritePerMTok = 3.75, cacheWrite1hPerMTok = 6.0, cacheReadPerMTok = 0.30, outputPerMTok = 15.0, ttlSec = 300, supportsSmallOutputCap = true }
    # "openai/gpt-4o" = { inputPerMTok = 2.5, cacheWritePerMTok = 2.5, cacheReadPerMTok = 1.25, outputPerMTok = 10.0, ttlSec = 300, supportsSmallOutputCap = true }
    # "IricalGpt/gpt-6-luna" = { inputPerMTok = 0.10, cacheWritePerMTok = 0.10, cacheReadPerMTok = 0.01, outputPerMTok = 0.50, ttlSec = 300, supportsSmallOutputCap = true }
  }

  # 2. 热态保活调度器
  keepWarm {
    mode = "shadow"               # "off" | "shadow" | "active"
    safetyMargin = 0.5            # 收益必须超过成本 (1 + safetyMargin) 倍
    guardWindowSec = 30           # 提前于 TTL 30s 触发
    maxWarmsPerSession = 6
    sessionBudgetUsd = 0.25
    botAllowlist = []             # 仅显式列入的持久 Bot/定时任务才允许空闲保活
  }

  # 3. 冷态小 LLM 预压缩
  coldPreCompact {
    enabled = true
    thresholdTokens = 20000       # L0 之后仍超此阈值才考虑调用 SmallLlmModel
    minSavingsRatio = 0.30        # 预期净节省成本须 >= 30%
  }
}
```

**核心可观测指标**（汇总至 `CacheStats` 与 `UsageRecordStore`）：
- `cache_keepwarm_decision_total{role, decision, reason}`：按角色与原因（`real-traffic-renews`、`negative-expected-value`、`k-max-reached` 等）统计决策分布。
- `cache_keepwarm_net_savings_usd`：$\sum (\Delta C_{\text{cold}} - C_{\text{ping}})$（区分 `shadow` 估算与 `active` 实测）。
- `cold_precompact_runs_total{outcome}` & `cold_precompact_tokens_saved`：小 LLM 预压缩触发次数、压缩前/后 token 数与节省的主模型冷读费用。

---

## 5. 分阶段实施计划与验收测试口径

**按「计费校准 Shadow 观测 → 冷态小 LLM 预压缩 → 生产保活执行器灰度」三阶段推进，每阶段均须通过对应的单元测试与无污染集成验证。**

| 阶段 | 交付内容 | 关键改动范围 | 验收测试口径 |
|---|---|---|---|
| **Phase 1: 计费校准与 Shadow 观测** | 1. 修正 `CacheWarming.warmCostUsd` 为 `cacheReadPerMTok` 滑窗模型并引入 $k_{\max}$ / $\Delta t_{\max}$ / $T_{\min}$。<br/>2. 在 `ModelRegistry` / 配置层补齐 `ModelPricing` 与 `ttlSec`。<br/>3. 为 `OpenAiAdapter` 增加 `prompt_cache_key` 支持。 | `CacheWarming.scala`、`ModelRegistry.scala`、`OpenAiAdapter.scala`、`UsageRecordStore.scala` | **单元测试**：`CacheWarmingSpec` 覆盖 Anthropic（$k_{\max}=7$）、OpenAI 50%（$k_{\max}=0$）、未知价格（`WarmShadow`）边界；`OpenAiAdapterSpec` 验证 `prompt_cache_key` 序列化与 `cached_tokens` 解析。 |
| **Phase 2: 冷态 L0+L1 预压缩链路** | 1. 基于 `FastMicroCompact` 保持与 Provider `ttlSec` 一致。<br/>2. 新增 `ColdPreCompact`，在 `AgentIdle` 唤醒进入 `AgentProcessing` 前校验冷态 + 经济门，调用 `SmallLlmModel` 生成摘要并替换历史。 | `FastMicroCompact.scala`、`CompactService.scala`、`AgentIdle.scala`、`ModelDecision.scala` | **集成测试**：模拟冷态大上下文唤醒（`idleMs > ttlSec`），验证依次执行 L0 与 L1 `SmallLlmModel` 压缩；验证 `SmallLlmModel` 回退为主模型时自动跳过 L1（不发生负优化）。 |
| **Phase 3: 生产保活执行器与灰度** | 1. 实现 `KeepWarmScheduler`（Fiber 定时 + 全路径即时取消）。<br/>2. 实现 `WarmupTransport`（零历史/UI 污染 + `GatedAdapter` 低优先级让位）。<br/>3. 接入 `Kernel`/`Dispatcher` 等待态与 `botAllowlist` 灰度放量。 | 新增 `KeepWarmScheduler.scala`、`WarmupTransport.scala`；接入 `AgentIdle.scala`、`ProjectActor.scala`、`BackoffSupervisor.scala` | **端到端验证**：1) 子任务提前完成时 `UserInput`/`ExternalEvent` 瞬间取消保活 Fiber（零多余请求）；2) 保活请求后 `state.messages` 长度、UI 事件数、`AgentStatus` 均零变化；3) 引擎重启后旧保活任务零复活；4) Shadow vs Active 账单对账净节省 $> 0$。 |
