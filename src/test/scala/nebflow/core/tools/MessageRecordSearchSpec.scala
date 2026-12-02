package nebflow.core.tools

import cats.effect.unsafe.implicits.global
import io.circe.{JsonObject, Json}
import io.circe.syntax.*
import munit.FunSuite

/**
 * message_record_search（ask 工具面）进程内化回归钉（作者令 2026-12-01：
 * 不再依赖 resolveToolPath 外部脚本查找，「找不到脚本」故障整体消失）。
 *
 * 定向负控（brief 纪律）：
 *   ① 旧 systemprop（legacy）+ 脚本缺席 → 仍显式报 "stand-recall CLI not found"（基点保留）；
 *   ② 进程内 + 无库 → 显式报错，绝不静默空结果；
 *   ③ 进程内 + 有库 → Right(JSON) 且命中 ≥1（引擎 e2e 由 RecallEngineSpec 承担）。
 */
class MessageRecordSearchSpec extends FunSuite:

  private val T0: Long = 1764568800000L

  private def msg(role: String, text: String, ts: Long): String =
    s"""{"role":"$role","content":${Json.fromString(text).noSpaces},"timestamp":$ts}"""

  private def seedAndIndex(root: os.Path): Unit =
    val sessions = root / "sessions"
    os.makeDir.all(sessions)
    os.write(sessions / "mrs-main.json", "[" + msg("user", "记忆检索探针：聚变堆第一壁材料裁定", T0) + "]")
    os.write(
      sessions / "_index.json",
      s"""{"activeId":"mrs-main","sessions":[{"agentName":"Nebula","id":"mrs-main","name":"MRS 测试主会话","createdAt":$T0,"updatedAt":${T0 + 1L},"hasUnread":false}],"folders":[]}"""
    )
    val _ = nebflow.core.RecallEngine.update(root, source = "auto")

  private def withDataRoot[A](root: os.Path)(test: => A): A =
    val original = nebflow.shared.PathUtil.dataRoot
    nebflow.shared.PathUtil.setDataRoot(root)
    try test
    finally nebflow.shared.PathUtil.setDataRoot(original)

  private def callQuery(q: String) =
    MessageRecordSearchTool
      .call(JsonObject("query" -> Json.fromString(q), "limit" -> 5.asJson), ToolContext(projectRoot = os.pwd.toString))
      .unsafeRunSync()

  private def withProp[A](value: Option[String])(test: => A): A =
    val original = sys.props.get("nebflow.memoryRecall.toolPath")
    value match
      case Some(v) => sys.props("nebflow.memoryRecall.toolPath") = v
      case None => sys.props.remove("nebflow.memoryRecall.toolPath")
    try test
    finally
      original match
        case Some(v) => sys.props("nebflow.memoryRecall.toolPath") = v
        case None => sys.props.remove("nebflow.memoryRecall.toolPath")

  test("负控①：legacy systemprop 在场而脚本缺席 → 显式 stand-recall CLI not found（基点保留）") {
    withProp(Some("D:/nonexistent/stand-recall-nowhere")) {
      // 掐掉 <cwd>/tools 兜底候选（否则仓根真脚本命中，legacy 路径可达）
      val originalUserDir = sys.props("user.dir")
      sys.props("user.dir") = os.pwd.toString + "/nonexistent-cwd"
      try
        val err = callQuery("聚变堆") match
          case Left(te) => te
          case Right(_) => fail("应为 Left")
        assert(err.message.contains("stand-recall CLI not found"), err.message)
      finally sys.props("user.dir") = originalUserDir
    }
  }

  test("负控②：进程内 + 库缺失 → 显式报错不静默空结果") {
    val tmp = os.temp.dir(prefix = "nb-mrs-empty-")
    try
      withProp(None) {
        withDataRoot(tmp) {
          val err = callQuery("聚变堆") match
            case Left(te) => te
            case Right(_) => fail("应为 Left")
          assert(err.message.contains("history index not found"), err.message)
          assert(err.message.contains("stand recall --update"), err.message)
        }
      }
    finally os.remove.all(tmp)
  }

  test("负控③：进程内 + 已建库 → Right(JSON) 命中 ≥1，形状与脚本 --json 一致") {
    val tmp = os.temp.dir(prefix = "nb-mrs-hit-")
    try
      withProp(None) {
        withDataRoot(tmp) {
          seedAndIndex(tmp)
          val res = callQuery("聚变堆")
          val out: String = res match
            case Right(v) => v
            case Left(e) => fail(s"应为 Right: ${e.message}")
          val json = io.circe.parser.parse(out) match
            case Right(j) => j
            case Left(e) => fail(s"JSON 解析失败: $e / $out")
          val arr = json.asArray.getOrElse(fail("必须是数组"))
          assert(arr.size >= 1)
          val keys = arr.head.asObject.get.keys.toVector
          assert(keys.contains("text") && keys.contains("neighbors") && keys.contains("session_id"))
          val hit = arr.head.hcursor.downField("text").as[String].toOption.getOrElse("")
          assert(hit.contains("聚变堆"), hit)
        }
      }
    finally os.remove.all(tmp)
  }
end MessageRecordSearchSpec
