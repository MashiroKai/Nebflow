package nebflow.core.mcp

import cats.effect.std.Semaphore
import cats.effect.{Deferred, IO, Ref}
import cats.syntax.all.*
import io.circe.*
import io.circe.syntax.*
import nebflow.core.{EventSink, SessionStorePort}
import nebflow.core.tools.{ToolContext, ToolError}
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
    resolvedAtMs: Option[Long] = None
  )

  object McpCardRecord:
    given Codec[McpCardRecord] = io.circe.generic.semiauto.deriveCodec

  case class McpCardActionOutcome(
    record: McpCardRecord,
    resultText: String,
    isError: Boolean,
    wasPostRestart: Boolean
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
        recordsRef.update(m => loaded.map(r => r.requestId -> r).toMap ++ m)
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
    val withFv = rec.finalValues.fold(withDec)(m => withDec.add("finalValues", Json.fromJsonObject(JsonObject.fromMap(m))))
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
      outcome <- deferred.get.timeoutTo(
        card.timeoutSec.seconds,
        expireCard(requestId, Some(client), effectiveStore)
      )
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
    if decision != "confirm" && decision != "cancel" then
      IO.pure(Left(s"不支持的卡片动作：$decision"))
    else
      lock.permit.use { _ =>
        recordsRef.get.map(_.get(requestId)).flatMap {
          case None =>
            IO.pure(Left(s"未找到卡片：$requestId"))
          case Some(rec) if rec.sessionId != sessionId && rec.rootSessionId != sessionId =>
            IO.pure(Left("无权操作其他会话的卡片"))
          case Some(rec) if rec.status != "pending" =>
            IO.pure(Left(s"卡片已处于终态（${rec.status}），不可重复提交"))
          case Some(rec) if System.currentTimeMillis() > rec.expiresAtMs =>
            // Release lock semantics avoided by updating inline; mark expired directly
            IO.pure(Left("卡片已超时过期"))
          case Some(rec) =>
            McpCardProtocol.validateAndComputeDiff(rec.card, submittedValues, decision) match
              case Left(validationErr) =>
                IO.pure(Left(validationErr))
              case Right((finalValues, diff)) =>
                for
                  cOpt <- clientLookup(rec.serverId).map(_.orElse(McpClientRegistry.get(rec.serverId)))
                  actionRes <- cOpt match
                    case None if decision == "cancel" => IO.pure(Right(("用户已取消", false)))
                    case None => IO.pure(Left(s"MCP 插件「${rec.serverId}」当前未连接，请稍后重试"))
                    case Some(client) =>
                      client.sendCardAction(
                        rec.card.cardId,
                        rec.toolName,
                        decision,
                        finalValues,
                        diff,
                        rec.originalArguments
                      )
                  res <- actionRes match
                    case Left(errMsg) =>
                      IO.pure(Left(s"插件执行失败：$errMsg"))
                    case Right((resultText, isErr)) =>
                      val now = System.currentTimeMillis()
                      val nextStatus = if decision == "confirm" then "confirmed" else "cancelled"
                      val summary =
                        if resultText.nonEmpty then resultText
                        else if nextStatus == "confirmed" then "已确认执行"
                        else "已取消"
                      val updated = rec.copy(
                        status = nextStatus,
                        decision = Some(decision),
                        finalValues = Some(finalValues),
                        diff = Some(diff),
                        resultSummary = Some(summary),
                        isError = isErr,
                        resolvedAtMs = Some(now)
                      )
                      for
                        _ <- recordsRef.update(_ + (requestId -> updated))
                        _ <- persistRecord(updated)
                        _ <- updateUiHistory(updated, None)
                        _ <- broadcastUpdate(updated)
                        waiterOpt <- waitersRef.get.map(_.get(requestId))
                        toolOutcome = if isErr then Left(ToolError(summary)) else Right(summary)
                        completedLive <- waiterOpt.traverse(_.complete(toolOutcome))
                        wasPostRestart = completedLive.isEmpty
                      yield Right(McpCardActionOutcome(updated, summary, isErr, wasPostRestart))
                yield res
        }
      }

  override def reconcileOnBoot: IO[Unit] =
    recordsRef.get.flatMap { all =>
      val now = System.currentTimeMillis()
      val pending = all.values.filter(_.status == "pending").toList
      pending.traverse_ { rec =>
        val remainingMs = rec.expiresAtMs - now
        if remainingMs <= 0 then expireCard(rec.requestId, None).void
        else
          (IO.sleep(remainingMs.millis) *> expireCard(rec.requestId, None).void).start.void
      }
    }
end McpCardStore
