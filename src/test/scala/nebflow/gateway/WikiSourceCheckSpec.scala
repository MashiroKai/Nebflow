package nebflow.gateway

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import nebflow.core.project.ProjectDef
import java.nio.file.{Files, Path}

class WikiSourceCheckSpec extends munit.FunSuite:

  private def withTempWorkspace[A](f: Path => A): A =
    val dir = Files.createTempDirectory("wiki-source-check-spec")
    try f(dir)
    finally
      def deleteRec(p: Path): Unit =
        if Files.isDirectory(p) then
          val stream = Files.list(p)
          try stream.forEach(deleteRec)
          finally stream.close()
        Files.deleteIfExists(p)
      deleteRec(dir)

  test("allows regular file inside project workspace and strips anchor") {
    withTempWorkspace { ws =>
      val sub = ws.resolve("docs")
      Files.createDirectories(sub)
      val file = sub.resolve("guide.md")
      Files.writeString(file, "# Guide\n")

      val pd = ProjectDef(name = "demo", workspace = ws.toString, agentFile = "agent.md", createdAt = 0L)
      val res = WikiSourceCheck
        .check(
          WikiSourceCheck.Request(Some("demo"), None, Some("docs/guide.md#section"), None),
          projectsIO = IO.pure(List(pd))
        )
        .unsafeRunSync()

      val c = res.hcursor
      assertEquals(c.downField("status").as[String], Right("allowed"))
      assertEquals(c.downField("allowed").as[Boolean], Right(true))
      assertEquals(c.downField("canReveal").as[Boolean], Right(true))
      assert(c.downField("handle").as[String].toOption.exists(_.nonEmpty))
    }
  }

  test("rejects outside_scope traversal without leaking resolved path") {
    withTempWorkspace { ws =>
      val inner = ws.resolve("ws")
      val secret = ws.resolve("outside.txt")
      Files.createDirectories(inner)
      Files.writeString(secret, "secret")

      val pd = ProjectDef(name = "demo", workspace = inner.toString, agentFile = "agent.md", createdAt = 0L)
      val res = WikiSourceCheck
        .check(
          WikiSourceCheck.Request(Some("demo"), None, Some("../outside.txt"), None),
          projectsIO = IO.pure(List(pd))
        )
        .unsafeRunSync()

      val c = res.hcursor
      assertEquals(c.downField("status").as[String], Right("outside_scope"))
      assertEquals(c.downField("allowed").as[Boolean], Right(false))
      assertEquals(c.downField("resolvedPath").as[String].toOption, None)
    }
  }

  test("returns not_found for missing file") {
    withTempWorkspace { ws =>
      val pd = ProjectDef(name = "demo", workspace = ws.toString, agentFile = "agent.md", createdAt = 0L)
      val res = WikiSourceCheck
        .check(
          WikiSourceCheck.Request(Some("demo"), None, Some("missing.md"), None),
          projectsIO = IO.pure(List(pd))
        )
        .unsafeRunSync()

      val c = res.hcursor
      assertEquals(c.downField("status").as[String], Right("not_found"))
      assertEquals(c.downField("allowed").as[Boolean], Right(false))
    }
  }

  test("returns indeterminate for remote device project") {
    withTempWorkspace { ws =>
      val pd = ProjectDef(
        name = "remote-demo",
        workspace = ws.toString,
        agentFile = "agent.md",
        createdAt = 0L,
        device = Some("peer-device-1")
      )
      val res = WikiSourceCheck
        .check(
          WikiSourceCheck.Request(Some("remote-demo"), None, Some("a.md"), None),
          projectsIO = IO.pure(List(pd))
        )
        .unsafeRunSync()

      val c = res.hcursor
      assertEquals(c.downField("status").as[String], Right("indeterminate"))
      assertEquals(c.downField("allowed").as[Boolean], Right(false))
    }
  }
end WikiSourceCheckSpec
