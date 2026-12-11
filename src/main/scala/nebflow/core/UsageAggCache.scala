package nebflow.core

import io.circe.generic.semiauto.{deriveDecoder, deriveEncoder}
import io.circe.{Decoder, Encoder}

import java.time.{LocalDateTime, ZoneId}

/**
 * Additive token counters — the merge unit of the incremental aggregate cache.
 *
 * Every field is a plain sum over records, so two disjoint byte ranges of the
 * append-only source merge by component-wise addition (`+`).
 *
 * `costEquivalent` is deliberately NOT a field here. Its formula
 * `(input - cacheRead) + (cacheRead * 0.1).toLong` truncates, so
 * `Σ cost(cell) != cost(Σ cell)` — summing per-cell costs accumulates one
 * truncation error per cell. It must be recomputed exactly once on the merged
 * totals (see [[UsageAggCache.build]]).
 */
final case class UsageCounters(count: Long, input: Long, output: Long, cacheRead: Long, cacheWrite: Long):

  def +(other: UsageCounters): UsageCounters =
    UsageCounters(
      count + other.count,
      input + other.input,
      output + other.output,
      cacheRead + other.cacheRead,
      cacheWrite + other.cacheWrite
    )

object UsageCounters:
  val zero: UsageCounters = UsageCounters(0L, 0L, 0L, 0L, 0L)
  given Encoder[UsageCounters] = deriveEncoder
  given Decoder[UsageCounters] = deriveDecoder

/**
 * One cell of the aggregate cache: a (provider, model, agent, category) tuple inside one
 * local-time hour (the hour key format is the store's `hourKey`).
 *
 * `agent` 是**归属键**（`bot:<id>` / `bot:bot-default` / `subagent` / `small-llm` 站点 id /
 * `temp`），`category` 是第二维（`default` / `subagent` / `small-llm` / `temp` /
 * `system`）——面板按 Bot 拆行、行内展开类别明细就是这两个维度的组合读面。
 *
 * The hour is the time granularity because it is the finest key any query shape
 * needs: `dim=hour` groups by it, `dim=day` groups by its date part, and every
 * other dim only needs it to decide whether a window edge cuts the bucket. A
 * window whose bounds are not hour-aligned is answered by (a) the cells of the
 * hours fully inside the window plus (b) an exact re-read of the (at most two)
 * hours an edge cuts — see `UsageRecordStore.edgeCells`.
 */
final case class UsageAggCell(
  hourKey: String,
  provider: String,
  model: String,
  agent: String,
  category: String,
  counters: UsageCounters
)

object UsageAggCell:
  given Encoder[UsageAggCell] = deriveEncoder
  given Decoder[UsageAggCell] = deriveDecoder

/** Byte range in the source jsonl that covers every **consumed** line of one local hour. */
final case class HourSpan(start: Long, end: Long)

object HourSpan:
  given Encoder[HourSpan] = deriveEncoder
  given Decoder[HourSpan] = deriveDecoder

/**
 * How far the cache has consumed the append-only source.
 *
 * `byteOffset` (end of the last complete line consumed) is the primary watermark.
 * Timestamps cannot serve as one: the live corpus has 43 rows below a
 * already-seen maximum (max backstep 1511 ms), so "ts <= W is final" is false.
 * `headDigest`/`tailDigest` are 64 KiB digests of `[0, min(64Ki, W))` and
 * `[max(0, W - 64Ki), W)` — the V4 in-place-rewrite probe.
 */
final case class UsageAggWatermark(
  byteOffset: Long,
  lineCount: Long,
  droppedLines: Long,
  maxTimestamp: Long,
  headDigest: String,
  tailDigest: String
)

object UsageAggWatermark:
  given Encoder[UsageAggWatermark] = deriveEncoder
  given Decoder[UsageAggWatermark] = deriveDecoder

/**
 * On-disk form of the persisted aggregate (`<baseDir>/usage-agg-v1.json`), the
 * durable half of the token-panel incremental fix.
 *
 * Invariants: `cells` is sorted by (hourKey, provider, model, agent); every cell
 * hour key has an entry in `hourSpans`; `hourSpans` bounds are byte offsets inside
 * `[0, watermark.byteOffset]`. Violations are treated as corruption (V6) and the
 * cache is rebuilt from the source.
 */
