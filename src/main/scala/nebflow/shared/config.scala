package nebflow.shared

import io.circe.generic.semiauto.{deriveDecoder, deriveEncoder}
import io.circe.parser.parse
import io.circe.syntax.*
import io.circe.{Decoder, Json, JsonObject}
import nebflow.shared.{Defaults, PathUtil}

/**
 * 模型不可用时段规则（model-schedule-unavailable 批，2026-10-29 作者令 17:44）：
 * `unavailableWindows` 数组的一项。时段内该 provider / 模型视为**计划性不可用**，
 * fallback 链构建时直接剔除（判定单点 = [[ModelAvailability]]）。
 *
 *   "unavailableWindows": [ { "from": "14:00", "to": "18:00" },
 *                           { "from": "23:00", "to": "07:00", "days": [6, 7] } ]
 *
 * @param from / to
 *   "HH:mm"（本机时区）；段语义 = [from, to)（14:00 整即禁、18:00 整即解）；
 *   from > to = 跨午夜段（23:00-07:00 = [23:00,24:00)∪[00:00,07:00)）；
 *   from == to 非法（fail-safe 永不命中——同 FreezeSchedule D6「误配即全停
 *   过于危险」口径，也**不**定义为 24h 全禁）。
 * @param days
 *   ISO 星期（1=周一…7=周日）；缺席 = 每天。跨午夜段的清晨腿归**昨天**的星期
 *   （周一 23:00 开窗 → 周二 06:59 仍禁，判据 = 昨天是周一）。
 *
 * 挂载点：`ProviderConfig`（provider 粒度，对该 provider 全部模型生效）与
 * `ModelConfig`（模型粒度）；生效窗口 = 两层并集。缺省（无本字段）= 无限制
 * ——零行为变化铁律。decoder 派生容忍缺字段；无 Encoder（config 写路径 =
 * raw-JSON 深合并，同 vision/maxTokens 先例）。
 */
case class UnavailableWindow(
  from: String,
  to: String,
  days: Option[List[Int]] = None
)

object UnavailableWindow:
  given Decoder[UnavailableWindow] = deriveDecoder[UnavailableWindow]

enum LlmProtocol:
  case Anthropic, OpenAI

  def name: String = this match
    case Anthropic => "anthropic"
    case OpenAI => "openai"

object LlmProtocol:

  given Decoder[LlmProtocol] = Decoder.decodeString.emap {
    case "anthropic" => Right(Anthropic)
    case "openai" => Right(OpenAI)
    case other => Left(s"Unknown protocol: $other")
  }

/**
 * One entry of `llm.providers.*.models[]`.
 *
 * maxcfg batch (2026-09-16, author ruling): the `maxTokens` key was REMOVED
 * from the user-configurable face — the output cap is now an internal engine
 * constant (`Defaults.MaxTokens` / `Defaults.MaxThinkingBudget`). The decoder
 * is derived, so circe silently ignores a legacy `maxTokens` key still present
 * in an existing `nebflow.json` (no error, no migration needed).
 *
 * visionfix batch (2026-09-23, author ruling): the `vision` key was REMOVED on
 * the same terms — it fed a per-candidate vision bit whose consumers are all
 * deleted, and the capability face is now pessimistic-free (images are always
 * sent). Because the decoder is derived, a legacy inline `"vision"` key in an
 * existing `nebflow.json` is silently ignored: no error, no migration, and the
 * on-disk format stays valid (there is no Encoder for these types — the config
 * is written by raw-JSON deep merge, so nothing re-serializes the field back).
 *
 * @param modelMaxContext
 *   案② B3（`chain-llmstall-fix`，2026-09-21）：provider 侧**真值上界**（该 model 实际
 *   可受理的上下文长度）。持久化字段，由模型列举端点上报的 `context_length` /
 *   `context_window` 经前端写回自动填充（见 `RestApiRoutes.extractModels` +
 *   `sidebar.js` 的 `fillContextIfEmpty`）。
 *   - **缺席 ⇒ `None` ⇒ 生效值逐字等于 `contextWindow`**（旧配置 / provider 未上报
 *     时的现行为，向后兼容的硬约束——derived decoder 容忍字段缺失）；
 *   - 存在时**只可能压低**生效窗口（`min(configured, modelMaxContext)`，取数单点
 *     `ProviderRegistry.effectiveContextWindow`），不可能放大；
 *   - 与 `contextWindow` 的分工：前者 = 用户的愿望上界（UI 可改），本字段 = 物理
 *     上界（机器上报，不应手改）。
 */
case class ModelConfig(
  id: String,
  contextWindow: Int = Defaults.ContextWindow,
  description: Option[String] = None,
  capabilities: Option[List[String]] = None,
  modelMaxContext: Option[Int] = None,
  /**
   * thinking-config 批（2026-10-28，设计 §4.1）：model 级 thinking 层（三层继承
   * 的最优先层，逐字段就近）。全字段 Option ⇒ 派生 decoder 容忍缺字段，旧配置
   * 解析行为逐字节不变。解析单点 = [[ThinkingMode.resolveEffective]]。
   */
  thinking: Option[ThinkingLayerConfig] = None,
  /**
   * 思考面能力类显式覆盖（设计 §4.2：启发式只影响缺省，显式配置永远赢）。
   * 缺省 = `ThinkingFamily.forModel(id)` 家族启发（AnthropicAdapter 单点取）。
   */
  thinkingKind: Option[ThinkingKind] = None,
  /**
   * 模型不可用时段规则（model-schedule-unavailable 批，2026-10-29）：模型粒度
   * 时段闸——见 [[UnavailableWindow]]。缺省 None = 无限制（零行为变化）。
   * 🔴 config-single-source 批（作者裁定④ 2026-11-05）起**已收敛到 provider 级**：
   *   · 面板只有 provider 级一份编辑面（一个 provider 的行为是一致的）；
   *   · 存量 model 级数据在加载/落盘时**向上合并**进 provider 级（
   *     `Config.mergeModelWindowsIntoProvider`，不丢数据），此后该键在文件里消失；
   *   · 读取面仍接受本键（union，向后兼容），但新写入路径不再产生它。
   * 生效窗口 = 本层 ∪ provider 层（判定单点 = [[ModelAvailability]]）。
   * 🔴 形状纪律：deriveDecoder **不认 case class 默认值**（ensureLlmDefaults
   * 批实测教训）——缺省字段必须 Option 形（本文件全部缺省字段同律），否则
   * 存量 nebflow.json 解码即抛 Missing required field。
   */
  unavailableWindows: Option[List[UnavailableWindow]] = None
)

object ModelConfig:
  given Decoder[ModelConfig] = deriveDecoder[ModelConfig]

