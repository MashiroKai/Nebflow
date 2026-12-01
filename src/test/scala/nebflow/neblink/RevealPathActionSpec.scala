package nebflow.neblink

import cats.effect.unsafe.implicits.global
import io.circe.JsonObject
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.neblink.misc.RevealPathAction
import nebflow.shared.PathUtil

import java.nio.file.Files

/**
 * Pop 文件卡「在所在设备的文件浏览器中打开」远端腿**对端面** spec
 * （pop-file-card-ctx 批 2026-12-01；作者令逐字「支持在所在设备的文件浏览器打开」）。
 *
 * 钉面（设备通道报文与对端处理逻辑——离线可判的全部判据；两台真机的端到端
 * 执行不在 CI 面，见交付报告「未真机验证」申报）：
 *   - 报文判据：`path` 必带且**绝对**（相对路径在接收端没有意义）⇒ 缺参/相对一律
 *     Left 可读原因——发送侧不会拿到静默成功；
 *   - 白名单闸（对端共享白名单 = Pop 跨设备引用同一张表）：白名单根外零执行零
 *     回执（Left 原文 = EgressWhitelist 拒绝语）；uploads 根内放行；
 *   - 路径判据闸（nf-file 同一阶梯）：目录（非常规文件）`not-a-file:`、不存在的
 *     路径 `not-found:` —— 前缀稳定，发送侧据其分档；
 *   - dryRun 放行回执：`ok/exists/dryRun` 三键 + platform/target/path（真实文件，
 *     **零进程执行**）；`path` = realpath（/var ⇄ /private/var 同一文件的坑不复发）；
 *   - `unsupported-platform` 前缀 = 对端无打开器的稳定信号（打开器注入面在
 *     RevealPath.opener —— 真实起进程的执行腿不在本 spec，与 RevealPathSpec 同判）。
 */
class RevealPathActionSpec extends CatsEffectSuite:

  private var savedRoot: os.Path = null
  private var tmp: os.Path = null

  override def beforeEach(context: munit.BeforeEach): Unit =
    savedRoot = PathUtil.dataRoot
    tmp = os.Path(Files.createTempDirectory("nb-reveal-action"))
    PathUtil.setDataRoot(tmp)

  override def afterEach(context: munit.AfterEach): Unit =
    PathUtil.setDataRoot(savedRoot)
    os.remove.all(tmp)

  private def handle(params: JsonObject) = RevealPathAction.handle(params).unsafeRunSync()

  test("报文判据：缺 path / 相对 path 一律 Left 可读原因（发送侧不会拿到静默成功）") {
    val missing = handle(JsonObject.empty)
    assert(missing.isLeft)
    assert(clue(missing).swap.toOption.get.contains("requires a non-empty 'path'"))
    val relative = handle(JsonObject("path" -> "rel/child/file.md".asJson))
    assert(relative.isLeft)
    assert(clue(relative).swap.toOption.get.contains("requires an absolute 'path'"))
  }

  test("白名单闸：uploads 根外零执行零回执（对端共享白名单 = Pop 跨设备引用同一张表）") {
    val outside = tmp / "outside.txt"
    os.write.over(outside, "no")
    val denied = handle(JsonObject("path" -> outside.toString.asJson))
    assert(denied.isLeft)
    assert(clue(denied).swap.toOption.get.contains("outside the device share whitelist"))
  }

  test("uploads 根内：目录 ⇒ not-found: 前缀（阶梯的非常规文件与不存在同一出口）；不存在的路径 ⇒ not-found: 前缀") {
    val uploads = tmp / "uploads"
    os.makeDir.all(uploads / "reveal-spec")
    val dir = handle(JsonObject("path" -> (uploads / "reveal-spec").toString.asJson))
    assert(dir.isLeft)
    assert(clue(dir).swap.toOption.get.startsWith("not-found:"))
    val ghost = handle(JsonObject("path" -> (uploads / "reveal-spec" / "ghost.md").toString.asJson))
    assert(ghost.isLeft)
    assert(clue(ghost).swap.toOption.get.startsWith("not-found:"))
  }

  test("dryRun 放行回执：ok/exists/dryRun + platform/target/path（realpath），零进程执行") {
    val uploads = tmp / "uploads"
    os.makeDir.all(uploads / "reveal-spec")
    val file = uploads / "reveal-spec" / "把 报告 (终版).md"
    os.write.over(file, "# fixture\n")
    val reply = handle(JsonObject("path" -> file.toString.asJson, "dryRun" -> true.asJson))
    val json = reply match
      case Left(err) => fail(s"unexpected refusal: $err")
      case Right(json) => json
    assertEquals(json.hcursor.get[Boolean]("ok").toOption, Some(true))
    assertEquals(json.hcursor.get[Boolean]("exists").toOption, Some(true))
    assertEquals(json.hcursor.get[Boolean]("dryRun").toOption, Some(true))
    assert(json.hcursor.get[String]("platform").toOption.nonEmpty)
    assert(json.hcursor.get[String]("target").toOption.nonEmpty)
    assertEquals(
      json.hcursor.get[String]("path").toOption,
      Some(file.toNIO.toRealPath().toString)
    )
  }

  test("UnsupportedPrefix 稳定：对端无打开器的 Left 必带该前缀（发送侧据此给显式文案）") {
    // 前缀即发送侧判据（RemoteExecutor/RevealPathRoutes.classifyPeerRevealError）：
    // 本断言钉「改前缀必须过两处 spec」——防静默文案降级。
    assert(RevealPathAction.UnsupportedPrefix == "unsupported-platform")
  }
end RevealPathActionSpec
