package nebflow.llm

import cats.effect.IO
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.ProviderHealthPort
import nebflow.net.HttpFaces
import nebflow.shared.{NebflowLogger, *}
import sttp.client4.*

import scala.concurrent.duration.*

/** How a capable provider wants search armed in an OpenAI-compatible request. */
sealed trait ProviderSearchKind extends Product with Serializable

object ProviderSearchKind:
  /**
   * zhipu GLM: server-side search tool — `{"type":"web_search"}` appended to
   * the tools array; search results surface in the answer + the response's
   * `web_search` field (structured, with URLs).
   */
  case object ZhipuWebSearchTool extends ProviderSearchKind

  /**
   * qwen (DashScope): request-level flag `enable_search: true`. NOTE
   * (documented nuance): DashScope's OpenAI compatible-mode has been
   * reported to silently ignore this field — the degrade path (no search
   * evidence → Tier 3) is an ACCEPTED outcome, verified at smoke time.
   */
  case object QwenEnableSearch extends ProviderSearchKind

  /**
   * kimi (Moonshot): `{"type":"builtin_function","function":{"name":"$web_search"}}`
   * appended to tools; mutually exclusive with thinking (forced disabled
   * by the adapter); requires the caller-side echo round-trip.
   */
  case object KimiBuiltinWebSearch extends ProviderSearchKind
end ProviderSearchKind

/** Which standalone search API adapter to use (Tier 2a, P2 2026-08-25). */
enum StandaloneSearchKind:
  /**
   * zhipu web_search API: POST https://open.bigmodel.cn/api/paas/v4/web_search
   * with the EXISTING zhipu key (Bearer), billed per call (search_std
   * ¥0.01/call) SEPARATELY from model token quotas — a model-quota DOWN
   * (zhipu 1310 / qwen insufficient_quota) no longer takes search down.
   */
  case ZhipuWebSearch
  case ZhipuCodingPlanMcp
  case DeepSeekWebSearch
  case KimiWebSearch
  case OpenAiResponsesWebSearch
  case AnthropicWebSearch
  case MiniMaxWebSearch

/** Which standalone fetch API adapter to use. */
enum StandaloneFetchKind:
  case ZhipuReader
  case ZhipuCodingPlanMcp
  case DeepSeekFetch
  case KimiFetch
  case AnthropicWebFetch

/** Resolved, ready-to-call standalone search configuration (Tier 2a). */
case class StandaloneSearchConfig(
  provider: String,
  apiKey: String,
  baseUrl: String,
  engine: String,
  kind: StandaloneSearchKind = StandaloneSearchKind.ZhipuWebSearch
)

/** Resolved, ready-to-call standalone fetch configuration. */
case class StandaloneFetchConfig(
  provider: String,
  apiKey: String,
  baseUrl: String,
  kind: StandaloneFetchKind = StandaloneFetchKind.DeepSeekFetch
)

object StandaloneSearchConfig:
  val DefaultZhipuBaseUrl = "https://open.bigmodel.cn/api/paas/v4/web_search"
  val DefaultZhipuReaderBaseUrl = "https://open.bigmodel.cn/api/paas/v4/reader"
  val DefaultZhipuCodingPlanSearchUrl = "https://open.bigmodel.cn/api/mcp/web_search_prime/mcp"
  val DefaultZhipuCodingPlanReaderUrl = "https://open.bigmodel.cn/api/mcp/web_reader/mcp"
  val DefaultDeepSeekBaseUrl = "https://api.deepseek.com/v1/tools/search"
  val DefaultDeepSeekFetchBaseUrl = "https://api.deepseek.com/v1/tools/fetch"
  val DefaultKimiSearchBaseUrl = "https://api.moonshot.cn/v1/tools/search"
  val DefaultKimiFetchBaseUrl = "https://api.moonshot.cn/v1/tools/fetch"
  val DefaultOpenAiResponsesBaseUrl = "https://api.openai.com/v1/responses"
  val DefaultAnthropicMessagesBaseUrl = "https://api.anthropic.com/v1/messages"
  val DefaultMiniMaxSearchBaseUrl = "https://api.minimaxi.com/v1/coding_plan/search"
  val DefaultMiniMaxGlobalSearchBaseUrl = "https://api.minimax.io/v1/coding_plan/search"
  val DefaultEngine = "search_std"
  val TimeoutMs = 15_000
  val FetchTimeoutMs = 30_000
  val Count = 8

sealed trait SearchRoute extends Product with Serializable

object SearchRoute:
  case class ProviderSearch(providerId: String, kind: ProviderSearchKind) extends SearchRoute
  case class StandaloneApi(providerId: String, kind: StandaloneSearchKind) extends SearchRoute
  case object BuiltinAggregated extends SearchRoute
end SearchRoute

/**
 * WebSearch productization, P0 (websearch audit-and-plan design note).
 *
 * Resolution chain for who actually executes a web search:
 *
 *   Tier 1  user-installed search MCP tools (P1 — not wired yet)
 *   Tier 2  current provider's builtin search (zhipu / kimi / qwen) — this file
 *   Tier 3  builtin multi-engine aggregation (WebSearchTool), annotated
 *           non-guaranteed (keyless HTML scraping, no SLA)
 *
 * Tier 2 has two cooperating halves:
 *   - request-construction injection (OpenAiAdapter, driven by
 *     SendMessageParams.providerSearch set per-candidate in interface.scala):
 *     arms the provider's native search for every tool-bearing agent request,
 *     so the model can search natively without our WebSearch tool at all;
 *   - WebSearch tool interception (AgentCore.executeTool → executeProviderSearchFor):
 *     when the model still calls WebSearch, a dedicated provider search
 *     request is issued and its results returned with provenance.
 *
 * #356 (2026-08-23): the interception's Tier 2 decision is chain-WIDE, not
 * chain-head-bound. The model chain is reordered (search-capable providers
 * lead, original relative order preserved, the rest sink to the tail) so a
 * deepseek-headed chain whose fallbacks include kimi routes the search to
 * kimi — only when NO chain member has builtin search do we degrade to
 * Tier 3. A chain whose head already has search capability reorders to the
 * same head (stable partition) — zero behavioral change on the incumbent
 * paths.
 *
 * Anti-hallucination evidence rule: a provider search only counts as
 * successful when the response carries PROOF of a real search — structured
 * searchInfo (zhipu `web_search` field / qwen `search_info` field) with at
 * least one URL, or (kimi) an actual `$web_search` round-trip. A model that
 * merely answers from parametric memory produces no evidence and the caller
 * degrades to the builtin aggregation — a fabricated "search result" must
 * never reach the agent (same philosophy as the Tier 3 garbage filter).
 */