case class ProviderConfig(
  baseUrl: String,
  apiKey: String,
  protocol: LlmProtocol,
  models: List[ModelConfig] = Nil,
  // Anthropic-protocol only: replay unsigned thinking blocks from assistant
  // history back to the API. DeepSeek's Anthropic-compatible endpoint REQUIRES
  // thinking blocks to be passed back in thinking mode (even without a
  // signature), while real Anthropic REJECTS them without one. Defaults per
  // providerId in ProviderRegistry; explicit config wins. thinking-config 批
  // （2026-10-28）：缺省判据从 providerId=="deepseek" 扩为「providerId 或任一
  // 模型 id 命中 DeepSeek 族」（[[ThinkingFamily.isDeepSeekFamily]]）——现配
  // cmdcode（服务 deepseek 模型族）由此根治 false 缺省的 400 隐患。
  requireThinkingPassback: Option[Boolean] = None,
  /** provider 级 thinking 层（三层继承中段；见 [[ModelConfig.thinking]]）。 */
  thinking: Option[ThinkingLayerConfig] = None,
  /** provider 级能力类覆盖（对该 provider 全部模型生效；model 级更优先）。 */
  thinkingKind: Option[ThinkingKind] = None,
  /**
   * 模型不可用时段规则（model-schedule-unavailable 批，2026-10-29）：provider
   * 粒度时段闸，对该 provider 全部模型生效——见 [[UnavailableWindow]] 与
   * [[ModelConfig.unavailableWindows]]。缺省 None = 无限制（零行为变化）。
   * 🔴 形状纪律同上：Option 形（deriveDecoder 不认默认值）。
   * 🔴 深合并存活面：本键是 provider **对象**上的键，provider 编辑弹窗保存
   * （不提及本键）经 `ConfigService.mergeConfig` 天然保留——无需前端携带。
   */
  unavailableWindows: Option[List[UnavailableWindow]] = None,
  /**
   * provider 摘除标记（reserveTier 语义修复批，2026-10-30，对齐
   * docs/20261030_cmdcode-provider-removal.md §5）：`true` = 该 provider 整体停发
   * （key 失效等运维摘除态），记录保留待重新启用。引擎语义 = **fail-closed**：
   * 链 tiering 全路径（全局链 / agent 链 / 储备层）一律不可被选——判定散列在
   * `ProviderRegistry` 各构建腿的 `disabled.getOrElse(false)` 守卫。缺省 None =
   * 未禁用（零行为变化铁律）。
   * 🔴 形状纪律同上：Option 形（deriveDecoder 不认默认值）。
   * 🔴 深合并存活面：同上方 unavailableWindows——provider 对象键，
   * `ConfigService.mergeConfig` 天然保留。
   */
  disabled: Option[Boolean] = None,
  /**
   * 该 provider 可同时「占坑」的 actor 上限（provider-concurrency 批，作者令
   * 2026-11-06：并发按 **actor** 计、在**派发那一刻**算一次——actor 的 fallback 链
   * 首落在本 provider 的在用 actor 数达到本上限时，下一个派发的 actor 链首顺延到
   * 链上的下一个 provider；此后该 actor 的链快照终生不重算，见
   * [[nebflow.llm.ProviderConcurrency]]）。缺省 None = **不限**（零行为变化：
   * 任何非 None 缺省都会改变既有部署的派发链首）。`<= 0` 非法 ⇒ 判定时当作
   * 不限（不许静默当 0 = 全拒，那会让链首永远落二档）。
   * 🔴 形状纪律同上：Option 形（deriveDecoder 不认默认值）。
   * 🔴 深合并存活面：同上方 unavailableWindows——provider 对象键，
   * `ConfigService.mergeConfig` 天然保留；前端 provider 编辑弹窗须显式携带。
   */
  maxConcurrentActors: Option[Int] = None,
  /**
   * 请求体 gzip 压缩（irical-stability 批 2026-12-01）：`true` = 该 provider 的
   * OpenAI 兼容面请求体整体 gzip（`Content-Encoding: gzip`）；`false` = 显式关闭；
   * 缺省 None = 按 host 自动（`Defaults.LlmRequestGzipHosts` 命中才开）。端点拒绝
   * （415 / 400 明说 encoding 不支持）⇒ 适配器实例内永久回退无压缩。
   * 🔴 形状纪律同上：Option 形（deriveDecoder 不认默认值）。
   * 🔴 深合并存活面：provider 对象键，`ConfigService.mergeConfig` 天然保留。
   */
  requestBodyGzip: Option[Boolean] = None,
  /**
   * provider 级额外 HTTP 头（protocol-compat 批，2026-11-01，作者实测令）。
   *
   * 事故：cmdcode 端点挂在 Cloudflare 后面，**无 User-Agent 的请求被边缘直接
   * 挡掉**——`HTTP 403 error code 1010`（Cloudflare 的 browser-signature 封禁），
   * 引擎侧只看到 403 → 判 Auth/永久 → provider 被摘除 → 归档注释写成「厂家重置
   * key 后启用」。**key 从来没死过**：同一请求换成 curl（自带 UA）立刻 200。
   *
   * 由此的硬纪律（[[nebflow.llm.providers.HttpHeaders]] 收口）：
   *   1. 所有协议路径的**每一个请求**都必须带一个诚实的 User-Agent；
   *   2. provider 可用本键追加/覆盖任意头（有的网关要 accept / anthropic-version
   *      / 自定义鉴权头）；
   *   3. 头的装配只有一处（两面共用），不允许某个 adapter 私自 header()。
   *
   * 形状：`{"user-agent":"...","accept":"application/json"}`。键大小写不敏感
   * （装配时归一为小写去重，provider 配置覆盖引擎缺省）。缺省 None = 只带引擎
   * 缺省头（零行为变化）。
   * 🔴 形状纪律同上：Option 形（deriveDecoder 不认默认值）。
   */
  headers: Option[Map[String, String]] = None,
  /** Exact full endpoint URL -> model ID -> allowed effort tiers; absence denies all. */
  effortAllowlist: Option[Map[String, Map[String, List[ThinkingEffort]]]] = None,
  /**
   * 隐式前缀缓存的**路由粘性键**能力（cache-attribution 修复批，2026-11-28）。
   *
   * OpenAI 兼容面是隐式前缀缓存：部分供应商额外接受 `prompt_cache_key`，用它把同一
   * 会话的请求钉到同一后端副本，命中稳定性更好。本键 = **显式能力声明**，缺省
   * `None` ⇒ **不发送**（零行为变化铁律）：
   *   · 不是所有兼容端点都认这个字段（严格校验的中转会 400），所以必须显式开；
   *   · 也没有「协议是 openai ⇒ 支持」这种推断——协议兼容不等于参数兼容
   *     （同 `reasoning_effort` 的既有教训），因此缺省关、由 provider 配置逐家开。
   * 开启后发送的值 = 该请求的 `sessionId`（会话内稳定、不含正文与密钥）。
   * 🔴 形状纪律同上：Option 形（deriveDecoder 不认默认值）。
   * 🔴 深合并存活面：provider 对象键，`ConfigService.mergeConfig` 天然保留；前端
   *    provider 编辑弹窗当前不携带本键 ⇒ 面板保存不会抹掉手写值（缺省关，故今日
   *    无影响；待面板补控制项时再加）。
   */
  promptCacheKey: Option[Boolean] = None
)

object ProviderConfig:
  given Decoder[ProviderConfig] = deriveDecoder[ProviderConfig]

case class ModelChainConfig(
  default: String,
  fallbacks: List[String] = Nil
)

object ModelChainConfig:

  given Decoder[ModelChainConfig] = Decoder.instance { c =>
    val defaultOpt = c.downField("default").as[Option[String]]
    val primaryOpt = c.downField("primary").as[Option[String]]
    val default = (defaultOpt, primaryOpt) match
      case (Right(Some(d)), _) => Right(d)
      case (Right(None), Right(Some(p))) => Right(p)
      case (Right(None), Right(None)) =>
        Left(io.circe.DecodingFailure("Missing field 'default' (alias 'primary' also accepted)", c.history))
      case (Left(err), _) => Left(err)
      case (_, Left(err)) => Left(err)
    for
      d <- default
      fallbacks <- c.downField("fallbacks").as[Option[List[String]]].map(_.getOrElse(Nil))
    yield ModelChainConfig(d, fallbacks)
  }

end ModelChainConfig

/**
 * One MCP server entry of the `mcpServers` map (mcp.json / nebflow.json).
 *
 * R3 (wait-timeout-fix, 2026-09-03 作者裁定②): `timeoutMs` — OPTIONAL
 * per-server tool-call ceiling in milliseconds, applied to `tools/call` only
 * (never to `initialize`/`tools/list`, which keep their fixed 30s
 * infrastructure-probe timeout). Semantics:
 *   - absent / null  → NO call timeout (default): the tool runs to
 *     completion like any built-in slow tool (Bash/Read); a truly wedged
 *     call is caught by the session-level backstops (no-progress ceiling /
 *     TaskStuckWatcher), replacing the removed blanket 120s client hard top.
 *   - set (e.g. 45000) → every tool of THIS server is capped at 45s; on
 *     expiry the call fails with the same error semantics as before
 *     (TimeoutException → ToolError "Error: timeout…" → next LLM turn).
 * Field naming follows the existing `stuckThresholdMs` convention
 * (milliseconds, camelCase). Decoder is derived — fully backward compatible
 * (existing configs without the field decode unchanged).
 */
