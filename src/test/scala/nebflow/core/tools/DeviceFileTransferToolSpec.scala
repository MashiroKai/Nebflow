package nebflow.core.tools

import cats.effect.IO
import io.circe.JsonObject
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.actor.{AgentDef, RootAgentIdentity}
import nebflow.agent.AgentCore

/**
 * DeviceFileTransferTool 授权面与参数闸（agent 跨设备文件传输批 #3425）。
 *
 * 覆盖：根会话专属（三层授权面的静态断言 + isRootAgent 身份闸动态断言）、op 词表、
 * 参数预检（缺 device / 缺 paths / 相对路径拒 / 缺落点 / 非法 onConflict）。
 * 动态断言全部走**参数预检路径**——它们在触达 DeviceXferService（生产数据根/名册）
 * 之前就显式失败，本 spec 零生产副作用；端到端行为面在 [[DeviceXferServiceSpec]]。
 */
class DeviceFileTransferToolSpec extends CatsEffectSuite:

  private val tool = DeviceFileTransferTool

  /** Nebula 本体根会话（isRootAgent 判据 = name=="Nebula" && depth==0，单点）。 */
  private def rootCtx: ToolContext =
    ToolContext(
      projectRoot = "",
      agentDef = Some(AgentDef(name = RootAgentIdentity.Name, description = "", tools = Nil)),
      depth = 0
    )

  private def plainCtx: ToolContext = ToolContext(projectRoot = "")

  private def call(input: JsonObject, ctx: ToolContext): Either[ToolError, String] =
    tool.call(input, ctx).unsafeRunSync()

  // ---------- 静态授权面（三层） ----------

  test("authorization face: registered, root-orchestration empowered, escape-proof, never remoteable") {
    assertEquals(ToolRegistry.TOOL_MAP.contains("DeviceFileTransfer"), true, "must be registered")
    assertEquals(
      AgentCore.RootOrchestrationTools.contains("DeviceFileTransfer"),
      true,
      "real empowerment = RootOrchestrationTools (SendMessage precedent)"
    )
    assertEquals(
      AgentCore.RootExclusiveTools.contains("DeviceFileTransfer"),
      true,
      "agent.json / plugin declarations (incl. \"*\") must not grant it to non-root identities"
    )
    assertEquals(
      AgentCore.RootOrchestrationToolsExpectedSize,
      AgentCore.RootOrchestrationTools.size,
      "expected-size guard must track the set exactly"
    )
    assertEquals(
      RemoteExecutor.remoteableTools.contains("DeviceFileTransfer"),
      false,
      "the transfer orchestrator must never ride the remote tool dispatch face"
    )
  }

  test("root-only gate: a non-root session is refused with XFER_ROOT_ONLY") {
    val out = call(JsonObject("op" -> "status".asJson, "transferId" -> "t".asJson), plainCtx)
    out.fold(err => assert(err.message.contains("XFER_ROOT_ONLY")), r => fail(s"expected refusal, got $r"))
  }

  // ---------- op 词表与参数预检（均在触达服务之前显式失败） ----------

  test("unknown op is refused with the word table") {
    val out = call(JsonObject("op" -> "teleport".asJson), rootCtx)
    out.fold(err => assert(err.message.contains("push, pull, status, cancel")), r => fail(s"expected refusal, got $r"))
  }

  test("push without paths is refused") {
    val out = call(JsonObject("op" -> "push".asJson, "device" -> "X".asJson), rootCtx)
    out.fold(err => assert(err.message.contains("paths")), r => fail(s"expected refusal, got $r"))
  }

  test("push with a relative source path is refused (absolute or project: only)") {
    val out = call(
      JsonObject(
        "op" -> "push".asJson,
        "device" -> "X".asJson,
        "paths" -> io.circe.Json.arr("relative/file.txt".asJson)
      ),
      rootCtx
    )
    out.fold(err => assert(err.message.contains("ABSOLUTE")), r => fail(s"expected refusal, got $r"))
  }

  test("push without remotePath is refused") {
    val out = call(
      JsonObject(
        "op" -> "push".asJson,
        "device" -> "X".asJson,
        "paths" -> io.circe.Json
          .arr(java.nio.file.Paths.get(java.lang.System.getProperty("java.io.tmpdir")).resolve("a.bin").toString.asJson)
      ),
      rootCtx
    )
    out.fold(err => assert(err.message.contains("remotePath"), err.message), r => fail(s"expected refusal, got $r"))
  }

  test("pull without a local targetPath is refused") {
    val out = call(
      JsonObject("op" -> "pull".asJson, "device" -> "X".asJson, "remotePath" -> "/remote/a.bin".asJson),
      rootCtx
    )
    out.fold(err => assert(err.message.contains("targetPath")), r => fail(s"expected refusal, got $r"))
  }

  test("invalid onConflict is refused with the policy word table") {
    val out = call(
      JsonObject(
        "op" -> "push".asJson,
        "device" -> "X".asJson,
        "paths" -> io.circe.Json.arr(
          java.nio.file.Paths.get(java.lang.System.getProperty("java.io.tmpdir")).resolve("a.bin").toString.asJson
        ),
        "remotePath" -> "/remote/a.bin".asJson,
        "onConflict" -> "clobber".asJson
      ),
      rootCtx
    )
    out.fold(err => assert(err.message.contains("fail, overwrite, autoRename")), r => fail(s"expected refusal, got $r"))
  }

  test("description and inputSchema expose timeout and auto-background semantics") {
    val props = tool.inputSchema("properties").flatMap(_.asObject).getOrElse(fail("missing properties"))
    assert(props.contains("timeout"), "inputSchema must expose optional timeout parameter")
    assert(tool.description.contains("foreground wait budget"), "description must document foreground wait budget")
    assert(
      tool.description.contains("status` and `cancel` never auto-background"),
      "description must document status/cancel non-backgrounding"
    )
  }

end DeviceFileTransferToolSpec
