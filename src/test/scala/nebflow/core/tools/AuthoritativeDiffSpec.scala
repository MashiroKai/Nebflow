package nebflow.core.tools

import cats.effect.IO
import io.circe.Json
import io.circe.JsonObject
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.actor.{AgentDef, RootAgentIdentity}
import nebflow.core.PermissionCardDetail
import nebflow.core.SafetyMode
import nebflow.shared.{MemoryPaths, PathUtil, ToolCall}

import java.nio.file.Files

class AuthoritativeDiffSpec extends CatsEffectSuite:

  private def editCall(path: String, oldStr: String, newStr: String, replaceAll: Boolean = false): ToolCall =
    ToolCall(
      id = "call-edit",
      name = "Edit",
      input = JsonObject(
        "file_path" -> path.asJson,
        "old_string" -> oldStr.asJson,
        "new_string" -> newStr.asJson,
        "replace_all" -> replaceAll.asJson
      )
    )

  private def writeCall(path: String, content: String): ToolCall =
    ToolCall(
      id = "call-write",
      name = "Write",
      input = JsonObject("file_path" -> path.asJson, "content" -> content.asJson)
    )

  test("registered tool surface excludes retired MultiEdit"):
    assert(!ToolRegistry.TOOL_MAP.contains("MultiEdit"))
    assert(!ToolRegistry.builtinToolNames.contains("MultiEdit"))
    assert(!ToolRegistry.ALL_TOOLS.exists(_.name == "MultiEdit"))

  test("RealDiffPreview: Edit single replacement produces unified diff") {
    val existing = "line1\nline2\nline3\nline4"
    val res = RealDiffPreview.computeFromContent(
      editCall("/tmp/a.txt", "line2", "line2-modified"),
      RealDiffPreview.FileReadOutcome.Found(existing)
    )
    res match
      case RealDiffPreview.PreviewResult.UnifiedDiff(text, added, removed) =>
        assertEquals(added, 1)
        assertEquals(removed, 1)
        assert(text.contains("-line2"), text)
        assert(text.contains("+line2-modified"), text)
      case other => fail(s"Expected UnifiedDiff, got $other")
  }

  test("RealDiffPreview: Edit replace_all replaces all occurrences in unified diff") {
    val existing = "foo\nbar\nfoo\nbaz"
    val res = RealDiffPreview.computeFromContent(
      editCall("/tmp/a.txt", "foo", "qux", replaceAll = true),
      RealDiffPreview.FileReadOutcome.Found(existing)
    )
    res match
      case RealDiffPreview.PreviewResult.UnifiedDiff(text, added, removed) =>
        assertEquals(added, 2)
        assertEquals(removed, 2)
        assert(text.contains("-foo") && text.contains("+qux"), text)
      case other => fail(s"Expected UnifiedDiff, got $other")
  }

  test("RealDiffPreview: Write existing file produces unified diff") {
    val res = RealDiffPreview.computeFromContent(
      writeCall("/tmp/a.txt", "alpha\nbeta-new\ngamma"),
      RealDiffPreview.FileReadOutcome.Found("alpha\nbeta\ngamma")
    )
    res match
      case RealDiffPreview.PreviewResult.UnifiedDiff(text, added, removed) =>
        assertEquals(added, 1)
        assertEquals(removed, 1)
        assert(text.contains("-beta") && text.contains("+beta-new"), text)
      case other => fail(s"Expected UnifiedDiff, got $other")
  }

  test("RealDiffPreview: Write new file marks NewFile with all added lines") {
    val res = RealDiffPreview.computeFromContent(
      writeCall("/tmp/new.txt", "one\ntwo"),
      RealDiffPreview.FileReadOutcome.NotFound
    )
    res match
      case RealDiffPreview.PreviewResult.NewFile(text, added) =>
        assertEquals(added, 2)
        assert(text.contains("+one") && text.contains("+two"), text)
      case other => fail(s"Expected NewFile, got $other")
  }

  test("RealDiffPreview: missing target for Edit returns Unavailable with honest reason") {
    val res = RealDiffPreview.computeFromContent(
      editCall("/tmp/missing.txt", "a", "b"),
      RealDiffPreview.FileReadOutcome.NotFound
    )
    res match
      case RealDiffPreview.PreviewResult.Unavailable(reason) =>
        assert(reason.nonEmpty)
      case other => fail(s"Expected Unavailable, got $other")
  }

  test("RealDiffPreview: remote unreachable returns Unavailable with honest reason") {
    val call = editCall("/remote/AGENTS.md", "a", "b")
    val io = RealDiffPreview.previewIO(
      call,
      targetDeviceOpt = Some("peer-offline"),
      isSelfDevice = _ => false,
      remoteFetcher = (_, _) => IO.pure(RealDiffPreview.FileReadOutcome.Failed("目标设备 peer-offline 不可达"))
    )
    io.map {
      case Some(RealDiffPreview.PreviewResult.Unavailable(reason)) =>
        assert(reason.contains("peer-offline"), reason)
      case other => fail(s"Expected Unavailable, got $other")
    }
  }

  test("AuthoritativeFiles: default list matches AGENTS.md, Soul.md, User.md, Memory.md and ignores non-list files") {
    val dataRoot = PathUtil.dataRoot.toString.replace("\\", "/")
    assert(AuthoritativeFiles.matchProtected("/workspace/AGENTS.md").isDefined)
    assert(AuthoritativeFiles.matchProtected(s"$dataRoot/Soul.md").isDefined)
    assert(AuthoritativeFiles.matchProtected(s"$dataRoot/User.md").isDefined)
    assert(AuthoritativeFiles.matchProtected(s"$dataRoot/Memory.md").isDefined)
    assert(AuthoritativeFiles.matchProtected("/somewhere/else/Soul.md").isDefined)
    assert(AuthoritativeFiles.matchProtected("/workspace/README.md").isEmpty)
    assert(AuthoritativeFiles.matchProtected("/workspace/.nebflow/agents.md.backup").isEmpty)
  }

  test("AuthoritativeWritePolicy: root Nebula Memory.md index writes are denied pending case validation") {
    val matched = AuthoritativeFiles.matchProtected("~/.stand/Memory.md").get
    val decision = AuthoritativeWritePolicy.decide(AuthoritativeWritePolicy.SessionRole.RootNebula, Some(matched))
    assertEquals(decision, AuthoritativeWritePolicy.WritePolicyDecision.RequireCard(matched))
  }

  test("AuthoritativeFiles: case-insensitive Windows path variants and configurable extra entries match") {
    val base = MemoryPaths.globalBases.head
    assert(AuthoritativeFiles.matchProtected(s"$base\\soul.MD", caseInsensitive = true).isDefined)
    assert(AuthoritativeFiles.matchProtected(s"$base/USER.md", caseInsensitive = true).isDefined)

    val cfg = AuthoritativeFilesConfig.fromJsonOpt(
      Some(Json.arr("/custom/OWNERS.md".asJson, "SECURITY.md".asJson))
    )
    assert(AuthoritativeFiles.matchProtected("/custom/OWNERS.md", cfg).isDefined)
    assert(AuthoritativeFiles.matchProtected("/any/repo/SECURITY.md", cfg).isDefined)
    assert(AuthoritativeFiles.matchProtected("/any/repo/OTHER.md", cfg).isEmpty)
  }

  test("AuthoritativeWritePolicy: non-root sessions require card; root Nebula is exempt with audit") {
    val soulMatch = AuthoritativeFiles.ProtectedMatch("Soul.md", AuthoritativeFiles.ProtectedKind.MemoryFile, "Soul.md")
    val agentsMatch =
      AuthoritativeFiles.ProtectedMatch("AGENTS.md", AuthoritativeFiles.ProtectedKind.AgentsDoc, "AGENTS.md")

    val rootCtx = ToolContext(
      projectRoot = "/workspace",
      depth = 0,
      agentDef = Some(AgentDef(RootAgentIdentity.Name, "root", Nil))
    )
    val delegateCtx = ToolContext(
      projectRoot = "/workspace",
      depth = 1,
      agentDef = Some(AgentDef("worker", "sub", Nil))
    )
    val dispatcherCtx = ToolContext(
      projectRoot = "/workspace",
      depth = 0,
      isDispatcher = true,
      agentDef = Some(AgentDef(RootAgentIdentity.Name, "root", Nil))
    )
    val remoteCtx = ToolContext(
      projectRoot = "/workspace",
      depth = 0,
      isRemoteExec = true,
      agentDef = Some(AgentDef(RootAgentIdentity.Name, "root", Nil))
    )

    assertEquals(
      AuthoritativeWritePolicy.SessionRole.fromToolContext(rootCtx),
      AuthoritativeWritePolicy.SessionRole.RootNebula
    )
    assertEquals(
      AuthoritativeWritePolicy.SessionRole.fromToolContext(delegateCtx),
      AuthoritativeWritePolicy.SessionRole.NonRootAgent
    )
    assertEquals(
      AuthoritativeWritePolicy.SessionRole.fromToolContext(dispatcherCtx),
      AuthoritativeWritePolicy.SessionRole.NonRootAgent
    )
    assertEquals(
      AuthoritativeWritePolicy.SessionRole.fromToolContext(remoteCtx),
      AuthoritativeWritePolicy.SessionRole.NonRootAgent
    )

    assertEquals(
      AuthoritativeWritePolicy.decide(AuthoritativeWritePolicy.SessionRole.RootNebula, Some(soulMatch)),
      AuthoritativeWritePolicy.WritePolicyDecision.AllowWithAudit(soulMatch)
    )
    assertEquals(
      AuthoritativeWritePolicy.decide(AuthoritativeWritePolicy.SessionRole.NonRootAgent, Some(soulMatch)),
      AuthoritativeWritePolicy.WritePolicyDecision.RequireCard(soulMatch)
    )
    assertEquals(
      AuthoritativeWritePolicy.decide(AuthoritativeWritePolicy.SessionRole.NonRootAgent, Some(agentsMatch)),
      AuthoritativeWritePolicy.WritePolicyDecision.RequireCard(agentsMatch)
    )
  }

end AuthoritativeDiffSpec