case class McpServerConfig(
  command: Option[String] = None,
  args: Option[List[String]] = None,
  env: Option[Map[String, String]] = None,
  url: Option[String] = None,
  headers: Option[Map[String, String]] = None,
  enabled: Option[Boolean] = None,
  timeoutMs: Option[Long] = None,
  /**
   * stdio 子进程工作目录。插件 MCP（协议符合度批，Agent Plugins 1.0.0 §11.1-7
   * 「默认以插件根为子进程工作目录」）：插件装载校验把 cwd 归一为
   * ${PLUGIN_ROOT}/${PLUGIN_DATA} 占位形式，PluginMcpManager.acquire 启动前
   * 展开为绝对路径并注入缺省（= 插件根）。全局 nebflow.json MCP 配置此前无此
   * 字段（decoder 派生，缺省 None = 沿用进程 cwd，零行为变化）；若显式配置，
   * 相对路径按进程 cwd 解析（ProcessBuilder 自然语义）。
   */
  cwd: Option[String] = None
)

object McpServerConfig:
  given Decoder[McpServerConfig] = deriveDecoder[McpServerConfig]

  extension (cfg: McpServerConfig) def isEnabled: Boolean = cfg.enabled.getOrElse(true)

/**
 * Standalone search API config — the top-level `search` block of
 * nebflow.json (Tier 2a, P2 2026-08-25). The schema existed but was unwired
 * until P2: a paid search API is billed per call, SEPARATE from model token
 * quotas, so a model-quota DOWN must not take search down with it.
 *
 *   "search": { "provider": "zhipu", "apiKey": "<existing zhipu key>",
 *               "engine": "search_std", "baseUrl": "<optional override>",
 *               "enabled": true }
 *
 * `provider` selects the adapter (zhipu / bocha); `apiKey` reuses the
 * provider's existing key (zhipu: zero new key); `engine` picks the search
 * tier (search_std ¥0.01/call / search_pro …); `baseUrl` overrides the
 * endpoint (smoke tests point it at a local mock — the reason it exists);
 * `enabled=false` or a missing/empty apiKey skips Tier 2a entirely (graceful
 * degrade, existing users need zero migration).
 */
case class SearchProviderEntry(
  `type`: String = "",
  apiKey: String = "",
  baseUrl: Option[String] = None,
  plan: Option[String] = None
)

object SearchProviderEntry:

  given Decoder[SearchProviderEntry] = Decoder.instance { c =>
    for
      tpe <- c.getOrElse[String]("type")("")
      apiKey <- c.getOrElse[String]("apiKey")("")
      baseUrl <- c.get[Option[String]]("baseUrl")
      plan <- c.get[Option[String]]("plan")
    yield SearchProviderEntry(`type` = tpe, apiKey = apiKey, baseUrl = baseUrl, plan = plan)
  }
  given io.circe.Encoder[SearchProviderEntry] = deriveEncoder[SearchProviderEntry]

case class SearchConfig(
  provider: String = "",
  apiKey: String = "",
  engine: Option[String] = None,
  model: Option[String] = None,
  baseUrl: Option[String] = None,
  enabled: Option[Boolean] = None,
  keyRef: Option[String] = None,
  fetchProvider: Option[String] = None,
  fetchBaseUrl: Option[String] = None,
  fetchKeyRef: Option[String] = None,
  fetchApiKey: Option[String] = None,
  activeProvider: Option[String] = None,
  providers: Option[Map[String, SearchProviderEntry]] = None,
  plan: Option[String] = None
)

object SearchConfig:

  given Decoder[SearchConfig] = Decoder.instance { c =>
    for
      provider <- c.getOrElse[String]("provider")("")
      apiKey <- c.getOrElse[String]("apiKey")("")
      engine <- c.get[Option[String]]("engine")
      model <- c.get[Option[String]]("model")
      baseUrl <- c.get[Option[String]]("baseUrl")
      enabled <- c.get[Option[Boolean]]("enabled")
      keyRef <- c.get[Option[String]]("keyRef")
      fetchProvider <- c.get[Option[String]]("fetchProvider")
      fetchBaseUrl <- c.get[Option[String]]("fetchBaseUrl")
      fetchKeyRef <- c.get[Option[String]]("fetchKeyRef")
      fetchApiKey <- c.get[Option[String]]("fetchApiKey")
      activeProvider <- c.get[Option[String]]("activeProvider")
      providers <- c.get[Option[Map[String, SearchProviderEntry]]]("providers")
      plan <- c.get[Option[String]]("plan")
    yield SearchConfig(
      provider = provider,
      apiKey = apiKey,
      engine = engine,
      model = model,
      baseUrl = baseUrl,
      enabled = enabled,
      keyRef = keyRef,
      fetchProvider = fetchProvider,
      fetchBaseUrl = fetchBaseUrl,
      fetchKeyRef = fetchKeyRef,
      fetchApiKey = fetchApiKey,
      activeProvider = activeProvider,
      providers = providers,
      plan = plan
    )
  }
  given io.circe.Encoder[SearchConfig] = deriveEncoder[SearchConfig]

/**
 * Embedding 检索面配置节（task-rag 批 #1227 / §Batch 7）：顶层 `embedding` 块，
 * 驱动 OpenAI 兼容 embeddings 端点（`POST {baseUrl}/embeddings`）。
 *
 *   "embedding": { "enabled": true, "baseUrl": "https://api.openai.com/v1",
 *                  "model": "text-embedding-3-small", "keyRef": "openai-api-key",
 *                  "timeoutMs": 20000 }
 *
 * ==Every field is optional ON PURPOSE==
 * Form precedent = `SearchConfig`-style graceful degrade (all-optional): a
 * partially written block decodes to its defaults instead of failing the
 * whole service-config read.
 *
 * ==Graceful degrade (zero migration)==
 * `enabled` absent/false, or a missing `baseUrl`/`model`, or a `keyRef` that
 * resolves to no readable secret ⇒ the embedding face is OFF and task search
 * falls back to lexical matching — existing users need zero migration. 🔴
 * Absent means OFF is the SAFE default: the face sends task/notes text
 * off-machine.
 *
 * @param keyRef
 *   NAME of a secret under `~/.nebflow/secrets/` (the pointer reference form:
 *   the config stores a POINTER, never a value; resolved by the consumer).
 * @param timeoutMs
 *   Per embeddings-call deadline. None → 20000.
 */
case class EmbeddingConfig(
  enabled: Option[Boolean] = None,
  baseUrl: Option[String] = None,
  model: Option[String] = None,
  keyRef: Option[String] = None,
  timeoutMs: Option[Long] = None
):
  /**
   * Toggle semantics: absent means OFF is the safe default for a face that
   * sends task text off-machine.
   */
  def isEnabled: Boolean = enabled.getOrElse(false)

object EmbeddingConfig:
  given Decoder[EmbeddingConfig] = deriveDecoder[EmbeddingConfig]

