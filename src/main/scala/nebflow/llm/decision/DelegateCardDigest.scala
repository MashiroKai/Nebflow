package nebflow.llm.decision

import cats.effect.IO
import io.circe.Json
import io.circe.parser.decode
import io.circe.syntax.*
import nebflow.core.delegate.DelegateRegistry
import nebflow.llm.ProviderRegistry
import nebflow.llm.kernel.{KernelCallSites, LlmKernel}
import nebflow.shared.{Message, MessageRole, PathUtil}

import java.security.MessageDigest

import scala.concurrent.duration.*

/**
 * DelegateCardDigest —— 引用卡的「人可读说明」生成腿（delegate-ref-card 批片 2，
 * 2026-12-05 作者令：「这里可能可以调用小LLM来结合每次delegate的任务以及我们的对话，
 * 来生成每次delegate的这个卡片说明。毕竟你delegate的对象是给agent，内容可读性不好」）。
 *
 * == 硬约束（作者逐条给了口径，本件逐条落）==
 *  ①**复用既有小模型槽**：`CandidateSource.SmallLlmModel`（`agents/small-llm/agent.json`，
 *    现配 `IricalGpt/gpt-6-luna`）——零新增模型配置项（作者原话「不要新增模型配置项」）。
 *  ②**按 (id, brief hash) 缓存**：结果落 `<dataRoot>/delegate-cards/<id>.json`
 *    （briefHash 不匹配 = 说明已过期，重新生成）——渲染面永不逐次调模型。
 *  ③**必须降级**：小模型不可用 / 超时 / 超预算 ⇒ 返回 `state=failed` +
 *    「brief 首行（截断）+ 执行器名」，**绝不留空**（作者原话「必须降级为 brief 首行 +
 *    执行器名而不是空着」）。
 *  ④**开关默认开**：`nebflow.json` → `delegateCards.digest=false` 关闭（热读，与
 *    `msgTokens.enabled` 同款形态；关闭时前端拿到 `state=disabled` 并直接显示降级文案）。
 *
 * == 失败不缓存 ==
 * 只有**成功**的生成进缓存：模型抖动后下一次点开会重试（一次点击最多付一次超时）。
 * 失败读数随响应返回并带 `state=failed`，前端据此显式标「说明生成失败（已降级）」。
 */
