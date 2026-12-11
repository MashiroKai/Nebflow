package nebflow.core.eventtask

import io.circe.*
import io.circe.derivation.{Configuration, ConfiguredCodec}
import io.circe.syntax.*

import java.util.UUID

enum EventTaskKind(val wire: String):
  case Scheduled extends EventTaskKind("scheduled")
  case Conditional extends EventTaskKind("conditional")
  case Heartbeat extends EventTaskKind("heartbeat")

object EventTaskKind:

  def fromWire(s: String): Either[String, EventTaskKind] =
    s.trim.toLowerCase match
      case "scheduled" | "task" => Right(Scheduled)
      case "conditional" | "condition" => Right(Conditional)
      case "heartbeat" | "daemon" => Right(Heartbeat)
      case other => Left(s"Unknown event task kind: $other")

  given Codec[EventTaskKind] = Codec.from(
    Decoder.decodeString.emap(fromWire),
    Encoder.encodeString.contramap(_.wire)
  )

enum ConditionalProbeKind(val wire: String):
  case ShellProbe extends ConditionalProbeKind("sh")
  case GitTip extends ConditionalProbeKind("git-tip")
  case TaskTerminal extends ConditionalProbeKind("task-terminal")

object ConditionalProbeKind:

  def fromWire(s: String): Either[String, ConditionalProbeKind] =
    s.trim.toLowerCase match
      case "sh" | "shell" => Right(ShellProbe)
      case "git-tip" => Right(GitTip)
      case "task-terminal" => Right(TaskTerminal)
      case other => Left(s"Unknown probe kind: $other")

  def detectFromCondition(condition: String): (ConditionalProbeKind, String) =
    val trimmed = condition.trim
    if trimmed.startsWith("git-tip:") then (GitTip, trimmed)
    else if trimmed.startsWith("task-terminal:") then (TaskTerminal, trimmed)
    else (ShellProbe, trimmed)

  given Codec[ConditionalProbeKind] = Codec.from(
    Decoder.decodeString.emap(fromWire),
    Encoder.encodeString.contramap(_.wire)
  )

enum EventTaskStatus(val wire: String):
  case Running extends EventTaskStatus("running")
  case Paused extends EventTaskStatus("paused")
  case Completed extends EventTaskStatus("completed")
  case Failed extends EventTaskStatus("failed")

object EventTaskStatus:

  def fromWire(s: String): Either[String, EventTaskStatus] =
    s.trim.toLowerCase match
      case "running" | "active" => Right(Running)
      case "paused" => Right(Paused)
      case "completed" | "done" | "cancelled" | "canceled" => Right(Completed)
      case "failed" => Right(Failed)
      case other => Left(s"Unknown event task status: $other")

  given Codec[EventTaskStatus] = Codec.from(
    Decoder.decodeString.emap(fromWire),
    Encoder.encodeString.contramap(_.wire)
  )

enum EventTaskSource(val wire: String):
  case AgentTool extends EventTaskSource("agent_tool")
  case Migrated extends EventTaskSource("migrated")
  case System extends EventTaskSource("system")

object EventTaskSource:

  def fromWire(s: String): Either[String, EventTaskSource] =
    s.trim.toLowerCase match
      case "agent_tool" | "agent" | "tool" => Right(AgentTool)
      case "migrated" => Right(Migrated)
      case "system" | "engine" => Right(System)
      case other => Left(s"Unknown event task source: $other")

  given Codec[EventTaskSource] = Codec.from(
    Decoder.decodeString.emap(fromWire),
    Encoder.encodeString.contramap(_.wire)
  )

sealed trait EventTriggerSpec

object EventTriggerSpec:

  final case class Scheduled(
    triggerAt: Long,
    repeat: Option[String] = None,
    referencePath: Option[String] = None,
    cron: Option[String] = None
  ) extends EventTriggerSpec

  final case class Conditional(
    probeKind: ConditionalProbeKind,
    probeParam: String,
    intervalMs: Long = 30 * 60 * 1000L,
    nextCheckAt: Long,
    repeat: Option[String] = None,
    conditionState: Option[String] = None,
    referencePath: Option[String] = None,
    probeMode: Option[String] = None
  ) extends EventTriggerSpec

  final case class Heartbeat(
    intervalMs: Long,
    nextBeatAt: Long,
    referencePath: Option[String] = None
  ) extends EventTriggerSpec

  given Encoder[EventTriggerSpec] = Encoder.instance {
    case Scheduled(triggerAt, repeat, referencePath, cron) =>
      Json.obj(
        "type" -> "scheduled".asJson,
        "triggerAt" -> triggerAt.asJson,
        "repeat" -> repeat.asJson,
        "referencePath" -> referencePath.asJson,
        "cron" -> cron.asJson
      )
    case Conditional(
          probeKind,
          probeParam,
          intervalMs,
          nextCheckAt,
          repeat,
          conditionState,
          referencePath,
          probeMode
        ) =>
      Json.obj(
        "type" -> "conditional".asJson,
        "probeKind" -> probeKind.asJson,
        "probeParam" -> probeParam.asJson,
        "intervalMs" -> intervalMs.asJson,
        "nextCheckAt" -> nextCheckAt.asJson,
        "repeat" -> repeat.asJson,
        "conditionState" -> conditionState.asJson,
        "referencePath" -> referencePath.asJson,
        "probeMode" -> probeMode.asJson
      )
    case Heartbeat(intervalMs, nextBeatAt, referencePath) =>
      Json.obj(
        "type" -> "heartbeat".asJson,
        "intervalMs" -> intervalMs.asJson,
        "nextBeatAt" -> nextBeatAt.asJson,
        "referencePath" -> referencePath.asJson
      )
  }

  given Decoder[EventTriggerSpec] = Decoder.instance { c =>
    c.get[String]("type").flatMap {
      case "scheduled" =>
        for
          triggerAt <- c.get[Long]("triggerAt")
          repeat <- c.getOrElse[Option[String]]("repeat")(None)
          ref <- c.getOrElse[Option[String]]("referencePath")(None)
          cron <- c.getOrElse[Option[String]]("cron")(None)
        yield Scheduled(triggerAt, repeat, ref, cron)
      case "conditional" =>
        for
          pk <- c.get[ConditionalProbeKind]("probeKind")
          pp <- c.get[String]("probeParam")
          interval <- c.getOrElse[Long]("intervalMs")(30 * 60 * 1000L)
          next <- c.get[Long]("nextCheckAt")
          repeat <- c.getOrElse[Option[String]]("repeat")(None)
          state <- c.getOrElse[Option[String]]("conditionState")(None)
          ref <- c.getOrElse[Option[String]]("referencePath")(None)
          mode <- c.getOrElse[Option[String]]("probeMode")(None)
        yield Conditional(pk, pp, interval, next, repeat, state, ref, mode)
      case "heartbeat" =>
        for
          interval <- c.get[Long]("intervalMs")
          next <- c.get[Long]("nextBeatAt")
          ref <- c.getOrElse[Option[String]]("referencePath")(None)
        yield Heartbeat(interval, next, ref)
      case other =>
        Left(DecodingFailure(s"Unknown triggerSpec type: $other", c.history))
    }
  }