/**
 * LLM provider 自适应并发限流器配置节（429 反应式并发闸批，作者令
 * 2026-10-29 21:32）——`nebflow.json` 的 `llm.adaptiveThrottle` 块：
 *
 *   "llm": { "providers": { ... },
 *            "adaptiveThrottle": { "enabled": true,
 *                                  "factors": [0.9, 0.7, 0.5],
 *                                  "hardFloor": 2,
 *                                  "quietWindowMs": 300000,
 *                                  "accountUpstreamCodes": ["1302"],
 *                                  "accountTextMarkers": ["您的账户已达到速率限制"] } }
 *
 * ==Every field is optional ON PURPOSE==
 * Form precedent = `SearchConfig`（全字段可选、半节解码为缺省而非抛——防
 * GatewayMain 走 crash-recovery 用 `{}` 快照打回 nebflow.json）。
 *
 * ==总闸缺省关 = 零行为变化==
 * `enabled` absent/false ⇒ 限流器整体旁路（acquire 纯透传、零状态、零日志），
 * 既有 retry/health 时间维路径逐字节现状。热读：每次过闸/信号/回松现读，配置
 * 改动即刻生效，无重启门槛。状态机与闸机制见 `nebflow.llm.AdaptiveThrottle`。
 *
 * @param factors
 *   降档因子阶梯（0-1 开区间，解析时降序去重、整数百分比化）。缺省
 *   0.9/0.7/0.5（作者语义：90% → 70% → 50% → 硬下限）。
 * @param hardFloor
 *   硬下限并发（≥1）。缺省 2（作者建议 1–2）。硬下限仍 429 ⇒ 交给既有
 *   health-DOWN 退避路径，闸不再降档。
 * @param quietWindowMs
 *   静默窗（≥1000ms）：窗内无账户级 429 ⇒ 回松一档（每档消耗一个观察窗）。
 *   缺省 300000（5min，作者建议 5–10min）。
 * @param accountUpstreamCodes
 *   账户级 429 的上游码判定集（`"code":"<c>"` / ` [<c>]` 形）。缺省
 *   `["1302"]`（zhipu 实证形态；Fallback.QuotaUpstreamCodes 同「只增确证
 *   语义的码」纪律）。
 * @param accountTextMarkers
 *   账户级 429 的响应体文本标记。缺省 zhipu 文案「您的账户已达到速率限制」。
 */
case class AdaptiveThrottleConfig(
  enabled: Option[Boolean] = None,
  factors: Option[List[Double]] = None,
  hardFloor: Option[Int] = None,
  quietWindowMs: Option[Long] = None,
  accountUpstreamCodes: Option[List[String]] = None,
  accountTextMarkers: Option[List[String]] = None
):
  /**
   * Toggle semantics: absent means OFF is the safe default — the gate sits on
   * EVERY model call's hot path, and a concurrency cap is a behavior change
   * even before the first 429.
   */
  def isEnabled: Boolean = enabled.getOrElse(false)

object AdaptiveThrottleConfig:
  given Decoder[AdaptiveThrottleConfig] = deriveDecoder[AdaptiveThrottleConfig]

/**
 * 生图 provider 子节（imagegen 双层批 2026-10-24）——`imagegen.providers.<name>` 项。
 *
 * 🔴 凭据纪律（embedding 同先例）：`keyRef` 是数据根 `secrets/` 下的**名字**
 * （指针，不落值）；解析方现读在位性，缺件/空/不可读 ⇒ 该 provider 腿自动关。
 */
case class ImageGenProviderConfig(
  `type`: String,
  model: String,
  baseUrl: Option[String] = None,
  keyRef: Option[String] = None,
  timeoutMs: Option[Long] = None
)

object ImageGenProviderConfig:
  given Decoder[ImageGenProviderConfig] = deriveDecoder[ImageGenProviderConfig]

/**
 * 生图面顶层节（imagegen 双层批 2026-10-24）——nebflow.json 顶层 `imagegen` 块：
 *
 *   "imagegen": { "enabled": true, "defaultProvider": "zhipu",
 *                 "providers": { "zhipu": { "type": "cogview", "model":
 *                   "cogview-3-flash", "keyRef": "zhipu-api-key" } } }
 *
 * ==Graceful degrade (zero migration)==：`enabled` 缺省 false——面把 prompt 文本送出
 * 本机，缺省必须关（同 `embedding` 方向）。
 */
case class ImageGenConfig(
  enabled: Option[Boolean] = None,
  defaultProvider: Option[String] = None,
  providers: Option[Map[String, ImageGenProviderConfig]] = None
):
  def isEnabled: Boolean = enabled.getOrElse(false)

object ImageGenConfig:
  given Decoder[ImageGenConfig] = deriveDecoder[ImageGenConfig]

/**
 * Delegate 判定机 utility model 配置节（worktree-judge-fifo 批 #1224 增补 §一/§3.1
 * —— SmallJudge 的「新可配 utility model」）: 顶层 `judge` 节，全字段可选。
 *
 * @param utilityModel
 *   SmallJudge（LLM 兜底腿）的模型 ref（`providerId/modelId` 形态）。None =
 *   缺省口径「全局候选链整链」（fail-open 根因修复批 2026-10-29 判定机同族刀：
 *   从「根链首选」升为整链遍历——已配且可解则该候选钉首位＋去重）。
 * @param timeoutMs
 *   判定调用时限（worktree 判定与终态三态判定共用）。None → 默认 30s（判定
 *   有界：spawn 腿与终态腿都绝不因判定机长悬）。
 */
case class JudgeConfig(
  utilityModel: Option[String] = None,
  timeoutMs: Option[Long] = None
)

object JudgeConfig:
  given Decoder[JudgeConfig] = deriveDecoder[JudgeConfig]

/**
 * Collaboration-sync remote 节（batch78 三裁②，BA:330 移出＋参数化）：顶层
 * `collabSync` 节。`remoteUrl` 缺省 `None` ⇒ dispatcher 提示词的协作同步句
 * 整句不渲染（零本地信息缺省面）；配置存在时渲染同步句（句内 remote 名取
 * 配置键名段 `collabSync`，非硬编码）。渲染时现读（BuiltinAgents.DispatcherPrompt
 * 为 def）＋fail-safe（配置读失败等同未配置）。全字段可选：半节解码为缺省
 * 而非抛（同 `judge` 节教训）。
 */
case class CollabSyncConfig(
  remoteUrl: Option[String] = None
)

object CollabSyncConfig:
  given Decoder[CollabSyncConfig] = deriveDecoder[CollabSyncConfig]

/**
 * Stream watchdog thresholds override (flow-node supervision P3, 2026-08-26):
 * llm.streamTimeouts { firstTokenSec, inactivitySec, noProgressSec } — each
 * independently optional; None → Defaults. Applied at boot (LlmInterface
 * .applyStreamTimeouts in GatewayMain); config changes take effect on restart.
 */
case class StreamTimeoutsConfig(
  firstTokenSec: Option[Int] = None,
  inactivitySec: Option[Int] = None,
  noProgressSec: Option[Int] = None
)

object StreamTimeoutsConfig:
  given Decoder[StreamTimeoutsConfig] = deriveDecoder[StreamTimeoutsConfig]

case class ServiceLlmConfig(
  // provider 缺失 → 空映射 = 未配置 LLM 的合法中间态（种子写 plugins.trust
  // 时可能只落 plugins 键、无 llm 节；解码缺省此处，见 NebflowServiceConfig.llm）。
  providers: Map[String, ProviderConfig] = Map.empty,
  /**
   * #339 D-b：llm.model 已退役——默认模型唯一来源是 Nebula 主链（agent.json
   * `model` 键；未配 = provider 推导种子链，SchemePolicy 单点）。Option 化的
   * schema 仅容忍存量文件的 llm.model 节（可解析但被忽略）。
   */
  model: Option[ModelChainConfig] = None,
  /**
   * **fallback 链单一源**（config-single-source 批，作者裁定①③ 2026-11-05）：
   * `llm.fallback = {"preferred": "<provider>/<model>", "fallbacks": [...]}` ——
   * 与 agent.json 的 `model` 键同一词汇，写进本文件后即**唯一真相**：
   *   · 有至少一个 ref ⇒ 全局候选链就是它（顺序 = 文件顺序），不再由代码常量
   *     或侧车文件决定（见 [[nebflow.llm.ProviderRegistry.getCandidatesUnfiltered]]）；
   *   · 缺省（None）⇒ 零行为变化：仍走 Nebula 侧车 / provider 推导种子链；
   *   · 引用不存在的 provider/model ⇒ 启动时 WARN（[[FallbackChain.validate]]），
   *     不静默跳过。
   * 形状纪律：Option 形（deriveDecoder 不认 case class 默认值）。
   */
  fallback: Option[AgentModelConfig] = None,
  streamTimeouts: Option[StreamTimeoutsConfig] = None,
  /**
   * LLM provider 自适应并发限流器（429 反应式并发闸批，作者令 2026-10-29 21:32）
   * ——见 [[AdaptiveThrottleConfig]]。`None` = 未配置 ⇒ 限流器整体旁路（缺省关 =
   * 零行为变化）；全字段可选，半节解码为缺省而非抛。热读：
   * 过闸点每次现读 `cfgRef`，改配置即刻生效。
   */
  adaptiveThrottle: Option[AdaptiveThrottleConfig] = None,
  /**
   * Small decision call route overrides. Example:
   * `"decisionRoutes":{"plugin-allocation":{"preferred":"provider/model"},"rerank":{"preferred":"provider/model"}}`.
   * Missing call type inherits Nebula's current primary route. `judge.utilityModel`
   * remains a compatible legacy override for the delegate-judge call.
   */
  decisionRoutes: Option[Map[String, AgentModelConfig]] = None
)

