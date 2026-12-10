package nebflow.core.mcp

import cats.effect.std.Semaphore
import cats.effect.{Deferred, IO, Ref}
import cats.syntax.all.*
import io.circe.*
import io.circe.syntax.*
import nebflow.core.tools.{ToolContext, ToolError}
import nebflow.core.{EventSink, SessionStorePort}
import nebflow.shared.{NebflowLogger, UiMessage}

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.UUID

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

trait McpCardCoordinator:

  def awaitCard(
    serverId: String,
    toolName: String,
    originalArguments: JsonObject,
    card: McpCardProtocol.McpCardPayload,
    client: McpClient,
    ctx: ToolContext
  ): IO[Either[ToolError, String]]

  def submitUserAction(
    requestId: String,
    sessionId: String,
    decision: String,
    submittedValues: Map[String, Json]
  ): IO[Either[String, McpCardStore.McpCardActionOutcome]]

  /**
   * 回合中断的单一原子收口：accepted 卡片保留并记录 interrupted=true；未 accepted 的
   * pending 卡片置 invalidated。返回 invalidated 数量。动作回执稍后由 handler 写入系统行。
   */
  def interruptSession(sessionId: String, reason: String): IO[Int]

  def invalidatePendingForSession(sessionId: String, reason: String): IO[Int] = interruptSession(sessionId, reason)

  def getCard(requestId: String): IO[Option[McpCardStore.McpCardRecord]]

  def reconcileOnBoot: IO[Unit]

object McpCardStore:
  private val logger = NebflowLogger.forName("nebflow.mcp.cards")

  case class McpCardRecord(
    requestId: String,
    sessionId: String,
    rootSessionId: String,
    serverId: String,
    toolName: String,
    originalArguments: JsonObject,
    card: McpCardProtocol.McpCardPayload,
    status: String, // "pending" | "confirmed" | "cancelled" | "expired"
    decision: Option[String] = None,
    finalValues: Option[Map[String, Json]] = None,
    diff: Option[McpCardProtocol.McpCardDiff] = None,
    resultSummary: Option[String] = None,
    isError: Boolean = false,
    createdAtMs: Long,
    expiresAtMs: Long,
    resolvedAtMs: Option[Long] = None,
    acceptedDecision: Option[String] = None,
    interrupted: Boolean = false,
    inFlight: Boolean = false,
    actionId: Option[String] = None,
    actionStartedAtMs: Option[Long] = None,
    interruptRequested: Boolean = false,
    recovered: Boolean = false
  )

  object McpCardRecord:
    given Codec[McpCardRecord] = io.circe.generic.semiauto.deriveCodec

  case class McpCardActionOutcome(
    record: McpCardRecord,
    resultText: String,
    isError: Boolean,
    wasPostRestart: Boolean,
    unconsumed: Boolean = false
  )

  def unsafe(): McpCardStore =
    new McpCardStore(
      storageDir = None,
      sessionStoreOpt = None,
      eventSinkOpt = None,
      clientLookup = sid => IO.pure(McpClientRegistry.get(sid)),
      recordsRef = Ref.unsafe(Map.empty),
      waitersRef = Ref.unsafe(Map.empty),
      lock = Semaphore[IO](1).unsafeRunSync()(using cats.effect.unsafe.implicits.global)
    )

  def create(
    storageDir: Option[Path] = None,
    sessionStore: Option[SessionStorePort] = None,
    eventSink: Option[EventSink] = None,
    clientLookup: String => IO[Option[McpClient]] = sid => IO.pure(McpClientRegistry.get(sid))
  ): IO[McpCardStore] =
    for
      _ <- storageDir.traverse_(dir => IO.blocking(Files.createDirectories(dir)))
      records <- Ref.of[IO, Map[String, McpCardRecord]](Map.empty)
      waiters <- Ref.of[IO, Map[String, Deferred[IO, Either[ToolError, String]]]](Map.empty)
      sem <- Semaphore[IO](1)
      store = new McpCardStore(storageDir, sessionStore, eventSink, clientLookup, records, waiters, sem)
      _ <- store.loadPersistedRecords()
    yield store

