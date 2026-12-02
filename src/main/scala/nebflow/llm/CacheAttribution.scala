package nebflow.llm

import cats.syntax.functor.*
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.shared.{NebflowLogger, StreamChunk, TokenUsage}

import scala.collection.mutable

/**
 * 可归因观测（cache-warmup 批 2026-11-06，方案 §三 + 作者补充令 §三）。
 *
 * 目标：每次实际候选发送，在**最终 wire 装配点**（两适配器的 body/requestMessages）
 * 采指纹；usage 落账时与同 (session, provider, model) 域**上一发**比对，把 miss
 * 归因到明确类别；区分「证实客户端变了」与「客户端没观测到变化」（后者只标
 * unknown，**不谎称已证实驱逐**）。
 *
 * 纪律（方案 §三 + 补充令 §三.8 逐条对应）：
 *   · 本地会话盐摘要——指纹混入每进程随机盐，不落密钥、不落正文（只存
 *     hash/计数/位置/长度）；日志行同口径（只含类别/索引/计数/域身份）。
 *   · 有界——每域指纹窗口 2 发、域表封顶 1024、miss 环封顶 512；段落指纹向量
 *     封顶 2048 条消息（超额只存总数）；哈希走 Json 结构折叠（**不做**全历史
 *     noSpaces 序列化，零 O(history) 内存放大）。
 *   · 口径——总率 = sum(cacheRead)/sum(input)，**不是**逐请求百分比平均
 *     （CacheAttributionSpec 判据⑦机械钉）；缺失 usage（None）单列
 *     UsageMissing，不进分母、不假装命中或免费；warmup 类账目与业务类
 *     **分列**（本批保温=shadow 零发送，字段先行，防未来混账）。
 *   · 归因类别（MissCategory）：NewSession / DomainSwitched（跨供应商或凭据域）/
 *     ConfigChanged（tools/system/thinking 指纹变化，标首个变化轴）/
 *     HistoryChanged（历史内容或顺序变化，标首个差异消息位）/ CompactionRebuild
 *     （前部重建：首位变且变短）/ EphemeralMarkerMisplaced（marker 落入临时段）/
 *     PersistentBreakpointMissing（非空持久历史无 marker）/ PersistentBreakpointMisplaced
 *     （持久 marker 不在尾消息）/ Unknown（指纹全同仍 miss ⇒ 供应商侧，只标记不断言）。
 *
 * 审查修复批（2026-11-28，`D:/stand-tmp/audit-cache-hit-rate` §3/§4 派发令）：
 * ① 指纹覆盖**完整 wire 消息**——字符串 content（OpenAI 兼容面对纯文本/工具结果
 *    就是这种形状）、`tool_calls`（含 id/name/arguments）、`tool` role 与其
 *    `tool_call_id` 配对标识、`reasoning_content` 旁支，一律进稳定序列化；
 *    旧实现只拍平 `content[]` 数组块 ⇒ 上述四类内容对指纹**完全不可见**，
 *    于是「历史真变了」被误判成「客户端未观测到变化 ⇒ unknown」（审查中
 *    unknown 402/469）。
 * ② 显式断点判据只对**有 cache_control 语义的协议面**成立：OpenAI 兼容面是
 *    隐式前缀缓存、从不写 marker，旧实现把「非空持久历史无 marker」套上去，
 *    产出 30 条 `persistent-breakpoint-missing` 假报（全部落在 d7c3cb54 的
 *    openai 兼容腿上）。另一条同源假报：`StablePrefix` / `None_` 腿**本就不钉
 *    尾断点**，也不许报缺。
 * ③ 「缺报」与「确实零命中」分离（UsagePresence）：无 usage = Missing；
 *    有 usage 但**没有**缓存读数字段 = Unreported（不知道，不是 0）；拿到读数
 *    且为 0 = Observed 真零命中。三者计数、日志字段都不混。
 *
 * 运行入口：`sbt "Test/testOnly nebflow.llm.CacheAttributionSpec"`
 * 归属 CI：既有 `sbt test` 家族。
 */
