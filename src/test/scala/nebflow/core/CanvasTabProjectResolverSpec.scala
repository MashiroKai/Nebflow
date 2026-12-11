package nebflow.core

import io.circe.{Json, parser}
import munit.CatsEffectSuite
import nebflow.core.project.{ProjectDef, ProjectOrigin}

class CanvasTabProjectResolverSpec extends CatsEffectSuite:

  private val dataRoot =
    if scala.util.Properties.isWin then os.Path("D:/stand-data") else os.Path("/stand-data")

  private val projects = List(
    ProjectDef(
      name = "stand",
      id = Some("proj-stand"),
      workspace = "D:\\stand\\stand",
      agentFile = "AGENTS.md",
      createdAt = 1L,
      device = Some("self")
    ),
    ProjectDef(
      name = "visual-report",
      id = Some("proj-vr"),
      workspace = "D:\\stand\\stand\\plugins\\visual-report",
      agentFile = "AGENTS.md",
      createdAt = 1L,
      device = Some("self")
    ),
    ProjectDef(
      name = "PsCube",
      id = Some("proj-pscube"),
      workspace = "D:\\projects\\PsCube",
      agentFile = "AGENTS.md",
      createdAt = 1L,
      device = Some("self")
    ),
    ProjectDef(
      name = "stand-kai",
      id = Some("proj-kai"),
      workspace = "C:/Users/Kai/stand",
      agentFile = "AGENTS.md",
      createdAt = 1L,
      device = Some("f2b9699f-device"),
      origin = Some(ProjectOrigin(device = "f2b9699f-device", path = "C:/Users/Kai/stand"))
    ),
    ProjectDef(
      name = "archived-p",
      id = Some("proj-arch"),
      workspace = "D:\\old\\archived",
      agentFile = "AGENTS.md",
      createdAt = 1L,
      archived = Some(true)
    ),
    ProjectDef(
      name = "unmounted-p",
      id = Some("proj-unm"),
      workspace = "D:\\old\\unmounted",
      agentFile = "AGENTS.md",
      createdAt = 1L,
      unmounted = Some(true)
    )
  )

  private val bots = List(
    BotRecord(
      id = "bot-pscube",
      name = "PsCube Bot",
      sessionId = "sess-pscube-1",
      createdAt = 1L,
      updatedAt = 1L,
      projectIds = List("proj-pscube")
    ),
    BotRecord(
      id = "bot-multi",
      name = "Multi Bot",
      sessionId = "sess-multi-1",
      createdAt = 1L,
      updatedAt = 1L,
      projectIds = List("proj-stand", "proj-pscube")
    )
  )

  test("resolves Windows backslash, extended prefix, worktree, and longest prefix") {
    assertEquals(
      CanvasTabProjectResolver.resolve(
        None,
        Some("""\\?\d:\STAND\stand\.stand\worktrees\wt-1\README.md"""),
        None,
        None,
        projects,
        dataRoot,
        bots
      ),
      Some("stand")
    )
    assertEquals(
      CanvasTabProjectResolver.resolve(
        None,
        Some("""D:\stand\stand\plugins\visual-report\SKILL.md"""),
        None,
        None,
        projects,
        dataRoot,
        bots
      ),
      Some("visual-report")
    )
  }

  test("resolves dataRoot/projects/<name>/ and ~/.stand/projects/<name>/") {
    val dataRootProjPath =
      if scala.util.Properties.isWin then """D:\stand-data\projects\stand\.stand\docs\Memory__20261204.md"""
      else "/stand-data/projects/stand/.stand/docs/Memory__20261204.md"
    assertEquals(
      CanvasTabProjectResolver.resolve(
        None,
        Some(dataRootProjPath),
        None,
        None,
        projects,
        dataRoot,
        bots
      ),
      Some("stand")
    )
    assertEquals(
      CanvasTabProjectResolver.resolve(
        None,
        Some("C:/Users/admin/.stand/projects/PsCube/.stand/docs/design.md"),
        None,
        None,
        projects,
        dataRoot,
        bots
      ),
      Some("PsCube")
    )
  }

  test("respects device isolation for cross-device projects") {
    assertEquals(
      CanvasTabProjectResolver.resolve(
        None,
        Some("C:/Users/Kai/stand/README.md"),
        None,
        None,
        projects,
        dataRoot,
        bots
      ),
      None
    )
    assertEquals(
      CanvasTabProjectResolver.resolve(
        None,
        Some("C:/Users/Kai/stand/README.md"),
        Some("f2b9699f-device"),
        None,
        projects,
        dataRoot,
        bots
      ),
      Some("stand-kai")
    )
  }

  test("resolves uploads/<sessionId>/... for single-project Bot and ignores multi-project or pickups") {
    assertEquals(
      CanvasTabProjectResolver.resolve(
        None,
        Some("""D:\stand-data\uploads\sess-pscube-1\figure.png"""),
        None,
        None,
        projects,
        dataRoot,
        bots
      ),
      Some("PsCube")
    )
    assertEquals(
      CanvasTabProjectResolver.resolve(
        None,
        Some("""D:\stand-data\uploads\sess-multi-1\figure.png"""),
        None,
        None,
        projects,
        dataRoot,
        bots
      ),
      None
    )
    assertEquals(
      CanvasTabProjectResolver.resolve(
        None,
        Some("""C:\Users\admin\.stand\uploads\pickups\4b24da60\report.md"""),
        None,
        None,
        projects,
        dataRoot,
        bots
      ),
      None
    )
  }

  test("backfillTabsJson idempotently fills missing project and preserves explicit project") {
    val dataRootUri = dataRoot.toString.replace('\\', '/')
    val raw = parser
      .parse(
        s"""{
           |  "v": 2,
           |  "tabs": [
           |    { "id": "projects", "title": "Projects", "type": "projects", "absPath": null },
           |    { "id": "file:1", "title": "Memory.md", "type": "markdown", "absPath": "$dataRootUri/projects/stand/.stand/docs/Memory.md" },
           |    { "id": "file:2", "title": "Explicit.md", "type": "markdown", "absPath": "D:/stand/stand/a.md", "project": "custom-proj" },
           |    { "id": "file:3", "title": "Upload.md", "type": "markdown", "absPath": "D:/stand-data/uploads/sess-pscube-1/note.md" }
           |  ]
           |}""".stripMargin
      )
      .toOption
      .get

    val (updated, changed1) = CanvasTabProjectResolver.backfillTabsJson(raw, projects, dataRoot, bots)
    assert(changed1)
    val tabs = updated.hcursor.downField("tabs").as[Vector[Json]].toOption.get
    assertEquals(tabs(0).hcursor.downField("project").as[Option[String]].toOption.flatten, None)
    assertEquals(tabs(1).hcursor.downField("project").as[Option[String]].toOption.flatten, Some("stand"))
    assertEquals(tabs(2).hcursor.downField("project").as[Option[String]].toOption.flatten, Some("custom-proj"))
    assertEquals(tabs(3).hcursor.downField("project").as[Option[String]].toOption.flatten, Some("PsCube"))

    val (_, changed2) = CanvasTabProjectResolver.backfillTabsJson(updated, projects, dataRoot, bots)
    assert(!changed2)
  }
