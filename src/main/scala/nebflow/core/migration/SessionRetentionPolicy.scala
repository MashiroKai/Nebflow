package nebflow.core.migration

import nebflow.shared.{SessionMeta, SessionScope}

/**
 * 会话常驻性与保留期判定单点（《会话保留与迁移口径设计》§1 / §4 + 作者三条裁定）。
 *
 * 清理器与 `stand pack` 迁移打包共用同一 `classifySessionRetention` 函数，严禁按显示名猜测：
 *   1. 常驻（`Resident`）：
 *      - `sessionId.startsWith("ask-")`（画布问答）；
 *      - 登记于 `sessions/_index.json` 且不命中 `SessionScope.BackgroundAgentPrefixes`（主会话 / Bot 桥接）；
 *      - `meta.pinned.contains(true)`（用户显式钉住）。
 *   2. 非常驻（命中 `SessionScope.BackgroundAgentPrefixes`：`delegate-`、`node-`、`dispatcher-`、
 *      `external-`、`dag-`、`workflow-`、`subagent-`、`subtask-`，含 `delegate-kernel-`）：
 *      - 按 `meta.updatedAt`（缺失时回退载体文件 `fileMtimeMs`）与 `nowMs - retentionDays * 86400_000L` 比较；
 *      - `>= cutoff` ⇒ `EphemeralWithinTtl`（默认打包带走、不自动清理）；
 *      - `< cutoff` ⇒ `EphemeralExpired`（默认排除出 `stand pack`、到期直接删除，除非 `--all-sessions`）。
 *   3. 历史孤儿（`OrphanUnindexed`：未入 `_index.json`、非 `ask-`、且不命中后台前缀的 UUID/碎片）：
 *      - 裁定 ②：暂不自动清理（`shouldAutoClean = false`）；打包保守带走以免误丢早期主对话。
 */
object SessionRetentionPolicy:

  val DefaultRetentionDays: Int = 7
  val MillisPerDay: Long = 86_400_000L
  val AskPrefix: String = "ask-"

  enum RetentionKind(val label: String):
    case Resident(reason: String) extends RetentionKind("resident")
    case EphemeralWithinTtl(updatedAtMs: Long) extends RetentionKind("ephemeral-within-ttl")
    case EphemeralExpired(updatedAtMs: Long) extends RetentionKind("ephemeral-expired")
    case OrphanUnindexed extends RetentionKind("orphan-unindexed")

  final case class RetentionDecision(
    sessionId: String,
    kind: RetentionKind,
    shouldPackDefault: Boolean,
    shouldAutoClean: Boolean,
    reason: String
  )

  /** 完整上下文判定单点（清理扫描与 `stand pack` 共用）。 */
  def classifySessionRetention(
    sessionId: String,
    meta: Option[SessionMeta],
    inMainIndex: Boolean,
    fileMtimeMs: Long,
    nowMs: Long,
    retentionDays: Int = DefaultRetentionDays
  ): RetentionDecision =
    val id = Option(sessionId).getOrElse("").trim
    val isPinned = meta.flatMap(_.pinned).contains(true)
    val isAsk = id.startsWith(AskPrefix)
    val isBg = SessionScope.isBackgroundAgentSession(id)

    if isPinned then
      RetentionDecision(
        id,
        RetentionKind.Resident("pinned"),
        shouldPackDefault = true,
        shouldAutoClean = false,
        "pinned=true"
      )
    else if isAsk then
      RetentionDecision(
        id,
        RetentionKind.Resident("ask"),
        shouldPackDefault = true,
        shouldAutoClean = false,
        "ask-session"
      )
    else if inMainIndex && !isBg then
      val reason = if meta.exists(_.bridges.nonEmpty) then "bot-bridge" else "main-index"
      RetentionDecision(id, RetentionKind.Resident(reason), shouldPackDefault = true, shouldAutoClean = false, reason)
    else if isBg then
      val effectiveUpdatedAt = meta.map(_.updatedAt).filter(_ > 0L).getOrElse(fileMtimeMs)
      val days = retentionDays.max(1)
      val cutoffMs = nowMs - days.toLong * MillisPerDay
      if effectiveUpdatedAt >= cutoffMs then
        RetentionDecision(
          id,
          RetentionKind.EphemeralWithinTtl(effectiveUpdatedAt),
          shouldPackDefault = true,
          shouldAutoClean = false,
          s"within-${days}d"
        )
      else
        RetentionDecision(
          id,
          RetentionKind.EphemeralExpired(effectiveUpdatedAt),
          shouldPackDefault = false,
          shouldAutoClean = true,
          s"expired-${days}d"
        )
    else
      // 裁定 ②：未入 _index.json 的历史孤儿 UUID 与测试碎片不自动清理；打包保守保留
      RetentionDecision(
        id,
        RetentionKind.OrphanUnindexed,
        shouldPackDefault = true,
        shouldAutoClean = false,
        "orphan-unindexed"
      )

  /**
   * 精简两参签名（供仅有 `sessionId` 与 `meta` 的调用方使用；默认按 `inMainIndex = meta.isDefined`、
   * `fileMtimeMs = meta.map(_.updatedAt).getOrElse(0L)`、`nowMs = System.currentTimeMillis()` 判定）。
   */
  def classifySessionRetention(sessionId: String, meta: Option[SessionMeta]): RetentionDecision =
    val now = System.currentTimeMillis()
    val mtime = meta.map(_.updatedAt).getOrElse(0L)
    classifySessionRetention(
      sessionId = sessionId,
      meta = meta,
      inMainIndex = meta.isDefined,
      fileMtimeMs = mtime,
      nowMs = now,
      retentionDays = DefaultRetentionDays
    )

  /** 从磁盘会话文件名剥离标准后缀，得到规范 `sessionId`（`<id>.json` / `<id>.ui.json` / `<id>.meta.json`）。 */
  def sessionIdFromEntryName(name: String): Option[String] =
    if name == "_index.json" || name == "_index.json.tmp" || name.startsWith(".") then None
    else if name.endsWith(".ui.json") then Some(name.stripSuffix(".ui.json")).filter(_.nonEmpty)
    else if name.endsWith(".meta.json") then Some(name.stripSuffix(".meta.json")).filter(_.nonEmpty)
    else if name.endsWith(".json") then Some(name.stripSuffix(".json")).filter(_.nonEmpty)
    else if name.nonEmpty then Some(name)
    else None

end SessionRetentionPolicy
