package nebflow.core.livesession

import io.circe.syntax.*
import io.circe.{Encoder, Json}

enum LiveKind(val wire: String):
  case Bu extends LiveKind("bu")
  case Cu extends LiveKind("cu")

enum ControllerState(val wire: String):
  case Idle extends ControllerState("idle")
  case Agent extends ControllerState("agent")
  case Human extends ControllerState("human")
  case Paused extends ControllerState("paused")

enum ConnectionState(val wire: String):
  case Live extends ConnectionState("live")
  case LastFrame extends ConnectionState("last_frame")
  case Disconnected extends ConnectionState("disconnected")
  case Closed extends ConnectionState("closed")

enum TakeoverOrigin(val wire: String):
  case AskHost extends TakeoverOrigin("ask_host")

final case class TargetIdentity(
  owner: String,
  taskSessionId: String,
  kind: LiveKind,
  deviceId: String,
  targetKey: String,
  generation: Long
):
  def stableId: String = s"${kind.wire}:$taskSessionId:$deviceId:$targetKey@$generation"

final case class LiveSessionSummary(
  identity: TargetIdentity,
  agentName: Option[String],
  title: String,
  redactedUrl: Option[String],
  connection: ConnectionState,
  controller: ControllerState,
  pendingAskHostId: Option[String],
  canObserve: Boolean,
  canTakeover: Boolean,
  unsupportedReason: Option[String]
)

object LiveSessionSummary:

  given Encoder[LiveSessionSummary] = Encoder.instance { s =>
    Json.obj(
      "stableId" -> s.identity.stableId.asJson,
      "kind" -> s.identity.kind.wire.asJson,
      "taskSessionId" -> s.identity.taskSessionId.asJson,
      "deviceId" -> s.identity.deviceId.asJson,
      "targetKey" -> s.identity.targetKey.asJson,
      "generation" -> s.identity.generation.asJson,
      "agentName" -> s.agentName.asJson,
      "title" -> s.title.asJson,
      "url" -> s.redactedUrl.asJson,
      "connection" -> s.connection.wire.asJson,
      "controller" -> s.controller.wire.asJson,
      "pendingAskHostId" -> s.pendingAskHostId.asJson,
      "canObserve" -> s.canObserve.asJson,
      "canTakeover" -> s.canTakeover.asJson,
      "unsupportedReason" -> s.unsupportedReason.asJson
    )
  }

enum TakeoverRejectReason(val code: String, val message: String):
  case Unauthorized extends TakeoverRejectReason("UNAUTHORIZED", "当前会话无权接管该目标")
  case TargetGone extends TakeoverRejectReason("TARGET_GONE", "目标已关闭或不存在")
  case GenerationMismatch extends TakeoverRejectReason("GENERATION_MISMATCH", "目标实例已变更，请重新打开")
  case Unsupported extends TakeoverRejectReason("UNSUPPORTED", "当前目标不支持实时接管")
  case TargetBusy extends TakeoverRejectReason("TARGET_BUSY", "目标已有其他人工控制租约")
  case InFlightAgentWrite extends TakeoverRejectReason("IN_FLIGHT_AGENT_WRITE", "代理正在执行写入，暂无法确认暂停")
  case Disconnected extends TakeoverRejectReason("DISCONNECTED", "连接已断开，请先重连或交还")
  case TakeoverDisabledM2 extends TakeoverRejectReason("TAKEOVER_DISABLED_M2", "CU 接管尚未开放（M2 仅支持只读观察）")
  case ReadonlyObserver extends TakeoverRejectReason("READONLY_OBSERVER", "只读观察连接拒绝输入帧")

final case class TakeoverGrant(
  leaseId: String,
  identity: TargetIdentity,
  origin: TakeoverOrigin,
  requestId: String,
  boundExistingAskHost: Boolean
)

enum HandbackOutcome:
  case Resumed(origin: TakeoverOrigin, requestId: String)
  case ClosedFinishedTask(origin: TakeoverOrigin, requestId: String)
  case KeptPaused(reason: String)
  case AlreadySettled

/** Sanitized audit record: state transitions and identifiers only (no input, frames, tickets, or full URLs). */
final case class LiveSessionAuditEvent(
  timestampMs: Long,
  kind: LiveKind,
  taskSessionId: String,
  deviceId: String,
  targetKey: String,
  generation: Long,
  action: String,
  fromController: ControllerState,
  toController: ControllerState,
  connection: ConnectionState,
  reasonCode: Option[String] = None
)
