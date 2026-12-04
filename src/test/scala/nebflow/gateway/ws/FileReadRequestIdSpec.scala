package nebflow.gateway.ws

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.Json
import munit.CatsEffectSuite
import nebflow.gateway.*
import nebflow.shared.NebflowLogger

import java.nio.file.Files

class FileReadRequestIdSpec extends CatsEffectSuite:

  private def ctx(shared: nebflow.agent.SharedResources = null): WsDispatchCtx = WsDispatchCtx(
    logger = NebflowLogger.forName("file.read.request.id.spec"),
    sessionService = null,
    agentService = null,
    configService = nebflow.service.ConfigService,
    configRef = null,
    sessionStore = null,
    sharedResources = shared,
    mcpManager = null,
    sttServiceRef = null,
    textSearch = null,
    sessionTextBuffers = null,
    sessionThinkingBuffers = null,
    sessionTurnStarts = null,
    replayPendingAsksImpl = null,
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

  private def exchange(path: String, id: Option[String], kind: String, root: String): IO[Json] =
    val fields = List(
      "type" -> Json.fromString(kind),
      "path" -> Json.fromString(path),
      "sessionId" -> Json.fromString("test-session"),
      "rootPath" -> Json.fromString(root)
    ) ++
      id.toList.map(v => "requestId" -> Json.fromString(v))
    for
      frames <- Ref.of[IO, List[Json]](Nil)
      _ <- WsDispatch.handlers(kind)(
        ctx(),
        Json.obj(fields*).noSpaces,
        (frame: Json) => frames.update(_ :+ frame),
        null
      )
      result <- frames.get
    yield
      assertEquals(result.size, 1)
      result.head

  test("remote read failure frame preserves the canonical source pointer projection") {
    val context = ctx(
      nebflow.agent.SharedResources(
        llm = null,
        dispatcher = null,
        sessionStore = null,
        projectRoot = os.pwd,
        thinkingConfigRef = Ref.unsafe[IO, nebflow.shared.ThinkingConfig](nebflow.shared.ThinkingConfig()),
        rateLimiter = null,
        fileChangeTracker = null,
        contextWindow = 0,
        agentLibrary = null,
        taskStore = null,
        historyArchiver = null,
        fileLockManager = null,
        sessionModelOverrides = Ref.unsafe[IO, Map[String, nebflow.llm.ModelCandidate]](Map.empty),
        providerRegistry = null,
        healthMonitor = null,
        actorSystem = null,
        voiceMutedRef = Ref.unsafe[IO, Boolean](false)
      )
    )
    for
      frames <- Ref.of[IO, List[Json]](Nil)
      _ <- WsDispatch.handlers("readFile")(
        context,
        Json
          .obj(
            "type" -> Json.fromString("readFile"),
            "path" -> Json.fromString("/shared/missing.md"),
            "device" -> Json.fromString("peer-offline"),
            "sessionId" -> Json.fromString("test-session")
          )
          .noSpaces,
        frame => frames.update(_ :+ frame),
        null
      )
      result <- frames.get
    yield
      assertEquals(result.size, 1)
      val frame = result.head
      assert(frame.hcursor.get[String]("error").toOption.exists(_.nonEmpty))
      assertEquals(frame.hcursor.downField("pointer").downField("device").as[String].toOption, Some("peer-offline"))
      assertEquals(frame.hcursor.downField("pointer").downField("path").as[String].toOption, Some("/shared/missing.md"))
  }

  test("both read kinds echo optional requestId on text, stream and error frames") {
    val dir = Files.createTempDirectory("file-read-id")
    val small = dir.resolve("small.txt")
    val large = dir.resolve("large.txt")
    Files.writeString(small, "hello")
    val file = new java.io.RandomAccessFile(large.toFile, "rw")
    try file.setLength(8L * 1024 * 1024 + 1)
    finally file.close()
    val missing = dir.resolve("missing.txt")
    val cases = List((small.toString, "text"), (large.toString, "stream"), (missing.toString, "error"))
    List("pop.readFile", "readFile")
      .traverse_ { kind =>
        cases.traverse_ { case (path, shape) =>
          for
            withId <- exchange(path, Some(s"id-$shape"), kind, dir.toString)
            withoutId <- exchange(path, None, kind, dir.toString)
          yield
            assertEquals(withId.hcursor.get[String]("requestId").toOption, Some(s"id-$shape"))
            assert(withoutId.hcursor.downField("requestId").focus.isEmpty)
            assertEquals(withId.hcursor.get[String]("type").toOption, Some("fileContent"))
            shape match
              case "text" => assertEquals(withId.hcursor.get[String]("content").toOption, Some("hello"))
              case "stream" =>
                assertEquals(withId.hcursor.downField("stream").get[String]("kind").toOption, Some("text"))
              case _ => assert(withId.hcursor.get[String]("error").toOption.exists(_.nonEmpty))
        }
      }
      .guarantee(IO {
        Files.deleteIfExists(small); Files.deleteIfExists(large); Files.deleteIfExists(dir)
      })
  }
end FileReadRequestIdSpec
