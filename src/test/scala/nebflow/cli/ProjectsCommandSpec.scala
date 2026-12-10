package nebflow.cli

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.Json
import io.circe.syntax.*
import munit.FunSuite
import nebflow.core.BotRecord

class ProjectsCommandSpec extends FunSuite:

  private def withTempDataRoot(testFn: os.Path => Unit): Unit =
    val dir = os.temp.dir(prefix = "stand-projects-cli-spec-")
    try testFn(dir)
    finally os.remove.all(dir)

  private def writeProject(
    dataRoot: os.Path,
    name: String,
    id: Option[String] = None,
    unmounted: Boolean = false
  ): Unit =
    val pDir = dataRoot / "projects" / name
    os.makeDir.all(pDir)
    val base = List(
      "name" -> name.asJson,
      "workspace" -> (dataRoot / "ws" / name).toString.asJson,
      "agentFile" -> "AGENTS.md".asJson,
      "description" -> s"desc-$name".asJson,
      "createdAt" -> 1000L.asJson
    )
    val withId = id.map(i => "id" -> i.asJson).toList ++ base
    val withUnmount =
      if unmounted then withId ++ List("unmounted" -> true.asJson, "unmountedAt" -> 2000L.asJson) else withId
    os.write.over(pDir / "project.json", Json.fromFields(withUnmount).spaces2)

  private def writeBots(dataRoot: os.Path, bots: List[BotRecord]): Unit =
    val botsFile = dataRoot / "bots" / "bots.json"
    os.makeDir.all(botsFile / os.up)
    os.write.over(botsFile, Json.obj("bots" -> bots.asJson).spaces2)

  private def offlineCtx(dataRoot: os.Path, json: Boolean = false): CliContext =
    CliContext(Map.empty, Nil, json = json, quiet = false, client = None, configDir = dataRoot)

  test("ProjectsCommand is registered and classified as offline"):
    assert(CommandRegistry.get("projects").contains(ProjectsCommand))
    assert(CliRouter.isOffline("projects", "list"))

  test("projects list outputs mounted and unmounted projects with responsible bots in offline mode"):
    withTempDataRoot { root =>
      writeProject(root, "app-main", id = Some("proj-main-1"))
      writeProject(root, "app-old", unmounted = true)
      val bot = BotRecord(
        id = "bot-owner",
        name = "OwnerBot",
        createdAt = 100L,
        updatedAt = 100L,
        isDefault = true,
        projectIds = List("proj-main-1", "app-old")
      )
      writeBots(root, List(bot))

      val res = ProjectsList
        .runWith(offlineCtx(root, json = true), probe = IO.pure(None))
        .unsafeRunSync()

      res match
        case CliResult.Json(j) =>
          val c = j.hcursor
          assertEquals(c.downField("source").as[String], Right("offline"))
          assertEquals(c.downField("mountedCount").as[Int], Right(1))
          assertEquals(c.downField("unmountedCount").as[Int], Right(1))
          val projects = c.downField("projects").as[List[Json]].toOption.get
          assertEquals(projects.head.hcursor.downField("name").as[String], Right("app-main"))
          assertEquals(projects.head.hcursor.downField("botIds").as[List[String]], Right(List("bot-owner")))
          assertEquals(projects.head.hcursor.downField("botNames").as[List[String]], Right(List("OwnerBot")))
          val unmounted = c.downField("unmounted").as[List[Json]].toOption.get
          assertEquals(unmounted.head.hcursor.downField("name").as[String], Right("app-old"))
          assertEquals(unmounted.head.hcursor.downField("botIds").as[List[String]], Right(List("bot-owner")))
        case other => fail(s"expected Json, got $other")
    }

  test("projects list falls back to offline when runtime gateway probe fails"):
    withTempDataRoot { root =>
      writeProject(root, "fallback-proj")
      writeBots(root, Nil)
      val dummyClient = new GatewayClient("http://127.0.0.1:0", "tok")

      val res = ProjectsList
        .runWith(
          offlineCtx(root, json = true),
          probe = IO.pure(Some(dummyClient)),
          fetchRuntime = _ => IO.raiseError(new RuntimeException("connection refused"))
        )
        .unsafeRunSync()

      res match
        case CliResult.Json(j) =>
          assertEquals(j.hcursor.downField("source").as[String], Right("offline"))
          assertEquals(j.hcursor.downField("sourceDetail").as[String], Right("local-readonly (gateway unreachable)"))
          assertEquals(j.hcursor.downField("mountedCount").as[Int], Right(1))
        case other => fail(s"expected Json, got $other")
    }
end ProjectsCommandSpec
