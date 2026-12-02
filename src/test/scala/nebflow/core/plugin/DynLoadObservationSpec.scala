package nebflow.core.plugin

import munit.FunSuite
import nebflow.shared.PathUtil

import java.nio.file.Files

/**
 * dynload-layer2 阶段 1（纯观测面）判据——作者 02:22「两层」令 + 08:27「插件为
 * 单位」裁定：记录「通告/装配了哪些插件挂载、模型是否真实调用动态面工具」，
 * 零 wire 行为变化。
 *
 * 负控口径（两步红法）：`DynLoadObservation` 与其两个插桩点（buildToolPlan 基线
 * 观测 / 工具执行腿调用观测）在本批基点 `2ce1d21de` 上**不存在**——同一断言在
 * 基点上红（编译期：符号缺失；行为期：事件文件零增长）。本 spec 全绿 = 阶段 1
 * 观测面成立；红 = 观测面被改坏。
 */
class DynLoadObservationSpec extends FunSuite:

  private def withTempDataRoot[A](body: => A): A =
    val temp = Files.createTempDirectory("dynload-observe-spec")
    val prev = PathUtil.dataRoot
    PathUtil.setDataRoot(os.Path(temp.toString))
    try body
    finally
      PathUtil.setDataRoot(prev)
      ()

  private def eventsFile = PathUtil.dataRoot / "logs" / "dynload-events.jsonl"

  private def readLines(): List[String] =
    if os.exists(eventsFile) then os.read(eventsFile).linesIterator.toList.filter(_.nonEmpty) else Nil

  test("event: append-only jsonl 落盘 + 判据键齐全（ts/event/sessionId/detail）"):
    withTempDataRoot {
      DynLoadObservation.event(
        DynLoadObservation.DynamicToolCall,
        "sess-1",
        Map("tool" -> "browser_open", "ok" -> "true")
      )
      val lines = readLines()
      assertEquals(lines.size, 1, "一条事件一行")
      val json = io.circe.parser.parse(lines.head).getOrElse(fail("事件行必须是合法 JSON"))
      assertEquals(json.hcursor.downField("event").as[String].getOrElse("?"), DynLoadObservation.DynamicToolCall)
      assertEquals(json.hcursor.downField("sessionId").as[String].getOrElse("?"), "sess-1")
      assertEquals(json.hcursor.downField("tool").as[String].getOrElse("?"), "browser_open")
      assert(json.hcursor.downField("ts").as[Long].isRight, "ts 必须在")
    }

  test("observeSessionMounts: 集合变化才落事件——同集重复装配零噪声，变更才第二条"):
    withTempDataRoot {
      DynLoadObservation.resetForSpec()
      // 首次：空集不落事件（空挂载 = 无信息量）
      DynLoadObservation.observeSessionMounts("sess-2", Nil)
      assertEquals(readLines().size, 0, "空集不落事件")
      // 首次非空：落一条
      DynLoadObservation.observeSessionMounts("sess-2", List("plugin_browser-use_engine"))
      assertEquals(readLines().size, 1, "首次非空集落一条 observed-mounts")
      // 同集重复（每腿重复装配）：零噪声
      DynLoadObservation.observeSessionMounts("sess-2", List("plugin_browser-use_engine"))
      assertEquals(readLines().size, 1, "同集重复不落事件（单调幂等判重）")
      // 键序无关：同集不同序 = 同一签名
      DynLoadObservation.observeSessionMounts("sess-2", List("plugin_browser-use_engine", "plugin_x_mcp"))
      DynLoadObservation.observeSessionMounts("sess-2", List("plugin_x_mcp", "plugin_browser-use_engine"))
      assertEquals(readLines().size, 2, "扩集落第二条；键序不敏感")
      // 回落（卸载形态——本批不做，观测如实记）也落事件
      DynLoadObservation.observeSessionMounts("sess-2", List("plugin_browser-use_engine"))
      assertEquals(readLines().size, 3, "缩集如实落事件（观测不撒谎）")
      val third = io.circe.parser.parse(readLines()(2)).getOrElse(fail("parse"))
      assert(third.hcursor.downField("previous").as[String].isRight, "变更事件携带 previous 签名")
    }

  test("isDynamicFaceTool: plugin MCP 前缀/引擎动词命中；基础面工具不命中"):
    assert(DynLoadObservation.isDynamicFaceTool("mcp__plugin_browser-use_default__navigate"))
    assert(DynLoadObservation.isDynamicFaceTool("browser_open"), "引擎动词（browser-use 九动词）命中")
    assert(!DynLoadObservation.isDynamicFaceTool("Bash"), "基础面工具不命中")
    assert(!DynLoadObservation.isDynamicFaceTool("WebSearch"), "builtin 白名单件不算动态面（调用级不可区分）")
    assert(!DynLoadObservation.isDynamicFaceTool("mcp__other__tool"), "非 plugin 前缀不命中")

end DynLoadObservationSpec
