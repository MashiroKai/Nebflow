package nebflow.core

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.parser.parse as jsonParse
import munit.CatsEffectSuite
import nebflow.actor.ActorSystem
import nebflow.agent.{BotIdentityResolver, SharedResources}
import nebflow.core.project.{ProjectDef, ProjectRuntimeRegistry, ProjectStore, ProjectUnmount}
import nebflow.llm.ModelCandidate
import nebflow.shared.{PathUtil, ThinkingConfig}

import java.nio.file.Files
import scala.concurrent.duration.*

class BotProjectBindingSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 60.seconds

  private val tempRoot: os.Path = os.pwd / "target" / "test-bot-project-binding"
  private val originalRoot = PathUtil.dataRoot

  override def beforeAll(): Unit =
    PathUtil.setDataRoot(tempRoot)
    os.remove.all(tempRoot)
    os.makeDir.all(tempRoot)

  override def afterAll(): Unit =
    ProjectRuntimeRegistry.clear
    PathUtil.setDataRoot(originalRoot)

  override def beforeEach(context: munit.BeforeEach): Unit = ProjectRuntimeRegistry.clear
  override def afterEach(context: munit.AfterEach): Unit = ProjectRuntimeRegistry.clear

  private def minimalResources(projectRoot: os.Path): SharedResources =
    new SharedResources(
      llm = null,
      dispatcher = null,
      sessionStore = null,
      projectRoot = projectRoot,
      thinkingConfigRef = Ref.unsafe[IO, ThinkingConfig](ThinkingConfig()),
      rateLimiter = null,
      fileChangeTracker = null,
      contextWindow = 100_000,
      agentLibrary = null,
      taskStore = null,
      historyArchiver = null,
      fileLockManager = null,
      sessionModelOverrides = Ref.unsafe[IO, Map[String, ModelCandidate]](Map.empty),
      providerRegistry = null,
      healthMonitor = null,
      actorSystem = null,
      voiceMutedRef = Ref.unsafe[IO, Boolean](false)
    )

  test("legacy project.json without id decodes cleanly and backfills deterministic immutable id on load") {
    val ws = tempRoot / "ws-legacy"
    os.makeDir.all(ws)
    val projJsonPath = ProjectStore.projectJsonPath("LegacyProj")
    os.makeDir.all(projJsonPath / os.up)
    val rawJson =
      s"""{
         |  "name": "LegacyProj",
         |  "workspace": "${ws.toString.replace("\\", "\\\\")}",
         |  "agentFile": "agent.md",
         |  "createdAt": 12345
         |}""".stripMargin
    os.write.over(projJsonPath, rawJson)

    val expectedId = ProjectStore.stableLegacyId("LegacyProj")
    for
      loaded <- ProjectStore.load("LegacyProj")
      pd = loaded.getOrElse(fail("Expected LegacyProj to load"))
      _ = assertEquals(pd.id, Some(expectedId))
      _ = assertEquals(ProjectStore.effectiveId(pd), expectedId)
      _ = assert(ProjectStore.matchesProjectRef(pd, "LegacyProj"))
      _ = assert(ProjectStore.matchesProjectRef(pd, expectedId))
      persisted <- IO.blocking(os.read(projJsonPath))
      parsed = jsonParse(persisted).toOption.flatMap(_.hcursor.get[String]("id").toOption)
      _ = assertEquals(parsed, Some(expectedId))
    yield ()
  }

  test("ProjectStore.rename cascades BotStore projectIds to immutable id and preserves resolution") {
    val ws = tempRoot / "ws-rename"
    os.makeDir.all(ws)
    val botsDir = tempRoot / "bots-rename-test"
    os.makeDir.all(botsDir)
    val botStore = new BotStore(botsDir / "bots.json")

    for
      _ <- ProjectStore.create("DOSTEL", ws.toString, None, "test")
      beforePd <- ProjectStore.load("DOSTEL").map(_.get)
      projId = ProjectStore.effectiveId(beforePd)
      _ = assert(projId.startsWith("proj-"))
      createdBot <- botStore.create(name = "PsCube", projectIds = List("DOSTEL"))
      bot = createdBot.toOption.get
      renamedRes <- ProjectStore.rename("DOSTEL", "PsCube", botStore)
      renamed = renamedRes.toOption.getOrElse(fail(s"rename failed: $renamedRes"))
      _ = assertEquals(renamed.name, "PsCube")
      _ = assertEquals(renamed.id, Some(projId))
      botAfter <- botStore.get(bot.id).map(_.get)
      _ = assertEquals(botAfter.projectIds, List(projId))
      (matched, dangling) = BotIdentityResolver.resolveProjectsForBot(List(renamed), botAfter)(
        _.name,
        p => Some(ProjectStore.effectiveId(p))
      )
      _ = assertEquals(matched.map(_.name), List("PsCube"))
      _ = assertEquals(dangling, Nil)
      audit = BotProjectBindingAudit.scan(List(botAfter), List(renamed))
      _ = assertEquals(audit.dangling, Nil)
    yield ()
  }

  test("ProjectUnmount.unmount cleans up bound bot projectIds (both name and immutable id)") {
    val ws = tempRoot / "ws-unmount-clean"
    os.makeDir.all(ws)
    val botsDir = tempRoot / "bots-unmount-test"
    os.makeDir.all(botsDir)
    val botStore = new BotStore(botsDir / "bots.json")

    val system = ActorSystem(s"bot-binding-${scala.util.Random.nextInt(100000)}")
    val res = minimalResources(ws)
    (for
      _ <- ProjectStore.create("stand-kai", ws.toString, None, "kai")
      pd <- ProjectStore.load("stand-kai").map(_.get)
      projId = ProjectStore.effectiveId(pd)
      _ <- ProjectRuntimeRegistry.mount(pd, system, res, None, "root-test")
      bot1 <- botStore.create(name = "Mashiro", projectIds = List("stand-kai", "other-proj")).map(_.toOption.get)
      bot2 <- botStore.create(name = "IdBoundBot", projectIds = List(projId)).map(_.toOption.get)
      unmountRes <- ProjectUnmount.unmount("stand-kai", res.agentRegistry, _ => IO.unit, botStore = botStore)
      _ = assert(unmountRes.isRight, s"Expected unmount to succeed, got $unmountRes")
      b1After <- botStore.get(bot1.id).map(_.get)
      b2After <- botStore.get(bot2.id).map(_.get)
      _ = assertEquals(b1After.projectIds, List("other-proj"))
      _ = assertEquals(b2After.projectIds, Nil)
    yield ()).guarantee(system.stopAll.handleErrorWith(_ => IO.unit))
  }

  test("BotProjectBindingAudit detects missing, unmounted, archived, and not_mounted dangling bindings") {
    val active = ProjectDef(
      id = Some("proj-11111111"),
      name = "ActiveProj",
      workspace = "/tmp/1",
      agentFile = "agent.md",
      createdAt = 1L
    )
    val unmounted = ProjectDef(
      id = Some("proj-22222222"),
      name = "stand-kai",
      workspace = "/tmp/2",
      agentFile = "agent.md",
      createdAt = 2L,
      unmounted = Some(true)
    )
    val archived = ProjectDef(
      id = Some("proj-33333333"),
      name = "OldProj",
      workspace = "/tmp/3",
      agentFile = "agent.md",
      createdAt = 3L,
      archived = Some(true)
    )
    val notMounted = ProjectDef(
      id = Some("proj-44444444"),
      name = "ColdProj",
      workspace = "/tmp/4",
      agentFile = "agent.md",
      createdAt = 4L
    )

    val bot1 = BotRecord(
      id = "bot-1",
      name = "PsCube",
      intro = "",
      plugins = Nil,
      modelRef = None,
      sessionId = "s-1",
      createdAt = 1L,
      updatedAt = 1L,
      projectIds = List("proj-11111111", "DOSTEL", "OldProj", "ColdProj")
    )
    val bot2 = BotRecord(
      id = "bot-2",
      name = "Mashiro",
      intro = "",
      plugins = Nil,
      modelRef = None,
      sessionId = "s-2",
      createdAt = 1L,
      updatedAt = 1L,
      projectIds = List("stand-kai")
    )

    val report = BotProjectBindingAudit.scan(
      bots = List(bot1, bot2),
      allProjects = List(active, unmounted, archived, notMounted),
      mountedProjectIdsOrNames = Some(Set("ActiveProj", "proj-11111111"))
    )

    assertEquals(report.scannedBots, 2)
    assertEquals(report.scannedBindings, 5)
    assertEquals(
      report.dangling.map(d => (d.botName, d.ref, d.reason)).toSet,
      Set(
        ("PsCube", "DOSTEL", "missing"),
        ("PsCube", "OldProj", "archived"),
        ("PsCube", "ColdProj", "not_mounted"),
        ("Mashiro", "stand-kai", "unmounted")
      )
    )
  }
