package nebflow.core

/**
 * Pure bot-scoped task filtering and attribution helpers for scheduled/event tasks.
 * Legacy tasks without an explicit `botId` and without a matching custom bot session
 * default to `bot-default`.
 */
object BotTaskIsolation:

  val DefaultBotId: String = "bot-default"

  def effectiveSessionId(bot: BotRecord): String =
    val trimmed = bot.sessionId.trim
    if trimmed.nonEmpty then trimmed else s"bot-sess-${bot.id}"

  def resolveBotId(
    explicitBotId: Option[String],
    sessionId: String,
    bots: List[BotRecord]
  ): Option[String] =
    val cleanExplicit = explicitBotId.map(_.trim).filter(_.nonEmpty)
    cleanExplicit.orElse {
      val cleanSid = sessionId.trim
      if cleanSid.isEmpty then None
      else bots.find(b => effectiveSessionId(b) == cleanSid).map(_.id)
    }

  def matchesScope(
    taskBotId: Option[String],
    taskSessionId: String,
    filterBotId: Option[String],
    filterSessionId: Option[String],
    bots: List[BotRecord]
  ): Boolean =
    val cleanFilterBot = filterBotId.map(_.trim).filter(_.nonEmpty)
    val cleanFilterSid = filterSessionId.map(_.trim).filter(_.nonEmpty)
    if cleanFilterBot.isEmpty && cleanFilterSid.isEmpty then true
    else
      val targetBotId = cleanFilterBot.orElse {
        cleanFilterSid.flatMap(sid => bots.find(b => effectiveSessionId(b) == sid).map(_.id))
      }
      val taskCleanSid = taskSessionId.trim
      val effectiveTaskBotId = taskBotId.map(_.trim).filter(_.nonEmpty).orElse {
        if taskCleanSid.isEmpty then None
        else bots.find(b => effectiveSessionId(b) == taskCleanSid).map(_.id)
      }
      targetBotId match
        case Some(reqBid) =>
          effectiveTaskBotId match
            case Some(taskBid) => taskBid == reqBid
            case None =>
              reqBid == DefaultBotId || cleanFilterSid.contains(taskCleanSid)
        case None =>
          cleanFilterSid.contains(taskCleanSid)
