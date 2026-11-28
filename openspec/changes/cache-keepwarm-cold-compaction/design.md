---
type: design
status: draft
summary: 面向 Stand 主会话、持久 Bot 及等待态 Kernel 与 Dispatcher 的上下文缓存保温及冷态小模型预压缩架构设计。给出分 Provider 盈亏平衡公式、无副作用保活机制、复用 FastMicroCompact 与 SmallLlmModel 的三级冷态降级链路及分阶段验收方案。
---

# 上下文缓存保温与冷态小 LLM 压缩机制架构设计

> **核心结论**：并非所有缓存都值得主动保温。按各供应商真实费率与滑窗续租语义，**Anthropic 5 分钟缓存（写 1.25×、读 0.10×）在等待活跃子任务或长工具返回时最多可盈利续租约 7 次（约 35 分钟）**；而 **OpenAI 50% 折扣模型（读 0.50×、写 1.0×）单次保活成本已等于一次冷读损失，最大划算保活次数 $k_{\max} = 0$，应零保温并直接走 [[冷态小 LLM 预压缩]]**；**DeepSeek 等数小时长缓存生存时间（TTL）模型无需主动保温**。当缓存确认变冷时，通过 **L0 零成本微压缩（复用 `FastMicroCompact`）→ L1 小模型预压缩（复用 `SmallLlmModel`）→ L2 热态主模型内联压缩（保留 `startDirectCompaction`）** 三级分流，避免主模型全价重算大历史。

**关键代码依据与现状限制**：
- 现有 `CacheWarming`（`src/main/scala/nebflow/agent/CacheWarming.scala:41-246`）仅处于 **shadow 模式**（无调度器、无发送器），且其 `warmCostUsd`（`:175-182`）误将保活输入按 `cacheWritePerMTok` 计费，对 Anthropic 高估了约 $12.5\times$。
- `ModelRegistry`（`src/main/scala/nebflow/llm/ModelRegistry.scala:26-136`）与 `UsageRecordStore`（`src/main/scala/nebflow/core/UsageRecordStore.scala:30-82,290`）尚无按模型配置的 `$/1M tokens` 单价表与 Provider TTL 表；未知价格/TTL 时必须保持 shadow，禁止盲目发送保活请求。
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

### 2.2 主流 Provider Prompt Cache 机制与费率对照表

> 注：Stand 代码中尚未内置各供应商官方报价表，下表费率倍率为各供应商公开标准口径，落地时必须在 `ModelPricing` 配置中按模型显式声明；**任何未知价格或未知 TTL 的模型，策略引擎一律降级为 `WarmShadow`，绝不盲目发送保活请求**。

| Provider / 协议通道 | 缓存触发方式 | 典型 TTL ($\tau$) | 写入倍率 ($P_{\text{write}}/P_{\text{in}}$) | 命中读取倍率 ($P_{\text{read}}/P_{\text{in}}$) | 协议与代码现状 | 主动保活经济性结论 |
|---|---|---|---|---|---|---|
| **Anthropic** (`LlmProtocol.Anthropic`) | 显式 `cache_control: ephemeral` | **5 分钟滑窗**（命中即续租；1h 扩展需显式配置） | **1.25×**（5m）<br/>**2.00×**（1h） | **0.10×**（90% 折扣） | 已完整支持三段断点与读写 token 解析 | **最适合保活**：冷读惩罚 $1.15 P_{\text{in}}$，单次 ping 仅 $0.10 P_{\text{in}}$，最多可续租约 7 次（~35 分钟） |
| **OpenAI** (`LlmProtocol.OpenAI`) | 自动前缀匹配（建议配 `prompt_cache_key`） | **5–10 分钟**非活跃期（最高 ~1h 驱逐，非严格保证） | **1.00×**（无写入溢价） | **0.50×**（部分新系列 0.25×） | 已解析 `cached_tokens`；需补 `prompt_cache_key` | **0.50× 折扣模型禁止主动保活**（$k_{\max}=0$）；仅 0.25× 折扣且超大上下文时边际可保 1–2 次 |
| **Google Gemini** (OpenAI 兼容 / 原生) | Implicit 自动 / Explicit `cachedContent` | Implicit 较短且不保证；Explicit 可配 TTL（按存储小时计费） | **1.00×**（Implicit） | **0.25×**（Implicit 75% 折扣） | 走 OpenAI 兼容层无 Explicit 存储管理 | Implicit TTL 不可控，**默认不主动保活**，优先走冷态压缩 |
| **DeepSeek** (`LlmProtocol.OpenAI`) | 自动硬盘前缀缓存 | **数小时至数天**（最近最少使用（LRU）驱逐） | **1.00×**（无写入溢价） | **0.10×**（90% 折扣） | 已解析 `cached_tokens` | **无需主动保活**：TTL 远大于常规等待窗口，仅冷态唤醒后按需压缩 |
| **通义千问 Qwen** (DashScope 兼容) | 隐式 / 显式前缀缓存（依模型而定） | 约 **5 分钟**（隐式） | **1.00×**（或依具体型号） | **0.10×–0.20×**（依具体型号） | 经 `OpenAiAdapter` 兼容路由 | 需在 `ModelPricing` 配实测倍率与 TTL 后按通用公式判定；未配则 shadow |

