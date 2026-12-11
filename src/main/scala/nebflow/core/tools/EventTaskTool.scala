package nebflow.core.tools

import cats.effect.IO
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.eventtask.*

import java.time.Instant

object EventTaskTool extends Tool:
  val name: String = "EventTask"

  val description: String =
    """Manage unified event-triggered tasks (scheduled, conditional, heartbeat).
      |Actions:
      |  - create: create a scheduled, conditional (sh / git-tip / task-terminal), or heartbeat event task.
      |  - list: list all event tasks with kind, status, trigger spec, and nextTriggerAt.
      |  - pause: pause a running event task by id.
      |  - resume: resume a paused event task by id.
      |  - cancel: cancel an event task by id (marks completed and stops future triggers).
      |Note: human todos are managed exclusively via the UI; this tool never writes todos.""".stripMargin

  val inputSchema: JsonObject = JsonObject(
    "type" -> Json.fromString("object"),
    "properties" -> Json.obj(
      "action" -> Json.obj(
        "type" -> Json.fromString("string"),
        "enum" -> Json.arr(
          Json.fromString("create"),
          Json.fromString("list"),
          Json.fromString("pause"),
          Json.fromString("resume"),
          Json.fromString("cancel")
        )
      ),
      "id" -> Json.obj("type" -> Json.fromString("string")),
      "kind" -> Json.obj(
        "type" -> Json.fromString("string"),
        "enum" -> Json.arr(
          Json.fromString("scheduled"),
          Json.fromString("conditional"),
          Json.fromString("heartbeat")
        )
      ),
      "title" -> Json.obj("type" -> Json.fromString("string")),
      "content" -> Json.obj("type" -> Json.fromString("string")),
      "detail" -> Json.obj("type" -> Json.fromString("string")),
      "name" -> Json.obj("type" -> Json.fromString("string")),
      "triggerAt" -> Json.obj(
        "type" -> Json.fromString("string"),
        "description" -> Json.fromString("ISO-8601 timestamp or epoch millis")
      ),
      "delaySeconds" -> Json.obj("type" -> Json.fromString("integer")),
      "repeat" -> Json
        .obj("type" -> Json.fromString("string"), "description" -> Json.fromString("hourly | daily | weekly")),
      "cron" -> Json.obj(
        "type" -> Json.fromString("string"),
        "description" -> Json.fromString("Standard 5-field cron expression: minute hour dayOfMonth month dayOfWeek")
      ),
      "condition" -> Json.obj(
        "type" -> Json.fromString("string"),
        "description" -> Json.fromString("sh probe, git-tip:<repo>[#<branch>], or task-terminal:<project>:<nodeId>")
      ),
      "intervalSeconds" -> Json.obj(
        "type" -> Json.fromString("integer"),
        "description" -> Json.fromString("Interval in seconds for heartbeat or conditional re-check")
      ),
      "referencePath" -> Json.obj("type" -> Json.fromString("string"))
    ),
    "required" -> Json.arr(Json.fromString("action"))
  )

  private def parseTriggerAt(input: JsonObject, now: Long): Either[String, Long] =
    input("delaySeconds").flatMap(_.asNumber).flatMap(_.toLong) match
      case Some(sec) if sec >= 0 => Right(now + sec * 1000L)
      case Some(_) => Left("delaySeconds must be non-negative")
      case None =>
        input("triggerAt").flatMap(_.asString).map(_.trim).filter(_.nonEmpty) match
          case Some(s) =>
            s.toLongOption match
              case Some(ms) => Right(ms)
              case None =>
                scala.util
                  .Try(Instant.parse(s).toEpochMilli)
                  .toEither
                  .left
                  .flatMap { _ =>
                    // Schedule 工具面把 kind=task 创建转发到这里（EventTask 迁移批），
                    // 而面上参数描述仍承诺自然语言 triggerAt（"in 30 minutes" / "21:30" /
                    // "明天下午3点"）⇒ 严格 epoch/ISO 解析失败后必须回落 ScheduleTool 的
                    // 单源解析器，不许让转发丢掉既有能力（ScheduleInitiativeSpec 回归钉）。
                    ScheduleTool.parseTriggerAt(
                      Some(io.circe.Json.fromString(s)),
                      now,
                      java.time.ZoneId.systemDefault()
                    )
                  }
          case None =>
            input("triggerAt").flatMap(_.asNumber).flatMap(_.toLong) match
              case Some(ms) => Right(ms)
              case None => Right(now)

  def summarize(input: JsonObject): String =
    val action = input("action").flatMap(_.asString).getOrElse("list")
    val idOpt = input("id").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
    idOpt match
      case Some(id) => s"EventTask($action $id)"
      case None => s"EventTask($action)"

  def summarizeResult(input: JsonObject, result: String): String =
    val action = input("action").flatMap(_.asString).getOrElse("list")
    s"EventTask($action): ${result.linesIterator.nextOption().getOrElse("").take(60)}"

  def call(input: JsonObject, ctx: ToolContext): IO[Either[ToolError, String]] =
    ctx.sharedResources match
      case None => IO.pure(Left(ToolError("SharedResources unavailable")))
      case Some(sr) =>
        val store = sr.eventTaskStore
        val service = sr.eventTaskService
        val action = input("action").flatMap(_.asString).map(_.trim.toLowerCase).getOrElse("")
        action match
          case "list" =>
            store.listAll().map { tasks =>
              if tasks.isEmpty then Right("No event tasks.")
              else
                val lines = tasks.map { t =>
                  val nextStr = t.nextTriggerAt.map(ms => Instant.ofEpochMilli(ms).toString).getOrElse("-")
                  s"- [${t.id}] (${t.kind.wire} / ${t.status.wire}) ${t.title} · next=$nextStr · target=${t.targetSessionId}"
                }
                Right(lines.mkString("\n"))
            }

          case "pause" =>
            input("id").flatMap(_.asString).map(_.trim).filter(_.nonEmpty) match
              case None => IO.pure(Left(ToolError("pause requires id")))
              case Some(id) =>
                store.pause(id).flatMap {
                  case None => IO.pure(Left(ToolError(s"EventTask not found: $id")))
                  case Some(t) =>
                    service.traverse_(_.notifyTaskChange()) *>
                      IO.pure(Right(s"Paused event task ${t.id} (${t.title})"))
                }

          case "resume" =>
            input("id").flatMap(_.asString).map(_.trim).filter(_.nonEmpty) match
              case None => IO.pure(Left(ToolError("resume requires id")))
              case Some(id) =>
                store.resume(id).flatMap {
                  case None => IO.pure(Left(ToolError(s"EventTask not found: $id")))
                  case Some(t) =>
                    service.traverse_(_.notifyTaskChange()) *>
                      IO.pure(Right(s"Resumed event task ${t.id} (${t.title})"))
                }

          case "cancel" =>
            input("id").flatMap(_.asString).map(_.trim).filter(_.nonEmpty) match
              case None => IO.pure(Left(ToolError("cancel requires id")))
              case Some(id) =>
                store.cancel(id).flatMap {
                  case None => IO.pure(Left(ToolError(s"EventTask not found: $id")))
                  case Some(t) =>
                    service.traverse_(_.notifyTaskChange()) *>
                      IO.pure(Right(s"Cancelled event task ${t.id} (${t.title})"))
                }

          case "create" =>
            val now = System.currentTimeMillis()
            val kindStr = input("kind").flatMap(_.asString).getOrElse("scheduled")
            val content = input("content").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
            val title = input("title")
              .flatMap(_.asString)
              .map(_.trim)
              .filter(_.nonEmpty)
              .orElse(input("name").flatMap(_.asString).map(_.trim).filter(_.nonEmpty))
              .orElse(content.map(c => c.linesIterator.nextOption().getOrElse("").take(48)))
              .getOrElse("")
            if content.isEmpty then IO.pure(Left(ToolError("create requires non-empty content")))
            else
              EventTaskKind.fromWire(kindStr) match
                case Left(err) => IO.pure(Left(ToolError(err)))
                case Right(kind) =>
                  val refPath = input("referencePath").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
                  val validRepeats = Set("hourly", "daily", "weekly")
                  val repeat = input("repeat").flatMap(_.asString).map(_.trim.toLowerCase).filter(validRepeats.contains)
                  val cronOpt = input("cron").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
                  val detail = input("detail").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
                  val nameOpt = input("name").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
                  val specOrErr: Either[String, EventTriggerSpec] = kind match
                    case EventTaskKind.Scheduled =>
                      cronOpt match
                        case Some(cronExpr) =>
                          CronExpression.parse(cronExpr).flatMap { parsed =>
                            parsed.nextFireAfter(now, java.time.ZoneId.systemDefault()) match
                              case Some(nextAt) =>
                                Right(EventTriggerSpec.Scheduled(nextAt, None, refPath, Some(parsed.raw)))
                              case None => Left(s"Cron expression has no future trigger time: $cronExpr")
                          }
                        case None =>
                          parseTriggerAt(input, now).flatMap { at =>
                            if at <= now then Left("triggerAt must be in the future")
                            else Right(EventTriggerSpec.Scheduled(at, repeat, refPath))
                          }
                    case EventTaskKind.Conditional =>
                      input("condition").flatMap(_.asString).map(_.trim).filter(_.nonEmpty) match
                        case None => Left("conditional event task requires condition")
                        case Some(cond) =>
                          val (pk, pp) = ConditionalProbeKind.detectFromCondition(cond)
                          val intervalMs = input("intervalSeconds")
                            .flatMap(_.asNumber)
                            .flatMap(_.toLong)
                            .map(_ * 1000L)
                            .getOrElse(30 * 60 * 1000L)
                          parseTriggerAt(input, now).map { at =>
                            EventTriggerSpec.Conditional(pk, pp, math.max(1000L, intervalMs), at, repeat, None, refPath)
                          }
                    case EventTaskKind.Heartbeat =>
                      val intervalSec = input("intervalSeconds").flatMap(_.asNumber).flatMap(_.toLong).getOrElse(1800L)
                      if intervalSec <= 0 then Left("heartbeat intervalSeconds must be positive")
                      else
                        val intervalMs = intervalSec * 1000L
                        Right(EventTriggerSpec.Heartbeat(intervalMs, now + intervalMs, refPath))

                  specOrErr match
                    case Left(err) => IO.pure(Left(ToolError(err)))
                    case Right(spec) =>
                      ctx.sessionId match
                        case None => IO.pure(Left(ToolError("No session ID available")))
                        case Some(sid) =>
                          val task = EventTask.create(
                            title = if title.nonEmpty then title else "事件任务",
                            content = content.get,
                            targetSessionId = sid,
                            kind = kind,
                            triggerSpec = spec,
                            source = EventTaskSource.AgentTool,
                            detail = detail,
                            name = nameOpt,
                            now = now
                          )
                          store.upsertByName(task).flatMap { case (saved, replaced) =>
                            service.traverse_(_.notifyTaskChange()) *>
                              IO.pure(
                                Right(
                                  s"Created event task ${saved.id} (${saved.kind.wire}): ${saved.title}" +
                                    replaced.map(r => s" (replaced ${r.id})").getOrElse("")
                                )
                              )
                          }

          case other =>
            IO.pure(Left(ToolError(s"Unknown EventTask action: $other")))
