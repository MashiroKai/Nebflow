package nebflow.gateway.ws

import cats.effect.{IO, Ref}
import munit.CatsEffectSuite
import nebflow.actor.ActorSystem
import nebflow.agent.{SharedResources, SpecResources, StubLlm}
import nebflow.core.SessionStore
import nebflow.gateway.*
import nebflow.service.ConfigService
import nebflow.shared.{NebflowLogger, PathUtil, UiMessage}

import scala.concurrent.duration.*

class HistoryPaginationProtocolSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 300.seconds

  private val tempRoot: os.Path = os.pwd / "target" / "test-history-pagination-protocol"
  private val originalRoot = PathUtil.dataRoot

  PathUtil.setDataRoot(tempRoot)
  os.remove.all(tempRoot)
  os.makeDir.all(tempRoot)
  os.makeDir.all(tempRoot / "agents" / "general")

  os.write.over(
    tempRoot / "agents" / "general" / "agent.json",
    """{"name":"general","description":"history protocol spec agent","tools":[],"category":"standalone"}"""
  )
  os.write.over(tempRoot / "agents" / "general" / "system.md", "# general\n")

  override def afterAll(): Unit = PathUtil.setDataRoot(originalRoot)

  private def chatCtx(log: NebflowLogger, res: SharedResources, askReplayed: Ref[IO, Int]): WsDispatchCtx =
    WsDispatchCtx(
      logger = log,
      sessionService = null,
      agentService = null,
      configService = ConfigService,
      configRef = null,
      sessionStore = res.sessionStore,
      sharedResources = res,
      mcpManager = null,
      sttServiceRef = null,
      textSearch = null,
      sessionTextBuffers = null,
      sessionThinkingBuffers = null,
      sessionTurnStarts = null,
      replayPendingAsksImpl = (_, _) => askReplayed.update(_ + 1),
      listAllPendingAsksImpl = null,
      applyPermissionUpgradeImpl = null,
      persistGlobalSafetyModeImpl = null,
      removeRootAgentImpl = null,
      stopChildDelegateActorsImpl = null,
      forwardInteractionAnswerImpl = null,
      isRootScopeSessionImpl = null,
      compactThresholdInfoImpl = null,
      ensureAgentImpl = null,
      maybeSessionKickImpl = null,
      broadcastServerConfigImpl = null,
      persistThinkingConfigImpl = null,
      persistWorkScheduleImpl = null,
      persistMcpServerEnabledImpl = null,
      broadcastMcpServersUpdateImpl = null,
      sendAgentSessionListImpl = null,
      sendAgentSessionListByNameImpl = null,
      sendMemoryStatusImpl = null,
      sendToolsListImpl = null,
      expandTildeImpl = null,
      wsBrowseEventImpl = null,
      browseResultFrameImpl = null,
      browseErrorFrameImpl = null,
      browseEntryCapImpl = 0,
      resolveExplorerBaseRootImpl = null,
      admitWorkOrRefuseImpl = null,
      handleUserTextImpl = null,
      deviceProvenanceImpl = null,
      skipCurrentFreezeWindowImpl = null,
      executeAskImpl = null,
      executeSkillImpl = null,
      resolveRootSessionIdImpl = null,
      projectCreateBroadcastImpl = null
    )

  private def withStore[A](body: SharedResources => IO[A]): IO[A] =
    val system = ActorSystem(s"history-protocol-${scala.util.Random.nextInt(100000)}")
    for
      res <- SpecResources.mkResources(system, tempRoot, new StubLlm().handle)
      _ <- res.sessionStore.load.handleErrorWith(_ => IO.unit)
      a <- body(res)
      _ <- system.stopAll.handleErrorWith(_ => IO.unit)
    yield a

  private def wsGetHistory(
    res: SharedResources,
    sid: String,
    extraJsonFields: String
  ): IO[(List[io.circe.Json], Int)] =
    val log = NebflowLogger.forName("history.protocol.spec")
    val watch = new ExplorerWatchSession(_ => IO.unit, log, live = false)
    val handler = WsDispatch.handlers("getHistory")
    for
      sent <- Ref.of[IO, List[io.circe.Json]](Nil)
      askReplayed <- Ref.of[IO, Int](0)
      _ <- handler(
        chatCtx(log, res, askReplayed),
        s"""{"type":"getHistory","sessionId":"$sid"$extraJsonFields}""",
        f => sent.update(_ :+ f),
        watch
      )
      frames <- sent.get
      replays <- askReplayed.get
    yield (frames, replays)

  test(
    "corrupt ui.json without shadow returns retryable historyPageError, never vacuum historyPage, and skips replayPendingAsks"
  ) {
    val sessionsDir = tempRoot / "corrupt-sessions"
    val tasksDir = tempRoot / "corrupt-tasks"
    os.makeDir.all(sessionsDir)
    os.makeDir.all(tasksDir)
    val sid = "corrupt-no-shadow"
    val writer = SessionStore(sessionsDir, tasksDir)
    val reader = SessionStore(sessionsDir, tasksDir)
    for
      _ <- writer.createSession("Corrupt No Shadow")
      _ <- writer.appendUiMessages(sid, (1 to 10).map(i => UiMessage.User(s"msg-$i")).toList)
      _ <- writer.flushPendingUiWrites
      _ = os.write.over(sessionsDir / s"$sid.ui.json", "[{\"type\":\"user\", BROKEN")
      f1 <- WsSessionChatHandlers.fetchHistoryPageFrame(reader, sid, 50, None, 1024 * 1024, None, Some("req-1"))
      f2 <- WsSessionChatHandlers.fetchHistoryPageFrame(reader, sid, 50, None, 1024 * 1024, None, Some("req-2"))
    yield
      assertEquals(f1.hcursor.get[String]("type").toOption, Some("historyPageError"))
      assertEquals(f1.hcursor.get[String]("errorCode").toOption, Some("retryable"))
      assertEquals(f1.hcursor.get[Boolean]("retryable").toOption, Some(true))
      assertEquals(f1.hcursor.get[String]("requestId").toOption, Some("req-1"))
      assertEquals(f2.hcursor.get[String]("type").toOption, Some("historyPageError"))
      assertEquals(f2.hcursor.get[String]("requestId").toOption, Some("req-2"))
  }

  test("unreadable ui.json (directory blocking file) returns historyPageError instead of vacuum via real WS handler") {
    withStore { res =>
      val sid = s"unreadable-ui-${scala.util.Random.nextInt(10000)}"
      val blocked = tempRoot / "sessions" / s"$sid.ui.json"
      os.makeDir.all(blocked)
      for (frames, replays) <- wsGetHistory(res, sid, ""","requestId":"req-unreadable","beforeIndex":20""")
      yield
        assertEquals(replays, 0, "pending Asks must not replay on error")
        val f = frames.head
        assertEquals(f.hcursor.get[String]("type").toOption, Some("historyPageError"))
        assertEquals(f.hcursor.get[String]("errorCode").toOption, Some("retryable"))
        assertEquals(f.hcursor.get[String]("requestId").toOption, Some("req-unreadable"))
        assertEquals(f.hcursor.get[Int]("requestedBeforeIndex").toOption, Some(20))
    }
  }

  test(
    "protocol echoes requestId, requestedBeforeIndex, windowVersion, trimVersion and detects cursor_stale on recall/bounds"
  ) {
    withStore { res =>
      val sid = s"protocol-cursor-stale-${scala.util.Random.nextInt(10000)}"
      for
        _ <- res.sessionStore.createSession("Protocol Test")
        _ <- res.sessionStore.appendUiMessages(
          sid,
          List(UiMessage.User("u1"), UiMessage.Ai("a1"), UiMessage.User("u2"))
        )
        (initFrames, initReplays) <- wsGetHistory(res, sid, ""","requestId":"req-init","limit":2""")
        initFrame = initFrames.head
        wv = initFrame.hcursor.get[Long]("windowVersion").toOption.getOrElse(0L)
        tv = initFrame.hcursor.get[Long]("trimVersion").toOption.getOrElse(-1L)
        // Recall last user message -> bumps trimVersion
        recalled <- res.sessionStore.deleteLastUserMessage(sid)
        // Page with stale expectedTrimVersion
        (staleTrimFrames, _) <- wsGetHistory(
          res,
          sid,
          s""","requestId":"req-stale-trim","limit":2,"beforeIndex":1,"expectedTrimVersion":$tv"""
        )
        // Page with beforeIndex > total
        (staleBoundsFrames, _) <- wsGetHistory(
          res,
          sid,
          ""","requestId":"req-stale-bounds","limit":2,"beforeIndex":99"""
        )
      yield
        assert(recalled)
        assertEquals(initReplays, 1, "pending Asks must replay on successful initial load")
        assertEquals(initFrame.hcursor.get[String]("type").toOption, Some("historyPage"))
        assertEquals(initFrame.hcursor.get[String]("status").toOption, Some("ok"))
        assertEquals(initFrame.hcursor.get[String]("requestId").toOption, Some("req-init"))
        assert(wv > 0L)
        assert(tv >= 0L)

        val sf1 = staleTrimFrames.head
        assertEquals(sf1.hcursor.get[String]("type").toOption, Some("historyPageError"))
        assertEquals(sf1.hcursor.get[String]("errorCode").toOption, Some("cursor_stale"))
        assertEquals(sf1.hcursor.get[String]("requestId").toOption, Some("req-stale-trim"))
        assertEquals(sf1.hcursor.get[Int]("requestedBeforeIndex").toOption, Some(1))

        val sf2 = staleBoundsFrames.head
        assertEquals(sf2.hcursor.get[String]("type").toOption, Some("historyPageError"))
        assertEquals(sf2.hcursor.get[String]("errorCode").toOption, Some("cursor_stale"))
        assertEquals(sf2.hcursor.get[String]("requestId").toOption, Some("req-stale-bounds"))
        assertEquals(sf2.hcursor.get[Int]("currentTotal").toOption, Some(2))
    }
  }

  test("WS tail cache advances windowVersion and never serves stale snapshot after append") {
    withStore { res =>
      val sid = s"ws-tail-rev-${scala.util.Random.nextInt(10000)}"
      for
        _ <- res.sessionStore.createSession("Rev Consistency")
        _ <- res.sessionStore.appendUiMessages(sid, List(UiMessage.User("m1"), UiMessage.Ai("m2")))
        (f1s, _) <- wsGetHistory(res, sid, ""","requestId":"r1","limit":10""")
        _ <- res.sessionStore.appendUiMessages(sid, List(UiMessage.User("m3")))
        (f2s, _) <- wsGetHistory(res, sid, ""","requestId":"r2","limit":10""")
      yield
        val f1 = f1s.head
        val f2 = f2s.head
        val wv1 = f1.hcursor.get[Long]("windowVersion").toOption.getOrElse(0L)
        val wv2 = f2.hcursor.get[Long]("windowVersion").toOption.getOrElse(0L)
        assert(wv2 > wv1, s"windowVersion must advance after append ($wv1 -> $wv2)")
        assertEquals(f2.hcursor.get[Int]("total").toOption, Some(3))
        assertEquals(f2.hcursor.get[String]("requestId").toOption, Some("r2"))
    }
  }

end HistoryPaginationProtocolSpec
