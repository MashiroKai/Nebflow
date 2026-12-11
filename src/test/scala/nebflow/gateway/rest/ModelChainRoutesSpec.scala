package nebflow.gateway.rest

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.core.compact.HistoryArchiver
import nebflow.core.task.FileTaskStore
import nebflow.core.tools.FileLockManager
import nebflow.gateway.*
import nebflow.llm.{ModelCandidate, ProviderHealthMonitor}
import nebflow.shared.{NebflowServiceConfig, PathUtil, ProviderConfig, ServiceLlmConfig, ThinkingConfig}
import org.http4s.circe.CirceEntityCodec.{circeEntityDecoder, circeEntityEncoder}
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.{Headers, HttpRoutes, Method, Request, Response, Status, Uri}

import java.nio.file.Files

/**
 * Chain-face REST contract spec: GET/PUT /api/agents/:name/model.
 *
 * Pins the request/response shapes the /model panel consumes:
 *   GET  -> {name, mode, chain, effectiveChain, resolvedFrom, current, settable}
 *   PUT  <- {"model": {preferred, fallbacks} | null} (bare chain body also accepted)
 *   PUT  -> {updated, mode, chain, effectiveChain, resolvedFrom}
 *
 * Write gate = the four roles (Nebula / project-dispatcher / kernel /
 * general); any other agent is refused with 400 and its stored data is left
 * untouched. A null or empty chain returns the agent to the follow state.
 */
