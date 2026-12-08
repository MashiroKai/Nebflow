package nebflow.agent

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.actor.{
  ActorPath,
  ActorRef,
  AgentCommand,
  AskUserAnswerSource,
  InteractionAnswered,
  InteractionHubCommand,
  InteractionKind,
  InteractionReply,
  InteractionRequest,
  SecretSlotSpec
}
import nebflow.db.{Db, DbConfig}
import nebflow.shared.UiMessage

import java.nio.file.Files
import scala.concurrent.duration.*

/**
 * 跨服务端重启 AskUserQuestion 卡片持久化、重挂、作答投递与清理契约测试（2026-12-08）。
 */
class AskUserCrossRestartSpec extends CatsEffectSuite:

  private def openDbAt(): IO[(java.nio.file.Path, nebflow.db.DbHandle)] =
    IO.blocking(Files.createTempDirectory("askuser-restart-db")).flatMap { root =>
      Db.open(DbConfig(dataRoot = root)).map(h => (root, h))
    }

  private def multiItemPayload(sessionId: String): Json =
    Json.obj(
      "type" -> "askUser".asJson,
      "sessionId" -> sessionId.asJson,
      "agentName" -> "Stand".asJson,
      "items" -> Json.arr(
        Json.obj(
          "question" -> "请选择要部署的环境".asJson,
          "multiple" -> true.asJson,
          "options" -> Json.arr(
            Json.obj("label" -> "Staging".asJson, "description" -> "预发布环境".asJson),
            Json.obj("label" -> "Production".asJson, "description" -> "生产环境".asJson)
          )
        ),
        Json.obj(
          "question" -> "请输入发布凭证".asJson,
          "secret" -> true.asJson,
          "secretName" -> "deploy-token".asJson
        )
      ),
      "attachments" -> Json.arr("/tmp/release-notes.md".asJson)
    )

  private def testSharedResources(
    ensureFn: String => IO[Option[ActorRef[AgentCommand]]]
  ): SharedResources =
    new SharedResources(
      llm = null,
      dispatcher = null,
      sessionStore = null,
      projectRoot = os.pwd,
      thinkingConfigRef = Ref.unsafe[IO, nebflow.shared.ThinkingConfig](nebflow.shared.ThinkingConfig()),
      rateLimiter = null,
      fileChangeTracker = null,
      contextWindow = 100_000,
      agentLibrary = null,
      taskStore = null,
      historyArchiver = null,
      fileLockManager = null,
      sessionModelOverrides = Ref.unsafe[IO, Map[String, nebflow.llm.ModelCandidate]](Map.empty),
      providerRegistry = null,
      healthMonitor = null,
      actorSystem = null,
      voiceMutedRef = Ref.unsafe[IO, Boolean](false),
      ensureSessionActorRef = Ref.unsafe[IO, Option[String => IO[Option[ActorRef[AgentCommand]]]]](Some(ensureFn))
    )

  private def recordingAgentRef(
    sid: String,
    inbox: Ref[IO, List[(String, AgentCommand)]]
  ): ActorRef[AgentCommand] =
    new ActorRef[AgentCommand]:
      def path: ActorPath = ActorPath("test", sid)
      def !(msg: AgentCommand): IO[Unit] = inbox.update(_ :+ (sid -> msg))
      def ?[R](makeMsg: ActorRef[R] => AgentCommand, timeout: Option[FiniteDuration]): IO[R] =
        IO.raiseError(new UnsupportedOperationException("not used"))

  test("full AskUser payload survives multiple restarts and reinstalls into InteractionHub without polluting history"):
    openDbAt().flatMap { case (_, db) =>
      val ledgerPath = os.temp.dir() / "pending-asks.json"
      val payload = multiItemPayload("temp-sess-1")
      val req = InteractionRequest(
        requestId = "asknb-multi-1",
        kind = InteractionKind.AskUser,
        payload = payload,
        reply = InteractionReply.AskUserReply(None),
        rootSessionId = "temp-sess-1",
        sourceAgent = "Stand",
        sourceSession = "temp-sess-1"
      )
      for
        // ── 第 1 代进程：挂起提问 ───────────────────────────────────────────
        sys1 <- IO(nebflow.actor.ActorSystem("ask-restart-1"))
        ledger1 = new PendingAskLedger(ledgerPath, db = Some(db))
        hub1 <- sys1.spawn(InteractionHub(ledger = Some(ledger1)), "hub-1")
        _ <- hub1 ! InteractionHubCommand.Request(req)
        _ <- IO.sleep(150.millis)
        _ <- sys1.stopAll

        // ── 第 2 代进程（首次重启）：db 闭单后仍保留完整 payload 重装进 hub2 ──
        sys2 <- IO(nebflow.actor.ActorSystem("ask-restart-2"))
        ledger2 = new PendingAskLedger(ledgerPath, db = Some(db))
        hub2 <- sys2.spawn(InteractionHub(ledger = Some(ledger2)), "hub-2")
        receipts2 <- Ref.of[IO, List[(String, UiMessage)]](Nil)
        report2 <- ledger2.bootReconcile(
          broadcast = _ => IO.unit,
          appendReceipt = (sid, m) => receipts2.update(_ :+ (sid -> m)),
          requesterGone = _ => IO.pure(None)
        )
        _ <- IO.sleep(150.millis)
        frames2 <- hub2.?[List[Json]](r => InteractionHubCommand.ListAllPendingAsks(r))
        slots2 <- hub2.?[Option[List[SecretSlotSpec]]](r => InteractionHubCommand.SecretSlotsOf("asknb-multi-1", r))
        rc2 <- receipts2.get
        _ <- sys2.stopAll
        _ = assertEquals(rc2, Nil, "存活会话重挂不得往会话历史追加系统回执（避免破坏 findLastRealMessage）")
        _ = assertEquals(report2.dbAskRehung, 1)
        _ = assertEquals(frames2.size, 1)
        _ = assertEquals(
          frames2.head.hcursor.downField("items").as[List[Json]].map(_.size),
          Right(2),
          "完整 2 道题载荷必须保留（不得降级成单题）"
        )
        _ = assertEquals(slots2.map(_.map(_.idx)), Some(List(1)), "secret 槽位元数据必须完整恢复")

        // ── 第 3 代进程（二次重启）：db 已无 open ask，仍可从台账完整重装 ────
        sys3 <- IO(nebflow.actor.ActorSystem("ask-restart-3"))
        ledger3 = new PendingAskLedger(ledgerPath, db = Some(db))
        hub3 <- sys3.spawn(InteractionHub(ledger = Some(ledger3)), "hub-3")
        _ <- ledger3.bootReconcile(
          broadcast = _ => IO.unit,
          appendReceipt = (_, _) => IO.unit,
          requesterGone = _ => IO.pure(None)
        )
        _ <- IO.sleep(150.millis)
        frames3 <- hub3.?[List[Json]](r => InteractionHubCommand.ListAllPendingAsks(r))
        _ <- sys3.stopAll
        _ = assertEquals(frames3.size, 1)
        _ = assertEquals(frames3.head.hcursor.downField("items").as[List[Json]].map(_.size), Right(2))
      yield ()
    }

  test("post-restart answer awakens root, custom bot, and temp sessions, cleans ledger, and is idempotent"):
    val sessionIds = List("root-main", "bot-custom-1", "temp-9988")
    sessionIds.traverse_ { sid =>
      openDbAt().flatMap { case (_, db) =>
        val ledgerPath = os.temp.dir() / s"pending-asks-$sid.json"
        val payload = Json.obj(
          "type" -> "askUser".asJson,
          "sessionId" -> sid.asJson,
          "agentName" -> sid.asJson,
          "items" -> Json.arr(
            Json.obj(
              "question" -> "是否继续执行？".asJson,
              "options" -> Json.arr(
                Json.obj("label" -> "继续".asJson),
                Json.obj("label" -> "取消".asJson)
              )
            )
          )
        )
        val rid = s"asknb-$sid"
        for
          inbox <- Ref.of[IO, List[(String, AgentCommand)]](Nil)
          wsFrames <- Ref.of[IO, List[Json]](Nil)
          resources = testSharedResources(target =>
            if target == sid then IO.pure(Some(recordingAgentRef(target, inbox))) else IO.pure(None)
          )
          // 第 1 代记录
          ledger1 = new PendingAskLedger(ledgerPath, db = Some(db))
          _ <- ledger1.record(
            PendingAskLedger.Entry(
              requestId = rid,
              kind = "AskUser",
              rootSessionId = sid,
              sourceSession = sid,
              sourceAgent = sid,
              firstQuestion = "是否继续执行？",
              createdAt = System.currentTimeMillis(),
              payload = payload
            )
          )
          // 第 2 代重启恢复
          sys2 <- IO(nebflow.actor.ActorSystem(s"ask-deliver-$sid"))
          ledger2 = new PendingAskLedger(ledgerPath, db = Some(db))
          hub2 <- sys2.spawn(
            InteractionHub(
              ledger = Some(ledger2),
              lateAskDeliverer = Some(LateAskUserReply.deliver(resources))
            ),
            s"hub-deliver-$sid"
          )
          _ <- hub2 ! InteractionHubCommand.RegisterRoot(sid, j => wsFrames.update(_ :+ j))
          _ <- ledger2.bootReconcile(
            broadcast = _ => IO.unit,
            appendReceipt = (_, _) => IO.unit,
            requesterGone = _ => IO.pure(None)
          )
          _ <- IO.sleep(150.millis)
          // 用户提交作答
          _ <- hub2 ! InteractionHubCommand.Answered(
            InteractionAnswered(rid, sid, Json.obj("answers" -> Json.arr("继续".asJson)))
          )
          _ <- IO.sleep(150.millis)
          // 重复提交（幂等检查：不得二次投递，返回 unknown-request-id）
          _ <- hub2 ! InteractionHubCommand.Answered(
            InteractionAnswered(rid, sid, Json.obj("answers" -> Json.arr("继续".asJson)))
          )
          _ <- IO.sleep(100.millis)
          delivered <- inbox.get
          remaining <- ledger2.load()
          frames <- wsFrames.get
          _ <- sys2.stopAll
          _ = assertEquals(delivered.size, 1, s"[$sid] 答案应恰好投递一次")
          _ = delivered.head._2 match
            case cmd: AgentCommand.ImmediateInput =>
              assert(cmd.text.contains("继续"), s"[$sid] 注入文本应包含用户答案")
              assertEquals(cmd.source, Some(AskUserAnswerSource.AnswerSource))
              assertEquals(cmd.fromUser, true)
            case other => fail(s"[$sid] expected ImmediateInput, got $other")
          _ = assertEquals(remaining, Nil, s"[$sid] 作答后应清理持久化台账")
          _ = assert(
            frames.exists(f =>
              f.hcursor.downField("type").as[String].toOption.contains("askUserClosed") &&
                f.hcursor.downField("requestId").as[String].toOption.contains(rid) &&
                f.hcursor.downField("reason").as[String].toOption.contains("answered")
            ),
            s"[$sid] 应广播 askUserClosed(answered)"
          )
          _ = assert(
            frames.exists(f =>
              f.hcursor.downField("type").as[String].toOption.contains("interactionAnswerRejected") &&
                f.hcursor.downField("reason").as[String].toOption.contains("unknown-request-id")
            ),
            s"[$sid] 重复提交应被拒绝为 unknown-request-id"
          )
        yield ()
      }
    }

end AskUserCrossRestartSpec