class McpCardStore private (
  storageDir: Option[Path],
  sessionStoreOpt: Option[SessionStorePort],
  eventSinkOpt: Option[EventSink],
  clientLookup: String => IO[Option[McpClient]],
  recordsRef: Ref[IO, Map[String, McpCardStore.McpCardRecord]],
  waitersRef: Ref[IO, Map[String, Deferred[IO, Either[ToolError, String]]]],
  lock: Semaphore[IO]
) extends McpCardCoordinator:

  import McpCardStore.*

  private def recordPath(requestId: String): Option[Path] =
    storageDir.map(_.resolve(s"$requestId.json"))

  private def persistRecord(rec: McpCardRecord): IO[Unit] =
    recordPath(rec.requestId).traverse_ { path =>
      IO.blocking {
        Option(path.getParent).foreach(Files.createDirectories(_))
        Files.writeString(path, rec.asJson.spaces2, StandardCharsets.UTF_8)
      }.handleErrorWith(e => logger.warn(s"Failed to persist MCP card ${rec.requestId}: ${e.getMessage}"))
    }

  private def loadPersistedRecords(): IO[Unit] =
    storageDir.traverse_ { dir =>
      IO.blocking {
        if !Files.exists(dir) then Nil
        else
          val stream = Files.list(dir)
          try
            stream
              .iterator()
              .asScala
              .filter(p => p.getFileName.toString.endsWith(".json"))
              .flatMap { p =>
                val raw = Files.readString(p, StandardCharsets.UTF_8)
                io.circe.parser.decode[McpCardRecord](raw).toOption
              }
              .toList
          finally stream.close()
      }.flatMap { loaded =>
        val recovered = loaded.map { record =>
          record.requestId -> record.copy(recovered = true, inFlight = false)
        }.toMap
        recordsRef.update(m => recovered ++ m)
      }.handleErrorWith(e => logger.warn(s"Failed to load persisted MCP cards: ${e.getMessage}"))
    }

  import scala.jdk.CollectionConverters.*

  private def toUiMessage(rec: McpCardRecord): UiMessage.McpCard =
    UiMessage.McpCard(
      requestId = rec.requestId,
      serverId = rec.serverId,
      toolName = rec.toolName,
      card = rec.card.asJson,
      status = rec.status,
      decision = rec.decision,
      finalValues = rec.finalValues.map(m => Json.fromJsonObject(JsonObject.fromMap(m))),
      diff = rec.diff.map(_.asJson),
      resultSummary = rec.resultSummary,
      isError = rec.isError,
      createdAtMs = rec.createdAtMs,
      expiresAtMs = rec.expiresAtMs,
      resolvedAtMs = rec.resolvedAtMs
    )

  private def buildCardFrame(frameType: String, rec: McpCardRecord): Json =
    val base = JsonObject(
      "type" -> frameType.asJson,
      "sessionId" -> rec.sessionId.asJson,
      "rootSessionId" -> rec.rootSessionId.asJson,
      "requestId" -> rec.requestId.asJson,
      "serverId" -> rec.serverId.asJson,
      "toolName" -> rec.toolName.asJson,
      "card" -> rec.card.asJson,
      "status" -> rec.status.asJson,
      "isError" -> rec.isError.asJson,
      "createdAtMs" -> rec.createdAtMs.asJson,
      "expiresAtMs" -> rec.expiresAtMs.asJson
    )
    val withDec = rec.decision.fold(base)(d => base.add("decision", d.asJson))
    val withFv =
      rec.finalValues.fold(withDec)(m => withDec.add("finalValues", Json.fromJsonObject(JsonObject.fromMap(m))))
    val withDiff = rec.diff.fold(withFv)(df => withFv.add("diff", df.asJson))
    val withRes = rec.resultSummary.fold(withDiff)(r => withDiff.add("resultSummary", r.asJson))
    val withResolved = rec.resolvedAtMs.fold(withRes)(t => withRes.add("resolvedAtMs", t.asJson))
    Json.fromJsonObject(withResolved)

  private def updateUiHistory(rec: McpCardRecord, storeOpt: Option[SessionStorePort]): IO[Unit] =
    storeOpt.orElse(sessionStoreOpt).traverse_ { store =>
      store
        .updateMcpCardUiMessage(
          rec.sessionId,
          rec.requestId,
          _ => toUiMessage(rec)
        )
        .void
        .handleErrorWith(e => logger.warn(s"Failed to update UI history for ${rec.requestId}: ${e.getMessage}"))
    }

  private def broadcastUpdate(rec: McpCardRecord): IO[Unit] =
    val frame = buildCardFrame("mcpCardUpdated", rec)
    eventSinkOpt.traverse_(_.broadcast(frame).handleErrorWith(_ => IO.unit))

  override def getCard(requestId: String): IO[Option[McpCardRecord]] =
    recordsRef.get.map(_.get(requestId))

  def pendingCardsForSession(sessionId: String): IO[List[McpCardRecord]] =
    recordsRef.get.map(_.values.filter(r => r.sessionId == sessionId && r.status == "pending").toList)

  def cardsForSession(sessionId: String): IO[List[McpCardRecord]] =
    recordsRef.get.map(_.values.filter(r => r.sessionId == sessionId).toList)

  override def interruptSession(sessionId: String, reason: String): IO[Int] =
    if sessionId.isEmpty then IO.pure(0)
    else
      lock.permit.use { _ =>
        recordsRef.get.flatMap { all =>
          val pending = all.values
            .filter(r =>
              r.status == "pending" &&
                (r.sessionId == sessionId || r.rootSessionId == sessionId)
            )
            .toList
          val toInvalidate = pending.filter(_.acceptedDecision.isEmpty)
          val toMarkInterrupted = pending.filter(_.acceptedDecision.nonEmpty)
          def update(rec: McpCardRecord, next: McpCardRecord): IO[Unit] =
            recordsRef.update(_ + (rec.requestId -> next)) *> persistRecord(next) *>
              updateUiHistory(next, None) *> broadcastUpdate(next)
          toMarkInterrupted.traverse_(rec => update(rec, rec.copy(interrupted = true, interruptRequested = true))) *>
            toInvalidate
              .traverse_ { rec =>
                val summary = s"回合已中断，卡片已失效；动作未执行：$reason"
                val next = rec.copy(
                  status = "invalidated",
                  resultSummary = Some(summary),
                  interrupted = true,
                  isError = true,
                  resolvedAtMs = Some(System.currentTimeMillis())
                )
                update(rec, next) *> waitersRef.get
                  .map(_.get(rec.requestId))
                  .flatMap(_.traverse_(_.complete(Left(ToolError(summary))).void))
              }
              .as(toInvalidate.size)
        }
      }

  override def awaitCard(
    serverId: String,
    toolName: String,
    originalArguments: JsonObject,
    card: McpCardProtocol.McpCardPayload,
    client: McpClient,
    ctx: ToolContext
  ): IO[Either[ToolError, String]] =
    val now = System.currentTimeMillis()
    val requestId = s"mcpc-${card.cardId}-${UUID.randomUUID().toString.take(8)}"
    val sessionId = ctx.sessionId.getOrElse("default")
    val rootSessionId = ctx.rootSessionId.getOrElse(sessionId)
    val expiresAtMs = now + card.timeoutSec * 1000L
    val rec = McpCardRecord(
      requestId = requestId,
      sessionId = sessionId,
      rootSessionId = rootSessionId,
      serverId = serverId,
      toolName = toolName,
      originalArguments = originalArguments,
      card = card,
      status = "pending",
      createdAtMs = now,
      expiresAtMs = expiresAtMs
    )
    val effectiveStore = ctx.sessionStore.orElse(sessionStoreOpt)
    for
      deferred <- Deferred[IO, Either[ToolError, String]]
      _ <- waitersRef.update(_ + (requestId -> deferred))
      _ <- recordsRef.update(_ + (requestId -> rec))
      _ <- persistRecord(rec)
      _ <- effectiveStore.traverse_ { store =>
        store.appendUiMessages(sessionId, List(toUiMessage(rec))) *> store.flushPendingUiWrites
      }
      liveFrame = buildCardFrame("mcpCard", rec)
      _ <- ctx.wsSend match
        case Some(send) => send(liveFrame).handleErrorWith(_ => IO.unit)
        case None => eventSinkOpt.traverse_(_.broadcast(liveFrame).handleErrorWith(_ => IO.unit))
      outcome <- deferred.get
        .timeoutTo(card.timeoutSec.seconds, expireCard(requestId, Some(client), effectiveStore))
        .onCancel(waitersRef.update(_ - requestId))
      _ <- waitersRef.update(_ - requestId)
    yield outcome

  private def expireCard(
    requestId: String,
    clientOpt: Option[McpClient],
    storeOpt: Option[SessionStorePort] = None
  ): IO[Either[ToolError, String]] =
    lock.permit.use { _ =>
      recordsRef.get.map(_.get(requestId)).flatMap {
        case None =>
          IO.pure(Left(ToolError(s"MCP card '$requestId' not found")))
        case Some(rec) if rec.status != "pending" =>
          val msg = rec.resultSummary.getOrElse(s"MCP card already ${rec.status}")
          IO.pure(if rec.isError then Left(ToolError(msg)) else Right(msg))
        case Some(rec) if rec.acceptedDecision.nonEmpty =>
          val summary = "作者已确认，但回合中断或实例重启，动作结果未记录（unknown-outcome）"
          val updated = rec.copy(
            status = "failed",
            resultSummary = Some(summary),
            isError = true,
            resolvedAtMs = Some(System.currentTimeMillis())
          )
          for
            _ <- recordsRef.update(_ + (requestId -> updated))
            _ <- persistRecord(updated)
            _ <- updateUiHistory(updated, storeOpt)
            _ <- broadcastUpdate(updated)
          yield Left(ToolError(summary))
        case Some(rec) =>
          val resolvedClientIO = clientOpt.fold(
            clientLookup(rec.serverId).map(_.orElse(McpClientRegistry.get(rec.serverId)))
          )(c => IO.pure(Some(c)))
          for
            cOpt <- resolvedClientIO
            pluginRes <- cOpt match
              case Some(c) =>
                c.sendCardAction(
                  rec.card.cardId,
                  rec.toolName,
                  "timeout",
                  rec.card.initialValues,
                  McpCardProtocol.McpCardDiff.empty,
                  rec.originalArguments
                )
              case None =>
                IO.pure(Right((s"卡片「${rec.card.title}」已超时过期（未连接插件）", true)))
            now = System.currentTimeMillis()
            (resText, resErr) = pluginRes match
              case Right((txt, err)) => (if txt.nonEmpty then txt else s"卡片「${rec.card.title}」已超时过期", err)
              case Left(errMsg) => (s"卡片「${rec.card.title}」已超时过期（$errMsg）", true)
            updated = rec.copy(
              status = "expired",
              decision = Some("timeout"),
              finalValues = Some(rec.card.initialValues),
              diff = Some(McpCardProtocol.McpCardDiff.empty),
              resultSummary = Some(resText),
              isError = resErr,
              resolvedAtMs = Some(now)
            )
            _ <- recordsRef.update(_ + (requestId -> updated))
            _ <- persistRecord(updated)
            _ <- updateUiHistory(updated, storeOpt)
            _ <- broadcastUpdate(updated)
            toolRes = if resErr then Left(ToolError(resText)) else Right(resText)
            _ <- waitersRef.get.map(_.get(requestId)).flatMap(_.traverse_(_.complete(toolRes).void))
          yield toolRes
      }
    }

  override def submitUserAction(
    requestId: String,
    sessionId: String,
    decision: String,
    submittedValues: Map[String, Json]
  ): IO[Either[String, McpCardActionOutcome]] =
    if decision != "confirm" && decision != "cancel" then IO.pure(Left(s"不支持的卡片动作：$decision"))
    else
      val actionId = UUID.randomUUID().toString
      val accept = lock.permit.use { _ =>
        recordsRef.get.map(_.get(requestId)).flatMap {
          case None => IO.pure(Left("未找到卡片"))
          case Some(rec) if rec.sessionId != sessionId && rec.rootSessionId != sessionId => IO.pure(Left("无权操作其他会话的卡片"))
          case Some(rec) if rec.status != "pending" => IO.pure(Left(s"卡片已处于终态或动作已接受（${rec.status}），不可重复提交"))
          case Some(rec) if rec.acceptedDecision.nonEmpty && rec.inFlight => IO.pure(Left("卡片动作正在执行"))
          case Some(rec) if rec.acceptedDecision.nonEmpty && !rec.inFlight && decision == "cancel" =>
            val recovered = rec.copy(
              status = "cancelled",
              decision = Some("cancel"),
              resultSummary = Some("重启后用户取消"),
              resolvedAtMs = Some(System.currentTimeMillis())
            )
            recordsRef.update(_ + (requestId -> recovered)) *> persistRecord(recovered) *>
              updateUiHistory(recovered, None) *> broadcastUpdate(recovered).as(
                Right(Left(McpCardActionOutcome(recovered, "重启后用户取消", false, true)))
              )
          case Some(rec) if rec.acceptedDecision.nonEmpty && !rec.inFlight =>
            IO.pure(Left("作者已确认，但回合中断或实例重启，动作结果未记录（unknown-outcome）；为避免重复执行，拒绝重发"))
          case Some(rec) if System.currentTimeMillis() > rec.expiresAtMs => IO.pure(Left("卡片已超时过期"))
          case Some(rec) =>
            McpCardProtocol.validateAndComputeDiff(rec.card, submittedValues, decision) match
              case Left(err) => IO.pure(Left(err))
              case Right((values, diff)) =>
                val wasPostRestart = rec.recovered
                val accepted = rec.copy(
                  acceptedDecision = Some(decision),
                  finalValues = Some(values),
                  diff = Some(diff),
                  inFlight = true,
                  actionId = Some(actionId),
                  actionStartedAtMs = Some(System.currentTimeMillis())
                )
                recordsRef.update(_ + (requestId -> accepted)) *> persistRecord(accepted) *>
                  updateUiHistory(accepted, None) *> broadcastUpdate(accepted).as(
                    Right(Right((accepted, values, diff, wasPostRestart)))
                  )
        }
      }
      accept.flatMap {
        case Left(err) => IO.pure(Left(err))
        case Right(Left(outcome)) => IO.pure(Right(outcome))
        case Right(Right((accepted, values, diff, wasPostRestart))) =>
          val action = (clientLookup(accepted.serverId)
            .map(_.orElse(McpClientRegistry.get(accepted.serverId)))
            .flatMap {
              case None if decision == "cancel" => IO.pure(Right(("用户已取消", false)))
              case None => IO.pure(Left(s"MCP 插件「${accepted.serverId}」当前未连接，请稍后重试"))
              case Some(client) =>
                client.sendCardAction(
                  accepted.card.cardId,
                  accepted.toolName,
                  decision,
                  values,
                  diff,
                  accepted.originalArguments
                )
            })
            .handleError(e => Left(s"mcp/card_action failed: ${e.getMessage}"))
          action.start.flatMap(_.joinWithNever).flatMap { actionRes =>
            lock.permit.use { _ =>
              recordsRef.get.map(_.get(requestId)).flatMap {
                case None => IO.pure(Left("卡片已不存在"))
                case Some(current) if !current.actionId.contains(actionId) => IO.pure(Left("卡片动作已被其他请求收敛"))
                case Some(current) =>
                  val (status, summary, isErr) = actionRes match
                    case Left(err) => ("failed", s"插件执行失败：$err", true)
                    case Right((text, err)) =>
                      val next = if err then "failed" else if decision == "confirm" then "confirmed" else "cancelled"
                      (
                        next,
                        Option(text)
                          .filter(_.nonEmpty)
                          .getOrElse(
                            if next == "confirmed" then "已确认执行" else if next == "failed" then "插件执行失败" else "已取消"
                          ),
                        err
                      )
                  val updated = current.copy(
                    status = status,
                    decision = Some(decision),
                    resultSummary = Some(summary),
                    isError = isErr,
                    inFlight = false,
                    resolvedAtMs = Some(System.currentTimeMillis())
                  )
                  val toolOutcome = if isErr then Left(ToolError(summary)) else Right(summary)
                  for
                    _ <- recordsRef.update(_ + (requestId -> updated))
                    _ <- persistRecord(updated)
                    _ <- updateUiHistory(updated, None)
                    _ <- broadcastUpdate(updated)
                    waiter <- waitersRef.get.map(_.get(requestId))
                    completed <- waiter.traverse(_.complete(toolOutcome))
                  yield Right(
                    McpCardActionOutcome(
                      updated,
                      summary,
                      isErr,
                      wasPostRestart = wasPostRestart,
                      unconsumed = current.interruptRequested || completed.isEmpty
                    )
                  )
              }
            }
          }
      }

  override def reconcileOnBoot: IO[Unit] =
    recordsRef.get.flatMap { all =>
      val now = System.currentTimeMillis()
      val pending = all.values.filter(_.status == "pending").toList
      val accepted = all.values.filter(r => r.status == "pending" && r.acceptedDecision.nonEmpty).toList
      accepted.traverse_(rec =>
        val summary = "作者已确认，但回合中断或实例重启，动作结果未记录（unknown-outcome）"
        val updated =
          rec.copy(status = "failed", resultSummary = Some(summary), isError = true, resolvedAtMs = Some(now))
        recordsRef.update(_ + (rec.requestId -> updated)) *> persistRecord(updated) *>
          updateUiHistory(updated, None) *> broadcastUpdate(updated)
      ) *> pending.filter(_.acceptedDecision.isEmpty).traverse_ { rec =>
        val remainingMs = rec.expiresAtMs - now
        if remainingMs <= 0 then expireCard(rec.requestId, None).void
        else (IO.sleep(remainingMs.millis) *> expireCard(rec.requestId, None).void).start.void
      }
    }
end McpCardStore