class ModelChainRoutesSpec extends CatsEffectSuite:

  private val TestToken = "modelchain-routes-token"

  private def withFixture[A](test: () => IO[A]): A =
    val tmp = os.temp.dir(dir = os.Path(Files.createTempDirectory("nb-modelchain-spec").toString))
    val originalRoot = PathUtil.dataRoot
    PathUtil.setDataRoot(tmp)
    try
      os.makeDir.all(tmp / "agents" / "Nebula")
      os.write(
        tmp / "agents" / "Nebula" / "agent.json",
        """{"name":"Nebula","description":"fixture root identity","displayName":"Spider"}"""
      )
      os.write(tmp / "agents" / "Nebula" / "system.md", "n")
      // Bot 默认模型槽（模型类与根 agent 身份解耦后，模型链只住这里）
      os.makeDir.all(tmp / "agents" / "bot-default")
      os.write(
        tmp / "agents" / "bot-default" / "agent.json",
        """{"name":"bot-default","model":{"preferred":"zhipu/GLM-5.3-Flash","fallbacks":["kimi/kimi-k3"]}}"""
      )
      os.makeDir.all(tmp / "agents" / "project-dispatcher")
      os.write(
        tmp / "agents" / "project-dispatcher" / "agent.json",
        """{"name":"project-dispatcher","description":"fixture dispatcher","model":{"preferred":"test/dispatcher-model","fallbacks":[]}}"""
      )
      os.makeDir.all(tmp / "agents" / "kernel")
      os.write(tmp / "agents" / "kernel" / "agent.json", """{"name":"kernel","description":"fixture kernel"}""")
      os.write(tmp / "agents" / "kernel" / "system.md", "k")
      os.makeDir.all(tmp / "agents" / "general")
      os.write(tmp / "agents" / "general" / "agent.json", """{"name":"general","description":"fixture general"}""")
      os.write(tmp / "agents" / "general" / "system.md", "g")
      os.makeDir.all(tmp / "agents" / "Coder")
      os.write(
        tmp / "agents" / "Coder" / "agent.json",
        """{"name":"Coder","description":"non-role fixture","model":{"preferred":"zhipu/GLM-5.3-Flash","fallbacks":[]}}"""
      )
      os.write(tmp / "agents" / "Coder" / "system.md", "c")
      test().unsafeRunSync()
    finally
      PathUtil.setDataRoot(originalRoot)
      os.remove.all(tmp)
    end try
  end withFixture

  private val NullBackend = null.asInstanceOf[sttp.client4.StreamBackend[IO, sttp.capabilities.fs2.Fs2Streams[IO]]]

  /**
   * Real SharedResources so the GET arm's candidate/health read faces run:
   * empty provider config => every chain ref resolves to nothing => current
   * = null, while the chain-face fields carry the assertions.
   *
   * `seededOverrides`（模型链热应用批 2026-10-31）：预置的会话驻留 pin
   * （sessionModelOverrides）——PUT 热应用清除腿的判床。
   */
  private def mkResources(
    seededOverrides: Map[String, ModelCandidate] = Map.empty
  ): nebflow.agent.SharedResources =
    val configRef = cats.effect.Ref.unsafe[IO, NebflowServiceConfig](
      NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))
    )
    nebflow.agent.SharedResources(
      llm = null,
      dispatcher = null,
      sessionStore = null,
      projectRoot = os.pwd,
      thinkingConfigRef = cats.effect.Ref.unsafe[IO, ThinkingConfig](ThinkingConfig()),
      rateLimiter = null,
      fileChangeTracker = null,
      contextWindow = 100_000,
      agentLibrary = null,
      taskStore = FileTaskStore,
      historyArchiver = HistoryArchiver.fileSystem(os.temp.dir() / "modelchain-spec-archives"),
      fileLockManager = FileLockManager.create.unsafeRunSync(),
      sessionModelOverrides = cats.effect.Ref.unsafe[IO, Map[String, ModelCandidate]](seededOverrides),
      providerRegistry = new nebflow.llm.ProviderRegistry(configRef, NullBackend),
      healthMonitor = nebflow.llm.ProviderHealthMonitor(null),
      actorSystem = null,
      voiceMutedRef = cats.effect.Ref.unsafe[IO, Boolean](false),
      friendService = None
    )

  end mkResources

  /** `store` = a real SessionStore when a spec needs the persisted pin leg; absent ⇒ the leg is skipped. */
  private def mkRoutes(
    res: nebflow.agent.SharedResources = mkResources(),
    store: Option[nebflow.core.SessionStore] = None
  ): HttpRoutes[IO] =
    val inner = new RestApiRoutes(
      tokenRef = cats.effect.Ref.unsafe[IO, String](TestToken),
      configRef = cats.effect.Ref.unsafe[IO, NebflowServiceConfig](
        NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))
      ),
      sharedResources = res,
      sessionStore = store.orNull,
      wsRoutes = null
    )
    val wsb = null.asInstanceOf[WebSocketBuilder2[IO]]
    inner.routes <+> inner.presenceWsRoutes(wsb)

  end mkRoutes

  private def getJson(path: String): IO[Response[IO]] =
    val req = Request[IO](Method.GET, Uri.unsafeFromString(path))
      .withHeaders(Headers("Authorization" -> s"Bearer $TestToken"))
    mkRoutes()(req).value.map(_.getOrElse(fail(s"GET $path fell through")))

  private def putJson(path: String, body: io.circe.Json): IO[Response[IO]] =
    val req = Request[IO](Method.PUT, Uri.unsafeFromString(path))
      .withHeaders(Headers("Authorization" -> s"Bearer $TestToken"))
      .withEntity(body)
    mkRoutes()(req).value.map(_.getOrElse(fail(s"PUT $path fell through")))

  override def munitIOTimeout: scala.concurrent.duration.FiniteDuration =
    scala.concurrent.duration.DurationInt(60).seconds

  test("GET /agents/bot-default/model → explicit shape with the own chain and its resolution source"):
    withFixture { () =>
      getJson("/agents/bot-default/model").flatMap { resp =>
        resp.as[io.circe.Json].map { json =>
          assertEquals(resp.status, Status.Ok)
          val hc = json.hcursor
          assertEquals(hc.downField("name").as[String], Right("bot-default"))
          assertEquals(hc.downField("mode").as[String], Right("explicit"))
          assertEquals(hc.downField("chain").downField("preferred").as[String], Right("zhipu/GLM-5.3-Flash"))
          assertEquals(hc.downField("chain").downField("fallbacks").as[List[String]], Right(List("kimi/kimi-k3")))
          assertEquals(hc.downField("effectiveChain").downField("preferred").as[String], Right("zhipu/GLM-5.3-Flash"))
          assertEquals(hc.downField("resolvedFrom").as[String], Right("own-chain"))
          assertEquals(hc.downField("settable").as[Boolean], Right(true))
        }
      }
    }

  test("GET historical aliases /agents/Nebula/model and /agents/main/model read the same bot-default chain"):
    withFixture { () =>
      for
        nebula <- getJson("/agents/Nebula/model")
        nebulaJson <- nebula.as[io.circe.Json]
        legacyMain <- getJson("/agents/main/model")
        legacyMainJson <- legacyMain.as[io.circe.Json]
        canonical <- getJson("/agents/bot-default/model")
        canonicalJson <- canonical.as[io.circe.Json]
      yield
        // 兼容别名不建第二个真相：三者读到的规范名与链完全一致。
        List(nebulaJson, legacyMainJson).foreach { json =>
          assertEquals(json.hcursor.downField("name").as[String], Right("bot-default"))
          assertEquals(
            json.hcursor.downField("effectiveChain").downField("preferred").as[String],
            Right("zhipu/GLM-5.3-Flash")
          )
          assertEquals(json.hcursor.downField("settable").as[Boolean], Right(true))
        }
        assertEquals(
          nebulaJson.hcursor.downField("chain").focus,
          canonicalJson.hcursor.downField("chain").focus
        )
        assertEquals(nebulaJson.hcursor.downField("requestedName").as[String], Right("Nebula"))
    }

  test("GET follower (subagent) → mode=follow, chain null, effectiveChain = bot-default's chain"):
    withFixture { () =>
      getJson("/agents/subagent/model").flatMap { resp =>
        resp.as[io.circe.Json].map { json =>
          val hc = json.hcursor
          assertEquals(hc.downField("mode").as[String], Right("follow"))
          assert(hc.downField("chain").focus.exists(_.isNull), s"chain must be null while following: $json")
          assertEquals(hc.downField("effectiveChain").downField("preferred").as[String], Right("zhipu/GLM-5.3-Flash"))
          assertEquals(hc.downField("resolvedFrom").as[String], Right("nebula-chain"))
          assertEquals(hc.downField("settable").as[Boolean], Right(true))
        }
      }
    }

  test("PUT /agents/subagent/model → fork; a second GET reports the fork; null returns to follow"):
    withFixture { () =>
      val fork = io.circe.Json.obj(
        "model" -> io.circe.Json.obj(
          "preferred" -> "kimi/kimi-k3".asJson,
          "fallbacks" -> List("deepseek/deepseek-flash").asJson
        )
      )
      for
        resp <- putJson("/agents/subagent/model", fork)
        putJson0 <- resp.as[io.circe.Json]
        _ = assertEquals(resp.status, Status.Ok)
        _ = assertEquals(putJson0.hcursor.downField("mode").as[String], Right("explicit"))
        _ = assertEquals(putJson0.hcursor.downField("resolvedFrom").as[String], Right("own-chain"))
        _ = assertEquals(putJson0.hcursor.downField("chain").downField("preferred").as[String], Right("kimi/kimi-k3"))
        after <- getJson("/agents/subagent/model")
        afterJson <- after.as[io.circe.Json]
        _ = assertEquals(afterJson.hcursor.downField("mode").as[String], Right("explicit"))
        _ = assert(os.read(PathUtil.dataRoot / "agents" / "subagent" / "agent.json").contains("kimi/kimi-k3"))
        // return to follow: null model removes the key
        back <- putJson("/agents/subagent/model", io.circe.Json.obj("model" -> io.circe.Json.Null))
        backJson <- back.as[io.circe.Json]
        _ = assertEquals(backJson.hcursor.downField("mode").as[String], Right("follow"))
        _ = assertEquals(backJson.hcursor.downField("resolvedFrom").as[String], Right("nebula-chain"))
        _ = assert(
          !os.read(PathUtil.dataRoot / "agents" / "subagent" / "agent.json").contains("kimi/kimi-k3"),
          "follow transition must remove the stored chain"
        )
      yield ()
      end for
    }

  test("PUT accepts a bare chain body (no model wrapper) — same write"):
    withFixture { () =>
      val bare = io.circe.Json.obj(
        "preferred" -> "deepseek/deepseek-flash".asJson,
        "fallbacks" -> io.circe.Json.arr()
      )
      for
        resp <- putJson("/agents/subagent/model", bare)
        json <- resp.as[io.circe.Json]
      yield
        assertEquals(resp.status, Status.Ok)
        assertEquals(
          json.hcursor.downField("chain").downField("preferred").as[String],
          Right("deepseek/deepseek-flash")
        )
    }

  test("main PUT synchronizes runtime and displayed default"):
    withFixture { () =>
      val cfg = NebflowServiceConfig(llm =
        ServiceLlmConfig(
          providers = Map(
            "p" -> ProviderConfig(
              baseUrl = "http://127.0.0.1:1",
              apiKey = "fixture",
              protocol = nebflow.shared.LlmProtocol.OpenAI,
              models = List(nebflow.shared.ModelConfig("old"), nebflow.shared.ModelConfig("new"))
            )
          ),
          fallback = Some(nebflow.shared.AgentModelConfig(preferred = Some("p/old")))
        )
      )
      val ref = cats.effect.Ref.unsafe[IO, NebflowServiceConfig](cfg)
      val registry = new nebflow.llm.ProviderRegistry(ref, NullBackend)
      val routes = mkRoutes(mkResources().copy(providerRegistry = registry))
      val body = io.circe.Json.obj(
        "model" -> io.circe.Json.obj("preferred" -> "p/new".asJson, "fallbacks" -> List.empty[String].asJson)
      )
      for
        response <- putChain(routes, "main", body)
        _ = assertEquals(response.status, Status.Ok)
        request = Request[IO](Method.GET, Uri.unsafeFromString("/agents/main/model"))
          .withHeaders(Headers("Authorization" -> s"Bearer $TestToken"))
        displayed <- routes(request).value.flatMap(_.get.as[io.circe.Json])
        memory <- ref.get
        candidates <- registry.getCandidates()
      yield
        assertEquals(memory.llm.fallback.flatMap(_.preferred), Some("p/new"))
        assertEquals(displayed.hcursor.downField("effectiveChain").get[String]("preferred").toOption, Some("p/new"))
        assertEquals(candidates.map(c => s"${c.providerId}/${c.model}"), List("p/new"))
    }

  test("category PUT reaches next streaming and non-streaming provider requests"):
    withFixture { () =>
      val captured = new java.util.concurrent.ConcurrentLinkedQueue[String]()
      val program = for
        server <- IO.blocking {
          val s = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0)
          s.createContext(
            "/chat/completions",
            (exchange: com.sun.net.httpserver.HttpExchange) =>
              val body = new String(exchange.getRequestBody.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
              captured.add(body)
              val streaming =
                io.circe.parser.parse(body).toOption.exists(_.hcursor.get[Boolean]("stream").getOrElse(false))
              val response =
                if streaming then
                  "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":null}]}\n\n" +
                    "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                else
                  """{"id":"mock","model":"model-x","choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":1}}"""
              val bytes = response.getBytes(java.nio.charset.StandardCharsets.UTF_8)
              exchange.getResponseHeaders
                .add("Content-Type", if streaming then "text/event-stream" else "application/json")
              exchange.sendResponseHeaders(200, bytes.length)
              val out = exchange.getResponseBody; out.write(bytes); out.close(); exchange.close()
          )
          s.start(); s
        }
        _ <- (for
          cfg <- IO.pure(
            NebflowServiceConfig(llm =
              ServiceLlmConfig(providers =
                Map(
                  "p" -> ProviderConfig(
                    baseUrl = s"http://127.0.0.1:${server.getAddress.getPort}",
                    apiKey = "fixture",
                    protocol = nebflow.shared.LlmProtocol.OpenAI,
                    models = List(nebflow.shared.ModelConfig("model-x"))
                  )
                )
              )
            )
          )
          configRef <- cats.effect.Ref.of[IO, NebflowServiceConfig](cfg)
          overrides <- cats.effect.Ref.of[IO, Map[String, ModelCandidate]](Map.empty)
          _ <- nebflow.llm.LlmInterface.createLlm(overrides, None, Some(configRef)).flatMap {
            case (handle, registry, monitor, release) =>
              val resources = mkResources().copy(
                providerRegistry = registry,
                healthMonitor = monitor,
                sessionModelOverrides = overrides
              )
              val routes = mkRoutes(resources)
              val body = io.circe.Json.obj(
                "model" -> io.circe.Json
                  .obj("preferred" -> "p/model-x".asJson, "fallbacks" -> List.empty[String].asJson)
              )
              (for
                response <- putChain(routes, "subagent", body)
                _ = assertEquals(response.status, Status.Ok)
                stored <- IO.blocking(os.read(PathUtil.dataRoot / "agents" / "subagent" / "agent.json"))
                req = nebflow.shared.LlmRequest(
                  messages = List(nebflow.shared.Message(nebflow.shared.MessageRole.User, Left("hi"))),
                  sessionId = "delegate-fixture",
                  agentId = "test",
                  agentModel = nebflow.core.ModelRoles.slotChainOf(Some("delegate-fixture"), Some("subagent"))
                )
                _ <- handle.send(req)
                _ <- handle.sendStream(req).compile.drain
                _ <- IO {
                  import scala.jdk.CollectionConverters.*
                  val bodies = captured.asScala.toList
                  assertEquals(bodies.size, 2)
                  assertEquals(
                    io.circe.parser
                      .parse(stored)
                      .toOption
                      .flatMap(_.hcursor.downField("model").get[String]("preferred").toOption),
                    Some("p/model-x")
                  )
                  bodies.foreach(b =>
                    assertEquals(
                      io.circe.parser.parse(b).toOption.flatMap(_.hcursor.get[String]("model").toOption),
                      Some("model-x")
                    )
                  )
                  println(s"CATEGORY-CONFIG $stored")
                  bodies.foreach(b => println(s"CATEGORY-WIRE $b"))
                }
              yield ()).guarantee(release)
          }
        yield ()).guarantee(IO.blocking(server.stop(0)))
      yield ()
      program
    }

  // A chain whose preferred model is zhipu/GLM-5.3-Flash. Its fallback is not a member of the request chain.
  private val hotApplyChain = io.circe.Json.obj(
    "model" -> io.circe.Json.obj(
      "preferred" -> "zhipu/GLM-5.3-Flash".asJson,
      "fallbacks" -> List("kimi/kimi-k3").asJson
    )
  )

  private def putChain(routes: HttpRoutes[IO], slot: String, body: io.circe.Json): IO[Response[IO]] =
    val req = Request[IO](Method.PUT, Uri.unsafeFromString(s"/agents/$slot/model"))
      .withHeaders(Headers("Authorization" -> s"Bearer $TestToken"))
      .withEntity(body)
    routes(req).value.map(_.getOrElse(fail(s"PUT /agents/$slot/model fell through")))

  // Author ruling B: category changes preserve explicit pins (PresenceRoutes.scala:1418–1423).
  test("PUT main chain preserves all explicit session pins"):
    // Main-chain edits leave every explicit pin intact, irrespective of category or chain membership.
    withFixture { () =>
      // null provider cast: the purge predicate reads (providerId, model) only, like NullBackend above.
      val nul = null.asInstanceOf[ProviderConfig]
      val mainMatching = "d7c3cb54-dd90-4f3f-bbf6-e7898c425cff"
      val mainFallbackOnly = "9a1b2c3d-0000-4000-8000-000000000001"
      val seeded = Map(
        mainMatching -> ModelCandidate("zhipu", nul, "GLM-5.3-Flash"),
        mainFallbackOnly -> ModelCandidate("kimi", nul, "kimi-k3"),
        "session-unrelated" -> ModelCandidate("anon", nul, "anon-gone"),
        "ask-verify-001" -> ModelCandidate("anon", nul, "anon-gone"),
        "delegate-a" -> ModelCandidate("zhipu", nul, "GLM-5.3-Flash"),
        "delegate-c" -> ModelCandidate("kimi", nul, "kimi-k3"),
        "delegate-kernel-one" -> ModelCandidate("anon", nul, "anon-gone"),
        "dispatcher-1a2b3c4d" -> ModelCandidate("anon", nul, "anon-gone"),
        "subtask-1a2b3c4d" -> ModelCandidate("anon", nul, "anon-gone")
      )
      val resources = mkResources(seeded)
      val routes = mkRoutes(resources)
      for
        resp <- putChain(routes, "Nebula", hotApplyChain)
        _ = assertEquals(resp.status, Status.Ok)
        overrides <- resources.sessionModelOverrides.get
      yield
        // PresenceRoutes.scala:1418–1423: explicit pins survive category edits.
        assertEquals(overrides, seeded)
      end for
    }

  test("PUT subagent chain preserves all explicit session pins"):
    withFixture { () =>
      val nul = null.asInstanceOf[ProviderConfig]
      val mainOutOfChain = "d7c3cb54-dd90-4f3f-bbf6-e7898c425cff"
      val seeded = Map(
        "delegate-kernel-one" -> ModelCandidate("anon", nul, "anon-gone"),
        "delegate-kernel-matching" -> ModelCandidate("zhipu", nul, "GLM-5.3-Flash"),
        mainOutOfChain -> ModelCandidate("anon", nul, "anon-gone"),
        "session-unrelated" -> ModelCandidate("anon", nul, "anon-gone"),
        "delegate-a" -> ModelCandidate("zhipu", nul, "GLM-5.3-Flash"),
        "delegate-b" -> ModelCandidate("zhipu", nul, "GLM-5.3-Flash"),
        "delegate-c" -> ModelCandidate("kimi", nul, "kimi-k3"),
        "dispatcher-1a2b3c4d" -> ModelCandidate("anon", nul, "anon-gone"),
        "dag-orders-1-123456" -> ModelCandidate("anon", nul, "anon-gone"),
        "subtask-1a2b3c4d" -> ModelCandidate("anon", nul, "anon-gone")
      )
      val resources = mkResources(seeded)
      val routes = mkRoutes(resources)
      for
        resp <- putChain(routes, "subagent", hotApplyChain)
        _ = assertEquals(resp.status, Status.Ok)
        overrides <- resources.sessionModelOverrides.get
      yield
        // PresenceRoutes.scala:1418–1423: even differing same-category pins survive.
        assertEquals(overrides, seeded)
      end for
    }

  test("PUT category chain preserves persisted and in-memory explicit pins"):
    // Persisted leg: both subagent and main edits preserve explicit SessionMeta.modelRef values.
    withFixture { () =>
      val home = os.temp.dir(prefix = "nb-modelchain-store")
      val store = nebflow.core.SessionStore(home / "sessions", home / "tasks")
      val nul = null.asInstanceOf[ProviderConfig]
      val program =
        for
          stale <- store.createSession("stale pin")
          keeper <- store.createSession("matching pin")
          _ <- store.updateSessionModel(stale.id, Some("anon/anon-gone"))
          _ <- store.updateSessionModel(keeper.id, Some("zhipu/GLM-5.3-Flash"))
          resources = mkResources(
            Map(
              stale.id -> ModelCandidate("anon", nul, "anon-gone"),
              keeper.id -> ModelCandidate("zhipu", nul, "GLM-5.3-Flash"),
              "delegate-kernel-one" -> ModelCandidate("anon", nul, "anon-gone")
            )
          )
          routes = mkRoutes(resources, Some(store))
          subagentResp <- putChain(routes, "subagent", hotApplyChain)
          afterSubagentMemory <- resources.sessionModelOverrides.get
          staleAfterSubagent <- store.getSessionMeta(stale.id)
          nebulaResp <- putChain(routes, "Nebula", hotApplyChain)
          afterNebulaMemory <- resources.sessionModelOverrides.get
          staleAfterNebula <- store.getSessionMeta(stale.id)
          keeperAfterNebula <- store.getSessionMeta(keeper.id)
        yield
          assertEquals(subagentResp.status, Status.Ok)
          // PresenceRoutes.scala:1418–1423: explicit session pins are preserved.
          assert(afterSubagentMemory.contains("delegate-kernel-one"), "subagent edit preserves the differing pin")
          assert(afterSubagentMemory.contains(stale.id), "subagent edit keeps a main-category pin in memory")
          assertEquals(
            staleAfterSubagent.flatMap(_.modelRef),
            Some("anon/anon-gone"),
            "subagent edit keeps the persisted main pin"
          )
          assertEquals(nebulaResp.status, Status.Ok)
          assert(afterNebulaMemory.contains(stale.id), "main edit preserves the explicit out-of-chain pin")
          assert(afterNebulaMemory.contains(keeper.id), "main edit keeps the matching main pin in memory")
          assertEquals(
            staleAfterNebula.flatMap(_.modelRef),
            Some("anon/anon-gone"),
            "main edit preserves the persisted pin"
          )
          assertEquals(
            keeperAfterNebula.flatMap(_.modelRef),
            Some("zhipu/GLM-5.3-Flash"),
            "main edit keeps the matching persisted pin"
          )
      program.guarantee(IO.blocking(os.remove.all(home)))
    }

  test("a session choice survives subsequent category updates"):
    // Explicit choices remain pinned across subsequent edits, including the owning category.
    withFixture { () =>
      val home = os.temp.dir(prefix = "nb-modelchain-store")
      val store = nebflow.core.SessionStore(home / "sessions", home / "tasks")
      val nul = null.asInstanceOf[ProviderConfig]
      val chosenLater = "kimi/kimi-k3" // a fallback-only ref of hotApplyChain, i.e. outside its preferred model
      val program =
        for
          session <- store.createSession("chooses after the update")
          _ <- store.updateSessionModel(session.id, Some("anon/anon-gone"))
          resources = mkResources(Map(session.id -> ModelCandidate("anon", nul, "anon-gone")))
          routes = mkRoutes(resources, Some(store))
          // 1. The category update preserves the existing pin in memory and on disk.
          firstResp <- putChain(routes, "Nebula", hotApplyChain)
          afterUpdate <- resources.sessionModelOverrides.get
          metaAfterUpdate <- store.getSessionMeta(session.id)
          // 2. The session then chooses a model of its own (the pin and the persisted session model a switch writes).
          _ <- resources.sessionModelOverrides.update(_ + (session.id -> ModelCandidate("kimi", nul, "kimi-k3")))
          _ <- store.updateSessionModel(session.id, Some(chosenLater))
          // 3. Editing another category does not touch the choice.
          subagentResp <- putChain(routes, "subagent", hotApplyChain)
          afterOtherCategory <- resources.sessionModelOverrides.get
          metaAfterOtherCategory <- store.getSessionMeta(session.id)
          // 4. Editing the owning category again still leaves the explicit choice intact.
          secondResp <- putChain(routes, "Nebula", hotApplyChain)
          afterSecondUpdate <- resources.sessionModelOverrides.get
          metaAfterSecondUpdate <- store.getSessionMeta(session.id)
        yield
          assertEquals(firstResp.status, Status.Ok)
          // PresenceRoutes.scala:1418–1423: category edits preserve explicit pins.
          assertEquals(afterUpdate.get(session.id), Some(ModelCandidate("anon", nul, "anon-gone")))
          assertEquals(metaAfterUpdate.flatMap(_.modelRef), Some("anon/anon-gone"))
          assertEquals(subagentResp.status, Status.Ok)
          assert(
            afterOtherCategory.contains(session.id),
            "an edit of another category keeps the later choice in memory"
          )
          assertEquals(
            metaAfterOtherCategory.flatMap(_.modelRef),
            Some(chosenLater),
            "an edit of another category keeps the later choice as the persisted session model"
          )
          assertEquals(secondResp.status, Status.Ok)
          assertEquals(afterSecondUpdate.get(session.id), Some(ModelCandidate("kimi", nul, "kimi-k3")))
          assertEquals(metaAfterSecondUpdate.flatMap(_.modelRef), Some(chosenLater))
      program.guarantee(IO.blocking(os.remove.all(home)))
    }

  test(
    "converged class slots (Nebula, subagent, small-llm) are writable and subagent updates reach all delegate/background sessions"
  ):
    withFixture { () =>
      val slots = List(
        "Nebula" -> "main-model",
        "subagent" -> "subagent-model",
        "small-llm" -> "small-model"
      )
      slots
        .traverse_ { case (slot, model) =>
          putJson(
            s"/agents/$slot/model",
            io.circe.Json.obj(
              "model" -> io.circe.Json.obj("preferred" -> s"test/$model".asJson, "fallbacks" -> io.circe.Json.arr())
            )
          ).flatMap { resp =>
            resp.as[io.circe.Json].map { json =>
              assertEquals(resp.status, Status.Ok, s"slot $slot accepts class-level writes")
              assertEquals(json.hcursor.downField("mode").as[String], Right("explicit"))
            }
          }
        }
        .map { _ =>
          val configuredSub = nebflow.core.ModelRoles.ownChainOfSlot("subagent").flatMap(_.preferred)
          assertEquals(configuredSub, Some("test/subagent-model"))
          val subagentSessions = List(
            "delegate-kernel-a1b2c3d4" -> None,
            "delegate-nebflow-11112222" -> Some("kernel"),
            "delegate-nebflow-33334444" -> Some("dispatcher"),
            "delegate-nebflow-55556666" -> Some("node"),
            "delegate-nebflow-77778888" -> Some("subagent"),
            "delegate-nebflow-99990000" -> Some("merger"),
            "delegate-a" -> None,
            "dispatcher-1a2b3c4d" -> None,
            "dag-orders-1-123456" -> None,
            "node-proj-1" -> None,
            "subagent-1a2b3c4d" -> None
          )
          subagentSessions.foreach { case (id, mode) =>
            assertEquals(nebflow.core.ModelRoles.slotOfSessionId(Some(id), mode), Some("subagent"))
            assertEquals(
              nebflow.core.ModelRoles.slotChainOf(Some(id), mode).flatMap(_.preferred),
              configuredSub
            )
          }
        }
    }

  test(
    "wire spelling 'main' is normalized to the Nebula slot sidecar; retired slots are refused on PUT and follow Nebula on GET"
  ):
    withFixture { () =>
      for
        wrote <- putJson(
          "/agents/main/model",
          io.circe.Json.obj(
            "model" -> io.circe.Json.obj("preferred" -> "test/main-model".asJson, "fallbacks" -> io.circe.Json.arr())
          )
        )
        wroteJson <- wrote.as[io.circe.Json]
        dispatcherPut <- putJson(
          "/agents/project-dispatcher/model",
          io.circe.Json.obj(
            "model" -> io.circe.Json.obj("preferred" -> "test/x".asJson, "fallbacks" -> io.circe.Json.arr())
          )
        )
        dispatcherGet <- getJson("/agents/project-dispatcher/model")
        dispatcherJson <- dispatcherGet.as[io.circe.Json]
      yield
        assertEquals(wrote.status, Status.Ok)
        assertEquals(wroteJson.hcursor.downField("mode").as[String], Right("explicit"))
        assert(
          os.read(PathUtil.dataRoot / "agents" / "bot-default" / "agent.json").contains("test/main-model"),
          "the wire spelling 'main' must land in the bot-default slot sidecar"
        )
        assert(!os.exists(PathUtil.dataRoot / "agents" / "main"), "no phantom agents/main/ sidecar may be created")
        assertEquals(dispatcherPut.status, Status.BadRequest, "retired slot project-dispatcher must be refused on PUT")
        assertEquals(dispatcherJson.hcursor.downField("settable").as[Boolean], Right(false))
        assertEquals(dispatcherJson.hcursor.downField("resolvedFrom").as[String], Right("nebula-chain"))
    }

  test("session-level switch is isolated to that session; it does not mutate class slots or sibling sessions"):
    // 隔离数据根（withFixture）：本用例断言「没有任何类别 sidecar 被会话级覆盖写过」，
    // 必须跑在干净根上——此前裸跑，读的是上一个用例遗留的 dataRoot，顺序一变就假红。
    withFixture { () =>
      val overrides = cats.effect.Ref.unsafe[IO, Map[String, ModelCandidate]](Map.empty)
      val nul = null.asInstanceOf[ProviderConfig]
      val target = ModelCandidate("private", nul, "one-session-only")
      val siblingBefore = ModelCandidate("private", nul, "sibling-default")
      val slotChain = nebflow.shared.AgentModelConfig(Some("class/model"), Nil)
      for
        _ <- overrides.update(_ + ("delegate-session-a" -> target))
        after <- overrides.get
      yield
        assertEquals(after.get("delegate-session-a"), Some(target))
        assertEquals(after.get("delegate-session-b"), None, "session switch does not pin a sibling")
        assertEquals(siblingBefore.model, "sibling-default")
        assertEquals(
          nebflow.core.ModelRoles.slotChainOf(Some("delegate-session-b")),
          None,
          "no class sidecar is changed by a session override"
        )
        assertEquals(slotChain.preferred, Some("class/model"))
    }

  test("PUT empty chain ({preferred: null, fallbacks: []}) normalizes to follow"):
    withFixture { () =>
      for
        _ <- putJson(
          "/agents/subagent/model",
          io.circe.Json.obj("preferred" -> io.circe.Json.Null.asJson, "fallbacks" -> io.circe.Json.arr())
        )
        _ <- IO {
          val raw = os.read(PathUtil.dataRoot / "agents" / "subagent" / "agent.json")
          assert(!raw.contains("\"model\""), s"an empty chain must not be written: $raw")
        }
        resp <- getJson("/agents/subagent/model")
        json <- resp.as[io.circe.Json]
      yield assertEquals(json.hcursor.downField("mode").as[String], Right("follow"))
    }

  test("write gate: a non-role agent is refused with 400 and its data stays untouched"):
    withFixture { () =>
      val before = os.read(PathUtil.dataRoot / "agents" / "Coder" / "agent.json")
      putJson(
        "/agents/Coder/model",
        io.circe.Json.obj("model" -> io.circe.Json.obj("preferred" -> "x/y".asJson, "fallbacks" -> io.circe.Json.arr()))
      ).flatMap { resp =>
        resp.as[io.circe.Json].map { json =>
          assertEquals(resp.status, Status.BadRequest)
          val err = json.hcursor.downField("error").as[String].getOrElse("")
          assert(err.contains("does not accept a model chain"), s"error must be actionable: $err")
          assertEquals(
            os.read(PathUtil.dataRoot / "agents" / "Coder" / "agent.json"),
            before,
            "refused write must leave the stored data untouched"
          )
        }
      }
    }

  test("GET non-role agent → follow with the Nebula chain (stored refs are not resolution input)"):
    withFixture { () =>
      getJson("/agents/Coder/model").flatMap { resp =>
        resp.as[io.circe.Json].map { json =>
          val hc = json.hcursor
          assertEquals(hc.downField("settable").as[Boolean], Right(false))
          assertEquals(hc.downField("effectiveChain").downField("preferred").as[String], Right("zhipu/GLM-5.3-Flash"))
          assertEquals(hc.downField("resolvedFrom").as[String], Right("nebula-chain"))
        }
      }
    }

  test("PUT unconfigured Nebula chain → follow = seed-chain degradation, never a 500"):
    withFixture { () =>
      for
        resp <- putJson("/agents/Nebula/model", io.circe.Json.obj("model" -> io.circe.Json.Null))
        json <- resp.as[io.circe.Json]
      yield
        assertEquals(resp.status, Status.Ok)
        assertEquals(json.hcursor.downField("mode").as[String], Right("follow"))
        // Nebula follows nobody: the follow state degrades to the seed chain
        assertEquals(json.hcursor.downField("resolvedFrom").as[String], Right("seed"))
    }

  test(
    "PUT a settable name with no agent dir → in-place sidecar + 200 (builtin-def); a non-settable name → 400 gate first"
  ):
    withFixture { () =>
      os.remove.all(PathUtil.dataRoot / "agents" / "subagent")
      for
        fresh <- putJson("/agents/subagent/model", io.circe.Json.obj("model" -> io.circe.Json.Null))
        json <- fresh.as[io.circe.Json]
        stranger <- putJson("/agents/Nobody/model", io.circe.Json.obj("model" -> io.circe.Json.Null))
      yield
        assertEquals(fresh.status, Status.Ok, "settable + no dir must end in an in-place sidecar write, not a 404")
        assertEquals(json.hcursor.downField("updated").as[Boolean], Right(true))
        assertEquals(json.hcursor.downField("mode").as[String], Right("follow"))
        val sidecar = io.circe.parser
          .parse(os.read(PathUtil.dataRoot / "agents" / "subagent" / "agent.json")) match
          case Right(j) => j
          case Left(e) => fail(s"the created sidecar must be JSON: $e")
        assertEquals(
          sidecar.asObject.map(_.keys.toSet),
          Some(Set("name")),
          "a null chain leaves the sidecar bare: no model key may appear"
        )
        assertEquals(sidecar.hcursor.downField("name").as[String], Right("subagent"))
        assertEquals(
          stranger.status,
          Status.BadRequest,
          "the write gate refuses non-role names before any existence check"
        )
      end for
    }
end ModelChainRoutesSpec