object DelegateCardDigest:

  /** 单次生成的总超时（与 SessionAutoTitleLeg 同族：短、可降级、绝不阻塞 UI 交互）。 */
  val DefaultTimeout: FiniteDuration = 6.seconds

  /** 生成说明的输入 brief 上限（字）——**只影响 prompt 成本，不改缓存键**（缓存键 = 全文 hash）。 */
  val MaxBriefChars: Int = 4000

  val MaxTitleChars: Int = 24

  val MaxSummaryChars: Int = 60

  val Instruction: String =
    "你是任务摘要助手。输入是一次 delegate（把任务派给另一个 agent）的 brief 原文。" +
      "请输出两行：第一行 = 这次任务要干什么（不超过 16 个汉字，不加引号句号）；" +
      "第二行 = 一句话说明它的目标与验收口径（不超过 40 个汉字，人读得懂、不搬术语）。" +
      "只输出这两行，不要编号、不要解释、不要 markdown。"

  /** 缓存根：`<dataRoot>/delegate-cards/`。 */
  def cacheDir: os.Path = PathUtil.dataRoot / "delegate-cards"

  /** 缓存文件：一个 delegate 一份（内含 briefHash——说明与 brief 版本绑定）。 */
  def cacheFile(id: String): os.Path =
    cacheDir / s"${id.replaceAll("[^a-zA-Z0-9._-]", "_")}.json"

  def briefHashOf(brief: String): String =
    MessageDigest
      .getInstance("SHA-256")
      .digest(brief.getBytes("UTF-8"))
      .map(b => f"$b%02x")
      .mkString
      .take(32)

  /** 降级说明：brief 首行（清洗 + 截断）+ 执行器名——**永不为空**（作者裁定③）。 */
  def degraded(brief: String, executor: String): (String, String) =
    val firstLine = brief.linesIterator.map(DelegateRegistry.cleanHeading).find(_.nonEmpty).getOrElse("")
    val title =
      if firstLine.isEmpty then s"delegate · ${if executor.isEmpty then "unknown" else executor}"
      else if firstLine.length <= MaxTitleChars then firstLine
      else firstLine.take(MaxTitleChars) + "…"
    val summary =
      if executor.trim.isEmpty then "执行器未知"
      else s"执行器 ${executor.trim}（小模型不可用，已降级为 brief 首行）"
    (title, summary)

  /** 生成结果的清洗（两行协议；单行/多行畸形都不许崩）。 */
  def parseReply(reply: String, brief: String, executor: String): (String, String) =
    val (fbTitle, fbSummary) = degraded(brief, executor)
    val lines = reply.linesIterator.map(_.trim).filter(_.nonEmpty).toList
    val rawTitle = lines.headOption.getOrElse("")
    val rawSummary = lines.drop(1).mkString(" ")
    def clean(s: String, max: Int): String =
      val t = DelegateRegistry.cleanHeading(s)
      if t.isEmpty then "" else if t.length <= max then t else t.take(max) + "…"
    val title = clean(rawTitle, MaxTitleChars)
    val summary = clean(rawSummary, MaxSummaryChars)
    (if title.isEmpty then fbTitle else title, if summary.isEmpty then fbSummary else summary)

  /** 缓存读数（briefHash 不匹配 = None = 需重生成）。 */
  private def readCache(id: String, briefHash: String): Option[(String, String, String, Long)] =
    val f = cacheFile(id)
    if !os.exists(f) then None
    else
      try
        decode[Json](os.read(f)).toOption.flatMap { j =>
          val c = j.hcursor
          for
            h <- c.get[String]("briefHash").toOption
            title <- c.get[String]("title").toOption
            summary <- c.get[String]("summary").toOption
            if h == briefHash
          yield (
            title,
            summary,
            c.get[String]("source").getOrElse("small-llm"),
            c.get[Long]("generatedAt").getOrElse(0L)
          )
        }
      catch case _: Exception => None

  private def writeCache(id: String, briefHash: String, title: String, summary: String, model: String): Unit =
    try
      val payload = Json.obj(
        "id" -> id.asJson,
        "briefHash" -> briefHash.asJson,
        "title" -> title.asJson,
        "summary" -> summary.asJson,
        "source" -> "small-llm".asJson,
        "model" -> model.asJson,
        "generatedAt" -> System.currentTimeMillis().asJson
      )
      os.write.over(cacheFile(id), payload.noSpaces, createFolders = true)
    catch
      case e: Exception =>
        nebflow.shared.NebflowLogger
          .forName("nebflow.llm.delegate-card-digest")
          .warnSync(s"delegate card digest cache write failed for '$id': ${e.getMessage}")

  /** 开关（热读；缺席/出错 = 开——与 `msgTokens.enabled` 同向）。 */
  def enabledFromConfig(): Boolean =
    try
      val p = PathUtil.configJsonReadPath(PathUtil.dataRoot)
      if !os.exists(p) then true
      else
        io.circe.parser
          .parse(os.read(p))
          .toOption
          .flatMap(_.hcursor.downField("delegateCards").downField("digest").as[Boolean].toOption)
          .getOrElse(true)
    catch case _: Exception => true

  private def payload(state: String, title: String, summary: String, source: String, model: String): Json =
    Json.obj(
      "state" -> state.asJson,
      "title" -> title.asJson,
      "summary" -> summary.asJson,
      "source" -> source.asJson,
      "model" -> model.asJson,
      "enabled" -> enabledFromConfig().asJson
    )

  /**
   * 取说明：缓存命中 ⇒ `state=cached`；未命中 ⇒ 一次小模型调用（超时可降级）；
   * 模型不可用/空回复/异常 ⇒ `state=failed` + 降级文案（**不缓存**）。
   * `state=disabled` = 开关关；`state=none` = 无 brief（任务行已清理，无事可摘）。
   */
  def generate(
    id: String,
    brief: String,
    executor: String,
    registry: ProviderRegistry,
    timeout: FiniteDuration = DefaultTimeout
  ): IO[Json] =
    val trimmed = brief.trim
    if trimmed.isEmpty then
      IO.pure(payload("none", degraded("", executor)._1, degraded("", executor)._2, "fallback", ""))
    else if !enabledFromConfig() then
      val (t, s) = degraded(trimmed, executor)
      IO.pure(payload("disabled", t, s, "fallback", ""))
    else
      val h = briefHashOf(trimmed)
      readCache(id, h) match
        case Some((title, summary, source, _)) => IO.pure(payload("cached", title, summary, source, ""))
        case None =>
          val (fbTitle, fbSummary) = degraded(trimmed, executor)
          val call = LlmKernel.KernelCall(
            site = KernelCallSites.DelegateCardDigest,
            systemPrefix = LlmKernel.SystemPrefix.Stable(Instruction),
            messages = List(Message(MessageRole.User, Left(trimmed.take(MaxBriefChars)))),
            source = LlmKernel.CandidateSource.SmallLlmModel,
            sessionId = Some(s"delegate-card:$id"),
            agentId = Some("delegate-card-digest"),
            maxTokensOverride = Some(nebflow.shared.Defaults.ProbeMaxTokens),
            retrySameCandidateOnTransportError = false
          )
          if registry == null then IO.pure(payload("failed", fbTitle, fbSummary, "fallback", ""))
          else
            LlmKernel
              .run(registry, call)
              .timeoutTo(timeout, IO.pure(None))
              .attempt
              .map {
                case Right(Some(reply)) if reply.reply.trim.nonEmpty =>
                  val (title, summary) = parseReply(reply.reply, trimmed, executor)
                  writeCache(id, h, title, summary, reply.model)
                  payload("ready", title, summary, "small-llm", reply.model)
                case _ => payload("failed", fbTitle, fbSummary, "fallback", "")
              }

end DelegateCardDigest