object ServiceLlmConfig:
  given Decoder[ServiceLlmConfig] = deriveDecoder[ServiceLlmConfig]

/**
 * 全局思考配置（`nebflow.json` 顶层 `thinkingConfig` 节）。
 *
 * thinking-config 批（2026-10-28，设计 §4.1/§4.3）：旧键名、字段、缺省全部
 * 不动——本节语义降格为三层继承的「全局缺省层」（继承基座）。新增两个可选
 * 字段：`effort`（产品档位，effort 型 wire 的档位来源）与 `clearThinking`
 * （仅 GLM 保留式思考消费）。decoder 手写容忍缺字段；encoder 手写省略 None
 * 字段 ⇒ 未配新字段时广播/落盘 JSON 与旧形态逐字节一致。
 *
 * @param enabled
 *   off 的唯一表示（产品档位里的 off 收敛到开关位，避免同一语义两处表示）。
 *   注意：强制思考模型（ThinkingKind.Toggle）的 off 在 wire 上兜底按 enabled 发。
 * @param budgetTokens
 *   旧字段语义不变：budget 型 wire（Anthropic ≤4.5 兜底）的数值来源 +
 *   max_tokens 推导输入；对 effort 型面仅作继承基座输入，不再是唯一旋钮。
 * @param effort
 *   产品档位 low|medium|high|max（三层继承逐字段就近）。三档面映射
 *   medium→high 单点 = EffortWire.threeTier。
 * @param clearThinking
 *   GLM 保留式思考（`thinking.clear_thinking:false`）——仅显式配置时上线。
 */
case class ThinkingConfig(
  enabled: Boolean = true,
  budgetTokens: Int = 32000,
  effort: Option[ThinkingEffort] = None,
  clearThinking: Option[Boolean] = None
)

object ThinkingConfig:

  /**
   * 手写 encoder：省略 None 字段——旧值（未配 effort/clearThinking）落盘与
   * 广播 JSON 与 deriveEncoder 旧形态逐字节一致（零破坏硬约束）。
   */
  given io.circe.Encoder[ThinkingConfig] = io.circe.Encoder.instance { tc =>
    val base: List[(String, Json)] = List(
      "enabled" -> tc.enabled.asJson,
      "budgetTokens" -> tc.budgetTokens.asJson
    )
    val extra: List[(String, Json)] = List(
      tc.effort.map(e => "effort" -> e.asJson),
      tc.clearThinking.map(c => "clearThinking" -> c.asJson)
    ).flatten
    io.circe.Json.obj((base ++ extra)*)
  }

  given io.circe.Decoder[ThinkingConfig] = io.circe.Decoder.instance { c =>
    for
      enabled <- c.downField("enabled").as[Option[Boolean]].map(_.getOrElse(true))
      budgetTokens <- c.downField("budgetTokens").as[Option[Int]].map(_.getOrElse(32000))
      effort <- c.downField("effort").as[Option[ThinkingEffort]]
      clearThinking <- c.downField("clearThinking").as[Option[Boolean]]
    yield ThinkingConfig(enabled, budgetTokens, effort, clearThinking)
  }

  /**
   * Convert to the raw JSON shape expected by LLM adapters (e.g. Anthropic extended thinking).
   *
   * 语义形态（thinking-config 批起）：enabled → budget 语义载体
   * `{"type":"enabled","budget_tokens":N}`；disabled → `Json.Null`（= 语义 off）。
   * **线上形态由 adapter 按能力类翻译**（AnthropicAdapter.wireThinkingFragment
   * 单点）：off 在 Budget/Toggle/EffortTopLevel 类上省略键（不再发
   * `"thinking": null`），EffortAnthropic 类发 `{"type":"disabled"}`。
   */
  def toLlmJson(tc: ThinkingConfig): io.circe.Json =
    if tc.enabled then
      val base = List("type" -> "enabled".asJson, "budget_tokens" -> tc.budgetTokens.asJson)
      val extra = List(
        tc.effort.map(e => "effort" -> e.asJson),
        tc.clearThinking.map(c => "clearThinking" -> c.asJson)
      ).flatten
      io.circe.Json.obj((base ++ extra)*)
    else io.circe.Json.Null

  /**
   * 四修④（2026-10-07 修复令）：worker 侧思考预算帽（纯函数——spec 判红锚）。
   * 派生会话（depth>0）不得继承根会话被用户调高的 thinking 预算——钳到
   * [[Defaults.SubagentThinkingBudgetCap]]（32000，UI 客户端缺省形态）以下；
   * 低于帽的配置原样通过（只设上限，不抬线下）。enabled=false 时预算字段
   * 照钳不误——本函数维护的单一不变式是「worker 预算 ≤ 帽」，与开关无关
   * （关着的时候字段不出口，但也不该滞留超帽值待人翻转开关）。
   */
  def cappedForSubagent(tc: ThinkingConfig): ThinkingConfig =
    if tc.budgetTokens > Defaults.SubagentThinkingBudgetCap then
      tc.copy(budgetTokens = Defaults.SubagentThinkingBudgetCap)
    else tc
end ThinkingConfig

