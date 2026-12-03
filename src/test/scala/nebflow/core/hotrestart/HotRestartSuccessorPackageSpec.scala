package nebflow.core.hotrestart

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import munit.CatsEffectSuite
import nebflow.shared.PathUtil

import scala.concurrent.duration.*

/**
 * **后继包选择**定向验收（热重启恢复批 2026-12-01 · D 项「热重启能换新版本」；
 * 审计 stand-hot-restart-status §二：改前后继 = 当前正在运行的同一个 jar ⇒ 热重启
 * 不换版本）。选择语义与复用声明见 `HotRestart.selectSuccessorJar`。
 *
 * 用例：
 *  - D1 无安装目录（未装配实例 / spec 形态）⇒ 无覆盖（同 jar，既有语义逐字节）。
 *  - D2 指针 = 本进程版本 ⇒ 无覆盖（普通重启，不换版本）。
 *  - D3（绿）指针 = 已晋升版本且 versions/<v>/ 有包 ⇒ 后继 = 该包路径。
 *  - D4 指针指向的包不可解析（staging 缺失/坏名）⇒ fail-open 回落（None，不抛）。
 *  - D5 bundled/unknown 形态 ⇒ 无覆盖（bundled 行为零变化）。
 *  - D6 intent 载体：successorJar 编解码往返；旧 intent（无字段）解码 None（向后兼容）；
 *    writeIntent 的 cmdPreview/successorJar 同源——defaultSpawn 按 intent.successorJar
 *    取包（fake 链证明 argv 用的是新包路径）。
 */
class HotRestartSuccessorPackageSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 60.seconds

  private val tempRoot: os.Path = os.pwd / "target" / "test-hot-restart-successor"
  private val originalRoot = PathUtil.dataRoot

  PathUtil.setDataRoot(tempRoot)
  os.remove.all(tempRoot)
  os.makeDir.all(tempRoot / "sessions")

  override def afterAll(): Unit = PathUtil.setDataRoot(originalRoot)

  override def beforeEach(context: munit.BeforeEach): Unit =
    HotRestart.resetForTest.unsafeRunSync()
    os.remove.all(tempRoot / "restart")

  /** 造一个带指针 + 版本留存包的安装目录（promote 语义的盘面形态）。 */
  private def withInstallDir(name: String, pointer: Option[String], packages: List[String]): os.Path =
    val dir = os.temp.dir(prefix = s"install-$name")
    pointer.foreach(v => os.write.over(dir / "current-version", s"$v\n", createFolders = true))
    packages.foreach { jarName =>
      val v = jarName.stripPrefix("stand-assembly-").stripSuffix(".jar")
      os.makeDir.all(dir / "versions" / v)
      os.write.over(dir / "versions" / v / jarName, "placeholder", createFolders = true)
    }
    dir

  private val runningJar = Some("/opt/stand/stand-assembly-2026.11.30.3.jar")
  private val runningVersion = "2026.11.30.3"

  test("D1: no install dir wired (specs / unwired instances) ⇒ no override — same running jar, existing semantics") {
    for selected <- HotRestart.selectSuccessorJar(None, "jar", runningJar, runningVersion)
    yield assertEquals(selected, None, "unwired instances keep the byte-identical same-jar behavior")
  }

  test("D2: pointer equals the running version ⇒ no override (ordinary restart does not switch versions)") {
    val dir = withInstallDir("same", Some("2026.11.30.3"), List("stand-assembly-2026.11.30.3.jar"))
    for selected <- HotRestart.selectSuccessorJar(Some(dir), "jar", runningJar, runningVersion)
    yield assertEquals(selected, None, "pointer == running version ⇒ same jar")
  }

  test("D3: promoted pointer with a retained package ⇒ successor runs the promoted package") {
    val dir = withInstallDir(
      "promoted",
      Some("2026.11.30.4"),
      List(
        "stand-assembly-2026.11.30.3.jar",
        "stand-assembly-2026.11.30.4.jar"
      )
    )
    for selected <- HotRestart.selectSuccessorJar(Some(dir), "jar", runningJar, runningVersion)
    yield assertEquals(
      selected.map(p => os.Path(p).last),
      Some("stand-assembly-2026.11.30.4.jar"),
      "the successor must run the promoted (winsort-newer) package"
    )
  }

  test(
    "D4: promoted pointer whose package is missing ⇒ fail-open falls back (None, never throws, restart stays available)"
  ) {
    val dir = withInstallDir("dangling", Some("2026.11.30.4"), List("stand-assembly-2026.11.30.3.jar"))
    for selected <- HotRestart.selectSuccessorJar(Some(dir), "jar", runningJar, runningVersion)
    yield assertEquals(selected, None, "dangling promoted pointer falls back to the running jar")
  }

  test("D5: bundled/unknown forms never participate in the selection (bundled behavior byte-identical)") {
    val dir = withInstallDir("bundled", Some("2026.11.30.4"), List("stand-assembly-2026.11.30.4.jar"))
    for
      bundled <- HotRestart.selectSuccessorJar(Some(dir), "bundled", runningJar, runningVersion)
      unknown <- HotRestart.selectSuccessorJar(Some(dir), "unknown", None, runningVersion)
    yield
      assertEquals(bundled, None, "bundled form: no override")
      assertEquals(unknown, None, "unknown form (sbt run): no override")
  }

  test("D6: intent carries successorJar (round-trip + legacy decode + defaultSpawn argv uses it)") {
    val intentPath = PathUtil.dataRoot / "restart" / "intent.json"
    os.makeDir.all(intentPath / os.up)
    // ① 往返：带 successorJar 的 intent 原样读回。
    val withJar = HotRestartIntent(
      generation = 1L,
      oldPid = 111L,
      host = "0.0.0.0",
      port = 6138,
      home = tempRoot.toString,
      form = "jar",
      spawnCmd = "java -jar /opt/stand/stand-assembly-2026.11.30.4.jar start",
      triggerSource = "spec",
      phase = "spawned",
      ts = System.currentTimeMillis(),
      successorJar = Some("/opt/stand/stand-assembly-2026.11.30.4.jar")
    )
    val legacyJson =
      """{"generation":2,"oldPid":222,"host":"0.0.0.0","port":6138,"home":"/tmp","form":"jar",""" +
        """"spawnCmd":"java -jar old.jar start","triggerSource":"legacy","phase":"spawned","ts":1,""" +
        """"probePort":null}"""
    val prevResolver = HotRestart.javaBinResolver
    val prevLauncherResolver = HotRestart.launcherResolver
    HotRestart.javaBinResolver = () => "/nonexistent-java-bin-for-spec"
    HotRestart.launcherResolver = () => None
    val legacy = io.circe.parser.decode[HotRestartIntent](legacyJson)
    val program =
      for
        _ <- SuccessorGate.writeIntent(intentPath, withJar)
        readBack <- SuccessorGate.readIntent(intentPath)
        // ③ defaultSpawn 的包来源：intent.successorJar 在场 ⇒ argv 用新包（spawn 因假
        //    javaBin 快速失败，错误文本携带新包路径 = argv 证据；零真实进程）。
        //    注意不加外层 .attempt——defaultSpawnWithJar 内层已 attempt 全化
        //    （异常 ⇒ Left 文本），再包一层会让 Left 变成 Right(Left)，匹配错层。
        spawned <- HotRestart.defaultSpawn(withJar.copy(form = "jar"))
      yield
        assertEquals(readBack.flatMap(_.successorJar), withJar.successorJar, "successorJar round-trips via the intent")
        assertEquals(legacy.map(_.successorJar).toOption.flatten, None, "legacy intent (no field) ⇒ None")
        spawned match
          case Left(err) =>
            assert(
              err.contains("stand-assembly-2026.11.30.4.jar"),
              s"spawn argv must name the promoted package; got: $err"
            )
          case Right(_) => fail("a fake javaBin must fail the spawn fast (no real process)")
    // 本地 io 语义让位：scala 层包名 io（io.circe）不得被局部 val 遮蔽
    val guarded = program.guarantee(IO {
      HotRestart.javaBinResolver = prevResolver
      HotRestart.launcherResolver = prevLauncherResolver
    })
    guarded
  }

end HotRestartSuccessorPackageSpec