object SearchProviderResolver:

  /**
   * kimi builtin search tool name (Moonshot round-trip semantics: the model
   * emits this tool call; the caller echoes the arguments back verbatim as
   * the tool result; the search then happens server-side on the next round).
   */
  val KimiWebSearchToolName = "$web_search"

  private val logger = NebflowLogger.forName("nebflow.llm.search")

  /**
   * Capability lookup by provider id and/or baseUrl host.
   *
   * Two signals, either sufficient:
   *   - baseUrl host match (strongest — works for any user-chosen provider
   *     id pointing at the canonical endpoint; used by the request
   *     construction injection, which has the real baseUrl);
   *   - id family-token match: the provider id split into alphanumeric
   *     tokens (qwen-openai → {qwen, openai}). Used by the WebSearch
   *     interception path, which resolves from the agent's model chain head
   *     WITHOUT a baseUrl. Token equality (not prefix/substring) keeps
   *     "qwenty" and "provider-x" clean.
   */
  def capabilityFor(providerId: String, baseUrl: String): Option[ProviderSearchKind] =
    val id = providerId.trim.toLowerCase
    val url = baseUrl.trim.toLowerCase
    val tokens = id.split("[^a-z0-9]+").filter(_.nonEmpty).toSet
    if url.contains("bigmodel.cn") || id == "zhipu" || tokens.contains("zhipu") then
      Some(ProviderSearchKind.ZhipuWebSearchTool)
    else if url.contains("moonshot") || id == "kimi" || tokens.contains("kimi") then
      Some(ProviderSearchKind.KimiBuiltinWebSearch)
    else if url.contains("dashscope") || id == "qwen" || tokens.contains("qwen") then
      Some(ProviderSearchKind.QwenEnableSearch)
    else None

  /**
   * Tier resolution for a provider (P0: Tier 1 MCP is a future stub — resolve
   * goes straight to Tier 2 or Tier 3). deepseek / provider-x / unknown → Tier 3.
   *
   * P2 (2026-08-25): Tier 2a — a STANDALONE search API (zhipu web_search,
   * per-call billing, independent of model quotas) is resolved separately
   * via resolveStandalone/loadStandaloneSearchConfig and tried BEFORE the
   * model-builtin path.
   */
  def resolve(providerId: String, baseUrl: String = ""): SearchRoute =
    capabilityFor(providerId, baseUrl) match
      case Some(kind) => SearchRoute.ProviderSearch(providerId, kind)
      case None => SearchRoute.BuiltinAggregated

  /**
   * Tier 2a route for a standalone search provider name (the nebflow.json
   * `search.provider` value). zhipu → StandaloneApi; anything else → None
   * (unknown providers are ignored, not fatal).
   */
  def resolveStandalone(provider: String): Option[SearchRoute] =
    normalizeStandaloneVendor(provider) match
      case "zhipu" => Some(SearchRoute.StandaloneApi("zhipu", StandaloneSearchKind.ZhipuWebSearch))
      case "deepseek" => Some(SearchRoute.StandaloneApi("deepseek", StandaloneSearchKind.DeepSeekWebSearch))
      case "kimi" => Some(SearchRoute.StandaloneApi("kimi", StandaloneSearchKind.KimiWebSearch))
      case "openai" => Some(SearchRoute.StandaloneApi("openai", StandaloneSearchKind.OpenAiResponsesWebSearch))
      case "anthropic" => Some(SearchRoute.StandaloneApi("anthropic", StandaloneSearchKind.AnthropicWebSearch))
      case "minimax" => Some(SearchRoute.StandaloneApi("minimax", StandaloneSearchKind.MiniMaxWebSearch))
      case _ => None

  private[llm] def normalizeStandaloneVendor(raw: String): String =
    raw.trim.toLowerCase match
      case "claude" => "anthropic"
      case "moonshot" => "kimi"
      case other => other

  /**
   * Resolve a secret key from either `keyRef` (named secret in `<dataRoot>/secrets/<name>`
   * or `secret:...` pointer) or legacy `apiKey` (`secret:config-...` or raw string).
   */
  private[llm] def resolveSecretKey(keyRef: Option[String], apiKey: String): String =
    val ref = keyRef.map(_.trim).filter(_.nonEmpty)
    ref match
      case Some(name) if name.startsWith("secret:") =>
        nebflow.core.secrets.ConfigCredentialStore
          .resolveManaged(nebflow.shared.PathUtil.dataRoot, name, "search-runtime")
      case Some(name) =>
        try
          val p = nebflow.shared.PathUtil.dataRoot / "secrets" / name
          if os.exists(p) then os.read(p).trim else ""
        catch case _: Exception => ""
      case None =>
        val raw = apiKey.trim
        if raw.isEmpty then ""
        else
          nebflow.core.secrets.ConfigCredentialStore
            .resolveManaged(nebflow.shared.PathUtil.dataRoot, raw, "search-runtime")

  private[llm] def resolveDeepSeekEndpoint(
    rawBase: Option[String],
    toolSuffix: String,
    defaultUrl: String
  ): String =
    rawBase.map(_.trim.replaceAll("/+$", "")).filter(_.nonEmpty) match
      case None => defaultUrl
      case Some(base) =>
        val normalized =
          if base.endsWith("/v1/tools/search") then base.stripSuffix("/v1/tools/search")
          else if base.endsWith("/v1/tools/fetch") then base.stripSuffix("/v1/tools/fetch")
          else base
        if normalized.endsWith("/v1") then s"$normalized/tools/${toolSuffix.stripPrefix("/v1/tools/")}"
        else s"$normalized$toolSuffix"

  private[llm] def resolveZhipuReaderEndpoint(rawBase: Option[String]): String =
    rawBase.map(_.trim.replaceAll("/+$", "")).filter(_.nonEmpty) match
      case None => StandaloneSearchConfig.DefaultZhipuReaderBaseUrl
      case Some(base) =>
        if base.endsWith("/reader") then base
        else if base.endsWith("/web_search") then base.stripSuffix("/web_search") + "/reader"
        else if base.endsWith("/api/paas/v4") then s"$base/reader"
        else s"$base/api/paas/v4/reader"

  private[llm] def resolveZhipuCodingPlanReaderEndpoint(rawBase: Option[String]): String =
    rawBase.map(_.trim.replaceAll("/+$", "")).filter(_.nonEmpty) match
      case None => StandaloneSearchConfig.DefaultZhipuCodingPlanReaderUrl
      case Some(base) =>
        if base.endsWith("/web_reader/mcp") then base
        else if base.endsWith("/web_search_prime/mcp") then
          base.stripSuffix("/web_search_prime/mcp") + "/web_reader/mcp"
        else if base.endsWith("/api/mcp") then s"$base/web_reader/mcp"
        else if base.contains("/api/mcp/") then base
        else StandaloneSearchConfig.DefaultZhipuCodingPlanReaderUrl

  private[llm] def isZhipuCodingPlan(plan: Option[String], cleanBase: Option[String]): Boolean =
    plan.exists(_.trim.equalsIgnoreCase("coding_plan")) || cleanBase.exists(_.contains("/api/mcp/"))

  private def resolveActiveEntry(c: SearchConfig): Option[(String, SearchProviderEntry)] =
    val active = c.activeProvider.map(_.trim).filter(_.nonEmpty).getOrElse(c.provider.trim)
    if active.isEmpty || active.equalsIgnoreCase("builtin") then None
    else c.providers.flatMap(_.get(active)).map(e => (active, e))

  def standaloneConfigForEntry(
    providerType: String,
    apiKey: String,
    baseUrl: Option[String],
    engine: Option[String] = None,
    plan: Option[String] = None
  ): Option[StandaloneSearchConfig] =
    val resolvedKey = resolveSecretKey(None, apiKey)
    if resolvedKey.trim.isEmpty then None
    else
      val cleanBase = baseUrl.map(_.trim.replaceAll("/+$", "")).filter(_.nonEmpty)
      normalizeStandaloneVendor(providerType) match
        case "zhipu" =>
          val codingPlan = isZhipuCodingPlan(plan, cleanBase)
          Some(
            StandaloneSearchConfig(
              provider = "zhipu",
              apiKey = resolvedKey,
              baseUrl = cleanBase.getOrElse(
                if codingPlan then StandaloneSearchConfig.DefaultZhipuCodingPlanSearchUrl
                else StandaloneSearchConfig.DefaultZhipuBaseUrl
              ),
              engine = engine.map(_.trim).filter(_.nonEmpty).getOrElse(StandaloneSearchConfig.DefaultEngine),
              kind =
                if codingPlan then StandaloneSearchKind.ZhipuCodingPlanMcp
                else StandaloneSearchKind.ZhipuWebSearch
            )
          )
        case "deepseek" =>
          Some(
            StandaloneSearchConfig(
              provider = "deepseek",
              apiKey = resolvedKey,
              baseUrl =
                resolveDeepSeekEndpoint(baseUrl, "/v1/tools/search", StandaloneSearchConfig.DefaultDeepSeekBaseUrl),
              engine = engine.map(_.trim).filter(_.nonEmpty).getOrElse("deepseek_search"),
              kind = StandaloneSearchKind.DeepSeekWebSearch
            )
          )
        case "kimi" =>
          Some(
            StandaloneSearchConfig(
              provider = "kimi",
              apiKey = resolvedKey,
              baseUrl =
                resolveDeepSeekEndpoint(baseUrl, "/v1/tools/search", StandaloneSearchConfig.DefaultKimiSearchBaseUrl),
              engine = engine.map(_.trim).filter(_.nonEmpty).getOrElse("kimi_search"),
              kind = StandaloneSearchKind.KimiWebSearch
            )
          )
        case "openai" =>
          Some(
            StandaloneSearchConfig(
              provider = "openai",
              apiKey = resolvedKey,
              baseUrl = cleanBase.getOrElse(StandaloneSearchConfig.DefaultOpenAiResponsesBaseUrl),
              engine = engine.map(_.trim).filter(_.nonEmpty).getOrElse("gpt-4o-mini"),
              kind = StandaloneSearchKind.OpenAiResponsesWebSearch
            )
          )
        case "anthropic" =>
          Some(
            StandaloneSearchConfig(
              provider = "anthropic",
              apiKey = resolvedKey,
              baseUrl = cleanBase.getOrElse(StandaloneSearchConfig.DefaultAnthropicMessagesBaseUrl),
              engine = engine.map(_.trim).filter(_.nonEmpty).getOrElse("claude-sonnet-4-20250514"),
              kind = StandaloneSearchKind.AnthropicWebSearch
            )
          )
        case "minimax" =>
          val defaultUrl =
            if plan.exists(_.trim.equalsIgnoreCase("global")) then
              StandaloneSearchConfig.DefaultMiniMaxGlobalSearchBaseUrl
            else StandaloneSearchConfig.DefaultMiniMaxSearchBaseUrl
          Some(
            StandaloneSearchConfig(
              provider = "minimax",
              apiKey = resolvedKey,
              baseUrl = cleanBase.getOrElse(defaultUrl),
              engine = engine.map(_.trim).filter(_.nonEmpty).getOrElse("minimax_search"),
              kind = StandaloneSearchKind.MiniMaxWebSearch
            )
          )
        case _ => None

  def standaloneFetchConfigForEntry(
    providerType: String,
    apiKey: String,
    baseUrl: Option[String],
    plan: Option[String] = None
  ): Option[StandaloneFetchConfig] =
    val resolvedKey = resolveSecretKey(None, apiKey)
    if resolvedKey.trim.isEmpty then None
    else
      val cleanBase = baseUrl.map(_.trim.replaceAll("/+$", "")).filter(_.nonEmpty)
      normalizeStandaloneVendor(providerType) match
        case "zhipu" =>
          val codingPlan = isZhipuCodingPlan(plan, cleanBase)
          Some(
            StandaloneFetchConfig(
              provider = "zhipu",
              apiKey = resolvedKey,
              baseUrl =
                if codingPlan then resolveZhipuCodingPlanReaderEndpoint(baseUrl)
                else resolveZhipuReaderEndpoint(baseUrl),
              kind =
                if codingPlan then StandaloneFetchKind.ZhipuCodingPlanMcp
                else StandaloneFetchKind.ZhipuReader
            )
          )
        case "deepseek" =>
          Some(
            StandaloneFetchConfig(
              provider = "deepseek",
              apiKey = resolvedKey,
              baseUrl =
                resolveDeepSeekEndpoint(baseUrl, "/v1/tools/fetch", StandaloneSearchConfig.DefaultDeepSeekFetchBaseUrl),
              kind = StandaloneFetchKind.DeepSeekFetch
            )
          )
        case "kimi" =>
          Some(
            StandaloneFetchConfig(
              provider = "kimi",
              apiKey = resolvedKey,
              baseUrl =
                resolveDeepSeekEndpoint(baseUrl, "/v1/tools/fetch", StandaloneSearchConfig.DefaultKimiFetchBaseUrl),
              kind = StandaloneFetchKind.KimiFetch
            )
          )
        case "anthropic" =>
          Some(
            StandaloneFetchConfig(
              provider = "anthropic",
              apiKey = resolvedKey,
              baseUrl = cleanBase.getOrElse(StandaloneSearchConfig.DefaultAnthropicMessagesBaseUrl),
              kind = StandaloneFetchKind.AnthropicWebFetch
            )
          )
        case _ => None

  /**
   * Pure mapping from the configured `search` block to a ready-to-call
   * standalone config (P2-4). None when disabled / empty key / unknown
   * provider / builtin — the caller then gracefully skips Tier 2a (existing users
   * with no `search` block are zero-migration: loadStandaloneSearchConfig returns
   * None and the old Tier 2b/3 chain runs unchanged).
   */
  private[llm] def standaloneConfigFrom(c: SearchConfig): Option[StandaloneSearchConfig] =
    if !c.enabled.getOrElse(true) then None
    else
      resolveActiveEntry(c) match
        case Some((_, entry)) =>
          standaloneConfigForEntry(entry.`type`, entry.apiKey, entry.baseUrl, c.engine, entry.plan.orElse(c.plan))
        case None =>
          val active = c.activeProvider.map(_.trim).filter(_.nonEmpty)
          if active.exists(_.equalsIgnoreCase("builtin")) then None
          else
            val resolvedKey = resolveSecretKey(c.keyRef, c.apiKey)
            if resolvedKey.trim.isEmpty then None
            else
              c.provider.trim.toLowerCase match
                case "" | "builtin" => None
                case other =>
                  val res = standaloneConfigForEntry(other, resolvedKey, c.baseUrl, c.engine, c.plan)
                  if res.isEmpty then
                    logger.warnSync(
                      s"search config references unsupported standalone provider '$other' — Tier 2a skipped"
                    )
                  res

  /**
   * Pure mapping from the configured `search` block to a ready-to-call
   * standalone fetch config. Automatically enabled when active provider
   * supports official Fetch (zhipu / deepseek / kimi / anthropic);
   * None when builtin / openai / minimax / disabled / missing key (falls back to builtin WebFetch).
   */
  private[llm] def standaloneFetchConfigFrom(c: SearchConfig): Option[StandaloneFetchConfig] =
    if !c.enabled.getOrElse(true) then None
    else
      resolveActiveEntry(c) match
        case Some((_, entry)) =>
          standaloneFetchConfigForEntry(entry.`type`, entry.apiKey, entry.baseUrl, entry.plan.orElse(c.plan))
        case None =>
          val active = c.activeProvider.map(_.trim).filter(_.nonEmpty)
          if active.exists(_.equalsIgnoreCase("builtin")) then None
          else
            c.fetchProvider.map(_.trim.toLowerCase).filter(_.nonEmpty) match
              case Some(fp) if fp != "builtin" =>
                val ownKey = resolveSecretKey(c.fetchKeyRef, c.fetchApiKey.getOrElse(""))
                val fallbackKey =
                  if ownKey.nonEmpty then ownKey
                  else if normalizeStandaloneVendor(c.provider) == normalizeStandaloneVendor(fp) then
                    resolveSecretKey(c.keyRef, c.apiKey)
                  else ""
                if fallbackKey.trim.isEmpty then None
                else standaloneFetchConfigForEntry(fp, fallbackKey, c.fetchBaseUrl, c.plan)
              case _ => None

  /**
   * Read the standalone search config from nebflow.json on every call (the
   * config file is the single source of truth; a hot edit is picked up
   * without restart). Any load/parse failure degrades to None — Tier 2a is
   * an enhancement, never a crash path.
   */
  def loadStandaloneSearchConfig(): Option[StandaloneSearchConfig] =
    try Config.loadServiceConfig().search.flatMap(standaloneConfigFrom)
    catch
      case e: Exception =>
        logger.warnSync(s"search config load failed (${e.getMessage.take(120)}) — Tier 2a skipped")
        None

  def loadStandaloneFetchConfig(): Option[StandaloneFetchConfig] =
    try Config.loadServiceConfig().search.flatMap(standaloneFetchConfigFrom)
    catch
      case e: Exception =>
        logger.warnSync(s"fetch config load failed (${e.getMessage.take(120)}) — external fetch skipped")
        None

  /**
   * Full model-ref chain for a WebSearch decision: the request's own chain
   * (the /model chain carried on `LlmRequest.agentModel`), else the /model
   * primary chain with seed-chain fallback.
   *
   * model-chain anchor batch (2026-10-29): the fallback leg must hand Nebula's
   * OWN stored chain to the resolver — `resolveModel(Nebula, None)` short-circuits
   * to the seed chain ("Nebula has no one to follow"), which made the search
   * routing (and the Tier 2/3 decision built on it) ignore the /model setting.
   */
  private def modelChainRefs(agentModel: Option[AgentModelConfig]): List[String] =
    agentModel.toList.flatMap(m => m.preferred.toList ++ m.fallbacks) match
      case nonEmpty @ _ :: _ => nonEmpty
      case Nil =>
        try
          val policy = nebflow.core.SchemePolicy
          val (am, _) = policy.resolveModel(policy.BotDefaultName, policy.botDefaultChain())
          am.preferred.toList ++ am.fallbacks
        catch case _: Exception => Nil

  private def providerIdOf(ref: String): Option[String] =
    try Some(Config.parseModelRef(ref)._1)
    catch case _: Exception => None

  /**
   * Head provider id of a model chain: agent's preferred, else first
   * fallback, else the global default preset's preferred. Used by the
   * WebSearch interception to decide Tier 2 vs Tier 3.
   */
  def chainHeadProviderId(agentModel: Option[AgentModelConfig]): Option[String] =
    modelChainRefs(agentModel).headOption.flatMap(providerIdOf)

  /**
   * Reorder the model chain for a Tier 2 provider search (#356): providers
   * with a builtin search capability float to the front (original relative
   * order preserved), the rest sink to the tail. The LlmHandle pipeline
   * (health/gate/fallback) then naturally lands on the FIRST AVAILABLE
   * search-capable provider — a deepseek-headed chain (no builtin search)
   * whose fallbacks include kimi now routes the search to kimi instead of
   * degrading straight to Tier 3. When every search-capable provider is
   * down/unavailable the request falls through to a non-search provider →
   * no search evidence → Tier 3 (existing degrade semantics, acceptance #3).
   *
   * A chain whose head already has search capability reorders to the same
   * head (stable partition) — zero behavioral change for the incumbent
   * zhipu/qwen/kimi paths (acceptance #2). Returns None only when the
   * chain is empty (nothing to route → caller goes Tier 3 directly).
   */
  def searchOrderedModel(agentModel: Option[AgentModelConfig]): Option[AgentModelConfig] =
    val refs = modelChainRefs(agentModel)
    if refs.isEmpty then None
    else
      val (capable, rest) = refs.partition(ref => providerIdOf(ref).exists(pid => capabilityFor(pid, "").isDefined))
      val ordered = capable ++ rest
      Some(AgentModelConfig(Some(ordered.head), ordered.tail))

  /**
   * kimi echo content: the model's arguments, byte-identical. Falls back to
   * compact re-serialization only when no raw string survived (hand-built
   * ToolCalls in tests / non-adapter sources).
   */
  def kimiEchoContent(call: ToolCall): String =
    call.rawArguments.getOrElse(Json.fromJsonObject(call.input).noSpaces)

  /**
   * Request-level injection gate (pure — unit tested): should this request,
   * going to THIS candidate, carry provider search injection? Called by
   * interface.scala per-candidate (fallback switches provider mid-request
   * and must not carry the previous provider's injection — e.g.
   * zhipu→deepseek must drop the web_search tool).
   *
   * Gates:
   *   - searchAllowed — housekeeping turns (compact/save/ask) and
   *     maintenance calls opt out;
   *   - tools.isDefined — the Tier 2 sub-request arms search via
   *     Some(Nil); tool-less maintenance calls (experience extraction,
   *     memory hook, onboarding probe) stay clean;
   *   - OpenAI protocol only — Anthropic-protocol candidates (provider-x,
   *     deepseek) have no P0 injection.
   */
  def searchInjectionFor(
    searchAllowed: Boolean,
    tools: Option[List[ToolDefinition]],
    protocol: LlmProtocol,
    providerId: String,
    baseUrl: String
  ): Option[ProviderSearchKind] =
    if !searchAllowed then None
    else if !tools.isDefined then None
    else if protocol != LlmProtocol.OpenAI then None
    else capabilityFor(providerId, baseUrl)

  // ── Tier 2 execution ─────────────────────────────────────────────────

  /**
   * Max LLM rounds for one provider search (kimi's echo round-trip needs an
   * extra round; the budget also caps a model that keeps re-issuing
   * $web_search without ever answering).
   */
  private val MaxSearchRounds = 3

  private def searchPrompt(query: String): String =
    s"""使用网络搜索（web search）查找以下内容，返回搜索结果列表。要求：
       |1. 每条结果包含标题、URL、简短摘要；
       |2. 只返回真实搜索到的内容，不要用你自己记忆中的知识补充；
       |3. 如果搜索没有返回结果，直接说明没有搜到。
       |
       |搜索内容：$query""".stripMargin

  // ── Tier 2a: standalone search API (P2, 2026-08-25) ──────────────────

  /**
   * Standalone search request body (P2-4 contract): search_query /
   * search_engine / count. Verified against the real zhipu endpoint
   * 2026-08-25 (the shape is accepted — the account returned 429 quota
   * error, not 400 schema error). Exposed private[llm] so the wire contract
   * is pinned by a unit test.
   */
  private[llm] def standaloneRequestBody(query: String, engine: String): Json =
    standaloneRequestBody(query, engine, StandaloneSearchKind.ZhipuWebSearch)

  private[llm] def standaloneRequestBody(query: String, engine: String, kind: StandaloneSearchKind): Json =
    kind match
      case StandaloneSearchKind.ZhipuWebSearch =>
        Json.obj(
          "search_query" -> query.asJson,
          "search_engine" -> engine.asJson,
          "search_intent" -> true.asJson,
          "count" -> StandaloneSearchConfig.Count.asJson
        )
      case StandaloneSearchKind.ZhipuCodingPlanMcp =>
        Json.obj(
          "search_query" -> query.asJson
        )
      case StandaloneSearchKind.DeepSeekWebSearch =>
        Json.obj(
          "query" -> query.asJson,
          "count" -> StandaloneSearchConfig.Count.asJson
        )
      case StandaloneSearchKind.KimiWebSearch =>
        Json.obj(
          "text_query" -> query.asJson,
          "limit" -> StandaloneSearchConfig.Count.asJson,
          "timeout_seconds" -> 15.asJson
        )
      case StandaloneSearchKind.MiniMaxWebSearch =>
        Json.obj(
          "query" -> query.asJson,
          "count" -> StandaloneSearchConfig.Count.asJson
        )
      case StandaloneSearchKind.OpenAiResponsesWebSearch =>
        val model = if engine.trim.nonEmpty && engine != "search_std" then engine.trim else "gpt-4o-mini"
        Json.obj(
          "model" -> model.asJson,
          "tools" -> Json.arr(Json.obj("type" -> "web_search".asJson)),
          "input" -> query.asJson
        )
      case StandaloneSearchKind.AnthropicWebSearch =>
        val model = if engine.trim.nonEmpty && engine != "search_std" then engine.trim else "claude-sonnet-4-20250514"
        Json.obj(
          "model" -> model.asJson,
          "max_tokens" -> 1024.asJson,
          "tools" -> Json.arr(
            Json.obj(
              "type" -> "web_search_20250305".asJson,
              "name" -> "web_search".asJson,
              "max_uses" -> 3.asJson
            )
          ),
          "messages" -> Json.arr(
            Json.obj("role" -> "user".asJson, "content" -> query.asJson)
          )
        )

  /**
   * HTTP-status error classification for the standalone API (P2-5):
   * 401/403 → auth, 429 → quota/rate (zhipu code 1113 "余额不足或无可用资源包"
   * when the account has no search balance), 5xx → server, timeout → explicit,
   * else generic — the provider's message is never swallowed.
   */
  private[llm] def classifyStandaloneError(code: Int, body: String, timeout: Boolean): String =
    if timeout then "standalone search API timeout"
    else if code == 401 || code == 403 then s"standalone search API auth failed (HTTP $code)"
    else if code == 429 then s"standalone search API quota/rate limited (HTTP 429): ${body.take(200)}"
    else if code >= 500 then s"standalone search API server error (HTTP $code)"
    else s"standalone search API error (HTTP $code): ${body.take(200)}"

  private[llm] def parseJsonUnwrappingString(raw: String, maxUnwraps: Int = 2): Option[Json] =
    def loop(j: Json, remaining: Int): Json =
      if remaining <= 0 then j
      else
        j.asString match
          case Some(inner) =>
            val t = inner.trim
            if t.startsWith("{") || t.startsWith("[") || t.startsWith("\"") then
              io.circe.parser.parse(t).toOption.map(loop(_, remaining - 1)).getOrElse(j)
            else j
          case None => j
    io.circe.parser.parse(raw).toOption.map(loop(_, maxUnwraps))

  /**
   * Parse the standalone API's structured result envelope:
   * - zhipu `search_result[]`: title/content/link
   * - deepseek `results[]` / `data[]` / `search_results[]`: title/snippet|content|summary/url|link
   * URL-less entries are dropped — a source-less entry cannot be cited.
   */
  private[llm] def parseStandaloneResults(body: String): Option[List[(String, String, String)]] =
    parseJsonUnwrappingString(body)
      .flatMap { json =>
        val h = json.hcursor
        val standardArr = h
          .downField("search_result")
          .as[List[Json]]
          .toOption
          .orElse(h.downField("results").as[List[Json]].toOption)
          .orElse(h.downField("search_results").as[List[Json]].toOption)
          .orElse(h.downField("organic").as[List[Json]].toOption)
          .orElse(h.downField("data").as[List[Json]].toOption)
          .orElse(json.as[List[Json]].toOption)
          .map(_.flatMap { entry =>
            val eh = entry.hcursor
            val url = eh.downField("link").as[String].toOption.orElse(eh.downField("url").as[String].toOption)
            url.filter(_.startsWith("http")).map { u =>
              val title = eh.downField("title").as[String].toOption.getOrElse("")
              val snippet = eh
                .downField("content")
                .as[String]
                .toOption
                .orElse(eh.downField("snippet").as[String].toOption)
                .orElse(eh.downField("summary").as[String].toOption)
                .orElse(eh.downField("description").as[String].toOption)
                .getOrElse("")
              (title, u, snippet)
            }
          })

        standardArr.orElse(parseOpenAiResponsesResults(json)).orElse(parseAnthropicSearchResults(json))
      }

  private def parseOpenAiResponsesResults(json: Json): Option[List[(String, String, String)]] =
    json.hcursor
      .downField("output")
      .as[List[Json]]
      .toOption
      .map { outputs =>
        val citations = outputs.flatMap { item =>
          val ih = item.hcursor
          val contentArr = ih.downField("content").as[List[Json]].toOption.getOrElse(Nil)
          contentArr.flatMap { c =>
            val ch = c.hcursor
            val textFallback = ch.downField("text").as[String].toOption.getOrElse("").take(300)
            val anns = ch.downField("annotations").as[List[Json]].toOption.getOrElse(Nil)
            anns.flatMap { ann =>
              val ah = ann.hcursor
              val urlOpt = ah.downField("url").as[String].toOption.filter(_.startsWith("http"))
              urlOpt.map { u =>
                val title = ah.downField("title").as[String].toOption.getOrElse("")
                val start = ah.downField("start_index").as[Int].toOption
                val end = ah.downField("end_index").as[Int].toOption
                val snippet = (start, end) match
                  case (Some(s), Some(e)) if s >= 0 && e > s && textFallback.length >= e =>
                    textFallback.substring(s, e)
                  case _ => textFallback
                (title, u, snippet)
              }
            }
          }
        }
        val distinct = citations.foldLeft(List.empty[(String, String, String)]) { case (acc, item) =>
          if acc.exists(_._2 == item._2) then acc else acc :+ item
        }
        distinct
      }
      .filter(_.nonEmpty)

  private def parseAnthropicSearchResults(json: Json): Option[List[(String, String, String)]] =
    json.hcursor
      .downField("content")
      .as[List[Json]]
      .toOption
      .map { blocks =>
        val fromToolResults = blocks.flatMap { blk =>
          val bh = blk.hcursor
          if bh.downField("type").as[String].toOption.contains("web_search_tool_result") then
            bh.downField("content").as[List[Json]].toOption.getOrElse(Nil).flatMap { entry =>
              val eh = entry.hcursor
              eh.downField("url").as[String].toOption.filter(_.startsWith("http")).map { u =>
                val title = eh.downField("title").as[String].toOption.getOrElse("")
                val age = eh.downField("page_age").as[String].toOption.map(a => s"Updated: $a").getOrElse("")
                (title, u, age)
              }
            }
          else if bh.downField("type").as[String].toOption.contains("text") then
            bh.downField("citations").as[List[Json]].toOption.getOrElse(Nil).flatMap { cit =>
              val ch = cit.hcursor
              ch.downField("url").as[String].toOption.filter(_.startsWith("http")).map { u =>
                val title = ch.downField("title").as[String].toOption.getOrElse("")
                val cited = ch.downField("cited_text").as[String].toOption.getOrElse("")
                (title, u, cited)
              }
            }
          else Nil
        }
        fromToolResults.foldLeft(List.empty[(String, String, String)]) { case (acc, item) =>
          if acc.exists(_._2 == item._2) then acc else acc :+ item
        }
      }
      .filter(_.nonEmpty)

  private[llm] def parseMcpJsonRpcPayload(body: String): Option[Json] =
    val trimmed = body.trim
    if trimmed.isEmpty then None
    else if trimmed.startsWith("{") || trimmed.startsWith("[") then io.circe.parser.parse(trimmed).toOption
    else
      val dataJsons = trimmed.linesIterator
        .map(_.trim)
        .filter(_.startsWith("data:"))
        .map(_.stripPrefix("data:").trim)
        .filter(d => d.nonEmpty && d != "[DONE]")
        .flatMap(io.circe.parser.parse(_).toOption)
        .toList
      dataJsons.reverse
        .find { j =>
          val h = j.hcursor
          h.downField("result").focus.isDefined || h.downField("error").focus.isDefined
        }
        .orElse(dataJsons.lastOption)

  private[llm] def checkMcpEnvelopeError(json: Json): Option[String] =
    val h = json.hcursor
    val successFalse = h.downField("success").as[Boolean].toOption.contains(false)
    val envelopeCode = h.downField("code").as[Int].toOption
    if successFalse || envelopeCode.exists(_ >= 400) then
      val c = envelopeCode.getOrElse(400)
      val msg = h
        .downField("msg")
        .as[String]
        .toOption
        .orElse(h.downField("message").as[String].toOption)
        .getOrElse(json.noSpaces.take(200))
      if c == 401 || c == 403 then Some(s"standalone search API auth failed (code $c): $msg")
      else if c == 429 then Some(s"standalone search API quota/rate limited (code 429): $msg")
      else Some(s"standalone search API error (code $c): $msg")
    else
      val rpcErr = h.downField("error")
      if rpcErr.focus.isDefined then
        val msg = rpcErr
          .downField("message")
          .as[String]
          .toOption
          .getOrElse(rpcErr.focus.map(_.noSpaces).getOrElse("MCP error"))
        Some(s"MCP tool error: ${msg.take(200)}")
      else None

  private[llm] def extractMcpResultText(json: Json): Either[String, String] =
    checkMcpEnvelopeError(json) match
      case Some(err) => Left(err)
      case None =>
        val resH = json.hcursor.downField("result")
        val isErr = resH.downField("isError").as[Boolean].toOption.contains(true)
        val texts = resH.downField("content").as[List[Json]].toOption.getOrElse(Nil).flatMap { blk =>
          blk.hcursor.downField("text").as[String].toOption.map(_.trim).filter(_.nonEmpty)
        }
        val combined =
          if texts.nonEmpty then texts.mkString("\n\n")
          else resH.downField("text").as[String].toOption.map(_.trim).filter(_.nonEmpty).getOrElse("")
        if isErr then Left(s"MCP tool returned error: ${combined.take(200)}")
        else if combined.isEmpty then Left("MCP tool returned empty content")
        else Right(combined)

  private[llm] def selectMcpToolName(
    availableTools: List[String],
    preferredNames: Seq[String],
    matchKeywords: Seq[String] = Nil
  ): Option[String] =
    val nonEmpty = availableTools.map(_.trim).filter(_.nonEmpty)
    if nonEmpty.isEmpty then None
    else
      def norm(s: String): String = s.toLowerCase.replace("_", "").replace("-", "")
      preferredNames
        .collectFirst(Function.unlift(p => nonEmpty.find(_ == p)))
        .orElse {
          val byNorm = nonEmpty.map(t => norm(t) -> t).toMap
          preferredNames.collectFirst(Function.unlift(p => byNorm.get(norm(p))))
        }
        .orElse {
          val normKw = matchKeywords.map(norm).filter(_.nonEmpty)
          if normKw.isEmpty then None
          else nonEmpty.find(t => normKw.exists(kw => norm(t).contains(kw)))
        }
        .orElse(if nonEmpty.size == 1 then nonEmpty.headOption else None)

  private def isMcpToolNotFoundError(err: String): Boolean =
    val lower = err.toLowerCase
    lower.contains("tool not found") || lower.contains("unknown tool") || lower.contains("method not found")

  private[llm] def executeMcpToolCall(
    endpointUrl: String,
    apiKey: String,
    toolName: String,
    arguments: Json,
    timeoutMs: Int,
    fallbackToolNames: Seq[String] = Nil,
    matchKeywords: Seq[String] = Nil
  ): Either[String, String] =
    try
      val backend = HttpFaces.sttpSync(HttpFaces.sharedToolsSync)
      def sendRpc(payload: Json, sessionId: Option[String]): Response[String] =
        val req0 = basicRequest
          .post(uri"$endpointUrl")
          .header("Content-Type", "application/json")
          .header("Accept", "application/json, text/event-stream")
          .header("Authorization", s"Bearer $apiKey")
        val req1 = sessionId.fold(req0)(sid => req0.header("Mcp-Session-Id", sid))
        req1.body(payload.noSpaces).readTimeout(timeoutMs.millis).response(asStringAlways).send(backend)

      def invokeTool(name: String, sid: Option[String], rpcId: Int): Either[String, String] =
        val callPayload = Json.obj(
          "jsonrpc" -> "2.0".asJson,
          "id" -> rpcId.asJson,
          "method" -> "tools/call".asJson,
          "params" -> Json.obj(
            "name" -> name.asJson,
            "arguments" -> arguments
          )
        )
        val callResp = sendRpc(callPayload, sid)
        if !callResp.code.isSuccess then
          Left(classifyStandaloneError(callResp.code.code, callResp.body, timeout = false))
        else
          parseMcpJsonRpcPayload(callResp.body) match
            case Some(json) => extractMcpResultText(json)
            case None => Left(s"MCP tool call returned unparseable body: ${callResp.body.take(200)}")

      def discoverTools(sid: Option[String]): Either[String, List[String]] =
        val listPayload = Json.obj(
          "jsonrpc" -> "2.0".asJson,
          "id" -> 3.asJson,
          "method" -> "tools/list".asJson,
          "params" -> Json.obj()
        )
        val listResp = sendRpc(listPayload, sid)
        if !listResp.code.isSuccess then
          Left(classifyStandaloneError(listResp.code.code, listResp.body, timeout = false))
        else
          parseMcpJsonRpcPayload(listResp.body) match
            case None => Left(s"MCP tools/list returned unparseable body: ${listResp.body.take(200)}")
            case Some(json) =>
              checkMcpEnvelopeError(json) match
                case Some(err) => Left(err)
                case None =>
                  val tools = json.hcursor.downField("result").downField("tools").as[List[Json]].toOption.getOrElse(Nil)
                  Right(tools.flatMap(_.hcursor.downField("name").as[String].toOption.map(_.trim).filter(_.nonEmpty)))

      val initPayload = Json.obj(
        "jsonrpc" -> "2.0".asJson,
        "id" -> 1.asJson,
        "method" -> "initialize".asJson,
        "params" -> Json.obj(
          "protocolVersion" -> "2024-11-05".asJson,
          "capabilities" -> Json.obj(),
          "clientInfo" -> Json.obj("name" -> "stand".asJson, "version" -> "1.0".asJson)
        )
      )
      val initResp = sendRpc(initPayload, None)
      if !initResp.code.isSuccess then Left(classifyStandaloneError(initResp.code.code, initResp.body, timeout = false))
      else
        val initErr = parseMcpJsonRpcPayload(initResp.body).flatMap(checkMcpEnvelopeError)
        initErr match
          case Some(err) => Left(err)
          case None =>
            val sid =
              initResp.header("Mcp-Session-Id").orElse(initResp.header("mcp-session-id")).map(_.trim).filter(_.nonEmpty)
            invokeTool(toolName, sid, rpcId = 2) match
              case Right(ok) => Right(ok)
              case Left(err) if isMcpToolNotFoundError(err) =>
                discoverTools(sid) match
                  case Left(_) => Left(err)
                  case Right(discovered) =>
                    selectMcpToolName(discovered, toolName +: fallbackToolNames, matchKeywords) match
                      case Some(resolved) if resolved != toolName =>
                        invokeTool(resolved, sid, rpcId = 4)
                      case _ =>
                        val avail = if discovered.isEmpty then "none" else discovered.mkString(", ")
                        Left(s"$err (available MCP tools: $avail)")
              case Left(err) => Left(err)
    catch
      case e: Exception =>
        val raw = Option(e.getMessage).getOrElse(e.getClass.getSimpleName)
        val isTimeout = raw.toLowerCase.contains("timed out") || raw.toLowerCase.contains("timeout")
        Left(classifyStandaloneError(0, raw.take(120), timeout = isTimeout))

  /**
   * Synchronous standalone search call (sttp over the layer sharedToolsSync
   * backend — SharedBackend.instance 的阶段 2 层内承接，构造参数逐字一致；no
   * LlmHandle, zero model tokens, no model health/quota gating). Returns
   * Right(formatted result with `search-api:<provider>` provenance) or
   * Left(diagnostic).
   */
  def executeStandaloneSearch(query: String, cfg: StandaloneSearchConfig): Either[String, String] =
    cfg.kind match
      case StandaloneSearchKind.ZhipuCodingPlanMcp =>
        executeMcpToolCall(
          cfg.baseUrl,
          cfg.apiKey,
          "web_search_prime",
          standaloneRequestBody(query, cfg.engine, cfg.kind),
          StandaloneSearchConfig.TimeoutMs,
          fallbackToolNames = Seq("webSearchPrime"),
          matchKeywords = Seq("search")
        ).flatMap { text =>
          parseStandaloneResults(text) match
            case Some(entries) if entries.nonEmpty =>
              Right(formatStandaloneResult(cfg.provider, formatEntries(entries)))
            case _ if text.trim.nonEmpty =>
              Right(formatStandaloneResult(cfg.provider, text.trim))
            case _ =>
              Left(s"standalone search API returned no parseable results (${cfg.provider})")
        }
      case _ =>
        try
          val backend = HttpFaces.sttpSync(HttpFaces.sharedToolsSync)
          val baseReq = basicRequest
            .post(uri"${cfg.baseUrl}")
            .header("Content-Type", "application/json")
          val authedReq = cfg.kind match
            case StandaloneSearchKind.AnthropicWebSearch =>
              baseReq
                .header("x-api-key", cfg.apiKey)
                .header("anthropic-version", "2023-06-01")
            case _ =>
              baseReq.header("Authorization", s"Bearer ${cfg.apiKey}")
          val request = authedReq
            .body(standaloneRequestBody(query, cfg.engine, cfg.kind).noSpaces)
            .readTimeout(StandaloneSearchConfig.TimeoutMs.millis)
            .response(asStringAlways)
          val resp = request.send(backend)
          if !resp.code.isSuccess then Left(classifyStandaloneError(resp.code.code, resp.body, timeout = false))
          else
            parseStandaloneResults(resp.body) match
              case Some(entries) if entries.nonEmpty =>
                Right(formatStandaloneResult(cfg.provider, formatEntries(entries)))
              case _ => Left(s"standalone search API returned no parseable results (${cfg.provider})")
        catch
          case e: Exception =>
            val raw = Option(e.getMessage).getOrElse(e.getClass.getSimpleName)
            val isTimeout = raw.toLowerCase.contains("timed out") || raw.toLowerCase.contains("timeout")
            Left(classifyStandaloneError(0, raw.take(120), timeout = isTimeout))

  private[llm] def standaloneFetchRequestBody(url: String): Json =
    standaloneFetchRequestBody(url, StandaloneFetchKind.DeepSeekFetch)

  private[llm] def standaloneFetchRequestBody(url: String, kind: StandaloneFetchKind): Json =
    kind match
      case StandaloneFetchKind.ZhipuReader =>
        Json.obj(
          "url" -> url.asJson,
          "return_format" -> "markdown".asJson,
          "retain_images" -> false.asJson,
          "timeout" -> 20.asJson
        )
      case StandaloneFetchKind.ZhipuCodingPlanMcp =>
        Json.obj("url" -> url.asJson)
      case StandaloneFetchKind.DeepSeekFetch | StandaloneFetchKind.KimiFetch =>
        Json.obj("url" -> url.asJson)
      case StandaloneFetchKind.AnthropicWebFetch =>
        Json.obj(
          "model" -> "claude-sonnet-4-20250514".asJson,
          "max_tokens" -> 4096.asJson,
          "tools" -> Json.arr(
            Json.obj(
              "type" -> "web_fetch_20250910".asJson,
              "name" -> "web_fetch".asJson,
              "max_uses" -> 1.asJson
            )
          ),
          "messages" -> Json.arr(
            Json.obj("role" -> "user".asJson, "content" -> s"Fetch and return the main content of $url".asJson)
          )
        )

  private[llm] def parseStandaloneFetchContent(body: String): Option[String] =
    val trimmed = body.trim
    if trimmed.isEmpty then None
    else
      parseJsonUnwrappingString(trimmed) match
        case Some(json) =>
          val h = json.hcursor
          val zhipuReader = h
            .downField("reader_result")
            .downField("content")
            .as[String]
            .toOption
            .map(_.trim)
            .filter(_.nonEmpty)
            .map { content =>
              val title =
                h.downField("reader_result").downField("title").as[String].toOption.map(_.trim).filter(_.nonEmpty)
              title match
                case Some(t) if !content.startsWith(s"# $t") => s"# $t\n\n$content"
                case _ => content
            }
          val topContentWithTitle = h
            .downField("content")
            .as[String]
            .toOption
            .map(_.trim)
            .filter(_.nonEmpty)
            .map { content =>
              val title = h.downField("title").as[String].toOption.map(_.trim).filter(_.nonEmpty)
              title match
                case Some(t) if !content.startsWith(s"# $t") => s"# $t\n\n$content"
                case _ => content
            }
          val anthropicFetch = h.downField("content").as[List[Json]].toOption.flatMap { blocks =>
            val toolData = blocks
              .collectFirst {
                case blk if blk.hcursor.downField("type").as[String].toOption.contains("web_fetch_tool_result") =>
                  val inner = blk.hcursor.downField("content")
                  inner
                    .downField("content")
                    .downField("source")
                    .downField("data")
                    .as[String]
                    .toOption
                    .orElse(inner.downField("content").downField("text").as[String].toOption)
                    .orElse(inner.downField("text").as[String].toOption)
              }
              .flatten
              .map(_.trim)
              .filter(_.nonEmpty)
            toolData.orElse {
              val texts = blocks.flatMap { blk =>
                if blk.hcursor.downField("type").as[String].toOption.contains("text") then
                  blk.hcursor.downField("text").as[String].toOption.map(_.trim).filter(_.nonEmpty)
                else None
              }
              if texts.nonEmpty then Some(texts.mkString("\n\n")) else None
            }
          }
          zhipuReader
            .orElse(h.downField("markdown").as[String].toOption.map(_.trim).filter(_.nonEmpty))
            .orElse(topContentWithTitle)
            .orElse(h.downField("text").as[String].toOption.map(_.trim).filter(_.nonEmpty))
            .orElse(h.downField("result").as[String].toOption.map(_.trim).filter(_.nonEmpty))
            .orElse(h.downField("data").downField("content").as[String].toOption.map(_.trim).filter(_.nonEmpty))
            .orElse(h.downField("data").downField("markdown").as[String].toOption.map(_.trim).filter(_.nonEmpty))
            .orElse(anthropicFetch)
        case None => Some(trimmed)

  /**
   * Synchronous standalone fetch call (Zhipu Reader / DeepSeek Fetch / Kimi Fetch / Anthropic WebFetch).
   * Returns Right(formatted content with provenance) or Left(diagnostic).
   */
  def executeStandaloneFetch(
    url: String,
    cfg: StandaloneFetchConfig,
    maxChars: Int = 20_000
  ): Either[String, String] =
    cfg.kind match
      case StandaloneFetchKind.ZhipuCodingPlanMcp =>
        executeMcpToolCall(
          cfg.baseUrl,
          cfg.apiKey,
          "webReader",
          standaloneFetchRequestBody(url, cfg.kind),
          StandaloneSearchConfig.FetchTimeoutMs,
          fallbackToolNames = Seq("web_reader"),
          matchKeywords = Seq("reader", "fetch")
        ).flatMap { text =>
          parseStandaloneFetchContent(text) match
            case Some(content) =>
              val capped = if maxChars > 0 && content.length > maxChars then content.take(maxChars) else content
              Right(s"Fetch source: fetch-api:${cfg.provider} (standalone fetch API)\n\n$capped")
            case None =>
              Left(s"standalone fetch API returned empty content (${cfg.provider})")
        }
      case _ =>
        try
          val backend = HttpFaces.sttpSync(HttpFaces.sharedToolsSync)
          val baseReq = basicRequest
            .post(uri"${cfg.baseUrl}")
            .header("Content-Type", "application/json")
          val authedReq = cfg.kind match
            case StandaloneFetchKind.AnthropicWebFetch =>
              baseReq
                .header("x-api-key", cfg.apiKey)
                .header("anthropic-version", "2023-06-01")
                .header("anthropic-beta", "web-fetch-2025-09-10")
            case _ =>
              baseReq.header("Authorization", s"Bearer ${cfg.apiKey}")
          val request = authedReq
            .body(standaloneFetchRequestBody(url, cfg.kind).noSpaces)
            .readTimeout(StandaloneSearchConfig.FetchTimeoutMs.millis)
            .response(asStringAlways)
          val resp = request.send(backend)
          if !resp.code.isSuccess then Left(classifyStandaloneError(resp.code.code, resp.body, timeout = false))
          else
            parseStandaloneFetchContent(resp.body) match
              case Some(content) =>
                val capped = if maxChars > 0 && content.length > maxChars then content.take(maxChars) else content
                Right(s"Fetch source: fetch-api:${cfg.provider} (standalone fetch API)\n\n$capped")
              case None => Left(s"standalone fetch API returned empty content (${cfg.provider})")
        catch
          case e: Exception =>
            val raw = Option(e.getMessage).getOrElse(e.getClass.getSimpleName)
            val isTimeout = raw.toLowerCase.contains("timed out") || raw.toLowerCase.contains("timeout")
            Left(classifyStandaloneError(0, raw.take(120), timeout = isTimeout))

  def executeProviderFetchFor(
    url: String,
    maxChars: Int = 20_000,
    standalone: Option[StandaloneFetchConfig] = None,
    health: Option[ProviderHealthPort] = None
  ): IO[Option[String]] =
    standalone.orElse(loadStandaloneFetchConfig()) match
      case None => IO.pure(None)
      case Some(cfg) =>
        IO.blocking(executeStandaloneFetch(url, cfg, maxChars)).flatMap {
          case Right(content) =>
            health.traverse_(_.recordSearchSuccess()).as(Some(content))
          case Left(err) =>
            health.traverse_(_.recordSearchFailure(err)) *>
              logger.warn(s"Standalone fetch failed (${cfg.provider}): $err — degrading to builtin WebFetch").as(None)
        }

  private def formatStandaloneResult(providerId: String, content: String): String =
    s"Search source: search-api:$providerId (standalone search API, per-call SLA)\n\n$content"

  /**
   * Tier 2a call + health recording (P2-6: the search API health channel
   * lives in ProviderHealthMonitor, independent of model-provider health).
   */
  // 严格DAG第⑥步第三批A裁定(dwfq-5c7a31ea-1,R-D):health 参数窄化 Option[ProviderHealthMonitor]→
  // Option[ProviderHealthPort](core 端口,recordSearchSuccess/recordSearchFailure 已镜像扩面;
  // 方法体仅经端口面调用,零行为差)——agent 侧经窄视图 AgentRuntimePort.healthMonitor 传参同型。
  private def executeStandaloneFor(
    query: String,
    cfg: StandaloneSearchConfig,
    health: Option[ProviderHealthPort]
  ): IO[Either[String, String]] =
    IO.blocking(executeStandaloneSearch(query, cfg)).flatTap {
      case Right(_) => health.traverse_(_.recordSearchSuccess())
      case Left(err) => health.traverse_(_.recordSearchFailure(err))
    }

  /**
   * WebSearch Tier resolution (P2, 2026-08-25): Tier 2a standalone search
   * API FIRST (configured `search` block — per-call billing, independent of
   * model quotas), then Tier 2b (provider builtin via the model pipeline),
   * then the caller falls back to Tier 3 (builtin aggregation). A 2a failure
   * degrades to 2b with a diagnostic; no `search` config → 2a skipped
   * silently (zero-migration for existing users).
   */
  def executeProviderSearchFor(
    query: String,
    llm: Option[LlmHandle[IO]],
    sessionId: String,
    agentId: String,
    agentModel: Option[AgentModelConfig],
    standalone: Option[StandaloneSearchConfig] = None,
    // 严格DAG第⑥步第三批A裁定(dwfq-5c7a31ea-1,R-D):窄化见 executeStandaloneFor 注释。
    health: Option[ProviderHealthPort] = None
  ): IO[Option[String]] =
    val cfg = standalone.orElse(loadStandaloneSearchConfig())
    cfg match
      case Some(c) =>
        executeStandaloneFor(query, c, health).flatMap {
          case Right(result) => IO.pure(Some(result))
          case Left(err) =>
            logger
              .warn(s"Tier 2a standalone search failed (${c.provider}): $err — degrading to Tier 2b (provider builtin)")
              *> tier2b(query, llm, sessionId, agentId, agentModel)
        }
      case None => tier2b(query, llm, sessionId, agentId, agentModel)

  end executeProviderSearchFor

  /**
   * Tier 2b: the model-builtin search path (unchanged from P0/#356 — chain-
   * wide reorder so a deepseek-headed chain routes to a search-capable
   * fallback). Runs through the FULL LlmHandle pipeline.
   */
  private def tier2b(
    query: String,
    llm: Option[LlmHandle[IO]],
    sessionId: String,
    agentId: String,
    agentModel: Option[AgentModelConfig]
  ): IO[Option[String]] =
    llm match
      case None => IO.pure(None)
      case Some(handle) =>
        // #356: the search sub-request must not be bound to the MAIN chain
        // head's search capability. Reorder the chain so search-capable
        // providers lead — the full LlmHandle pipeline (health/gate/fallback)
        // then lands on the first AVAILABLE search-capable provider. Only
        // when NO chain member has builtin search (or the chain is empty)
        // do we go Tier 3 directly.
        searchOrderedModel(agentModel) match
          case None => IO.pure(None) // Tier 3 directly (no chain / deepseek-only / provider-x / unknown)
          case Some(ordered) =>
            chainHeadProviderId(Some(ordered)).flatMap(capabilityFor(_, "")) match
              case None => IO.pure(None) // no search-capable member in chain → Tier 3
              case Some(kind) =>
                execute(query, handle, sessionId, agentId, Some(ordered), kind)

  private def execute(
    query: String,
    handle: LlmHandle[IO],
    sessionId: String,
    agentId: String,
    agentModel: Option[AgentModelConfig],
    kind: ProviderSearchKind
  ): IO[Option[String]] =
    def loop(messages: List[Message], round: Int, sawKimiSearch: Boolean): IO[Option[String]] =
      if round > MaxSearchRounds then
        logger
          .warn(s"provider search exceeded round budget ($MaxSearchRounds) — degrading to builtin")
          .as(None)
      else
        handle
          .send(
            LlmRequest(
              messages = messages,
              sessionId = sessionId,
              agentId = agentId,
              tools = Some(Nil),
              agentModel = agentModel
            )
          )
          .flatMap { resp =>
            val kimiCalls = resp.toolCalls.filter(_.name == KimiWebSearchToolName)
            if kimiCalls.nonEmpty then
              // kimi round-trip: echo the model's arguments back verbatim as
              // the tool results; the search happens server-side next round.
              val echoMessages = messages ++
                List(
                  Message(
                    MessageRole.Assistant,
                    Right(resp.toolCalls.map(tc => ContentBlock.ToolUse(tc.id, tc.name, tc.input)))
                  )
                ) ++
                kimiCalls.map(tc =>
                  Message(MessageRole.User, Right(List(ContentBlock.ToolResult(tc.id, kimiEchoContent(tc)))))
                )
              loop(echoMessages, round + 1, sawKimiSearch = true)
            else
              evidence(resp, sawKimiSearch) match
                case Some(content) =>
                  IO.pure(Some(formatProviderResult(resp.meta.providerId, content)))
                case None =>
                  logger
                    .info(
                      s"provider search produced no search evidence (provider=${resp.meta.providerId}, " +
                        s"searchInfo=${resp.searchInfo.isDefined}, kimiRoundTrip=$sawKimiSearch) — " +
                        "degrading to builtin aggregation"
                    )
                    .as(None)
            end if
          }

    loop(List(Message(MessageRole.User, Left(searchPrompt(query)))), 1, sawKimiSearch = false)
      .handleErrorWith { e =>
        logger
          .warn(s"provider search failed (${e.getMessage.take(160)}) — degrading to builtin aggregation")
          .as(None)
      }
  end execute

  /** Success evidence for a provider search response. */
  private def evidence(resp: LlmResponse, sawKimiSearch: Boolean): Option[String] =
    resp.searchInfo.flatMap(searchEntries) match
      case Some(entries) if entries.nonEmpty => Some(formatEntries(entries))
      case _ =>
        if sawKimiSearch && resp.reply.nonEmpty then Some(resp.reply.take(15_000))
        else None

  /**
   * Normalize zhipu's `web_search` array / qwen's `search_info` object into
   * (title, url, snippet) triples. Entries without a URL are dropped — a
   * source-less entry cannot be cited. Field-name note: zhipu's entries use
   * `link` for the URL (verified against the real endpoint 2026-08-23);
   * qwen uses `url` — accept both.
   */
  private[llm] def searchEntries(searchInfo: Json): Option[List[(String, String, String)]] =
    val arr: Option[List[Json]] =
      if searchInfo.isArray then searchInfo.asArray.map(_.toList)
      else if searchInfo.isObject then
        searchInfo.hcursor
          .downField("search_results")
          .as[List[Json]]
          .toOption
          .orElse(searchInfo.hcursor.downField("results").as[List[Json]].toOption)
      else None
    arr.map(_.flatMap { entry =>
      val h = entry.hcursor
      val urlOpt = h
        .downField("url")
        .as[String]
        .toOption
        .orElse(h.downField("link").as[String].toOption)
      urlOpt.filter(u => u.startsWith("http")).map { url =>
        val title = h.downField("title").as[String].toOption.getOrElse("")
        val snippet =
          h.downField("content")
            .as[String]
            .toOption
            .orElse(h.downField("snippet").as[String].toOption)
            .orElse(h.downField("summary").as[String].toOption)
            .getOrElse("")
        (title, url, snippet)
      }
    })

  end searchEntries

  private def formatEntries(entries: List[(String, String, String)]): String =
    entries
      .map { case (title, url, snippet) =>
        val t = if title.nonEmpty then s"**$title**\n" else ""
        val s = if snippet.nonEmpty then s"\n$snippet" else ""
        s"$t$url$s"
      }
      .mkString("\n\n")

  private def formatProviderResult(providerId: String, content: String): String =
    s"Search source: provider:$providerId (provider builtin web search, SLA-backed)\n\n$content"

end SearchProviderResolver