case class NebflowServiceConfig(
  // 2026-09-07 插件信任持久化修复：llm 缺省 = 未配置 LLM 的合法中间态。种子在
  // 冷启动（空 home）把 plugins.trust 写进一个无 llm 节的配置（mutateNebflowJson
  // 首写 Json.obj() 骨架）；若无缺省，重启时 decode 抛 "Missing required field
  // '.llm'" → GatewayMain 走 crash-recovery → restoreLatest 用冷启动期的 {} 快照
  // 打回 → 信任表被抹掉。配合 Config.ensureLlmDefaults 缺省注入 + 本默认值，使
  // 该形态解码为 defaultServiceConfig 等价物，不再触发恢复。
  llm: ServiceLlmConfig = ServiceLlmConfig(providers = Map.empty),
  mcpServers: Option[Map[String, McpServerConfig]] = None,
  search: Option[SearchConfig] = None,
  thinkingConfig: Option[ThinkingConfig] = None,
  // P0 阶段 3（2026-08-18）：TaskStuckWatcher 卡死判定阈值（ms）。
  // None → Defaults.StuckThresholdMs（10min）。显式配置可收紧（测试/调试）。
  stuckThresholdMs: Option[Long] = None,
  /**
   * 冻结调度（freeze-schedule，#337 黑名单语义）：顶层 workSchedule 节原样 JSON
   * （键名保留前端契约，语义=冻结时段，支持跨午夜）——FreezeSchedule.load
   * fail-safe 解析（非法配置视为关闭）。updateConfig 深合并保留未提及顶层键。
   */
  workSchedule: Option[io.circe.Json] = None,
  /**
   * Bash 卡死防护（#26 前台直跑）：bashBackgroundHardTimeoutMs（默认 30min
   * 硬超时起点）、bashStuckWindowSec（默认 120s 停滞窗口）、
   * bashHealthCheckIntervalSec（默认 30s 健康检查间隔，测试/冒烟可注入小值
   * 加速验证）——只服务显式 run_in_background 后台任务。None → Defaults 值。
   *
   * main-agent-nonblocking 批（2026-10-21 作者裁定）新增
   * `bashForegroundWaitBudgetMs`：前台等待预算 ms（默认 300s，作者可调）——
   * 前台命令超预算即自动转后台（不杀、完成照旧通知），主 agent 前台零阻塞。
   * 实例级一份（→ BashResilienceConfig.foregroundWaitBudgetMs → 全部会话）。
   */
  bashBackgroundHardTimeoutMs: Option[Long] = None,
  bashStuckWindowSec: Option[Int] = None,
  bashHealthCheckIntervalSec: Option[Int] = None,
  bashForegroundWaitBudgetMs: Option[Long] = None,
  /**
   * 工具结果 TTL 清理（#341，tool-result-ttl 设计件）：顶层
   * toolResultTtl 节原样 JSON——ToolResultTtlConfig.load fail-safe 解析（非法
   * 配置视为关闭）。默认关（enabled=false）。request-only 清理，会话文件不动。
   */
  toolResultTtl: Option[io.circe.Json] = None,
  /**
   * 缓存治理节（cache-keepwarm 批 2026-11-28，设计
   * `openspec/changes/cache-keepwarm-cold-compaction/design.md` §4.4）：顶层
   * `cacheGovernance` 节原样 JSON——`CacheGovernanceConfig.load` fail-safe 解析
   * （缺节/非法 ⇒ 缺省 = 保温 shadow、冷压关闭 ⇒ **零真实请求**）。
   * 三个子节：`pricingByModel`（按 provider/model/route 的价格与 TTL）、
   * `keepWarm`（保温调度）、`coldPreCompact`（冷态小模型预压缩）。
   */
  cacheGovernance: Option[io.circe.Json] = None,
  /**
   * 执行环境 provider 配置节（§G.1；拆围栏批 S3 起语义 = design §4.2 的
   * `sandbox.provider`）：顶层 sandbox 节原样 JSON——SandboxConfig.load fail-safe
   * 解析（absent → 缺省 provider=host / enabled=true）。provider 取值非法或
   * container/auto 未实现 ⇒ 显式失败（不静默回落宿主执行）；enabled=false 保留为
   * 旧行为回退点（§4.5）。
   */
  sandbox: Option[io.circe.Json] = None,
  /**
   * LLM 日志记录开关持久化（2026-09-13「默认关」批，D-A）：顶层 `llmLog` 节
   * 原样 JSON——`LlmLogWriter.loadEnabled` fail-safe 解析（缺失 / 非法 ⇒ None
   * ⇒ 保持默认关）。None（既有安装无落盘值）与 `{"enabled":false}` 行为等价；
   * 仅用户显式开/关（WS `setLlmLog`）才写入本键。
   */
  llmLog: Option[io.circe.Json] = None,
  /**
   * daemon 配置面板（daemonpanel Phase A）的顶层 `daemonPanel` 节原样 JSON。
   * 现读唯一消费者 = `DaemonPanelSchema.allowWeb`：`kind:"web"` 逃生口**默认
   * 关闭**，只有本节显式 `{"allowWeb":true}` 才生效（缺省/非法 ⇒ 拒绝，fail-closed）。
   * 开关本身是作者动作，agent 改它会留下可见 diff。无效值不影响其它键解码。
   */
  daemonPanel: Option[io.circe.Json] = None,
  /**
   * 受保护的人类权威文件清单（authoritative-diff 批）：顶层 `authoritativeFiles` 节，
   * 支持字符串数组或 `{"paths":[...],"includeDefaults":true}` 对象。缺省 = 默认清单
   * （各仓根 `AGENTS.md`、数据根 `Soul.md` / `User.md`）。
   */
  authoritativeFiles: Option[io.circe.Json] = None,
  /**
   * Delegate 判定机 utility model 节（worktree-judge-fifo 批 #1224 增补）——见
   * [[JudgeConfig]]。`None` = 未配置 ⇒ SmallJudge 走「全局候选链整链」缺省
   * （2026-10-29 判定机同族刀：从「根链首选」升为整链遍历）；全字段可选，
   * 半节解码为缺省而非抛。jev-retire 批（2026-11-16）起顶层 `jev` 节整体退役
   * ——旧文件残留的 `jev` 块被解码器忽略（零迁移），不再有任何读点。
   */
  judge: Option[JudgeConfig] = None,
  /**
   * Collaboration-sync remote 节（batch78 三裁②，BA:330 移出＋参数化）——见
   * [[CollabSyncConfig]]。`None` = 未配置 ⇒ dispatcher 提示词的协作同步句整句
   * 不渲染；渲染时现读，配置改动即席生效（无重启门槛）。
   */
  collabSync: Option[CollabSyncConfig] = None,
  /**
   * Embedding 检索面节（task-rag 批 #1227 / §Batch 7）——见 [[EmbeddingConfig]]。
   * `None` = 未配置 ⇒ embedding 面关、任务检索走词法降级（零迁移）；全字段
   * 可选，半节解码为缺省而非抛（同 `judge` 节教训）。
   */
  embedding: Option[EmbeddingConfig] = None,
  /**
   * 生图面节（imagegen 双层批 2026-10-24）——顶层 `imagegen` 块。`None` = 未配置 ⇒
   * 生图面关（腿①工具提交即给可行动配置文案；腿②路由 503——零迁移安全缺省，方向
   * 同 `embedding`）；全字段可选、半节解码为缺省而非抛。
   * 适配器形态按协议划分：`cogview` / `openai-images`（gpt-image-1 与一切 OpenAI
   * 兼容 images 端点，含豆包 Seedream/火山方舟兼容模式）/ `imagen`（预留位）。
   */
  imagegen: Option[ImageGenConfig] = None,
  /**
   * 消息身份牌机制节（msgtokens 批 2026-10-31，作者拍板③）——顶层 `msgTokens` 块。
   * `None` = 未配置 ⇒ 机制开（铸牌 / reminder 宣告 / 投递前消解全活）——与
   * `plugins.enabled` 同向（缺席=开）：本机制是实例内引擎侧机制，安全面不依赖默认关；
   * 运行时是热读（MsgTokenRegistry.enabledFromConfig，GlobalSafety 同款形态），本
   * 类型化节主要服务 GET /api/config 透传可见与 PATCH 深合并可写。
   */
  msgTokens: Option[MsgTokensConfig] = None,
  /**
   * Delegate 引擎开关节（dispatcher-seal 批 2026-11-18）——顶层 `delegate` 节原样
   * JSON——[[nebflow.core.delegate.DispatcherSeal]] fail-safe 解析：键
   * `dispatcherMode` = `"sealed"`（缺省：节/键缺失与非法词都落这里，fail-closed）/
   * `"enabled"`（恢复 dispatcher 派发）。派发点热读，改动即席生效；本批只封「新
   * 派发入口」，dispatcher 实现与读面一行不动。旧 `delegate.dualMode` 键在该节内
   * 残留不影响解码（原样 JSON，无 schema）。
   */
  delegate: Option[io.circe.Json] = None,
  delegateProgressNotifications: Option[Boolean] = None,
  /**
   * 账本双库与 Memory 地图合流配置节（§6.2 五项待裁定参数 + 各阶段回滚开关）。
   * 缺席 = 使用设计稿建议默认值；所有开关与权重均可热配置与独立回滚。
   */
  memoryMerge: Option[MemoryMergeConfig] = None,
  /**
   * 账号级同步节（去主机化 · 期 3-A，作者 2026-12-05 14:51 裁定「分钟级」）——顶层
   * `sync` 节原样 JSON，[[nebflow.gateway.AccountSyncPoll.configuredPollSec]] fail-safe
   * 解析：键 `pollSec` = 轮询周期秒数，缺省 60、**钳位下限 30**（配小于 30 一律按 30
   * 生效，防止退化成秒级轮询把中心打爆）。缺失 / 非法 ⇒ 全部取缺省（零迁移）。
   */
  sync: Option[io.circe.Json] = None,
  /**
   * 跨设备控制台持久缓存配置节（[[CrossDeviceCacheConfig]]）：含 `privateFileCacheEnabled`、
   * `messageCacheEnabled`、`diskBudgetBytes`、`maxEntryBytes`、`allowedOrigins`。缺省全开。
   */
  crossDeviceCache: Option[io.circe.Json] = None
)

