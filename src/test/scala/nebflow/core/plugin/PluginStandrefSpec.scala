package nebflow.core.plugin

import cats.effect.IO
import munit.CatsEffectSuite
import nebflow.shared.{Branding, PathUtil}

import scala.concurrent.duration.*

/**
 * standref 指针面 spec（生产切换读写封口批 2026-11-30，#3475 续席）：
 * 指针解析（plugin.dir = 版本树叶）/ 同名真目录影没（不构成第二候选、不触发重名
 * 全拒）/ 悬空·坏指针·stem 错配显式拒载（绝不静默缺席）/ 翻转即重扫 / 双指针重名
 * 全拒 / plugins.removed 墓碑按指针名过滤 / 协议标记（引擎写、缺则重写）/ 版本树
 * 损坏经重扫显式拒载（缓存签名含 plugins/ 之外的目标树）。
 * 隔离 dataRoot（PluginRegistrySpec 先例；Test/parallelExecution=false 串行）。
 */
class PluginStandrefSpec extends CatsEffectSuite:

  override val munitIOTimeout: FiniteDuration = 60.seconds

  private val tempRoot: os.Path = os.pwd / "target" / "test-plugin-standref"
  private val originalRoot = PathUtil.dataRoot

  PathUtil.setDataRoot(tempRoot)
  os.remove.all(tempRoot)
  os.makeDir.all(tempRoot)
  os.makeDir.all(tempRoot / "plugins")
  os.write.over(tempRoot / Branding.configFileName, "{}")

  override def afterAll(): Unit =
    PathUtil.setDataRoot(originalRoot)

  private def markerPath: os.Path = tempRoot / ".stand-plugins-protocol.json"

  private def scan: IO[List[PluginRegistry.PluginDef]] = PluginRegistry.scan()

  private def rejectedNames: IO[Map[String, String]] =
    PluginRegistry.listWithRejected().map { case (_, rej) => rej.toMap }

  private def reset: IO[Unit] = IO {
    os.write.over(tempRoot / Branding.configFileName, "{}")
    PluginRegistry.invalidateCache()
  }

  /** 版本树：plugins-versions/<stem>/<tag>/<stem>/（CLI 同构布局：stamp 目录 + 身份叶）。 */
  private def makeVersionTree(stem: String, manifestName: String, version: String, tag: String): os.Path =
    val leaf = tempRoot / PluginRegistry.StandrefVersionsDir / stem / tag / stem
    os.makeDir.all(leaf)
    os.write.over(
      leaf / "plugin.json",
      s"""{"$$schema":"${PluginRegistry.CanonicalSchema}","name":"$manifestName","version":"$version","description":"standref fixture"}"""
    )
    os.makeDir.all(leaf / "skills" / "main")
    os.write.over(leaf / "skills" / "main" / "SKILL.md", "---\nname: main\ndescription: main skill\n---\n# main\n")
    leaf

  private def writeSidecar(stem: String, rel: String): Unit =
    os.write.over(
      tempRoot / "plugins" / s"$stem.standref",
      s"""{"v":1,"target":"$rel","version":"1","at":"2026-11-30T00:00:00Z"}"""
    )

  test("standref 指针解析：plugin.dir = 版本树叶目录，resolve 可达") {
    for
      _ <- reset
      leaf = makeVersionTree("p-resolve", "p-resolve", "1.0.0", "t1")
      _ <- IO(writeSidecar("p-resolve", "plugins-versions/p-resolve/t1/p-resolve"))
      defs <- scan
      found = defs.find(_.name == "p-resolve")
      _ <- IO(assert(found.isDefined, s"pointer plugin must load, got ${defs.map(_.name)}"))
      _ <- IO(assert(os.Path(found.get.dir) == leaf, s"dir must be the version leaf, got ${found.get.dir}"))
      resolved <- PluginRegistry.resolve("p-resolve")
    yield assert(resolved.isRight, "resolve must reach the pointer-resolved plugin")
  }

  test("指针在场 = 同名真目录整体影没（无重名全拒）；指针移除后真目录回归") {
    for
      _ <- reset
      leaf = makeVersionTree("p-shadow", "p-shadow", "2.0.0", "t2")
      _ <- IO(writeSidecar("p-shadow", "plugins-versions/p-shadow/t2/p-shadow"))
      real = tempRoot / "plugins" / "p-shadow"
      _ <- IO {
        os.makeDir.all(real / "skills" / "main")
        os.write.over(
          real / "plugin.json",
          s"""{"$$schema":"${PluginRegistry.CanonicalSchema}","name":"p-shadow","version":"1.0.0","description":"legacy real dir"}"""
        )
        os.write.over(real / "skills" / "main" / "SKILL.md", "---\nname: main\ndescription: m\n---\n# m\n")
      }
      defs <- scan
      shadowed = defs.filter(_.name == "p-shadow")
      _ <- IO(assert(shadowed.size == 1, s"exactly one candidate must survive the shadow rule, got ${shadowed.map(_.dir)}"))
      _ <- IO(assert(os.Path(shadowed.head.dir) == leaf, "shadow rule must keep the pointer version live"))
      rej <- rejectedNames
      _ <- IO(assert(!rej.contains("p-shadow"), s"no duplicate-identity rejection may fire, got $rej"))
      _ <- IO(os.remove(tempRoot / "plugins" / "p-shadow.standref"))
      defs2 <- scan
    yield
      assert(
        defs2.filter(_.name == "p-shadow").exists(p => os.Path(p.dir) == real),
        "removing the pointer must surface the real dir again (legacy rollback path)"
      )
  }

  test("悬空指针 = 显式拒载点名（绝不静默缺席）") {
    for
      _ <- reset
      _ <- IO(writeSidecar("p-dangling", "plugins-versions/p-dangling/none/p-dangling"))
      defs <- scan
      _ <- IO(assert(!defs.exists(_.name == "p-dangling"), "dangling pointer must not load"))
      rej <- rejectedNames
    yield
      assert(rej.get("p-dangling").exists(_.contains("standref pointer dangling")), s"got $rej")
  }

  test("坏指针 JSON = 显式拒载点名") {
    for
      _ <- reset
      _ <- IO(os.write.over(tempRoot / "plugins" / "p-bad.standref", "{not json"))
      defs <- scan
      _ <- IO(assert(!defs.exists(_.name == "p-bad")))
      rej <- rejectedNames
    yield assert(rej.get("p-bad").exists(_.contains("standref pointer unreadable")), s"got $rej")
  }

  test("指针翻转即重扫：新版本树原地生效（缺席窗在指针面不存在）") {
    for
      _ <- reset
      leaf1 = makeVersionTree("p-flip", "p-flip", "1.0.0", "t1")
      _ <- IO(writeSidecar("p-flip", "plugins-versions/p-flip/t1/p-flip"))
      defs1 <- scan
      _ <- IO(assert(defs1.find(_.name == "p-flip").exists(p => os.Path(p.dir) == leaf1)))
      leaf2 = makeVersionTree("p-flip", "p-flip", "2.0.0", "t2")
      _ <- IO(writeSidecar("p-flip", "plugins-versions/p-flip/t2/p-flip"))
      defs2 <- scan
    yield
      assert(
        defs2.find(_.name == "p-flip").exists(p => os.Path(p.dir) == leaf2),
        "after the flip the scan must serve the new version leaf"
      )
  }

  test("两个指针指向同一 manifest 身份 = 双双显式拒载（身份配对结构性排除重名，绝不静默仲裁）") {
    for
      _ <- reset
      _ = makeVersionTree("dup-a", "dup-p", "1.0.0", "t1")
      _ = makeVersionTree("dup-b", "dup-p", "1.0.0", "t1")
      _ <- IO(writeSidecar("dup-a", "plugins-versions/dup-a/t1/dup-a"))
      _ <- IO(writeSidecar("dup-b", "plugins-versions/dup-b/t1/dup-b"))
      defs <- scan
      _ <- IO(assert(!defs.exists(_.name == "dup-p"), "ambiguous identity must not load"))
      _ <- IO(assert(!defs.exists(p => p.name == "dup-a" || p.name == "dup-b")))
      rej <- rejectedNames
    yield
      // 严格 stem↔manifest 配对使跨指针重名结构性不可能：两个指针都想让 'dup-p'
      // 入册 ⇒ 各自 stem 配对失败双双拒载点名——不存在可猜的静默仲裁路径。
      assert(rej.get("dup-a").exists(_.contains("does not match target manifest name")), s"got $rej")
      assert(rej.get("dup-b").exists(_.contains("does not match target manifest name")), s"got $rej")
  }

  test("指针 stem ≠ 目标 manifest name = 显式拒载（身份配对）") {
    for
      _ <- reset
      _ = makeVersionTree("mismatch-p", "other-name", "1.0.0", "t1")
      _ <- IO(writeSidecar("mismatch-p", "plugins-versions/mismatch-p/t1/mismatch-p"))
      defs <- scan
      _ <- IO(assert(!defs.exists(p => p.name == "other-name" || p.name == "mismatch-p")))
      rej <- rejectedNames
    yield
      assert(rej.get("mismatch-p").exists(_.contains("does not match target manifest name")), s"got $rej")
  }

  test("协议标记：首次扫描补写、缺则重写、内容可解析 standref=true（引擎写，CLI 只读）") {
    for
      _ <- reset
      _ <- scan
      _ <- IO(assert(os.isFile(markerPath), "first scan must write the protocol marker"))
      content = os.read(markerPath)
      parsed <- IO(io.circe.parser.parse(content).toOption)
      _ <- IO(
        assert(
          parsed.flatMap(_.asObject).flatMap(_.apply("standref")).flatMap(_.asBoolean).contains(true),
          s"marker must declare standref=true, got $content"
        )
      )
      _ <- IO(os.remove(markerPath))
      _ <- scan
    yield assert(os.isFile(markerPath), "marker must be rewritten when missing")
  }

  test("版本树损坏（skills 全删）经重扫显式拒载——缓存签名含 plugins/ 之外的目标树") {
    for
      _ <- reset
      leaf = makeVersionTree("p-corrupt", "p-corrupt", "1.0.0", "t1")
      _ <- IO(writeSidecar("p-corrupt", "plugins-versions/p-corrupt/t1/p-corrupt"))
      defs1 <- scan
      _ <- IO(assert(defs1.exists(_.name == "p-corrupt"), "must load while healthy"))
      _ <- IO(os.remove.all(leaf / "skills"))
      defs2 <- scan
      _ <- IO(assert(!defs2.exists(_.name == "p-corrupt"), "mutated version tree must be re-scanned"))
      rej <- rejectedNames
    yield assert(rej.get("p-corrupt").exists(_.contains("standref target rejected")), s"got $rej")
  }

  test("plugins.removed 墓碑按指针名过滤 = 整体消失（不进 plugins 也不进 rejected）") {
    for
      _ <- IO {
        makeVersionTree("p-tomb", "p-tomb", "1.0.0", "t1")
        writeSidecar("p-tomb", "plugins-versions/p-tomb/t1/p-tomb")
        os.write.over(
          tempRoot / Branding.configFileName,
          """{"plugins":{"removed":{"p-tomb":{"at":1}}}}"""
        )
        PluginRegistry.invalidateCache()
      }
      defs <- scan
      rej <- rejectedNames
    yield
      assert(!defs.exists(_.name == "p-tomb"), "tombstoned pointer plugin must be absent")
      assert(!rej.contains("p-tomb"), "removed = zero voice (neither loaded nor rejected)")
  }
