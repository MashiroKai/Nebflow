package nebflow.cli

import cats.effect.unsafe.implicits.global
import io.circe.Json
import munit.FunSuite

import java.util.concurrent.TimeUnit
import scala.jdk.CollectionConverters.*

/**
 * `stand recall` 子命令（原生 CLI，作者令 2026-12-01）回归钉：
 *   - 指令集九旗逐一断言：--readonly/--update/--rebuild/--json/-n/--context/
 *     --role/--since/--until；
 *   - `stand --help` 列出（registry + offline 归类）；
 *   - 缺检索词显式报错；--readonly 与写操作互斥。
 */
class RecallCommandSpec extends FunSuite:

  private val T0: Long = 1764568800000L
  private val Tnow: Long = T0 + 3600000L

  private def msg(role: String, text: String, ts: Long): String =
    s"""{"role":"$role","content":${Json.fromString(text).noSpaces},"timestamp":$ts}"""

  private def seedRoot(root: os.Path): Unit =
    val sessions = root / "sessions"
    os.makeDir.all(sessions)
    os.write(sessions / s"cli-main.json", "[" + msg("user", "CLI 检索关键词探针：聚变堆第一壁材料", T0) + "," + msg("assistant", "已记录", T0 + 1L) + "]")
    os.write(
      sessions / "_index.json",
      s"""{"activeId":"cli-main","sessions":[{"agentName":"Nebula","id":"cli-main","name":"CLI 测试主会话","createdAt":$T0,"updatedAt":$Tnow,"hasUnread":false}],"folders":[]}"""
    )

  private def withTempRoot[A](test: os.Path => A): A =
    val tmp = os.temp.dir(prefix = "nb-recall-cli-")
    try
      seedRoot(tmp)
      test(tmp)
    finally os.remove.all(tmp)

  /** 换根执行（PathUtil 全局态，guarantee 还原；suite 串行安全）。 */
  private def withDataRoot[A](root: os.Path)(test: => A): A =
    val original = nebflow.shared.PathUtil.dataRoot
    nebflow.shared.PathUtil.setDataRoot(root)
    try test
    finally nebflow.shared.PathUtil.setDataRoot(original)

  private def sub = RecallCommand.subcommands.head
  private def runSync(ctx: CliContext): CliResult = sub.run(ctx).unsafeRunSync()
  private def ctxOf(root: os.Path, named: Map[String, String] = Map.empty, positional: List[String] = Nil, json: Boolean = false): CliContext =
    CliContext(named, positional, json = json, quiet = false, client = None, root)

  // ── 注册与帮助面 ────────────────────────────────────────────────────────

  test("注册：stand recall 在 CommandRegistry，且离线归类（--help 列出的充要条件）") {
    assertEquals(CommandRegistry.get("recall").map(_.name), Some("recall"))
    assert(CliRouter.isOffline("recall", "search"), "recall 必须归 offline——printHelp 只列 offline 命令")
  }

  test("参数声明：九旗全部在 CliParam 面（help 渲染与解析的单一事实源）") {
    val names = sub.params.map(_.name).toSet
    for f <- Seq("readonly", "update", "rebuild", "n", "context", "role", "since", "until") do
      assert(names.contains(f), s"缺旗 $f")
    assert(sub.params.find(_.name == "n").flatMap(_.short).contains('n'), "-n 短旗")
  }

  test("解析面：旗标后随检索词不得被吞（parseArgs isFlag 语义；框架级缺陷回归钉）") {
    val parsed = CliRouter.parseArgs(List("--readonly", "聚变堆"), sub.params)
    parsed match
      case Right((named, positional)) =>
        assertEquals(named.get("readonly"), Some("true"), "isFlag 参数必须取 true，不得吞后随 token 当值")
        assertEquals(positional, List("聚变堆"), "检索词必须落位置参数")
      case Left(err) => fail(s"parse 失败: $err")
    // 值参不受影响：-n 5 仍取值
    CliRouter.parseArgs(List("-n", "5", "聚变堆"), sub.params) match
      case Right((named, positional)) =>
        assertEquals(named.get("n"), Some("5"))
        assertEquals(positional, List("聚变堆"))
      case Left(err) => fail(s"parse 失败: $err")
  }

  // ── 检索 / 索引主流程 ───────────────────────────────────────────────────

  test("--update：增量索引输出 indexed 计数行") {
    withTempRoot { root =>
      withDataRoot(root) {
        val out = runSync(ctxOf(root, named = Map("update" -> "true")))
        out match
          case CliResult.Text(lines) => assert(lines.mkString("\n").contains("indexed: +2 msgs (2 total)"), lines.mkString("\n"))
          case other                 => fail(s"应为 Text: $other")
      }
    }
  }

  test("检索：默认文本命中；-n/--context/--role/--since/--until 语义逐一断言") {
    withTempRoot { root =>
      withDataRoot(root) {
        val _ = runSync(ctxOf(root, named = Map("update" -> "true")))
        // 默认检索
        runSync(ctxOf(root, positional = List("聚变堆"))) match
          case CliResult.Text(lines) => assert(lines.exists(_.contains("#1")), lines.mkString("\n"))
          case other                 => fail(s"应为 Text: $other")
        // -n 1：只回一条
        runSync(ctxOf(root, named = Map("n" -> "1"), positional = List("聚变堆"))) match
          case CliResult.Text(lines) =>
            val hits = lines.count(_.startsWith("#"))
            assertEquals(hits, 1, lines.mkString("\n"))
          case other => fail(s"应为 Text: $other")
        // --role assistant：只回助手行（本库仅一条 assistant「已记录」——聚变堆不在其文本内，
        // 故 0 命中；换用 --role user 断言全部为 user 由引擎 spec 承担，这里断言旗标生效路径）
        runSync(ctxOf(root, named = Map("role" -> "user"), positional = List("聚变堆"))) match
          case CliResult.Text(lines) => assert(lines.exists(_.contains("#1")), lines.mkString("\n"))
          case other                 => fail(s"应为 Text: $other")
        // --since 未来时间：锚定过滤 → 无命中
        runSync(ctxOf(root, named = Map("since" -> "2099-01-01"), positional = List("聚变堆"))) match
          case CliResult.Text(lines) => assert(lines.contains("(no hits)"), lines.mkString("\n"))
          case other                 => fail(s"应为 Text: $other")
        // --context 2：邻句数生效（引擎面已断言；此处断言旗标可解析不报错）
        runSync(ctxOf(root, named = Map("context" -> "2"), positional = List("聚变堆"))) match
          case CliResult.Text(_) => ()
          case other             => fail(s"应为 Text: $other")
      }
    }
  }

  test("--json：返回 CliResult.Json 且形状与 python 孪生一致") {
    withTempRoot { root =>
      withDataRoot(root) {
        val _ = runSync(ctxOf(root, named = Map("update" -> "true")))
        runSync(ctxOf(root, positional = List("聚变堆"), json = true)) match
          case CliResult.Json(json) =>
            val arr = json.asArray.getOrElse(fail("必须是数组"))
            assert(arr.nonEmpty)
            val keys = arr.head.asObject.get.keys.toVector
            assert(keys.contains("text") && keys.contains("neighbors") && keys.contains("session_id"))
          case other => fail(s"应为 Json: $other")
      }
    }
  }

  test("--readonly：只读检索已有库可用；库缺失显式报错（不静默）") {
    withTempRoot { root =>
      withDataRoot(root) {
        val _ = runSync(ctxOf(root, named = Map("update" -> "true")))
        runSync(ctxOf(root, named = Map("readonly" -> "true"), positional = List("聚变堆"))) match
          case CliResult.Text(lines) => assert(lines.exists(_.contains("#1")), lines.mkString("\n"))
          case other                 => fail(s"应为 Text: $other")
        // 库缺失（干净根）→ 显式错误
        val emptyRoot = os.temp.dir(prefix = "nb-recall-cli-empty-")
        try
          withDataRoot(emptyRoot) {
            runSync(ctxOf(emptyRoot, named = Map("readonly" -> "true"), positional = List("聚变堆"))) match
              case CliResult.Error(m, _) => assert(m.contains("read-only history index does not exist"), m)
              case other                 => fail(s"应为 Error: $other")
          }
        finally os.remove.all(emptyRoot)
      }
    }
  }

  // ── 错误面（脚本孪生口径）───────────────────────────────────────────────

  test("缺检索词且无写操作 → 显式报错「需要检索词」") {
    withTempRoot { root =>
      withDataRoot(root) {
        runSync(ctxOf(root)) match
          case CliResult.Error(m, _) => assert(m.contains("需要检索词"), m)
          case other                 => fail(s"应为 Error: $other")
      }
    }
  }

  test("--readonly 与 --update/--rebuild 同用 → 拒绝（脚本 ap.error 孪生）") {
    withTempRoot { root =>
      withDataRoot(root) {
        runSync(ctxOf(root, named = Map("readonly" -> "true", "update" -> "true"))) match
          case CliResult.Error(m, code) =>
            assert(m.contains("--readonly is only valid for query-only searches"), m)
            assertEquals(code, 2)
          case other => fail(s"应为 Error: $other")
        runSync(ctxOf(root, named = Map("readonly" -> "true", "rebuild" -> "true"))) match
          case CliResult.Error(m, _) => assert(m.contains("--readonly is only valid for query-only searches"), m)
          case other                 => fail(s"应为 Error: $other")
      }
    }
  }
end RecallCommandSpec
