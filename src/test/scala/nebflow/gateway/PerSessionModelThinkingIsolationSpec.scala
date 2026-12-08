package nebflow.gateway

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import io.circe.Json
import io.circe.parser.parse
import munit.CatsEffectSuite
import nebflow.agent.BotIdentityResolver
import nebflow.core.{BotStore, SessionStore}
import nebflow.llm.{LlmInterface, ModelCandidate}
import nebflow.shared.*

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

class PerSessionModelThinkingIsolationSpec extends CatsEffectSuite:

  override val munitIOTimeout = 60.seconds

  private def withTempDataRoot[A](f: os.Path => IO[A]): IO[A] =
    val original = PathUtil.dataRoot
    val tmp = os.temp.dir(prefix = "nb-per-sess-iso-")
    PathUtil.setDataRoot(tmp)
    f(tmp).guarantee(IO(PathUtil.setDataRoot(original)) *> IO(os.remove.all(tmp)))

  private def writeConfig(root: os.Path, port: Int, defaultPreferred: String): Unit =
    val json =
      s"""{
         |  "llm": {
         |    "fallback": { "preferred": "$defaultPreferred" },
         |    "providers": {
         |      "provA": {
         |        "baseUrl": "http://127.0.0.1:$port",
         |        "apiKey": "k-a",
         |        "protocol": "anthropic",
         |        "models": [{"id": "model-a", "maxTokens": 4096, "contextWindow": 32768, "vision": false}]
         |      },
         |      "provB": {
         |        "baseUrl": "http://127.0.0.1:$port",
         |        "apiKey": "k-b",
         |        "protocol": "anthropic",
         |        "models": [{"id": "model-b", "maxTokens": 4096, "contextWindow": 32768, "vision": false}]
         |      },
         |      "provC": {
         |        "baseUrl": "http://127.0.0.1:$port",
         |        "apiKey": "k-c",
         |        "protocol": "anthropic",
         |        "models": [{"id": "model-c", "maxTokens": 4096, "contextWindow": 32768, "vision": false}]
         |      }
         |    }
         |  }
         |}""".stripMargin
    os.write.over(root / Branding.configFileName, json)

  private def startCapturingServer(captured: ConcurrentLinkedQueue[Json]): IO[(HttpServer, Int)] =
    IO.blocking {
      val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool())
      server.createContext(
        "/v1/messages",
        (exchange: HttpExchange) =>
          val raw = new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
          parse(raw).foreach(captured.add)
          val sse =
            Seq(
              "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_mock\",\"usage\":{\"input_tokens\":5,\"output_tokens\":0}}}\n\n",
              "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n",
              "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\n",
              "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n",
              "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":1}}\n\n",
              "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n",
              "data: [DONE]\n\n"
            ).mkString.getBytes(StandardCharsets.UTF_8)
          exchange.getResponseHeaders.add("Content-Type", "text/event-stream")
          exchange.sendResponseHeaders(200, 0)
          val out = exchange.getResponseBody
          out.write(sse)
          out.flush()
          out.close()
          exchange.close()
      )
      server.start()
      (server, server.getAddress.getPort)
    }

  test("Session A and B isolate model and thinking overrides without mutating global default or bot card") {
    withTempDataRoot { root =>
      val sessionStore = new SessionStore(root / "sessions", root / "tasks")
      val botStore = new BotStore(root / "bots.json")
      val globalThinkingRef = Ref.unsafe[IO, ThinkingConfig](
        ThinkingConfig(enabled = true, budgetTokens = 8192, effort = Some(ThinkingEffort.Medium))
      )
      for
        _ <- sessionStore.load
        _ <- sessionStore.getOrCreateSession("sess-a", "Session A", sessionKind = Some("temp"))
        _ <- sessionStore.getOrCreateSession("sess-b", "Session B", sessionKind = Some("temp"))
        botRes <- botStore.create(name = "Bot One", modelRef = Some("provA/model-a"))
        bot = botRes.toOption.get
        _ <- sessionStore.getOrCreateSession(bot.sessionId, bot.name, sessionKind = Some("bot"))
        _ <- sessionStore.promoteToBotSession(bot.sessionId, bot.id)

        thinkA = ThinkingConfig(enabled = true, budgetTokens = 32768, effort = Some(ThinkingEffort.High))
        thinkB = ThinkingConfig(enabled = false, budgetTokens = 32000, effort = None)

        _ <- sessionStore.updateSessionModel("sess-a", Some("provA/model-a"))
        _ <- sessionStore.updateSessionThinking("sess-a", Some(thinkA))
        _ <- sessionStore.updateSessionModel("sess-b", Some("provB/model-b"))
        _ <- sessionStore.updateSessionThinking("sess-b", Some(thinkB))
        // Session override on bot session does not mutate BotRecord.modelRef
        _ <- sessionStore.updateSessionModel(bot.sessionId, Some("provC/model-c"))

        metaA <- sessionStore.getSessionMeta("sess-a")
        metaB <- sessionStore.getSessionMeta("sess-b")
        metaBot <- sessionStore.getSessionMeta(bot.sessionId)
        botReloaded <- BotIdentityResolver.resolveForSession(Some(bot.sessionId), sessionStore, botStore)
        globalAfter <- globalThinkingRef.get

        _ = assertEquals(metaA.flatMap(_.modelRef), Some("provA/model-a"))
        _ = assertEquals(metaA.flatMap(_.thinking), Some(thinkA))
        _ = assertEquals(metaB.flatMap(_.modelRef), Some("provB/model-b"))
        _ = assertEquals(metaB.flatMap(_.thinking), Some(thinkB))
        _ = assertEquals(metaBot.flatMap(_.modelRef), Some("provC/model-c"))
        _ = assertEquals(botReloaded.flatMap(_.modelRef), Some("provA/model-a"))
        _ = assertEquals(globalAfter.effort, Some(ThinkingEffort.Medium))
      yield ()
    }
  }

  test("Modifying global default does not overwrite modified Session A, while new Session C inherits global default") {
    withTempDataRoot { root =>
      val sessionStore = new SessionStore(root / "sessions", root / "tasks")
      val globalThinkingRef = Ref.unsafe[IO, ThinkingConfig](
        ThinkingConfig(enabled = true, budgetTokens = 8192, effort = Some(ThinkingEffort.Medium))
      )
      val sessionThinkingOverrides = Ref.unsafe[IO, Map[String, ThinkingConfig]](Map.empty)
      val thinkA = ThinkingConfig(enabled = true, budgetTokens = 2048, effort = Some(ThinkingEffort.Low))
      val newGlobal = ThinkingConfig(enabled = true, budgetTokens = 65536, effort = Some(ThinkingEffort.Max))
      for
        _ <- sessionStore.load
        _ <- sessionStore.getOrCreateSession("sess-a", "Session A", sessionKind = Some("temp"))
        _ <- sessionStore.updateSessionModel("sess-a", Some("provB/model-b"))
        _ <- sessionStore.updateSessionThinking("sess-a", Some(thinkA))
        _ <- sessionThinkingOverrides.update(_ + ("sess-a" -> thinkA))

        // Update global default
        _ <- globalThinkingRef.set(newGlobal)

        // Create new Session C without overrides
        _ <- sessionStore.getOrCreateSession("sess-c", "Session C", sessionKind = Some("temp"))
        metaA <- sessionStore.getSessionMeta("sess-a")
        metaC <- sessionStore.getSessionMeta("sess-c")
        thinkingMap <- sessionThinkingOverrides.get
        g <- globalThinkingRef.get

        effectiveA = thinkingMap.get("sess-a").getOrElse(g)
        effectiveC = thinkingMap.get("sess-c").getOrElse(g)
        _ = assertEquals(metaA.flatMap(_.modelRef), Some("provB/model-b"))
        _ = assertEquals(effectiveA, thinkA)
        _ = assertEquals(metaC.flatMap(_.modelRef), None)
        _ = assertEquals(effectiveC, newGlobal)
      yield ()
    }
  }

  test("Reloading SessionStore from disk and hydrating overrides preserves Session A model and thinking") {
    withTempDataRoot { root =>
      val captured = new ConcurrentLinkedQueue[Json]()
      startCapturingServer(captured).flatMap { case (server, port) =>
        val io = for
          _ <- IO(writeConfig(root, port, "provA/model-a"))
          store1 = new SessionStore(root / "sessions", root / "tasks")
          _ <- store1.load
          _ <- store1.getOrCreateSession("sess-a", "Session A", sessionKind = Some("temp"))
          thinkA = ThinkingConfig(enabled = true, budgetTokens = 32768, effort = Some(ThinkingEffort.High))
          _ <- store1.updateSessionModel("sess-a", Some("provB/model-b"))
          _ <- store1.updateSessionThinking("sess-a", Some(thinkA))

          // Simulate restart: new SessionStore loaded from disk + GatewayMain-style hydration
          store2 = new SessionStore(root / "sessions", root / "tasks")
          _ <- store2.load
          sessionModelOverrides <- Ref.of[IO, Map[String, ModelCandidate]](Map.empty)
          sessionThinkingOverrides <- Ref.of[IO, Map[String, ThinkingConfig]](Map.empty)
          llmTuple <- LlmInterface.createLlm(
            sessionModelOverrides,
            sessionThinkingOverrides = sessionThinkingOverrides
          )
          (handle, registry, _, release) = llmTuple
          _ <- {
            for
              allMetas <- store2.listSessions
              thinkingMap = allMetas.flatMap(m => m.thinking.map(m.id -> _)).toMap
              modelMap <- allMetas
                .flatMap(m => m.modelRef.map(_.trim).filter(_.nonEmpty).map(m.id -> _))
                .traverse { case (sid, ref) =>
                  registry.getCandidateForRef(ref).map(_.map(cand => sid -> cand))
                }
                .map(_.flatten.toMap)
              _ <- sessionThinkingOverrides.set(thinkingMap)
              _ <- sessionModelOverrides.set(modelMap)

              // Also add Session B with thinking OFF and provC/model-c, and Session C with no override (follows global)
              _ <- store2.getOrCreateSession("sess-b", "Session B", sessionKind = Some("temp"))
              thinkB = ThinkingConfig(enabled = false, budgetTokens = 32000, effort = None)
              _ <- store2.updateSessionThinking("sess-b", Some(thinkB))
              _ <- sessionThinkingOverrides.update(_ + ("sess-b" -> thinkB))
              candC <- registry.getCandidateForRef("provC/model-c").map(_.get)
              _ <- sessionModelOverrides.update(_ + ("sess-b" -> candC))

              globalMedium = ThinkingConfig(enabled = true, budgetTokens = 8192, effort = Some(ThinkingEffort.Medium))
              reqA = LlmRequest(
                messages = List(Message(MessageRole.User, Left("hello A"))),
                sessionId = "sess-a",
                agentId = "Nebula",
                agentModel = Some(AgentModelConfig(preferred = Some("provA/model-a"))),
                thinking = Some(ThinkingConfig.toLlmJson(thinkA))
              )
              reqB = LlmRequest(
                messages = List(Message(MessageRole.User, Left("hello B"))),
                sessionId = "sess-b",
                agentId = "Nebula",
                agentModel = Some(AgentModelConfig(preferred = Some("provA/model-a"))),
                thinking = Some(ThinkingConfig.toLlmJson(thinkB))
              )
              reqC = LlmRequest(
                messages = List(Message(MessageRole.User, Left("hello C"))),
                sessionId = "sess-c",
                agentId = "Nebula",
                agentModel = Some(AgentModelConfig(preferred = Some("provA/model-a"))),
                thinking = Some(ThinkingConfig.toLlmJson(globalMedium))
              )

              _ <- handle.sendStream(reqA).compile.drain
              _ <- handle.sendStream(reqB).compile.drain
              _ <- handle.sendStream(reqC).compile.drain

              reqs = captured.asScala.toList
              _ = assertEquals(reqs.size, 3)
              _ = assertEquals(reqs(0).hcursor.get[String]("model").toOption, Some("model-b"))
              _ = assertEquals(reqs(0).hcursor.downField("thinking").get[String]("type").toOption, Some("enabled"))
              _ = assertEquals(reqs(0).hcursor.downField("thinking").get[Int]("budget_tokens").toOption, Some(32768))

              _ = assertEquals(reqs(1).hcursor.get[String]("model").toOption, Some("model-c"))
              _ = assertEquals(reqs(1).hcursor.downField("thinking").focus.isEmpty, true)

              _ = assertEquals(reqs(2).hcursor.get[String]("model").toOption, Some("model-a"))
              _ = assertEquals(reqs(2).hcursor.downField("thinking").get[String]("type").toOption, Some("enabled"))
              _ = assertEquals(reqs(2).hcursor.downField("thinking").get[Int]("budget_tokens").toOption, Some(8192))
            yield ()
          }.guarantee(release)
        yield ()
        io.guarantee(IO(server.stop(0)))
      }
    }
  }