object CacheAttribution:

  private val logger = NebflowLogger.forName("nebflow.llm.cache-attribution")
  @volatile private[llm] var attributionLogSink: String => Unit = logger.infoSync

  /** 每进程随机盐（指纹去内容化；跨实例不可比是特性不是缺陷）。 */
  private val salt: Long = scala.util.Random.nextLong()

  // ── 有界常量 ──────────────────────────────────────────────────────────
  private val DomainCap = 1024 // (session, provider, model) 域表封顶
  private val MissRing = 512 // 最近归因记录
  private val MaxHistorySegments = 2048 // 消息段落指纹向量封顶（超额只记总数）

  /** 协议面常量：只有 Anthropic 面把 `cache_control` 写上线（显式断点）。 */
  private val FaceAnthropic = "anthropic"

  /**
   * 命中带阈值：read/input ≥ 0.5 记正常带（不做归因）；< 0.5 进归因。
   * 口径声明：这是观测阈值不是供应商契约（补充令一：不拿命中率当远端契约）。
   */
  private val MissThreshold = 0.5

  // ── 指纹结构 ──────────────────────────────────────────────────────────

  final case class WireFingerprint(
    face: String, // "anthropic" | "openai"
    providerId: String,
    model: String,
    sessionId: String,
    agentId: String,
    streaming: Boolean,
    thinkingFp: Long,
    toolsFp: Long,
    toolsCount: Int,
    systemFp: Long,
    systemChars: Long,
    /** 逐消息稳定序列化指纹（封顶 MaxHistorySegments）；索引 = 持久历史消息位。 */
    historySegmentFps: Vector[Long],
    historySegments: Int, // 未封顶总数 = 持久历史消息数
    historyChars: Long,
    breakpointIdx: Int, // 持久区内的断点消息位（-1 = 无）
    ephemeralSegments: Int,
    ephemeralChars: Long,
    /** 缺陷签名：marker 漏进临时段（旧装配「断点钉在 H+R 的 R 上」的直接证据）。 */
    ephemeralMarked: Boolean,
    /** 本协议面是否给显式断点（cache_control）语义——openai 兼容面为 false。 */
    markerFace: Boolean,
    /** 本腿是否**应当**钉尾断点（markerFace ∧ 断点策略 Conversation）；否则缺断点不是缺陷。 */
    expectsTailMarker: Boolean,
    sentAtMs: Long
  )

  sealed trait MissCategory:
    def name: String

  case object NewSession extends MissCategory:
    val name = "new-session"

  case object DomainSwitched extends MissCategory:
    val name = "domain-switched"

  case object ConfigChanged extends MissCategory:
    val name = "config-changed"

  case object HistoryChanged extends MissCategory:
    val name = "history-changed"

  case object CompactionRebuild extends MissCategory:
    val name = "compaction-rebuild"

  case object EphemeralMarkerMisplaced extends MissCategory:
    val name = "ephemeral-marker-misplaced"

  case object PersistentBreakpointMissing extends MissCategory:
    val name = "persistent-breakpoint-missing"

  case object PersistentBreakpointMisplaced extends MissCategory:
    val name = "persistent-breakpoint-misplaced"

  case object UsageMissing extends MissCategory:
    val name = "usage-missing"

  /**
   * 有 usage 但**没有**缓存读数字段（供应商未上报 / 本腿未启用缓存）——读数不存在，
   * 既不是命中也不是零命中。旧实现把它 `getOrElse(0)` 当零命中归因，于是「不知道」
   * 被写成「没命中」（审查 §3 的 0 命中口径歧义根源之一）。
   */
  case object CacheReadUnreported extends MissCategory:
    val name = "cache-read-unreported"

  case object Unknown extends MissCategory:
    val name = "unknown"

  /**
   * 读数可用性自分判（审查修复批 2026-11-28 ③）：缺报、未上报与真零命中三态。
   * 只有 [[Observed]] 才允许参与「命中/未命中」判定；另两态只记账目与计数。
   */
  enum UsagePresence:
    case Observed, Unreported, Missing

  /** 一条归因记录（无正文——只有类别/位置/计数/域身份）。 */
  final case class MissRecord(
    category: MissCategory,
    sessionId: String,
    providerId: String,
    model: String,
    firstDiffIdx: Option[Int],
    detail: String,
    inputTokens: Long,
    cacheReadTokens: Long,
    atMs: Long,
    requestId: Option[String] = None,
    /** 本记录对应的读数可用性——缺报/未上报永不与「确实零命中」混记。 */
    usage: UsagePresence = UsagePresence.Observed
  )

  /** token 账目（总率口径 = sum(read)/sum(input)）。 */
  final case class TokenTotals(
    requests: Long = 0L,
    inputTokens: Long = 0L,
    cacheRead: Long = 0L,
    cacheWrite: Long = 0L,
    outputTokens: Long = 0L
  ):
    def hitPct: Double = if inputTokens <= 0 then 0.0 else cacheRead * 100.0 / inputTokens

    def plus(u: TokenUsage): TokenTotals =
      TokenTotals(
        requests + 1,
        inputTokens + u.inputTokens.toLong,
        cacheRead + u.cacheReadTokens.getOrElse(0).toLong,
        cacheWrite + u.cacheWriteTokens.getOrElse(0).toLong,
        outputTokens + u.outputTokens.toLong
      )

  end TokenTotals

  final case class Snapshot(
    business: TokenTotals,
    warmup: TokenTotals, // 保温请求单列——永不混入 business
    perDomain: Map[String, TokenTotals],
    missCounts: Map[String, Int],
    recentMisses: List[MissRecord],
    /** 完全没有 usage 的完成请求数（读数不存在；不进分母，也不等于 zero-hit）。 */
    usageMissing: Long = 0L,
    /** 有 usage 但无缓存读数字段（未上报）；与上者及真零命中三分。 */
    cacheReadUnreported: Long = 0L
  )

  // ── 状态（进程内有界环；重启清零——不复活过期观测）───────────────────

  /** 每域最近两发指纹（0=prev，1=cur；observeWire 先落 cur，usage 时比对）。 */
  private val recentByDomain = mutable.LinkedHashMap.empty[String, mutable.ArrayDeque[WireFingerprint]]
  private val missRing = mutable.ArrayDeque.empty[MissRecord]
  private var businessTotals = TokenTotals()
  private var warmupTotals = TokenTotals()
  private val domainTotals = mutable.Map.empty[String, TokenTotals]
  private val missCounts = mutable.Map.empty[String, Int]
  private var usageMissingCount = 0L
  private var cacheReadUnreportedCount = 0L

  private def domainKey(sessionId: String, providerId: String, model: String): String =
    s"$sessionId|$providerId|$model"

  // ── 稳定序列化（结构折叠，无字符串物化；混盐）──────────────────────────

  private def hashString(s: String): Long =
    var h = 0xcbf29ce484222325L ^ salt
    var i = 0
    while i < s.length do
      h = (h ^ s.charAt(i).toLong) * 0x100000001b3L
      i += 1
    h

  private def mix(acc: Long, v: Long): Long = (acc ^ v) * 0x100000001b3L

  /** 缓存元数据键：移动 ≠ 语义前缀变更，进折叠时丢弃（任意深度）。 */
  private def isMetadataKey(k: String): Boolean = k == "cache_control"

  /** 字符串里套 JSON 的规范化标签（`tool_calls[].function.arguments` 就是这种形状）。 */
  private val NestedJsonTag = "__json__"

  /**
   * 稳定序列化（审查修复批 ②的序列化面）：同一语义内容必须得到同一折叠值。
   *   · 对象键**排序**后折叠——键序是装配抖动，不是前缀内容差异；
   *   · 缓存元数据键（[[isMetadataKey]]）在任意深度丢弃；
   *   · 数组顺序**保留**（消息顺序与块顺序是语义）；
   *   · 字符串里套 JSON（工具参数）解析成功则递归规范化并打 [[NestedJsonTag]] 标签，
   *     解析失败原样保留——不猜内容、不把两种形状混成一种。
   */
  private def canonical(j: Json): Json =
    j.fold(
      Json.Null,
      b => Json.fromBoolean(b),
      n => Json.fromJsonNumber(n),
      s => canonicalString(s),
      arr => Json.fromValues(arr.map(canonical)),
      obj =>
        Json.fromJsonObject(
          JsonObject.fromIterable(
            obj.toList.filterNot { case (k, _) => isMetadataKey(k) }.sortBy { case (k, _) => k }.map { case (k, v) =>
              k -> canonical(v)
            }
          )
        )
    )

  private def canonicalString(s: String): Json =
    if s.isEmpty then Json.fromString("")
    else
      io.circe.parser.parse(s).toOption match
        case Some(nested) if nested.isObject || nested.isArray => Json.obj(NestedJsonTag -> canonical(nested))
        case _ => Json.fromString(s)

  private def hashJson(j: Json): Long = foldCanonical(canonical(j))

  /** 折叠已规范化形态（不再二次规范化）。 */
  private def foldCanonical(j: Json): Long =
    j.fold(
      mix(0xcbf29ce484222325L, 1L),
      b => mix(0xcbf29ce484222325L, if b then 2L else 3L),
      n => mix(0xcbf29ce484222325L, hashString(n.toString)),
      s => mix(0xcbf29ce484222325L, hashString(s)),
      arr => arr.foldLeft(0xcbf29ce484222325L)((a, x) => mix(a, foldCanonical(x))),
      obj =>
        obj.toList.foldLeft(0xcbf29ce484222325L) { case (a, (k, v)) => mix(mix(a, hashString(k)), foldCanonical(v)) }
    )

  /** 消息是否携带显式断点标记（顶层或 content 块内）。 */
  private def messageMarked(msg: Json): Boolean =
    msg.hcursor.downField("cache_control").focus.isDefined ||
      msg.hcursor
        .downField("content")
        .focus
        .flatMap(_.asArray)
        .exists(_.exists(b => b.hcursor.downField("cache_control").focus.isDefined))

  /**
   * 消息体量信号（只计数，不存原文）：字符串 content、块内 text/content 串、
   * `tool_calls[].function.arguments` 与 `tool_call_id` 的长度。
   */
  private def messageChars(msg: Json): Long =
    val c = msg.hcursor
    val contentChars = c.downField("content").focus match
      case Some(j) if j.isString => j.asString.getOrElse("").length.toLong
      case Some(j) if j.isArray =>
        j.asArray.getOrElse(Vector.empty).foldLeft(0L) { (acc, b) =>
          acc + b.hcursor.get[String]("text").toOption.map(_.length.toLong).getOrElse(0L) +
            b.hcursor.get[String]("content").toOption.map(_.length.toLong).getOrElse(0L)
        }
      case _ => 0L
    val callChars = c.downField("tool_calls").focus.flatMap(_.asArray).fold(0L) { calls =>
      calls.foldLeft(0L) { (acc, call) =>
        val argsChars = call.hcursor
          .downField("function")
          .downField("arguments")
          .as[String]
          .toOption
          .map(_.length.toLong)
          .getOrElse(0L)
        acc + argsChars
      }
    }
    val pairChars = c.get[String]("tool_call_id").toOption.map(_.length.toLong).getOrElse(0L)
    contentChars + callChars + pairChars

  // ── 采集点（最终 wire 装配点；sessionId 缺省的辅助面跳过）────────────

  /**
   * @param face          协议面（"anthropic" | "openai"）
   * @param providerId    真实候选腿的 providerId（adapter 内部名是协议名，域分列以腿为准）
   * @param persistedWire 持久历史段的 wire 消息（断点应对它的尾消息）
   * @param ephemeralWire 临时尾段（REQUEST-ONLY 提醒 + systemDynamic）的 wire 形态
   */
  def observeWire(
    face: String,
    params: SendMessageParams,
    providerId: String,
    persistedWire: List[Json],
    ephemeralWire: List[Json]
  ): Unit =
    params.sessionId match
      case None => () // 辅助面（probe/judge/allocator）无缓存连续性，零采集
      case Some(sid) =>
        // 断点判据的适用面（审查修复批 ②）：显式 marker 只存在于 anthropic 协议面，
        // 尾断点只在 Conversation 策略下才应当出现；两者任一不成立 ⇒ 缺断点不是缺陷。
        val markerFace = face == FaceAnthropic
        val expectsTailMarker = markerFace && params.cacheBreakpoints == CacheBreakpoints.Conversation
        val breakpointIdx = persistedWire.lastIndexWhere(messageMarked)
        val ephemeralMarked =
          markerFace && ephemeralWire.exists(messageMarked)
        val fp = WireFingerprint(
          face = face,
          providerId = providerId,
          model = params.model,
          sessionId = sid,
          agentId = params.agentId.getOrElse(""),
          streaming = false, // wire 形状与流式无关（stream 是 body 顶层键）；两面一致
          thinkingFp = params.thinking.filter(!_.isNull).map(hashJson).getOrElse(0L),
          toolsFp = params.tools
            .map(ts =>
              hashJson(
                Json.fromValues(
                  ts.map(t =>
                    Json.obj(
                      "name" -> t.name.asJson,
                      "description" -> t.description.asJson,
                      "schema" -> Json.fromJsonObject(t.inputSchema),
                      "deferLoading" -> t.deferLoading.asJson
                    )
                  )
                )
              )
            )
            .getOrElse(0L),
          toolsCount = params.tools.foldLeft(0)(_ + _.size),
          systemFp = params.systemStable.map(hashString).getOrElse(0L),
          systemChars = params.systemStable.map(_.length.toLong).getOrElse(0L),
          historySegmentFps = persistedWire.take(MaxHistorySegments).map(hashJson).toVector,
          historySegments = persistedWire.length,
          historyChars = persistedWire.foldLeft(0L)((acc, m) => acc + messageChars(m)),
          breakpointIdx = breakpointIdx,
          ephemeralSegments = ephemeralWire.length,
          ephemeralChars = ephemeralWire.foldLeft(0L)((acc, m) => acc + messageChars(m)),
          ephemeralMarked = ephemeralMarked,
          markerFace = markerFace,
          expectsTailMarker = expectsTailMarker,
          sentAtMs = System.currentTimeMillis()
        )
        recordFingerprint(fp)

  private def recordFingerprint(fp: WireFingerprint): Unit = synchronized {
    val key = domainKey(fp.sessionId, fp.providerId, fp.model)
    val dq = recentByDomain.getOrElseUpdate(key, mutable.ArrayDeque.empty[WireFingerprint])
    dq.addOne(fp)
    while dq.length > 2 do dq.removeHead() // 只留 prev/cur
    recentByDomain.remove(key)
    recentByDomain.update(key, dq) // LRU touch
    while recentByDomain.size > DomainCap do recentByDomain.remove(recentByDomain.keys.iterator.next())
  }

  /**
   * usage 落账（与 CacheStats.record 同点位调用）。kind="business"|"warmup" 分列。
   * 返回归因记录（正常命中带/保温腿返回 None）。
   *
   * 读数可用性（审查修复批 ③）：
   *   · `usage = None` ⇒ UsageMissing（缺报：读数根本不存在，不进分母，不算零命中）；
   *   · `usage.cacheReadTokens = None` ⇒ CacheReadUnreported（有 usage、没缓存读数：
   *     不知道，不判命中也不判零命中）——旧实现 `getOrElse(0)` 把「不知道」写成
   *     「0 命中」，是审查里 0 命中口径歧义的一半来源；
   *   · `Some(0)` ⇒ 真零命中，照常归因（这才是被归因的对象）。
   */
  def observeUsage(
    sessionId: String,
    providerId: String,
    model: String,
    usage: Option[TokenUsage],
    kind: String = "business",
    nowMs: Long = System.currentTimeMillis(),
    requestId: Option[String] = None
  ): Option[MissRecord] =
    val record: Option[MissRecord] = synchronized {
      val prevAndCur = recentByDomain.get(domainKey(sessionId, providerId, model))
      usage match
        case None =>
          if kind == "business" then
            Some(
              bump(
                MissRecord(
                  UsageMissing,
                  sessionId,
                  providerId,
                  model,
                  None,
                  "usage absent in completed response",
                  0,
                  0,
                  nowMs,
                  usage = UsagePresence.Missing
                )
                  .copy(requestId = requestId)
              )
            )
          else None
        case Some(u) if kind == "warmup" => None // 保温账目只记账不归因（无业务前缀连续性）
        case Some(u) if u.cacheReadTokens.isEmpty =>
          Some(
            bump(
              MissRecord(
                CacheReadUnreported,
                sessionId,
                providerId,
                model,
                None,
                "usage present but no cache-read reading (not claimed as a zero hit)",
                u.inputTokens.toLong,
                0L,
                nowMs,
                usage = UsagePresence.Unreported
              )
                .copy(requestId = requestId)
            )
          )
        case Some(u) =>
          val ratio = if u.inputTokens <= 0 then 1.0 else u.cacheReadTokens.getOrElse(0).toDouble / u.inputTokens
          if ratio >= MissThreshold then None // 正常命中带
          else Some(classify(prevAndCur, sessionId, providerId, model, u, nowMs, requestId))
      end match
    }
    usage.foreach { u =>
      synchronized {
        if kind == "warmup" then warmupTotals = warmupTotals.plus(u)
        else
          businessTotals = businessTotals.plus(u)
          val dk = s"$providerId/$model"
          domainTotals.update(dk, domainTotals.getOrElse(dk, TokenTotals()).plus(u))
      }
    }
    record.foreach { r =>
      // observeUsage is a synchronous Unit API; NebflowLogger.info returns a lazy IO,
      // so discarding it silently suppressed every attribution event in production logs.
      // 行内含且仅含：类别 / 域身份 / 读数可用性 / 计数 / 位置——**无消息原文、无密钥**
      // （指纹本身只有 hash 与长度，本行只是把它们翻成类别名）。
      attributionLogSink(
        s"cache-attribution: category=${r.category.name} session=${r.sessionId} domain=$providerId/$model " +
          s"request_id=${requestId.getOrElse("-")} firstDiff=${r.firstDiffIdx.getOrElse("-")} " +
          s"input=${r.inputTokens} read=${r.cacheReadTokens} usage=${presenceName(r.usage)} detail=${r.detail}"
      )
    }
    record

  end observeUsage

  /** 读数可用性的日志口径（与「确实零命中」机械可分）。 */
  private def presenceName(p: UsagePresence): String = p match
    case UsagePresence.Observed => "observed"
    case UsagePresence.Unreported => "cache-read-unreported"
    case UsagePresence.Missing => "missing"

  private def bump(r: MissRecord): MissRecord =
    missRing.addOne(r)
    while missRing.length > MissRing do missRing.removeHead()
    missCounts.update(r.category.name, missCounts.getOrElse(r.category.name, 0) + 1)
    r.usage match
      case UsagePresence.Missing => usageMissingCount += 1
      case UsagePresence.Unreported => cacheReadUnreportedCount += 1
      case UsagePresence.Observed => ()
    r

  private def classify(
    prevAndCur: Option[mutable.ArrayDeque[WireFingerprint]],
    sessionId: String,
    providerId: String,
    model: String,
    u: TokenUsage,
    nowMs: Long,
    requestId: Option[String]
  ): MissRecord =
    def remember(record: MissRecord): MissRecord = bump(record.copy(requestId = requestId))
    val pair: Option[(WireFingerprint, WireFingerprint)] =
      prevAndCur.flatMap(dq => if dq.length >= 2 then Some((dq(0), dq(dq.length - 1))) else None)
    val (inTok, readTok) = (u.inputTokens.toLong, u.cacheReadTokens.getOrElse(0).toLong)
    pair match
      case None =>
        // 本域无上一发：同会话换域（failover/换凭据）⇒ DomainSwitched；否则新会话
        val switched = recentByDomain.keys.iterator.exists { k =>
          val seg = k.split("\\|")
          val sameSess = seg.headOption.contains(sessionId)
          val otherDom = seg.length >= 3 && !(seg(1) == providerId && seg(2) == model)
          sameSess && otherDom
        }
        val cat = if switched then DomainSwitched else NewSession
        remember(
          MissRecord(
            cat,
            sessionId,
            providerId,
            model,
            None,
            if switched then "same session, different provider/model domain"
            else "no prior fingerprint in this cache domain",
            inTok,
            readTok,
            nowMs
          )
        )
      case Some((p, cur)) =>
        // ① 显式断点判据只在**适用面**上成立（审查修复批 ②）：
        //    openai 兼容面是隐式前缀缓存、从不写 cache_control —— 把「非空持久历史
        //    无 marker」套上去只会产出假报；StablePrefix / None_ 腿本就不钉尾断点，
        //    同样不许报缺。空历史（0 条消息）不判（首轮前无历史可钉）。
        if cur.markerFace && cur.ephemeralMarked then
          remember(
            MissRecord(
              EphemeralMarkerMisplaced,
              sessionId,
              providerId,
              model,
              Some(cur.breakpointIdx),
              s"cache marker present in ephemeral blocks: persistedIdx=${cur.breakpointIdx} segments=${cur.historySegments}",
              inTok,
              readTok,
              nowMs
            )
          )
        else if cur.expectsTailMarker && cur.historySegments > 0 && cur.breakpointIdx < 0 then
          remember(
            MissRecord(
              PersistentBreakpointMissing,
              sessionId,
              providerId,
              model,
              Some(cur.breakpointIdx),
              s"persistent history has no cache marker: persistedIdx=${cur.breakpointIdx} segments=${cur.historySegments}",
              inTok,
              readTok,
              nowMs
            )
          )
        else if cur.expectsTailMarker && cur.historySegments > 0 && cur.breakpointIdx != cur.historySegments - 1 then
          remember(
            MissRecord(
              PersistentBreakpointMisplaced,
              sessionId,
              providerId,
              model,
              Some(cur.breakpointIdx),
              s"persistent cache marker is not at history tail: persistedIdx=${cur.breakpointIdx} segments=${cur.historySegments}",
              inTok,
              readTok,
              nowMs
            )
          )
        // ② 配置面变化（tools/system/thinking 任一轴——首个变化轴即报）
        else if cur.toolsFp != p.toolsFp || cur.toolsCount != p.toolsCount then
          remember(
            MissRecord(
              ConfigChanged,
              sessionId,
              providerId,
              model,
              None,
              "tools schema/order fingerprint changed",
              inTok,
              readTok,
              nowMs
            )
          )
        else if cur.systemFp != p.systemFp then
          remember(
            MissRecord(
              ConfigChanged,
              sessionId,
              providerId,
              model,
              None,
              "system fingerprint changed",
              inTok,
              readTok,
              nowMs
            )
          )
        else if cur.thinkingFp != p.thinkingFp then
          remember(
            MissRecord(
              ConfigChanged,
              sessionId,
              providerId,
              model,
              None,
              "thinking config fingerprint changed",
              inTok,
              readTok,
              nowMs
            )
          )
        // ③ 历史内容变化（消息位口径——与断点消息位同尺度）
        else
          val shared = cur.historySegmentFps.zip(p.historySegmentFps).takeWhile { case (a, b) => a == b }.length
          val minSegments = math.min(cur.historySegments, p.historySegments)
          val firstDiff = if shared < minSegments then Some(shared) else None
          if firstDiff.isEmpty && cur.historySegments >= p.historySegments then
            // 纯追加 + 指纹全同仍 miss ⇒ 客户端未观测到变化（不谎称驱逐）
            remember(
              MissRecord(
                Unknown,
                sessionId,
                providerId,
                model,
                None,
                "no client-observed change; provider-side (not claimed as eviction)",
                inTok,
                readTok,
                nowMs
              )
            )
          else if firstDiff.contains(0) && cur.historySegments < p.historySegments then
            remember(
              MissRecord(
                CompactionRebuild,
                sessionId,
                providerId,
                model,
                firstDiff,
                "front rebuilt and shrunk (compaction/lifecycle signature)",
                inTok,
                readTok,
                nowMs
              )
            )
          else
            remember(
              MissRecord(
                HistoryChanged,
                sessionId,
                providerId,
                model,
                firstDiff,
                s"history content/order changed at message ${firstDiff.getOrElse(-1)} (persisted=${cur.historySegments} prev=${p.historySegments})",
                inTok,
                readTok,
                nowMs
              )
            )

          end if

    end match

  end classify

  /**
   * Account only after normal stream completion. Match AgentStreamPipelines' selection:
   * first positive-input usage, otherwise the first Done's usage. Done frames pass through unchanged.
   *
   * kernel-spec 批（2026-11-19）：`kind` 参数化（缺省 "business" 与批前逐字一致）——
   * 统一内核（`LlmKernel.stream`）的探针腿走 "warmup"（探针是恢复机制的微量探测，
   * 不进业务 miss 归因），主腿不变。
   */
  private[llm] def accountStream(
    source: fs2.Stream[cats.effect.IO, StreamChunk],
    sessionId: String,
    providerId: String,
    model: String,
    requestId: Option[String],
    kind: String = "business"
  ): fs2.Stream[cats.effect.IO, StreamChunk] =
    fs2.Stream.eval(cats.effect.IO.ref((false, Option.empty[TokenUsage], Option.empty[TokenUsage]))).flatMap { state =>
      source.evalTap {
        case StreamChunk.Done(_, usage, _, _) =>
          state.update { case (seen, first, positive) =>
            (true, if seen then first else usage, positive.orElse(usage.filter(_.inputTokens > 0)))
          }
        case _ => cats.effect.IO.unit
      } ++ fs2.Stream
        .eval(state.get.flatMap { case (seen, first, positive) =>
          cats.effect.IO {
            if seen then
              val usage = positive.orElse(first)
              CacheStats.record(providerId, model, usage)
              observeUsage(sessionId, providerId, model, usage, kind = kind, requestId = requestId)
          }.void
        })
        .drain
    }

  // ── 读数面 ────────────────────────────────────────────────────────────

  def snapshot: Snapshot = synchronized {
    Snapshot(
      business = businessTotals,
      warmup = warmupTotals,
      perDomain = domainTotals.toMap,
      missCounts = missCounts.toMap,
      recentMisses = missRing.toList,
      usageMissing = usageMissingCount,
      cacheReadUnreported = cacheReadUnreportedCount
    )
  }

  /** 测试钩子：清空进程内账目（真实引擎不调用）。 */
  private[llm] def resetForTest(): Unit = synchronized {
    recentByDomain.clear()
    missRing.clear()
    businessTotals = TokenTotals()
    warmupTotals = TokenTotals()
    domainTotals.clear()
    missCounts.clear()
    usageMissingCount = 0L
    cacheReadUnreportedCount = 0L
  }

end CacheAttribution
