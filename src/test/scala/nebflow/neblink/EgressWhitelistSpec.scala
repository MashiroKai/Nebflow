package nebflow.neblink

import munit.CatsEffectSuite
import nebflow.core.xfer.EgressWhitelist
import nebflow.neblink.core.*
import nebflow.shared.PathUtil

import java.nio.file.Files

/**
 * 浏览面出口白名单（v2 §C.4 / v2.1 阶段 1 §C.1-3）承重断言：
 *   - 判据核（纯）：segment 前缀语义——同根/子根放行，前缀串编造（`/a/bc` vs
 *     `/a/b`）与越根拒绝；
 *   - 固定根 = captures/ + uploads/；browse 闸经 checkBrowseAccess 的放行/拒绝
 *     两腿（临时 dataRoot 的空项目表下 uploads 落点即为白名单内）；
 *   - `deviceShare.extraPaths` 配置追加根（宽容解码：坏条目跳过、缺配置 = Nil）。
 */
class EgressWhitelistSpec extends CatsEffectSuite:

  private var savedRoot: os.Path = null
  private var tmp: os.Path = null

  override def beforeEach(context: munit.BeforeEach): Unit =
    savedRoot = PathUtil.dataRoot
    tmp = os.Path(Files.createTempDirectory("nb-egress"))
    PathUtil.setDataRoot(tmp)

  override def afterEach(context: munit.AfterEach): Unit =
    PathUtil.setDataRoot(savedRoot)
    os.remove.all(tmp)

  private val root = os.Path("/data/share")

  test("isAllowed: same root and subpaths pass; sibling-prefix and outside fail") {
    val roots = List(root)
    assert(EgressWhitelist.isAllowed(root, roots))
    assert(EgressWhitelist.isAllowed(root / "sub" / "file.txt", roots))
    assert(!EgressWhitelist.isAllowed(root / os.up, roots)) // 越根
    assert(!EgressWhitelist.isAllowed(os.Path("/data/sharex"), roots)) // 前缀串编造（segment 语义拒绝）
    assert(!EgressWhitelist.isAllowed(os.Path("/etc/passwd"), roots))
  }

  test("isAllowed: empty root set denies everything (fail-closed)") {
    assert(!EgressWhitelist.isAllowed(root, Nil))
  }

  test("isAllowed: multiple roots — any hit suffices") {
    val roots = List(os.Path("/data/a"), os.Path("/data/b"))
    assert(EgressWhitelist.isAllowed(os.Path("/data/b/c"), roots))
    assert(!EgressWhitelist.isAllowed(os.Path("/data/c"), roots))
  }

  test("browse gate: uploads subtree is servable; outside paths are denied") {
    val uploads = EgressWhitelist.uploadsRoot
    os.makeDir.all(uploads / "pickups" / "abc")
    os.write.over(uploads / "pickups" / "abc" / "x.txt", "hi")
    // 执行模型纪律：unsafeRunSync 落定后纯断言（体中段落 assertIO 静默丢弃）。
    val inside = EgressWhitelist.checkBrowseAccess(uploads / "pickups" / "abc" / "x.txt").unsafeRunSync()
    assertEquals(inside, None)
    val outside = tmp / "outside.txt"
    os.write.over(outside, "no")
    val denied = EgressWhitelist.checkBrowseAccess(outside).unsafeRunSync()
    assert(denied.isDefined)
  }

  test("deviceShare.extraPaths: configured extra roots extend the whitelist (tolerant decode)") {
    val extra = tmp / "extra-share"
    os.makeDir.all(extra)
    os.write.over(extra / "y.txt", "yo")
    // 路径进 JSON 先归一正斜杠：Windows 反斜杠形态（os.Path.toString）裸插会造出
    // `\U` 非法转义 ⇒ circe 解析整段失败 ⇒ 宽容解码回 Nil（断言假红）。
    os.write.over(
      tmp / nebflow.shared.Branding.configFileName,
      s"""{"deviceShare": {"extraPaths": ["/definitely/not/a/real/dir", "${extra.toString.replace('\\', '/')}"]}}"""
    )
    // 坏条目被跳过（WARN 留痕），好条目生效。
    val allowed = EgressWhitelist.checkBrowseAccess(extra / "y.txt").unsafeRunSync()
    assertEquals(allowed, None)
    // 无配置 = 无追加根（宽容解码 Nil ⇒ 拒绝）。
    os.write.over(tmp / nebflow.shared.Branding.configFileName, "{}")
    val denied = EgressWhitelist.checkBrowseAccess(extra / "y.txt").unsafeRunSync()
    assert(denied.isDefined)
  }

  // ======================================================================
  // fix3617 A —— xfer 闸：数据根顶层 captures/ 根 + 别名（junction）两侧一致
  // ======================================================================
  //
  // 现场实测（fix3617，2026-12-01）：`C:\Users\admin\.stand` 是指向 `D:\stand-data`
  // 的 **NTFS junction**（reparse tag 0xa0000003；MSYS bash 显示成 symlink），
  // `File.getCanonicalPath` 不解析 junction ⇒ 生产 dataRoot（junction 拼写）下算出的
  // 白名单根与真实侧拼写的请求路径永远对不上 ⇒ `D:\stand-data\captures\…` 被拒。
  // 叠加第二缺陷：固定根表只放 `dataRoot/neblink/captures`（CapturePull 回拉根），
  // 没有数据根顶层 `captures/`（DesktopObserve 截图根 `captures/desktop` 的根；工具面
  // 文案承诺的 "captures/"）——顶层 captures 拉取本就应放行。两条都修：
  //   ① normalize 能穿透 junction/symlink（别名两侧一致）；
  //   ② 固定根表补 `dataRoot/captures`；非白名单路径照拒。

  /** mklink /J（目录 junction；非 Windows / 无权限 ⇒ 抛带说明的异常供 assume 跳过）。 */
  private def mkJunction(jlink: os.Path, real: os.Path): Boolean =
    if !scala.util.Properties.isWin then throw new IllegalStateException("Windows-only junction test")
    val res =
      os.proc("cmd", "/c", "mklink", "/J", jlink.toString, real.toString)
        .call(check = false, stderr = os.Pipe, stdout = os.Pipe)
    if os.isDir(jlink) then true
    else throw new IllegalStateException(s"mklink /J failed: exit=${res.exitCode} err=${res.err.text().trim}")
  end mkJunction

  test("xfer gate: the data-root captures/ root is whitelisted (fix3617 A)") {
    // ① 数据根顶层 captures/（工具面承诺的 "captures/"；DesktopObserve 截图根的父根）
    val topCaptures = EgressWhitelist.checkXferAccess(tmp / "captures" / "nsim-20261201" / "report.md").unsafeRunSync()
    assertEquals(topCaptures, None, "the top-level data-root captures/ root must pass the xfer gate")
    // ② neblink/captures（CapturePull 回拉根，既有）保持放行
    val neblinkCaptures =
      EgressWhitelist.checkXferAccess(tmp / "neblink" / "captures" / "dev-1" / "shot.png").unsafeRunSync()
    assertEquals(neblinkCaptures, None, "the neblink/captures root must keep passing")
    // ③ uploads（既有）保持放行
    val uploads = EgressWhitelist.checkXferAccess(tmp / "uploads" / "pickups" / "x.bin").unsafeRunSync()
    assertEquals(uploads, None, "the uploads root must keep passing")
    // ④ 数据根下非 captures/uploads/项目工作区 仍拒
    val outside = EgressWhitelist.checkXferAccess(tmp / "sessions" / "leak.bin").unsafeRunSync()
    assert(outside.isDefined, "a plain data-root subtree must stay outside the xfer whitelist")
  }

  test("normalize resolves through junction aliases — both spellings judge identically (fix3617 A)") {
    val real = tmp / "alias-root"
    os.makeDir.all(real / "captures")
    os.write.over(real / "captures" / "report.md", "r")
    val jlink = tmp / "alias-jlink"
    try mkJunction(jlink, real)
    catch case e: IllegalStateException => assume(false, e.getMessage)
    try
      // 同一物理目录的两个拼写归一到同一路径（生产现场 = C:\Users\admin\.stand ↔ D:\stand-data）
      assertEquals(
        EgressWhitelist.normalize(jlink / "captures" / "report.md"),
        EgressWhitelist.normalize(real / "captures" / "report.md")
      )
      // 根写在真实侧、路径写在 junction 侧（派发现场的形态）⇒ 放行
      val rootsReal = List(real)
      assert(
        EgressWhitelist.isAllowed(jlink / "captures" / "report.md", rootsReal),
        "path via junction side must hit a real-spelled root"
      )
      // 反向：根写在 junction 侧、路径写在真实侧 ⇒ 放行
      val rootsLink = List(jlink)
      assert(
        EgressWhitelist.isAllowed(real / "captures" / "report.md", rootsLink),
        "path via real side must hit a junction-spelled root"
      )
      // 非白名单照拒：白名单外的另一目录不因别名穿透而放行
      val stranger = tmp / "alias-stranger"
      os.makeDir.all(stranger)
      assert(!EgressWhitelist.isAllowed(stranger / "f.bin", rootsReal))
      // captures 根内的兄弟目录不在根下时仍拒（root=real/captures 时 real 本体不放行）
      assert(!EgressWhitelist.isAllowed(real / "f.bin", List(real / "captures")))
    finally os.remove(jlink)
    end try
  }

  test("xfer gate: registered project workspace is allowed under both alias spellings (fix3617 A)") {
    val real = tmp / "alias-ws"
    os.makeDir.all(real / "runs")
    os.write.over(real / "runs" / "fig.png", "p")
    val jlink = tmp / "alias-ws-link"
    try mkJunction(jlink, real)
    catch case e: IllegalStateException => assume(false, e.getMessage)
      // 登记项目：workspace 写真实侧拼写（本机定义项目 = origin 缺省）
    val projDir = tmp / "projects" / "alias-proj"
    os.makeDir.all(projDir)
    os.write.over(
      projDir / "project.json",
      s"""{"name":"alias-proj","workspace":"${real.toString
          .replace('\\', '/')}","agentFile":"AGENTS.md","createdAt":0}"""
    )
    try
      // 真实侧拼写放行（既有语义，保持）
      assertEquals(
        EgressWhitelist.checkXferAccess(real / "runs" / "fig.png").unsafeRunSync(),
        None,
        "real-spelled workspace path must pass"
      )
      // junction 侧拼写放行（基点红：normalize 不穿透 junction 时此腿必拒）
      assertEquals(
        EgressWhitelist.checkXferAccess(jlink / "runs" / "fig.png").unsafeRunSync(),
        None,
        "junction-spelled workspace path must pass identically"
      )
      // 白名单外照拒
      assert(EgressWhitelist.checkXferAccess(tmp / "not-a-project" / "x.bin").unsafeRunSync().isDefined)
    finally os.remove(jlink)
    end try
  }

  test("S1: resolveProjectAddress & collectRoots block migrated old-host projects and allow current-host projects") {
    val tmp = os.temp.dir(prefix = "nb-egress-s1-")
    val prev = nebflow.shared.PathUtil.dataRoot
    val prevSelfRead = EgressWhitelist.selfIdRead
    val localWs = tmp / "new-host-ws"
    val oldWs = tmp / "old-host-ws"
    os.makeDir.all(localWs)
    os.makeDir.all(oldWs)
    os.makeDir.all(tmp / "projects" / "local-proj")
    os.makeDir.all(tmp / "projects" / "old-proj")
    val localJson =
      s"""{"name":"local-proj","workspace":"${localWs.toString.replace(
          "\\",
          "\\\\"
        )}","agentFile":"AGENTS.md","createdAt":1,"device":"new-host-uuid"}"""
    val oldJson =
      s"""{"name":"old-proj","workspace":"${oldWs.toString.replace(
          "\\",
          "\\\\"
        )}","agentFile":"AGENTS.md","createdAt":1,"device":"old-host-uuid"}"""
    os.write.over(tmp / "projects" / "local-proj" / "project.json", localJson)
    os.write.over(tmp / "projects" / "old-proj" / "project.json", oldJson)
    nebflow.shared.PathUtil.setDataRoot(tmp)
    EgressWhitelist.selfIdRead = Some(Some("new-host-uuid"))
    try
      val resLocal = EgressWhitelist.resolveProjectAddress("project:local-proj/src/Main.scala").unsafeRunSync()
      assertEquals(resLocal, Right(Some(localWs / "src" / "Main.scala")))
      val resOld = EgressWhitelist.resolveProjectAddress("project:old-proj/src/Main.scala").unsafeRunSync()
      assert(resOld.isLeft, s"old-host migrated project must be rejected by resolveProjectAddress: $resOld")
      assert(resOld.left.toOption.get.contains("old-host-uuid"), resOld.toString)
      val roots = EgressWhitelist.collectRoots.unsafeRunSync()
      assert(roots.contains(EgressWhitelist.normalize(localWs)), s"localWs must be in collectRoots: $roots")
      assert(!roots.contains(EgressWhitelist.normalize(oldWs)), s"oldWs must NOT be in collectRoots: $roots")
    finally
      EgressWhitelist.selfIdRead = prevSelfRead
      nebflow.shared.PathUtil.setDataRoot(prev)
      os.remove.all(tmp)
    end try
  }

end EgressWhitelistSpec
