package nebflow.agent

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import munit.CatsEffectSuite
import nebflow.core.{BotRecord, ModelRoles}
import nebflow.llm.ProviderRegistry
import nebflow.shared.*
import sttp.capabilities.fs2.Fs2Streams
import sttp.client4.StreamBackend

import scala.concurrent.duration.*

class DelegateSubagentModelRoutingSpec extends CatsEffectSuite:

  override val munitIOTimeout = 60.seconds

  private val NullBackend = null.asInstanceOf[StreamBackend[IO, Fs2Streams[IO]]]

  private def provider(models: String*): ProviderConfig =
    ProviderConfig(
      baseUrl = "http://127.0.0.1:1/",
      apiKey = "fake-key-not-a-secret",
      protocol = LlmProtocol.OpenAI,
      models = models.toList.map(m => ModelConfig(m, contextWindow = 1000))
    )

  private val cfg: NebflowServiceConfig =
    NebflowServiceConfig(
      llm = ServiceLlmConfig(
        providers = Map(
          "p1" -> provider("main-m", "bot-main"),
          "p2" -> provider("sub-m1"),
          "p3" -> provider("sub-m2"),
          "p4" -> provider("bot-sub")
        ),
        fallback = Some(AgentModelConfig(Some("p1/main-m"), Nil))
      )
    )

  private def withTempDataRoot[A](body: os.Path => IO[A]): IO[A] =
    IO.blocking {
      val original = PathUtil.dataRoot
      val tmp = os.temp.dir(prefix = "nb-delegate-subagent-routing-")
      PathUtil.setDataRoot(tmp)
      (original, tmp)
    }.bracket { case (_, tmp) => body(tmp) } { case (original, tmp) =>
      IO.blocking {
        PathUtil.setDataRoot(original)
        os.remove.all(tmp)
      }
    }

  private def writeSlotModel(tmp: os.Path, slot: String, refOpt: Option[String]): IO[Unit] =
    IO.blocking {
      val jsonPath = tmp / "agents" / slot / "agent.json"
      refOpt match
        case Some(ref) =>
          os.write.over(
            jsonPath,
            s"""{"name":"$slot","model":{"preferred":"$ref","fallbacks":[]}}""",
            createFolders = true
          )
        case None =>
          os.write.over(jsonPath, s"""{"name":"$slot"}""", createFolders = true)
    }

  private def resolveForDelegate(
    reg: ProviderRegistry,
    sessionId: String,
    delegateMode: Option[String],
    ownerBot: Option[BotRecord]
  ): IO[Option[AgentModelConfig]] =
    val slot = ModelRoles.slotOfSessionId(Some(sessionId), delegateMode).get
    AgentSessionExecution
      .resolveFreshSlotPin(reg, Some(sessionId), delegateMode, slot)
      .map { pinOpt =>
        AgentSessionExecution.resolveEffectiveAgentModel(
          botRecordOpt = None,
          ownerBotRecordOpt = ownerBot,
          sessionId = Some(sessionId),
          delegateMode = delegateMode,
          baseModel = None,
          effectivePin = None,
          slotModelPin = pinOpt
        )
      }

  test("runtime change to global subagent slot immediately applies to next Delegate (kernel mode) without restart") {
    withTempDataRoot { tmp =>
      for
        reg <- Ref.of[IO, NebflowServiceConfig](cfg).map(r => new ProviderRegistry(r, NullBackend))
        _ <- writeSlotModel(tmp, "Nebula", Some("p1/main-m"))

        // 1. Unset subagent slot -> Delegate (kernel mode) falls back to Nebula/global default
        m0 <- resolveForDelegate(reg, "delegate-nebflow-11112222", Some("kernel"), ownerBot = None)
        _ = assertEquals(m0.flatMap(_.preferred), Some("p1/main-m"))

        // 2. Runtime switch of global subagent slot -> next Delegate immediately uses p2/sub-m1
        _ <- writeSlotModel(tmp, "subagent", Some("p2/sub-m1"))
        m1 <- resolveForDelegate(reg, "delegate-nebflow-33334444", Some("kernel"), ownerBot = None)
        _ = assertEquals(m1.flatMap(_.preferred), Some("p2/sub-m1"))

        // 3. Second runtime switch of global subagent slot -> next Delegate immediately uses p3/sub-m2
        _ <- writeSlotModel(tmp, "subagent", Some("p3/sub-m2"))
        m2 <- resolveForDelegate(reg, "delegate-nebflow-55556666", Some("kernel"), ownerBot = None)
        _ = assertEquals(m2.flatMap(_.preferred), Some("p3/sub-m2"))

        // 4. Clear global subagent slot -> next Delegate falls back to p1/main-m
        _ <- writeSlotModel(tmp, "subagent", None)
        m3 <- resolveForDelegate(reg, "delegate-nebflow-77778888", Some("kernel"), ownerBot = None)
        _ = assertEquals(m3.flatMap(_.preferred), Some("p1/main-m"))
      yield ()
    }
  }

  test("priority chain: Bot explicit subagentModelRef > global subagent slot > fallback default") {
    withTempDataRoot { tmp =>
      val botWithSub = BotRecord(
        id = "bot-default",
        name = "Stand",
        modelRef = Some("p1/bot-main"),
        subagentModelRef = Some("p4/bot-sub"),
        createdAt = 1L,
        updatedAt = 1L
      )
      val botFollowGlobal = botWithSub.copy(subagentModelRef = None)

      for
        reg <- Ref.of[IO, NebflowServiceConfig](cfg).map(r => new ProviderRegistry(r, NullBackend))
        _ <- writeSlotModel(tmp, "Nebula", Some("p1/main-m"))
        _ <- writeSlotModel(tmp, "subagent", Some("p2/sub-m1"))

        // 1. Bot explicit subagentModelRef overrides global subagent slot (Delegate & Subagent)
        mDelegateBot <- resolveForDelegate(reg, "delegate-nebflow-aaaa1111", Some("kernel"), Some(botWithSub))
        mSubagentBot <- resolveForDelegate(reg, "subagent-aaaa1111", None, Some(botWithSub))
        _ = assertEquals(mDelegateBot.flatMap(_.preferred), Some("p4/bot-sub"))
        _ = assertEquals(mSubagentBot.flatMap(_.preferred), Some("p4/bot-sub"))

        // 2. Clearing Bot subagentModelRef falls back to global subagent slot (does NOT leak bot.modelRef)
        mDelegateFollow <- resolveForDelegate(reg, "delegate-nebflow-bbbb2222", Some("kernel"), Some(botFollowGlobal))
        mSubagentFollow <- resolveForDelegate(reg, "subagent-bbbb2222", None, Some(botFollowGlobal))
        _ = assertEquals(mDelegateFollow.flatMap(_.preferred), Some("p2/sub-m1"))
        _ = assertEquals(mSubagentFollow.flatMap(_.preferred), Some("p2/sub-m1"))

        // 3. Clearing global subagent slot falls back to global fallback default (p1/main-m)
        _ <- writeSlotModel(tmp, "subagent", None)
        mDelegateFallback <- resolveForDelegate(reg, "delegate-nebflow-cccc3333", Some("kernel"), Some(botFollowGlobal))
        _ = assertEquals(mDelegateFallback.flatMap(_.preferred), Some("p1/main-m"))
      yield ()
    }
  }

  test("all 4 delegate modes + absent/unknown mode route to subagent slot and ignore legacy hidden sidecars") {
    withTempDataRoot { tmp =>
      for
        reg <- Ref.of[IO, NebflowServiceConfig](cfg).map(r => new ProviderRegistry(r, NullBackend))
        _ <- writeSlotModel(tmp, "Nebula", Some("p1/main-m"))
        _ <- writeSlotModel(tmp, "subagent", Some("p2/sub-m1"))
        // Legacy hidden slot sidecars on disk must not hijack any delegate mode
        _ <- writeSlotModel(tmp, "kernel", Some("p3/sub-m2"))
        _ <- writeSlotModel(tmp, "node", Some("p3/sub-m2"))
        _ <- writeSlotModel(tmp, "project-dispatcher", Some("p3/sub-m2"))
        _ <- writeSlotModel(tmp, "nebflow", Some("p3/sub-m2"))

        modes = List(Some("kernel"), Some("dispatcher"), Some("node"), Some("subagent"), None, Some("merger"))
        results <- modes.zipWithIndex.map { case (m, idx) =>
          resolveForDelegate(reg, s"delegate-nebflow-dddd000$idx", m, ownerBot = None).map(m -> _)
        }.sequence
        _ = results.foreach { case (m, resolved) =>
          assertEquals(
            resolved.flatMap(_.preferred),
            Some("p2/sub-m1"),
            s"delegate mode=$m must hit subagent slot p2/sub-m1"
          )
        }
      yield ()
    }
  }

end DelegateSubagentModelRoutingSpec