final case class UsageAggCacheFile(
  schemaVersion: Int,
  timezoneId: String,
  watermark: UsageAggWatermark,
  cells: List[UsageAggCell],
  hourSpans: Map[String, HourSpan]
)

object UsageAggCacheFile:
  given Encoder[UsageAggCacheFile] = deriveEncoder
  given Decoder[UsageAggCacheFile] = deriveDecoder

/**
 * Pure half of the incremental aggregate cache: key derivation, cell/span merge,
 * window classification and the aggregate builder. No IO — every function here is
 * directly unit-testable (and is what the equivalence spec drives).
 */
object UsageAggCache:

  /**
   * 缓存 schema。**4**（按 Bot 拆分 + 类别第二维批）：`UsageAggCell` 增加 `category`
   * 列、归属键口径改为 `bot:<id>`，旧缓存（≤3）在 schema 闸处判为过期 ⇒ 整份重建
   * （`UsageRecordStore` 的 V-级校验：schemaVersion 不匹配 = 重建，不是错误）。
   */
  val SchemaVersion: Int = 4

  /** The dimensions `aggregate` accepts (anything else falls back to totals only). */
  val Dims: Set[String] = Set("provider", "model", "agent", "category", "hour", "day")

  /** 用量类别（第二维）词汇。 */
  val CategoryDefault = "default"
  val CategorySubagent = "subagent"
  val CategorySmallLlm = "small-llm"
  val CategoryTemp = "temp"
  val CategorySystem = "system"

  /** 根会话的归属 Bot（`bot-default` = 平台默认 Bot；历史行里记成 `Nebula`）。 */
  val RootSessionBotId: String = nebflow.core.BotTaskIsolation.DefaultBotId

  /** 根会话归属键。 */
  val RootSessionKey: String = s"bot:$RootSessionBotId"

  /** 临时会话归属键（单独成行，不混进任何 Bot）。 */
  val TempSessionKey: String = CategoryTemp

  private val UuidPattern = "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$".r

  private val AuxiliarySiteIds: Set[String] =
    nebflow.llm.kernel.KernelCallSites.all
      .filter(_ != nebflow.llm.kernel.KernelCallSites.MainAgent)
      .map(_.id.toLowerCase)
      .toSet

  private val SubagentLegacyAgents: Set[String] = Set(
    "nebflow",
    "kernel",
    "node",
    "project-dispatcher",
    "dispatcher",
    "general",
    "subagent",
    "executor"
  )

  private def classifyAuxiliarySite(raw: String): Option[String] =
    val s = raw.trim
    if s.isEmpty then None
    else
      val lower = s.toLowerCase
      if AuxiliarySiteIds.contains(lower) then Some(lower)
      else if lower.startsWith("delegate-card:") then Some(nebflow.llm.kernel.KernelCallSites.DelegateCardDigest.id)
      else None

  private def classifyAgentOrSessionToken(raw: String): Option[String] =
    val s = raw.trim
    if s.isEmpty then None
    else
      val lower = s.toLowerCase
      if lower.startsWith("delegate-") ||
        lower.startsWith("subagent-") ||
        lower.startsWith("dispatcher-") ||
        lower.startsWith("dag-") ||
        lower.startsWith("node-") ||
        lower.startsWith("kernel-") ||
        SubagentLegacyAgents.contains(lower)
      then Some(ModelRoles.SubagentWire)
      else if lower.startsWith("bot-sess-") then Some(s"bot:${s.drop("bot-sess-".length)}")
      else if lower.startsWith("bot:") then Some(s"bot:${s.drop("bot:".length)}")
      else if lower.startsWith("temp-") then Some(TempSessionKey)
      else if lower.startsWith("ask-") ||
        lower == "nebula" ||
        lower == "main" ||
        lower == ModelRoles.BotDefaultSlot ||
        UuidPattern.matches(lower)
      then Some(RootSessionKey)
      else None

  /** 归属 Bot ID 的规范拼写（去空白；空 = None）。 */
  private def normalizeBotId(raw: Option[String]): Option[String] =
    raw.map(_.trim).filter(_.nonEmpty).map { id =>
      if id.toLowerCase.startsWith("bot:") then id.drop("bot:".length) else id
    }

  /**
   * Canonicalize a usage record into (归属键, 类别) —— 按 Bot 拆分的两个正交维。
   *
   * 归属键（`agent` 维）：
   *   - 辅助 kernel 调用点（`delegate-card-digest` / `session-auto-title` / `cold-pre-compact` …）
   *     → 该站点 id（面板就此展开明细）；
   *   - 子智能体 → `subagent`；临时会话 → `temp`（单独成行，不混进任何 Bot）；
   *   - 有 `botId` 的行 → `bot:<id>`；根会话（历史记成 `Nebula` / `main` / `ask-` /
   *     UUID 会话）→ `bot:bot-default`；`bot-sess-<id>` → `bot:<id>`。
   *
   * 类别（第二维）按 `usageClass` 归一：旧值 `main` / `bot` ⇒ `default`；追不到归属
   * ⇒ `system`（面板把 `system` 归到「未归属」）。
   */
  def canonicalize(
    agent: String,
    sessionId: Option[String],
    usageClass: Option[String],
    siteId: Option[String],
    botId: Option[String]
  ): (String, String) =
    val normalizedSite = siteId.map(_.trim).filter(_.nonEmpty)
    val normalizedClass = usageClass.map(_.trim.toLowerCase).filter(_.nonEmpty)
    val providedBotId = normalizeBotId(botId)
    val auxSiteKey = normalizedSite
      .flatMap(classifyAuxiliarySite)
      .orElse(classifyAuxiliarySite(agent))
      .orElse(sessionId.flatMap(classifyAuxiliarySite))
    normalizedClass match
      case Some(ModelRoles.SmallLlmWire) =>
        (
          normalizedSite
            .flatMap(classifyAuxiliarySite)
            .orElse(normalizedSite)
            .orElse(auxSiteKey)
            .getOrElse(ModelRoles.SmallLlmWire),
          CategorySmallLlm
        )
      case Some(ModelRoles.SubagentWire) => (ModelRoles.SubagentWire, CategorySubagent)
      case Some("temp") => (TempSessionKey, CategoryTemp)
      case Some("system") => (agent.trim, CategorySystem)
      case Some("default") | Some("bot") | Some("main") =>
        (defaultKey(agent, sessionId, providedBotId), CategoryDefault)
      case _ =>
        auxSiteKey match
          case Some(site) => (site, CategorySmallLlm)
          case None =>
            val token = sessionId.flatMap(classifyAgentOrSessionToken).orElse(classifyAgentOrSessionToken(agent))
            token match
              case Some(ModelRoles.SubagentWire) => (ModelRoles.SubagentWire, CategorySubagent)
              case Some(TempSessionKey) => (TempSessionKey, CategoryTemp)
              case Some(_) => (defaultKey(agent, sessionId, providedBotId), CategoryDefault)
              case None =>
                if agent.trim.isEmpty then ("", CategorySystem)
                else (agent.trim, CategorySystem)
  end canonicalize

  def canonicalize(r: LlmUsageRecord): (String, String) =
    canonicalize(r.agent, r.sessionId, r.usageClass, r.siteId, r.botId)

  /** 类别（第二维）。 */
  def canonicalCategory(r: LlmUsageRecord): String = canonicalize(r)._2

  /**
   * 归属键。历史行（无 `botId`）按 agent/session 推断：`Nebula` / `main` / `ask-` /
   * 主会话 UUID → `bot:bot-default`；`bot-sess-<id>` / `bot:<id>` → `bot:<id>`；
   * `delegate-*` → `subagent`（未归属子智能体）。
   */
  def canonicalAgent(r: LlmUsageRecord): String = canonicalize(r)._1

  def canonicalAgent(agent: String, sessionId: Option[String]): String =
    canonicalize(agent, sessionId, None, None, None)._1

  def canonicalAgent(
    agent: String,
    sessionId: Option[String],
    usageClass: Option[String],
    siteId: Option[String]
  ): String =
    canonicalize(agent, sessionId, usageClass, siteId, None)._1

  /** `default` 类别的归属键：显式 `botId` 优先，其次会话/agent 推断，根会话归默认 Bot。 */
  private def defaultKey(agent: String, sessionId: Option[String], providedBotId: Option[String]): String =
    providedBotId
      .map(id => s"bot:$id")
      .orElse {
        sessionId
          .flatMap(classifyAgentOrSessionToken)
          .filter(_ != TempSessionKey)
          .orElse(classifyAgentOrSessionToken(agent).filter(_ != TempSessionKey))
      }
      .getOrElse(RootSessionKey)

  private val HourKeyPattern = "^\\d{4}-\\d{2}-\\d{2}T\\d{2}$".r

  /**
   * Local-time hour key — byte-for-byte the format the full-recompute path uses
   * (`UsageRecordStore.hourKey`); the equivalence spec pins the two together.
   */
  def hourKey(ts: Long, zone: ZoneId): String =
    val z = java.time.ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(ts), zone)
    f"${z.getYear}%04d-${z.getMonthValue}%02d-${z.getDayOfMonth}%02dT${z.getHour}%02d"

  /** Day key of a cell: the date part of its hour key (same local calendar). */
  def dayKey(hourKey: String): String = hourKey.take(10)

  def isHourKey(s: String): Boolean = HourKeyPattern.matches(s)

  /** Local epoch-millis bounds `[start, end)` of an hour key. */
  def hourBounds(hourKey: String, zone: ZoneId): (Long, Long) =
    val y = hourKey.substring(0, 4).toInt
    val mo = hourKey.substring(5, 7).toInt
    val d = hourKey.substring(8, 10).toInt
    val h = hourKey.substring(11, 13).toInt
    val start = LocalDateTime.of(y, mo, d, h, 0, 0).atZone(zone)
    (start.toInstant.toEpochMilli, start.plusHours(1).toInstant.toEpochMilli)

  def countersOf(r: LlmUsageRecord): UsageCounters =
    UsageCounters(
      count = 1L,
      input = r.inputTokens.toLong,
      output = r.outputTokens.toLong,
      cacheRead = r.cacheReadTokens.toLong,
      cacheWrite = r.cacheWriteTokens.toLong
    )

  def cellOf(r: LlmUsageRecord, hourKey: String): UsageAggCell =
    val (key, category) = canonicalize(r)
    UsageAggCell(hourKey, r.provider, r.model, key, category, countersOf(r))

  /** Merge two disjoint cell tables (prefix + delta); output order is the on-disk invariant. */
  def mergeCells(base: List[UsageAggCell], delta: List[UsageAggCell]): List[UsageAggCell] =
    val acc = scala.collection.mutable.LinkedHashMap.empty[(String, String, String, String, String), UsageCounters]
    def add(c: UsageAggCell): Unit =
      val k = (c.hourKey, c.provider, c.model, c.agent, c.category)
      acc.update(k, acc.getOrElse(k, UsageCounters.zero) + c.counters)
    base.foreach(add)
    delta.foreach(add)
    acc.toList
      .sortBy { case ((h, p, m, a, cat), _) => (h, p, m, a, cat) }
      .map { case ((h, p, m, a, cat), c) => UsageAggCell(h, p, m, a, cat, c) }

  /** Merge two span tables: the union of the byte ranges carrying each hour key. */
  def mergeSpans(base: Map[String, HourSpan], delta: Map[String, HourSpan]): Map[String, HourSpan] =
    val acc = scala.collection.mutable.LinkedHashMap.empty[String, HourSpan]
    def add(k: String, s: HourSpan): Unit =
      acc.update(
        k,
        acc.get(k) match
          case Some(o) => HourSpan(math.min(o.start, s.start), math.max(o.end, s.end))
          case None => s
      )
    base.foreach { case (k, s) => add(k, s) }
    delta.foreach { case (k, s) => add(k, s) }
    acc.toMap

  private def fullyInside(hourKey: String, from: Option[Long], to: Option[Long], zone: ZoneId): Boolean =
    val (hs, he) = hourBounds(hourKey, zone)
    from.forall(hs >= _) && to.forall(he <= _)

  private def intersects(hourKey: String, from: Option[Long], to: Option[Long], zone: ZoneId): Boolean =
    val (hs, he) = hourBounds(hourKey, zone)
    from.forall(he > _) && to.forall(hs < _)

  /**
   * Cells that answer the window on their own: their hour lies fully inside
   * `[from, to)`, so every record in them satisfies the time predicate.
   */
  def interiorCells(
    cache: UsageAggCacheFile,
    from: Option[Long],
    to: Option[Long],
    zone: ZoneId
  ): List[UsageAggCell] =
    if from.isEmpty && to.isEmpty then cache.cells
    else cache.cells.filter(c => fullyInside(c.hourKey, from, to, zone))

  /**
   * Hour keys a window edge cuts: they have consumed lines, they intersect the
   * window, and they are not fully inside it. Their cells must be replaced (not
   * supplemented) by an exact re-read, otherwise the partial hour would be
   * counted with records outside the window.
   */
  def edgeHours(
    hours: Iterable[String],
    from: Option[Long],
    to: Option[Long],
    zone: ZoneId
  ): List[String] =
    if from.isEmpty && to.isEmpty then Nil
    else
      hours.iterator
        .filter(h => intersects(h, from, to, zone) && !fullyInside(h, from, to, zone))
        .toList
        .sorted

  /**
   * Build the aggregate from ready-to-sum cells. Mirrors the full-recompute path
   * exactly: filter (equality on provider/model/agent) → group by dim → sort by key
   * → totals → cost recomputed on the merged totals.
   *
   * `dim=category` 是**第二维**读面：面板展开某个 Bot 行时带 `agent=<归属键>` 过滤
   * 再加 `dim=category`，得到该 Bot 的类别明细（default / subagent / small-llm …）。
   */
  def build(
    cells: Iterable[UsageAggCell],
    dim: Option[String],
    provider: Option[String],
    model: Option[String],
    agent: Option[String]
  ): UsageAggregate =
    val filtered = cells.filter { c =>
      provider.forall(_ == c.provider) && model.forall(_ == c.model) && agent.forall(_ == c.agent)
    }
    val dimKey: UsageAggCell => String = dim.map(_.toLowerCase) match
      case Some("provider") => c => c.provider
      case Some("model") => c => c.model
      case Some("agent") => c => c.agent
      case Some("category") => c => c.category
      case Some("hour") => c => c.hourKey
      case Some("day") => c => dayKey(c.hourKey)
      case _ => _ => "" // totals only
    val buckets: List[UsageBucket] = dim match
      case Some(d) if Dims.contains(d.toLowerCase) =>
        filtered
          .groupBy(dimKey)
          .toList
          .sortBy(_._1)
          .map { case (key, cs) =>
            val t = cs.foldLeft(UsageCounters.zero)(_ + _.counters)
            UsageBucket(
              key = key,
              count = t.count.toInt,
              inputTokens = t.input,
              outputTokens = t.output,
              cacheReadTokens = t.cacheRead,
              cacheWriteTokens = t.cacheWrite
            )
          }
      case _ => Nil
    val total = filtered.foldLeft(UsageCounters.zero)(_ + _.counters)
    val costEquivalent = (total.input - total.cacheRead) + (total.cacheRead * 0.1).toLong
    UsageAggregate(
      totalInput = total.input,
      totalOutput = total.output,
      totalCacheRead = total.cacheRead,
      totalCacheWrite = total.cacheWrite,
      count = total.count.toInt,
      costEquivalent = costEquivalent,
      buckets = buckets
    )
  end build

