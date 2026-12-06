package nebflow.core.tools

import io.circe.JsonObject
import nebflow.core.memory.{MemoryOutputValidator, StructuredMemoryStore}
import nebflow.core.memory.MemoryOutputValidator.{RejectedItem, SchemaFailure}
import nebflow.core.memory.StructuredMemoryStore.CommitReport
import nebflow.core.memory.VisibleMessageFilter.MessageEnvelope
import nebflow.core.project.TaskLedgerStore

/**
 * 阶段二小 LLM 专用结构化提交工具（设计件 §2.2 / §2.4 / §2.5）。
 *
 * 入参 Schema 与 Gate ① 共享同一份 `MemoryOutputValidator.CommitJsonSchema`；
 * 通过六道确定性关卡校验后在同一 SQLite 事务内原子落盘。
 */
object MemoryCommitTool:

  val ToolName: String = "MemoryCommit"

  val InputSchema: JsonObject = MemoryOutputValidator.CommitJsonSchema

  final case class CommitResult(
    report: CommitReport,
    rejected: List[RejectedItem]
  )

  def execute(
    dataRoot: os.Path,
    windowKey: String,
    sessionId: Option[String],
    input: JsonObject,
    envelopes: List[MessageEnvelope],
    reinjectedFactIds: Set[Long],
    reinjectedFactClaims: Map[Long, String] = Map.empty,
    taskExists: String => Boolean = defaultTaskExists,
    minConfidence: Double = MemoryOutputValidator.DefaultMinConfidence
  ): Either[SchemaFailure, CommitResult] =
    MemoryOutputValidator.validate(
      input = input,
      envelopes = envelopes,
      reinjectedFactIds = reinjectedFactIds,
      reinjectedFactClaims = reinjectedFactClaims,
      taskExists = taskExists,
      minConfidence = minConfidence
    ) match
      case Left(sf) =>
        Left(sf)
      case Right(vr) =>
        val report = StructuredMemoryStore.commitBatch(dataRoot, windowKey, vr.batch)
        if vr.rejected.nonEmpty then
          MemoryOutputValidator.recordFailure(
            dataRoot = dataRoot,
            windowKey = windowKey,
            sessionId = sessionId,
            stage = "partial_item_rejection",
            errors = vr.rejected.map(r => s"[${r.gate}] ${r.itemType}: ${r.detail}"),
            rawPayload = None
          )
        Right(CommitResult(report, vr.rejected))

  def defaultTaskExists(taskId: String): Boolean =
    scala.util.Try(TaskLedgerStore.open().findSync(taskId).isDefined).getOrElse(false)

end MemoryCommitTool
