// scalafix:off DisableSyntax.return
package nebflow.core

import io.circe.syntax.*
import io.circe.{Json, parser}

import java.time.{Instant, OffsetDateTime}

import scala.collection.mutable.ListBuffer
import scala.util.matching.Regex

/**
 * `stand messages` 引擎（原生迁移自 `tools/stand-messages`）：
 * 只读检索 `<dataRoot>/sessions/_index.json` 与 `*.ui.json` 中的保留消息窗口。
 */
object MessagesEngine:

  final class MessagesError(message: String) extends RuntimeException(message)

  final case class QueryOpts(
    window: Option[String] = None,
    channel: Option[String] = None,
    sender: Option[String] = None,
    since: Option[Long] = None,
    until: Option[Long] = None,
    keyword: Option[String] = None,
    limit: Int = 100
  )

  final case class MessageRow(
    window: String,
    name: String,
    channels: List[String],
    sender: String,
    timestamp: Option[Long],
    text: String
  ):

    def asJson: Json = Json.obj(
      "window" -> window.asJson,
      "name" -> name.asJson,
      "channels" -> channels.asJson,
      "sender" -> sender.asJson,
      "timestamp" -> timestamp.asJson,
      "text" -> text.asJson
    )

  final case class QueryResult(
    rows: List[MessageRow],
    skippedWindows: Int
  )

  private val EpochMsRe: Regex = """^\d{1,15}$""".r
  private val IsoWithZoneRe: Regex = """.*(?:Z|[+-]\d{2}:\d{2})$""".r

  private val SensitiveRe: Regex =
    """(?i)(password|passwd|secret|api[_-]?key|access[_-]?token|bearer\s+[A-Za-z0-9._-]+|sk-[A-Za-z0-9]{16,})""".r

  def parseTime(raw: String, flagName: String): Long =
    val s = Option(raw).map(_.trim).getOrElse("")
    if s.isEmpty then throw MessagesError(s"invalid $flagName: empty")
    if EpochMsRe.matches(s) then s.toLongOption.getOrElse(throw MessagesError(s"invalid $flagName: $raw"))
    else if IsoWithZoneRe.matches(s) then
      try OffsetDateTime.parse(s).toInstant.toEpochMilli
      catch case _: Exception => throw MessagesError(s"invalid $flagName: $raw")
    else throw MessagesError(s"invalid $flagName (expected epoch ms or ISO-8601 with zone): $raw")

  private final case class IndexMeta(name: String, channels: List[String])

  def query(dataRoot: os.Path, opts: QueryOpts): QueryResult =
    if opts.limit <= 0 then throw MessagesError(s"--limit must be a positive integer, got ${opts.limit}")
    (opts.since, opts.until) match
      case (Some(s), Some(u)) if s > u =>
        throw MessagesError(s"--since ($s) must be <= --until ($u)")
      case _ => ()

    val sessionsDir = dataRoot / "sessions"
    if !os.isDir(sessionsDir) then return QueryResult(Nil, 0)

    val indexFile = sessionsDir / "_index.json"
    val indexMap: Map[String, IndexMeta] =
      if !os.exists(indexFile) then Map.empty
      else
        val parsed = parser
          .parse(os.read(indexFile))
          .left
          .map(e => throw MessagesError(s"invalid _index.json: ${e.message}"))
          .merge
        val arr = parsed.hcursor
          .downField("sessions")
          .as[List[Json]]
          .getOrElse(
            throw MessagesError("invalid _index.json: missing 'sessions' array")
          )
        arr.flatMap { item =>
          val c = item.hcursor
          c.downField("id").as[String].toOption.map { id =>
            val name = c.downField("name").as[String].getOrElse("")
            val bridgesObj = c.downField("meta").downField("bridges").focus.flatMap(_.asObject)
            val channels = bridgesObj.map(_.keys.toList.sorted).getOrElse(Nil)
            id -> IndexMeta(name, channels)
          }
        }.toMap

    val uiFiles = os.list(sessionsDir).filter(p => os.isFile(p) && p.last.endsWith(".ui.json")).toList
    var skipped = 0
    val collected = ListBuffer.empty[MessageRow]

    val winNeedle = opts.window.map(_.trim.toLowerCase).filter(_.nonEmpty)
    val chanNeedle = opts.channel.map(_.trim.toLowerCase).filter(_.nonEmpty)
    val senderNeedle = opts.sender.map(_.trim.toLowerCase).filter(_.nonEmpty)
    val kwNeedle = opts.keyword.map(_.trim.toLowerCase).filter(_.nonEmpty)

    uiFiles.foreach { file =>
      val windowId = file.last.stripSuffix(".ui.json")
      val meta = indexMap.getOrElse(windowId, IndexMeta("", Nil))

      val windowMatches = winNeedle.forall { w =>
        windowId.toLowerCase.contains(w) || meta.name.toLowerCase.contains(w)
      }
      val channelMatches = chanNeedle.forall { ch =>
        meta.channels.exists(_.toLowerCase == ch)
      }

      if windowMatches && channelMatches then
        val maybeArr =
          try parser.parse(os.read(file)).toOption.flatMap(_.asArray)
          catch case _: Exception => None

        maybeArr match
          case None => skipped += 1
          case Some(arr) =>
            arr.foreach { rowJson =>
              val c = rowJson.hcursor
              val role = c.downField("role").as[String].getOrElse("")
              if role == "user" || role == "ai" || role == "agent" then
                val text = c.downField("text").as[String].getOrElse("")
                if text.nonEmpty then
                  val sender = role match
                    case "user" => c.downField("sender").as[String].toOption.filter(_.nonEmpty).getOrElse("user")
                    case "ai" => c.downField("sender").as[String].toOption.filter(_.nonEmpty).getOrElse("assistant")
                    case "agent" =>
                      c.downField("agentId")
                        .as[String]
                        .toOption
                        .filter(_.nonEmpty)
                        .orElse(c.downField("sender").as[String].toOption.filter(_.nonEmpty))
                        .getOrElse("agent")
                    case _ => role
                  val ts = c
                    .downField("timestamp")
                    .as[Long]
                    .toOption
                    .orElse(c.downField("timestamp").as[Double].toOption.filter(_.isFinite).map(_.toLong))

                  val isSensitive =
                    SensitiveRe.findFirstIn(text).isDefined ||
                      SensitiveRe.findFirstIn(meta.name).isDefined ||
                      SensitiveRe.findFirstIn(sender).isDefined

                  val timeOk = (opts.since, opts.until) match
                    case (None, None) => true
                    case (sOpt, uOpt) =>
                      ts.exists { t =>
                        sOpt.forall(t >= _) && uOpt.forall(t <= _)
                      }

                  val senderOk = senderNeedle.forall(s => sender.toLowerCase.contains(s))
                  val kwOk = kwNeedle.forall(k => text.toLowerCase.contains(k))

                  if !isSensitive && timeOk && senderOk && kwOk then
                    collected += MessageRow(windowId, meta.name, meta.channels, sender, ts, text)
                end if
              end if
            }
        end match
      end if
    }

    val sorted = collected.toList
      .sortBy(r => r.timestamp.getOrElse(Long.MinValue))(Ordering[Long].reverse)
      .take(opts.limit)

    QueryResult(sorted, skipped)
  end query

  def renderJson(rows: List[MessageRow]): Json =
    Json.arr(rows.map(_.asJson)*)

  def renderText(rows: List[MessageRow]): List[String] =
    if rows.isEmpty then List("(no matching messages)")
    else
      val header = "TIME (UTC) | WINDOW | CHANNELS (binding) | SENDER | TEXT"
      val lines = rows.map { r =>
        val tStr = r.timestamp.map(ts => Instant.ofEpochMilli(ts).toString).getOrElse("-")
        val wStr = if r.name.nonEmpty then s"${r.window} (${collapse(r.name)})" else r.window
        val cStr = if r.channels.isEmpty then "-" else r.channels.mkString(",")
        s"$tStr | $wStr | $cStr | ${collapse(r.sender)} | ${collapse(r.text)}"
      }
      header :: lines

  private def collapse(s: String): String =
    s.replaceAll("""[\r\n\t\x00-\x1f]+""", " ").replaceAll("""\s+""", " ").trim

end MessagesEngine