/**
 * 账本双库与 Memory 地图合流可配置项（§6.2 待裁定项 + 回滚开关）。
 * 所有字段均可选，缺席时取设计稿建议默认值。
 */
case class MemoryMergeConfig(
  // 阶段一：活跃任务列表注入与回滚开关（§6.2 #1）
  activeInjectionEnabled: Option[Boolean] = None,
  activeTopN: Option[Int] = None,
  activeMaxChars: Option[Int] = None,
  activeUrgencyWeight: Option[Double] = None,
  activeImportanceWeight: Option[Double] = None,
  activeRecencyWeight: Option[Double] = None,
  // 阶段二：压缩边界小 LLM 提炼开关与模型预算（§6.2 #4）
  extractionEnabled: Option[Boolean] = None,
  extractionModel: Option[String] = None,
  extractionConfidenceThreshold: Option[Double] = None,
  // 阶段三：提醒频率与存量回填策略（§6.2 #2, #3, #4）
  reminderEnabled: Option[Boolean] = None,
  reminderOverdueMode: Option[String] = None,
  reminderLowImportanceSilent: Option[Boolean] = None,
  backfillStaleOpenDefaultPhase: Option[String] = None,
  backfillStaleDaysThreshold: Option[Int] = None,
  backfillMaxConcurrency: Option[Int] = None,
  backfillTokenBudget: Option[Int] = None,
  // 阶段四：Memory.md 地图启用与词法白名单守卫（§6.2 #5）
  memoryMapEnabled: Option[Boolean] = None,
  memoryMapLexicalGuardEnabled: Option[Boolean] = None
):
  def isActiveInjectionEnabled: Boolean = activeInjectionEnabled.getOrElse(true)
  def resolvedActiveTopN: Int = activeTopN.filter(_ > 0).getOrElse(20)
  def resolvedActiveMaxChars: Int = activeMaxChars.filter(_ >= 200).getOrElse(2500)
  def resolvedUrgencyWeight: Double = activeUrgencyWeight.filter(_ >= 0.0).getOrElse(0.5)
  def resolvedImportanceWeight: Double = activeImportanceWeight.filter(_ >= 0.0).getOrElse(0.3)
  def resolvedRecencyWeight: Double = activeRecencyWeight.filter(_ >= 0.0).getOrElse(0.0)
  def isExtractionEnabled: Boolean = extractionEnabled.getOrElse(false)

  def resolvedConfidenceThreshold: Double =
    extractionConfidenceThreshold.filter(v => v >= 0.0 && v <= 1.0).getOrElse(0.6)
  def isReminderEnabled: Boolean = reminderEnabled.getOrElse(false)
  def resolvedReminderOverdueMode: String = reminderOverdueMode.getOrElse("daily")
  def isReminderLowImportanceSilent: Boolean = reminderLowImportanceSilent.getOrElse(false)

  def resolvedBackfillStaleOpenDefaultPhase: String =
    backfillStaleOpenDefaultPhase.getOrElse("waiting-author")
  def resolvedBackfillStaleDaysThreshold: Int = backfillStaleDaysThreshold.filter(_ > 0).getOrElse(30)
  def resolvedBackfillMaxConcurrency: Int = backfillMaxConcurrency.filter(_ > 0).getOrElse(4)
  def resolvedBackfillTokenBudget: Int = backfillTokenBudget.filter(_ > 0).getOrElse(500000)
  def isMemoryMapEnabled: Boolean = memoryMapEnabled.getOrElse(false)
  def isMemoryMapLexicalGuardEnabled: Boolean = memoryMapLexicalGuardEnabled.getOrElse(false)

object MemoryMergeConfig:
  given Decoder[MemoryMergeConfig] = deriveDecoder
  val Default: MemoryMergeConfig = MemoryMergeConfig()

  def current(): MemoryMergeConfig =
    try Config.loadServiceConfig().memoryMerge.getOrElse(Default)
    catch case _: Throwable => Default

/**
 * 消息身份牌机制开关（msgtokens 批）——nebflow.json 顶层 `msgTokens` 块。
 * 缺席 = 开（作者拍板③； contrast `embedding.enabled`，那面朝机器外发，安全方向相反）。
 */
case class MsgTokensConfig(enabled: Option[Boolean] = None):
  def isEnabled: Boolean = enabled.getOrElse(true)

object MsgTokensConfig:
  given Decoder[MsgTokensConfig] = deriveDecoder

object NebflowServiceConfig:
  given Decoder[NebflowServiceConfig] = deriveDecoder[NebflowServiceConfig]