end EventTriggerSpec

final case class EventTask(
  id: String,
  title: String,
  content: String,
  detail: Option[String] = None,
  targetSessionId: String,
  kind: EventTaskKind,
  triggerSpec: EventTriggerSpec,
  status: EventTaskStatus = EventTaskStatus.Running,
  lastTriggeredAt: Option[Long] = None,
  nextTriggerAt: Option[Long] = None,
  source: EventTaskSource = EventTaskSource.AgentTool,
  createdAt: Long,
  updatedAt: Long,
  name: Option[String] = None,
  idleStreak: Int = 0,
  reviewFlag: Boolean = false,
  lastFiredAt: Option[Long] = None,
  lastResultSummary: Option[String] = None,
  lastError: Option[String] = None,
  revision: Long = 0L,
  executionPolicy: Option[String] = None,
  botId: Option[String] = None,
  version: Int = EventTask.CurrentVersion
):
  def isRunnable: Boolean = status == EventTaskStatus.Running

  def referencePath: Option[String] = triggerSpec match
    case EventTriggerSpec.Scheduled(_, _, ref, _) => ref
    case EventTriggerSpec.Conditional(_, _, _, _, _, _, ref, _) => ref
    case EventTriggerSpec.Heartbeat(_, _, ref) => ref

  def repeatPattern: Option[String] = triggerSpec match
    case EventTriggerSpec.Scheduled(_, r, _, _) => r
    case EventTriggerSpec.Conditional(_, _, _, _, r, _, _, _) => r
    case EventTriggerSpec.Heartbeat(_, _, _) => None

  def cronExpression: Option[String] = triggerSpec match
    case EventTriggerSpec.Scheduled(_, _, _, c) => c.map(_.trim).filter(_.nonEmpty)
    case _ => None
end EventTask

object EventTask:
  val CurrentVersion: Int = 1

  given Configuration = Configuration.default.withDefaults
  given Codec[EventTask] = ConfiguredCodec.derived

  def create(
    title: String,
    content: String,
    targetSessionId: String,
    kind: EventTaskKind,
    triggerSpec: EventTriggerSpec,
    source: EventTaskSource = EventTaskSource.AgentTool,
    detail: Option[String] = None,
    name: Option[String] = None,
    now: Long = System.currentTimeMillis(),
    id: String = UUID.randomUUID().toString.take(8),
    botId: Option[String] = None
  ): EventTask =
    val nextAt = triggerSpec match
      case EventTriggerSpec.Scheduled(at, _, _, _) => Some(at)
      case EventTriggerSpec.Conditional(_, _, _, next, _, _, _, _) => Some(next)
      case EventTriggerSpec.Heartbeat(_, next, _) => Some(next)
    EventTask(
      id = id,
      title = title.trim,
      content = content,
      detail = detail.map(_.trim).filter(_.nonEmpty),
      targetSessionId = targetSessionId,
      kind = kind,
      triggerSpec = triggerSpec,
      status = EventTaskStatus.Running,
      lastTriggeredAt = None,
      nextTriggerAt = nextAt,
      source = source,
      createdAt = now,
      updatedAt = now,
      name = name.map(_.trim).filter(_.nonEmpty),
      botId = botId.map(_.trim).filter(_.nonEmpty)
    )
end EventTask

final case class EventTaskFile(
  version: Int = EventTask.CurrentVersion,
  tasks: List[EventTask] = Nil
)

object EventTaskFile:

  given Encoder[EventTaskFile] = Encoder.instance { f =>
    Json.obj(
      "version" -> f.version.asJson,
      "tasks" -> f.tasks.asJson
    )
  }

  given Decoder[EventTaskFile] = Decoder.instance { c =>
    c.as[List[EventTask]] match
      case Right(legacyList) => Right(EventTaskFile(EventTask.CurrentVersion, legacyList))
      case Left(_) =>
        for
          ver <- c.getOrElse[Int]("version")(EventTask.CurrentVersion)
          tasks <- c.getOrElse[List[EventTask]]("tasks")(Nil)
        yield EventTaskFile(ver, tasks)
  }