end UsageAggCache

/** Diagnostics of the persisted cache — the deterministic performance readings (J-P1/J-P2). */
final case class UsageCacheDiagnostics(
  cachePath: String,
  cacheFileExists: Boolean,
  schemaVersion: Int,
  timezoneId: String,
  byteOffset: Long,
  lineCount: Long,
  droppedLines: Long,
  maxTimestamp: Long,
  cellCount: Int,
  hourCount: Int,
  sourceSize: Long,
  /**
   * Source bytes consumed by the most recent source-advancing `ensureCache` (a full
   * rebuild or an R2 delta merge). A cache hit consumes nothing but does not clear this
   * value, so the reading describes the last actual advance; use [[totalSourceBytes]]
   * (which must not grow across warm requests) to judge J-P2.
   */
  lastDeltaBytes: Long,
  /** Source bytes consumed by this store instance in total (the lock/single-flight reading). */
  totalSourceBytes: Long,
  /** Times the cache layer threw and the request was served by the full recompute. */
  fallbacks: Long,
  /** `loadAll` calls (whole-ledger reads) — 0 growth over warm requests is the anti-fake judge. */
  fullPathCalls: Long,
  /** Bytes read by whole-ledger reads. */
  fullPathBytes: Long,
  /** Full rebuilds performed by this store instance (V1–V7 exceptions only). */
  rebuilds: Long,
  /** Incremental merges performed by this store instance. */
  increments: Long,
  /** `ensureCache` calls answered without touching the source content. */
  hits: Long
)