object Config:
  // def (not val): PathUtil.dataRoot and the config-file dual-read must be
  // resolved per access — an object val would freeze the first-touched
  // dataRoot and break test isolation (setDataRoot after first access).
  def NebflowHome: os.Path = PathUtil.dataRoot
  def DefaultConfigPath: os.Path = PathUtil.configJsonReadPath(NebflowHome)

  /** When true, skip opening the browser on startup (shared single source for cli & gateway). */
  @volatile private var _noBrowser: Boolean = false
  def setNoBrowser(v: Boolean): Unit = _noBrowser = v
  def noBrowser: Boolean = _noBrowser

  /**
   * 配置文件显式 `port` 键（双生分家批 2026-10-31，作者裁定「config 支持显式
   * port 键并写进文档」）：读 `<dataRoot>/<configFileName>`（`nebflow.json`，
   * dual-read 惯例经 `Config.DefaultConfigPath`）顶层的**JSON 数字** `port`。
   *
   * 下沉到 shared（层级红线：core→gateway 反向边，见 scripts/check-scala-layers.mjs）：
   * gateway 的 `GatewayConfig.configFilePort` 委托此处，core 侧（AutoStartService）
   * 直接取本函数，单一实现不另抄。
   *
   * 容忍纪律：文件缺失 / 空 / `{}` / 非法 JSON / 非数字（含数字字符串——circe
   * 对 `"6199"` 这类字面宽容解码，此处显式只认 `asNumber`，与文档「整数」口径
   * 一致）/ 越界 —— 一律 `None` 回落下一链腿，**绝不抛错**（端口门是启动前第
   * 一道闸，配置面的故障由稍后的 `Config.loadServiceConfig` 大声报出，不在此
   * 提前炸）。越界/零值由端口解析链的 `Port.fromInt` + 正值闸丢弃。
   */
  def configFilePort(): Option[Int] =
    try
      val path = DefaultConfigPath
      if !os.exists(path) then None
      else
        val raw = os.read(path).trim
        if raw.isEmpty || raw == "{}" then None
        else
          parse(raw).toOption
            .flatMap(_.hcursor.downField("port").focus.flatMap(_.asNumber).flatMap(_.toInt))
    catch case _: Exception => None

  /**
   * 配置文件整读（`<dataRoot>/<brand>.json`；缺失/空/`{}`/非法 ⇒ None，各键独立回落，
   * 与 [[configFilePort]] 同纪律）。static-layers-fix 批（2026-12-02）自 cli.JvmHeapPlan
   * 下沉：core/AutoStartService（guard.enabled 读面）与 cli/JvmArgsCommand、DaemonSpawn
   * 两侧共用同一读面——cli 层不是 core 的合法上游，单源落 shared 底层
   * （configFilePort 下沉同款先例）。
   */
  def readConfigJson(): Option[io.circe.Json] =
    try
      val path = DefaultConfigPath
      if !os.exists(path) then None
      else
        val raw = os.read(path).trim
        if raw.isEmpty || raw == "{}" then None
        else parse(raw).toOption
    catch case _: Throwable => None

  private val envVarLogger = nebflow.shared.NebflowLogger.forName("nebflow.config")

  def resolveEnvVars(str: String): String =
    """\$\{([^}]+)\}""".r.replaceAllIn(
      str,
      m =>
        val key = m.group(1)
        sys.env.get(key) match
          case Some(value) => java.util.regex.Matcher.quoteReplacement(value)
          case None =>
            envVarLogger.infoSync(
              "Environment variable $" + key + " not found in config value, replacing with empty string"
            )
            ""
    )

  def parseModelRef(ref: String): (String, String) =
    val idx = ref.indexOf('/')
    if idx == -1 then throw new IllegalArgumentException(s"Invalid model ref \"$ref\", expected \"providerId/modelId\"")
    (ref.take(idx), ref.drop(idx + 1))

  def loadServiceConfig(configPath: Option[String] = None): NebflowServiceConfig =
    val path = configPath match
      case Some(p) => os.Path(p, os.pwd)
      case None => DefaultConfigPath

    if !os.exists(path) then defaultServiceConfig
    else
      val raw = os.read(path).trim
      if raw.isEmpty || raw == "{}" || raw.replace("\n", "").replace("\r", "").trim == "{}" then defaultServiceConfig
      else loadFromJson(raw)

  private def loadFromJson(raw: String): NebflowServiceConfig =
    val json = parse(raw) match
      case Right(j) => j
      case Left(err) => throw new RuntimeException(s"Invalid JSON in config: ${err.message}")

    // Resolve env vars in JSON string values
    val resolvedJson = resolveEnvVarsInJson(json)
    // 2026-09-07 插件信任持久化修复：合法中间态（种子写 plugins.trust 时可能无
    // llm 节、或 llm 无 providers）缺省注入，使解码成功而非抛
    // "Missing required field '.llm'"——否则 GatewayMain 走 crash-recovery 用
    // 冷启动期的 {} 快照打回 nebflow.json，信任表被抹掉。
    val normalized = normalizeConfigJson(resolvedJson)

    normalized.as[NebflowServiceConfig] match
      case Right(cfg) => cfg
      case Left(err) =>
        val path = io.circe.CursorOp.opsToPath(err.history)
        throw new RuntimeException(s"Config parse error at '$path': ${err.message}")

  end loadFromJson

  /**
   * 仅当 llm 节缺席、或 llm 存在但 providers 缺席时补一个空 providers；
   * 其余字段（含非法形态）原样保留——非法形态仍会正常解码失败，不被掩盖。
   *
   * 🔴 公开（而非 private）：任何**从原始 JSON 直接解**
   * `NebflowServiceConfig` 的调用点都必须先过这里，否则冷启动中间态
   * （种子只写 `plugins.trust`、无 `llm` 节）会因 `deriveDecoder` **不认**
   * case class 默认值而解失败。实测缺陷（personal-agent 批）：WS 面
   * `getOnboardingModels` 直接 raw-as 解码 ⇒ 全新 home 上回
   * `{type:"error","message":"current config is unreadable"}`，引导的模型步骤
   * 在主路径（首装）上直接断掉。单一实现对源 = [[loadFromJson]] 亦走本函数。
   */
  private[nebflow] def ensureLlmDefaults(json: Json): Json =
    json.asObject match
      case None => json
      case Some(obj) =>
        val llmNorm = obj("llm") match
          case None =>
            // 顶层无 llm 节（种子中间态）：注入空 providers 的 llm
            Json.obj("providers" -> Json.obj())
          case Some(l) =>
            l.asObject match
              case Some(llmObj) if !llmObj.contains("providers") =>
                Json.fromJsonObject(llmObj.add("providers", Json.obj()))
              case _ => l // 已含 providers 或非对象 → 原样
        Json.fromJsonObject(obj.add("llm", llmNorm))

  /**
   * Full load-time normalization (single entry for every JSON→config decode).
   *
   * = [[ensureLlmDefaults]] (cold-start intermediate states) + the
   * unavailable-window convergence of the config-single-source batch (author
   * ruling ④ 2026-11-05): model-level `unavailableWindows` are merged UP into
   * the provider level and dropped from the model entries — "one provider, one
   * behaviour". Nothing is discarded: the union is written to the provider.
   *
   * Applied on READ (so the runtime already sees the converged shape even before
   * the file is rewritten) and on WRITE ([[nebflow.service.ConfigService]]
   * persists the converged shape, so `stand.json` becomes the single place the
   * setting lives in).
   */
  private[nebflow] def normalizeConfigJson(json: Json): Json =
    mergeModelWindowsIntoProvider(ensureLlmDefaults(json))

  /**
   * Move every `llm.providers.<id>.models[].unavailableWindows` entry up to
   * `llm.providers.<id>.unavailableWindows` (dedup by from/to/days, provider
   * entries first, order preserved) and remove the model-level key.
   *
   * Idempotent: a file with no model-level windows comes back byte-equivalent
   * (only re-serialized). Providers that declare no windows anywhere are left
   * untouched (no empty array is written — an absent key means "no restriction").
   */
  private[nebflow] def mergeModelWindowsIntoProvider(json: Json): Json =
    def windowsOf(node: Json): List[Json] =
      node.hcursor.downField("unavailableWindows").as[Option[List[Json]]].toOption.flatten.getOrElse(Nil)

    def dedupe(list: List[Json]): List[Json] =
      list.distinctBy { w =>
        (
          w.hcursor.downField("from").as[Option[String]].toOption.flatten,
          w.hcursor.downField("to").as[Option[String]].toOption.flatten,
          w.hcursor.downField("days").as[Option[List[Int]]].toOption.flatten
        )
      }

    (for
      root <- json.asObject
      llm <- root("llm").flatMap(_.asObject)
      providers <- llm("providers").flatMap(_.asObject)
    yield
      val rewritten = providers.toList.map { case (pid, pJson) =>
        pJson.asObject match
          case None => pid -> pJson
          case Some(p) =>
            val modelWindows = p("models").flatMap(_.asArray).toList.flatten.flatMap(windowsOf)
            if modelWindows.isEmpty then pid -> pJson
            else
              val merged = dedupe(windowsOf(pJson) ++ modelWindows)
              val strippedModels = p("models").flatMap(_.asArray).map { arr =>
                Json.fromValues(arr.map { m =>
                  m.asObject.map(mo => Json.fromJsonObject(mo.remove("unavailableWindows"))).getOrElse(m)
                })
              }
              val withModels = strippedModels.fold(p)(ms => p.add("models", ms))
              pid -> Json.fromJsonObject(withModels.add("unavailableWindows", Json.fromValues(merged)))
      }
      Json.fromJsonObject(
        root.add(
          "llm",
          Json.fromJsonObject(llm.add("providers", Json.fromJsonObject(JsonObject.fromIterable(rewritten))))
        )
      )
    ).getOrElse(json)
  end mergeModelWindowsIntoProvider

  /** Minimal default config used when no config file exists. */
  private lazy val defaultServiceConfig: NebflowServiceConfig =
    NebflowServiceConfig(
      llm = ServiceLlmConfig(
        providers = Map.empty
        // #339：占位 llm.model default 已删——未配置时默认 preset 链为空，
        // registry 走"首 provider 首模型"兜底（与首配前的真实状态一致）
      )
    )

  private def resolveEnvVarsInJson(json: Json): Json =
    json.fold(
      jsonNull = Json.Null,
      jsonBoolean = b => Json.fromBoolean(b),
      jsonNumber = n => Json.fromJsonNumber(n),
      jsonString = s => Json.fromString(resolveEnvVars(s)),
      jsonArray = arr => Json.fromValues(arr.map(resolveEnvVarsInJson)),
      jsonObject = obj =>
        Json.fromJsonObject(
          io.circe.JsonObject.fromIterable(
            obj.toList.map { case (k, v) => (k, resolveEnvVarsInJson(v)) }
          )
        )
    )
end Config
