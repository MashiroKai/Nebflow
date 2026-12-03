package nebflow.service

import cats.effect.unsafe.implicits.global
import munit.FunSuite
import nebflow.shared.PathUtil

import java.nio.file.{AccessDeniedException, Files}
import scala.collection.mutable.ListBuffer

/**
 * 定向验证（config-acl-selflock 批 2a）：
 *  1. ConfigSnapshot.restoreLatest 快照遍历逐文件容错：单份快照不可读（AccessDeniedException）或
 *     JSON 解析失败时跳过并记 WARN（含文件名与异常类名），继续试更早的快照。
 *  2. 全部快照均不可用时走「无可用快照」路径（返回 false，不抛异常）。
 *  3. 当前配置不可读（AccessDeniedException）时不得被判成「内容损坏」，如实报「不可读」及原因，
 *     不进入快照覆盖流程。
 */
class ConfigSnapshotFaultToleranceSpec extends FunSuite:

  private var prevRoot: os.Path = os.Path("/tmp")
  private var home: os.Path = os.Path("/tmp")

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    prevRoot = PathUtil.dataRoot
    home = os.Path(Files.createTempDirectory("nb-snap-fault"))
    PathUtil.setDataRoot(home)
    os.makeDir.all(home / "backups")

  override def afterEach(context: AfterEach): Unit =
    PathUtil.setDataRoot(prevRoot)
    try os.remove.all(home)
    catch case _: Exception => ()
    super.afterEach(context)

  private def configPath: os.Path = PathUtil.configJsonWritePath(home)

  private def writeSnap(ts: String, content: String): os.Path =
    val p = home / "backups" / s"${configPath.last}.$ts"
    os.write.over(p, content)
    p

  test("2a-1 最新快照不可读(AccessDeniedException)时跳过并记WARN，继续恢复更早的有效快照"):
    os.write.over(configPath, "{ invalid json")
    val badSnap = writeSnap("20261202-154430", "{}")
    val goodSnap = writeSnap("20261202-092158", """{"llm":{"providers":{}}}""")
    val warns = ListBuffer.empty[String]

    val res = ConfigSnapshot
      .restoreLatestWith(
        readText = p =>
          if p == badSnap then throw new AccessDeniedException(p.toString)
          else os.read(p),
        warn = msg => warns += msg
      )
      .unsafeRunSync()

    assertEquals(res.restored, true, "must fall back to earlier valid snapshot")
    assertEquals(res.unreadableConfig, false)
    assert(os.read(configPath).contains("providers"), "config must be restored from goodSnap")
    assert(
      warns.exists(w => w.contains(badSnap.last) && w.contains("AccessDeniedException")),
      s"WARN must mention snapshot filename and AccessDeniedException, got: ${warns.toList}"
    )

  test("2a-2 最新快照解析失败(非JSON)时跳过并记WARN，继续恢复更早的有效快照"):
    os.write.over(configPath, "{ invalid json")
    val badSnap = writeSnap("20261202-154430", "not valid json {{{")
    val goodSnap = writeSnap("20261202-092158", """{"llm":{"providers":{}}}""")
    val warns = ListBuffer.empty[String]

    val res = ConfigSnapshot
      .restoreLatestWith(
        readText = p => os.read(p),
        warn = msg => warns += msg
      )
      .unsafeRunSync()

    assertEquals(res.restored, true, "must fall back to earlier valid snapshot when latest fails to parse")
    assert(os.read(configPath).contains("providers"), "config must be restored from goodSnap")
    assert(
      warns.exists(w => w.contains(badSnap.last) && w.contains("ParsingFailure")),
      s"WARN must mention snapshot filename and ParsingFailure, got: ${warns.toList}"
    )

  test("2a-3 所有快照均不可读或损坏时返回 false 且不抛异常"):
    os.write.over(configPath, "{ invalid json")
    val s1 = writeSnap("20261202-154430", "{}")
    val s2 = writeSnap("20261202-092158", "bad json")
    val warns = ListBuffer.empty[String]

    val res = ConfigSnapshot
      .restoreLatestWith(
        readText = p =>
          if p == s1 then throw new AccessDeniedException(p.toString)
          else os.read(p),
        warn = msg => warns += msg
      )
      .unsafeRunSync()

    assertEquals(res.restored, false, "all-failed snapshots must return false cleanly")
    assertEquals(warns.size, 2, s"both failed snapshots must emit WARN, got: ${warns.toList}")

  test("2a-4 当前配置不可读(AccessDeniedException)不得判为损坏，不覆盖配置且如实报不可读"):
    os.write.over(configPath, """{"sentinel":"keep-me"}""")
    writeSnap("20261202-092158", """{"sentinel":"old-snap"}""")
    val warns = ListBuffer.empty[String]

    val res = ConfigSnapshot
      .restoreLatestWith(
        readText = p =>
          if p == configPath then throw new AccessDeniedException(p.toString)
          else os.read(p),
        warn = msg => warns += msg
      )
      .unsafeRunSync()

    assertEquals(res.restored, false, "unreadable current config must NOT trigger snapshot overwrite")
    assertEquals(res.unreadableConfig, true, "must flag config as unreadable, not corrupt")
    assert(os.read(configPath).contains("keep-me"), "current config must remain untouched")
    assert(
      warns.exists(w => w.contains("不可读") || w.toLowerCase.contains("unreadable")) &&
        warns.exists(_.contains("AccessDeniedException")),
      s"WARN must honestly report unreadable + AccessDeniedException, got: ${warns.toList}"
    )