### 2.3 显式盈亏平衡公式与边界推导

设会话可复用前缀长度为 $T$（tokens），预计下一次业务调用/回调延迟为 $\Delta t$（秒），Provider 缓存 TTL 为 $\tau$（秒），安全提前量 $\delta_{\text{guard}}$（秒，建议 $\max(30, 0.1\tau)$），有效续租周期 $\tau_{\text{eff}} = \tau - \delta_{\text{guard}}$。单价（$/1M tokens）分别为 $P_{\text{in}}$（未命中）、$P_{\text{read}}$（缓存读）、$P_{\text{write}}$（缓存写）、$P_{\text{out}}$（输出）。

1. **单次保活 ping 真实成本 $C_{\text{ping}}(T)$**：
   $$C_{\text{ping}}(T) = \frac{T}{10^6} \cdot P_{\text{read}} + \frac{\Delta_{\text{ping}}}{10^6} \cdot P_{\text{in}} + \frac{O_{\text{ping}}}{10^6} \cdot P_{\text{out}}$$
   其中 $\Delta_{\text{ping}}$ 为最小无害探针输入（约 10–20 tokens），$O_{\text{ping}}$ 为最小安全输出预算（兼容 `thinking` 预算与各厂商 `max_tokens` 下限，保守取 `64` 或能力声明下限）。

2. **不保活导致的单次冷态额外损失 $\Delta C_{\text{cold}}(T)$**：
   - 有写入溢价（如 Anthropic）：下次业务请求不仅失去 $P_{\text{read}}$ 折扣，还需重新支付 $P_{\text{write}}$：
     $$\Delta C_{\text{cold}}(T) = \frac{T}{10^6} \cdot (P_{\text{write}} - P_{\text{read}})$$
   - 无写入溢价（如 OpenAI / DeepSeek / Gemini Implicit）：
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
     当分母 $\le 0$（例如 OpenAI 50% 折扣模型：$1.0 - 0.5 - 1.5 \times 0.5 = -0.25 \le 0$）时，$T_{\min} = +\infty$，直接判为 **数学上永不划算保活**。

### 2.4 算例验证（基于 $T = 50{,}000$ tokens，$p_{\text{wake}} = 1.0$，$m = 0.5$）

| 模型口径（示例单价 $/1M） | $C_{\text{ping}}$ (单次) | $\Delta C_{\text{cold}}$ (冷态惩罚) | $k_{\max}$ (最大保活次数) | $\Delta t_{\max}$ ($\tau_{\text{eff}}=270\text{s}$) | 策略结论 |
|---|---|---|---|---|---|
| **Anthropic Sonnet 档** ($P_{\text{in}}=3, P_{\text{write}}=3.75, P_{\text{read}}=0.3, P_{\text{out}}=15$) | $\$0.015 + \$0.001 \approx \$0.016$ | $\$0.1725$ | **7 次** | **~36 分钟** | 在 36 分钟内等待子任务/长工具返回时保活显著省钱 |
| **OpenAI 50% 折扣档** ($P_{\text{in}}=2.5, P_{\text{write}}=2.5, P_{\text{read}}=1.25, P_{\text{out}}=10$) | $\$0.0625 + \$0.0007 \approx \$0.063$ | $\$0.0625$ | **0 次** | **0 分钟** | **永远不主动保活**，超时自然变冷后走小 LLM 压缩 |
| **DeepSeek 缓存档** ($\tau \gg 1\text{h}, P_{\text{read}}=0.1 P_{\text{in}}$) | — | — | **0 次 (免 ping)** | **无需续租** | 长 TTL 天然保持热态，无需发送保活请求 |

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

### 4.4 配置项 Schema 与可观测指标

```hocon
nebflow.cacheGovernance {
  # 1. 模型费率与缓存 TTL 注册表（未配置的模型默认按未知处理 -> shadow）
  pricingByModel {
    # "anthropic/claude-sonnet-4" = { inputPerMTok = 3.0, cacheWritePerMTok = 3.75, cacheReadPerMTok = 0.30, outputPerMTok = 15.0, ttlSec = 300, supportsSmallOutputCap = true }
    # "openai/gpt-4o" = { inputPerMTok = 2.5, cacheWritePerMTok = 2.5, cacheReadPerMTok = 1.25, outputPerMTok = 10.0, ttlSec = 300, supportsSmallOutputCap = true }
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
