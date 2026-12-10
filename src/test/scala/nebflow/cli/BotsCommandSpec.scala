package nebflow.cli

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.Json
import io.circe.syntax.*
import munit.FunSuite
import nebflow.core.{BotRecord, BotStore}

class BotsCommandSpec extends FunSuite:

  private def withTempDataRoot(testFn: os.Path => Unit): Unit =
    val dir = os.temp.dir(prefix = "stand-bots-cli-spec-")
    try testFn(dir)
    finally os.remove.all(dir)

  private def writeProject(
    dataRoot: os.Path,
    name: String,
    id: Option[String] = None,
    unmounted: Boolean = false,
    archived: Boolean = false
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
    val withArchive =
      if archived then withUnmount ++ List("archived" -> true.asJson, "archivedAt" -> 3000L.asJson) else withUnmount
    os.write.over(pDir / "project.json", Json.fromFields(withArchive).spaces2)

  private def writeBots(dataRoot: os.Path, bots: List[BotRecord]): Unit =
    val botsFile = dataRoot / "bots" / "bots.json"
    os.makeDir.all(botsFile / os.up)
    os.write.over(botsFile, Json.obj("bots" -> bots.asJson).spaces2)

  private def writeSecretFixture(dataRoot: os.Path): Unit =
    val secDir = dataRoot / "secrets"
    os.makeDir.all(secDir)
    os.write.over(secDir / "api-token", "SUPER_SECRET_DO_NOT_LEAK_999")

  private def offlineCtx(
    dataRoot: os.Path,
    args: Map[String, String] = Map.empty,
    positional: List[String] = Nil,
    json: Boolean = false
  ): CliContext =
    CliContext(args, positional, json = json, quiet = false, client = None, configDir = dataRoot)

  test("BotsCommand is registered and classified as offline"):
    assert(CommandRegistry.get("bots").contains(BotsCommand))
    assert(CliRouter.isOffline("bots", "list"))
    assert(CliRouter.isOffline("bots", "show"))
    assert(CliRouter.isOffline("bots", "doctor"))

  test("bots list and show resolve by id and name in offline read-only mode without leaking secrets"):
    withTempDataRoot { root =>
      writeSecretFixture(root)
      writeProject(root, "alpha", id = Some("proj-alpha-01"))
      writeProject(root, "beta")
      val bot = BotRecord(
        id = "bot-1",
        name = "AlphaBot",
        intro = "Helper",
        plugins = List("stand-dev"),
        modelRef = Some("openai/gpt-5"),
        sessionId = "bot-sess-1",
        createdAt = 100L,
        updatedAt = 100L,
        isDefault = true,
        projectIds = List("proj-alpha-01", "beta")
      )
      writeBots(root, List(bot))
      val botsMtimeBefore = os.mtime(root / "bots" / "bots.json")

      val listRes = BotsList
        .runWith(offlineCtx(root, json = true), probe = IO.pure(None))
        .unsafeRunSync()
      listRes match
        case CliResult.Json(j) =>
          val c = j.hcursor
          assertEquals(c.downField("source").as[String], Right("offline"))
          assertEquals(c.downField("botCount").as[Int], Right(1))
          assertEquals(c.downField("danglingCount").as[Int], Right(0))
          val botsArr = c.downField("bots").as[List[Json]].toOption.get
          assertEquals(botsArr.size, 1)
          val resolved = botsArr.head.hcursor.downField("resolvedProjects").as[List[Json]].toOption.get
          assertEquals(resolved.map(_.hcursor.downField("matchedBy").as[String].toOption.get), List("id", "name"))
          assert(!j.noSpaces.contains("SUPER_SECRET_DO_NOT_LEAK_999"))
        case other => fail(s"expected Json, got $other")

      val showRes = BotsShow
        .runWith(offlineCtx(root, args = Map("id" -> "bot-1"), json = true), probe = IO.pure(None))
        .unsafeRunSync()
      showRes match
        case CliResult.Json(j) =>
          val bc = j.hcursor.downField("bot")
          assertEquals(bc.downField("id").as[String], Right("bot-1"))
          assertEquals(bc.downField("danglingCount").as[Int], Right(0))
          assert(!j.noSpaces.contains("SUPER_SECRET_DO_NOT_LEAK_999"))
        case other => fail(s"expected Json, got $other")

      assertEquals(os.mtime(root / "bots" / "bots.json"), botsMtimeBefore)
    }

  test("bots doctor detects rename/missing, unmount_ghost, and archived dangling refs and exits 1"):
    withTempDataRoot { root =>
      writeProject(root, "live-proj")
      writeProject(root, "unmounted-proj", unmounted = true)
      writeProject(root, "archived-proj", archived = true)
      val bot = BotRecord(
        id = "bot-doc",
        name = "DocBot",
        createdAt = 100L,
        updatedAt = 100L,
        projectIds = List("live-proj", "old-renamed-name", "unmounted-proj", "archived-proj")
      )
      writeBots(root, List(bot))

      val res = BotsDoctor
        .runWith(offlineCtx(root, json = true), probe = IO.pure(None))
        .unsafeRunSync()

      res match
        case CliResult.Exit(code, out) =>
          assertEquals(code, 1)
          val parsed = io.circe.parser.parse(out).toOption.get
          val c = parsed.hcursor
          assertEquals(c.downField("healthy").as[Boolean], Right(false))
          assertEquals(c.downField("danglingCount").as[Int], Right(3))
          assertEquals(c.downField("summary").downField("renameOrMissing").as[Int], Right(1))
          assertEquals(c.downField("summary").downField("unmountGhost").as[Int], Right(1))
          assertEquals(c.downField("summary").downField("archived").as[Int], Right(1))
          val issues = c.downField("issues").as[List[Json]].toOption.get
          assertEquals(
            issues.map(_.hcursor.downField("category").as[String].toOption.get).toSet,
            Set("rename_or_missing", "unmount_ghost", "archived")
          )
        case other => fail(s"expected Exit(1, ...), got $other")
    }

  test("bots doctor exits 0 when all bot.projectIds resolve cleanly"):
    withTempDataRoot { root =>
      writeProject(root, "clean-proj")
      val bot = BotRecord(
        id = "bot-clean",
        name = "CleanBot",
        createdAt = 100L,
        updatedAt = 100L,
        projectIds = List("clean-proj")
      )
      writeBots(root, List(bot))

      val res = BotsDoctor
        .runWith(offlineCtx(root, json = true), probe = IO.pure(None))
        .unsafeRunSync()

      res match
        case CliResult.Json(j) =>
          assertEquals(j.hcursor.downField("healthy").as[Boolean], Right(true))
          assertEquals(j.hcursor.downField("danglingCount").as[Int], Right(0))
        case other => fail(s"expected Json, got $other")
    }

  test("bots list prefers runtime gateway when reachable and marks source=runtime"):
    withTempDataRoot { root =>
      val dummyClient = new GatewayClient("http://127.0.0.1:0", "tok")
      val botsJson = Json.obj(
        "bots" -> Json.arr(
          BotRecord(
            id = "bot-rt",
            name = "RuntimeBot",
            createdAt = 1L,
            updatedAt = 1L,
            isDefault = true,
            projectIds = List("rt-proj")
          ).asJson
        )
      )
      val projectsJson = Json.obj(
        "projects" -> Json.arr(
          Json.obj(
            "name" -> "rt-proj".asJson,
            "workspace" -> "D:/ws/rt-proj".asJson,
            "description" -> "".asJson,
            "device" -> "self".asJson,
            "local" -> true.asJson,
            "botIds" -> List("bot-rt").asJson,
            "botNames" -> List("RuntimeBot").asJson,
            "bots" -> Json.arr(
              Json.obj("id" -> "bot-rt".asJson, "name" -> "RuntimeBot".asJson, "isDefault" -> true.asJson)
            )
          )
        ),
        "unmounted" -> Json.arr()
      )
      val res = BotsList
        .runWith(
          offlineCtx(root, json = true),
          probe = IO.pure(Some(dummyClient)),
          fetchRuntime = _ => IO.pure((botsJson, projectsJson))
        )
        .unsafeRunSync()

      res match
        case CliResult.Json(j) =>
          assertEquals(j.hcursor.downField("source").as[String], Right("runtime"))
          assertEquals(j.hcursor.downField("danglingCount").as[Int], Right(0))
        case other => fail(s"expected Json, got $other")
    }
end BotsCommandSpec
