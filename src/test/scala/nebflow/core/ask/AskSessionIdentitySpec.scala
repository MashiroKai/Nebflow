package nebflow.core.ask

import cats.effect.unsafe.implicits.global

import java.nio.charset.StandardCharsets
import java.nio.file.Files

/* ═══════════════════════════════════════════════════════════════════════════
 * Ask 文件身份规范键 spec（ask-file-identity 批 2026-11-30）
 *
 * 根因（作者 2026-11-30 22:13 报障 + IMG_2113/2114/2115/2116）：会话 id 与绑定键
 * 此前按**路径拼写原串**求 sha256 —— 同一文件的 `D:/…` / `D:\…` / `\\?\D:\…` /
 * `C:\Users\admin\.stand\…`（数据根 Junction 别名）各生一个会话号；客户端按 A
 * 拼写派生 id、服务端按 B 拼写落绑定 ⇒ `askQuestion: no file binding`。现场证据
 * （`D:\stand-data\ask\index.json` 只读取证）：`ask-0ac18fd0` = `D:\stand-tmp\
 * stand-llm-session-id-wire\report.md` 在表，正斜杠派生的 `ask-6fc30924` 不在表。
 *
 * 组：
 *   K1  规范拼写：正/反斜杠、盘符大小写、`\\?\` / `//?/` 扩展前缀折叠到同一拼写；
 *       点段拼写不折叠（reparse 反例，同标签身份层口径）
 *   K2  会话号：同文件任意拼写 ⇒ 同 id；同名不同目录 ⇒ 不同 id（不串）
 *   K3  绑定收敛：bind(反斜杠) 后 bind(正斜杠) ⇒ 复用同一绑定（id/file 收敛，
 *       fileName 刷新），index.json 不再出现第二条同文件绑定
 *   K4  存量兼容（旧 id 别名表）：改前口径落的 index.json（旧 id = 原串哈希），
 *       新代码按规范 id 查询仍能命中旧绑定；旧 id 查询也照常命中（转录不迁移）
 *   K5  Junction 别名（实盘同文件复用）：`mklink /J` 链接路径与目标路径 bind ⇒
 *       同一绑定（非 Windows / 无权限 ⇒ cancel 跳过）
 *   K6  冲突闸保留：同 id 不同文件 ⇒ 依旧拒绑（不放宽既有防护）
 *   K7  别名表不遮蔽真绑定：规范 id 已被真绑定时，别名腿不重复建
 * ═══════════════════════════════════════════════════════════════════════════ */
final class AskSessionIdentitySpec extends munit.FunSuite:

  private def tempRoot(): os.Path = os.Path(Files.createTempDirectory("ask-identity-spec"))

  /** 改前口径：对**原串**直接求 sha256 前 4 字节（旧 index.json 里的 id 形态）。 */
  private def legacySid(raw: String): String =
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    digest.digest(raw.getBytes(StandardCharsets.UTF_8)).take(4).map(b => f"${b & 0xff}%02x").mkString

  private def writeLegacyIndex(root: os.Path, entries: (String, String, String)*): Unit =
    val dir = root / "ask"
    if !os.exists(dir) then os.makeDir.all(dir)
    val items = entries.map { case (id, f, n) =>
      io.circe.Json.obj(
        "id" -> io.circe.Json.fromString(id),
        "file" -> io.circe.Json.fromString(f),
        "fileName" -> io.circe.Json.fromString(n),
        "createdAt" -> io.circe.Json.fromLong(1796047809790L),
        "mainSessionId" -> io.circe.Json.fromString(""),
        "kind" -> io.circe.Json.fromString("file")
      )
    }
    os.write(dir / "index.json", io.circe.Json.obj("bindings" -> io.circe.Json.fromValues(items.toList)).spaces2)

  // ── K1 规范拼写 ────────────────────────────────────────────────────────────

  test("K1 正/反斜杠、盘符大小写、\\\\?\\ 与 //?/ 扩展前缀折叠到同一规范拼写") {
    val expected = Some("d:/stand-tmp/stand-llm-session-id-wire/report.md")
    assertEquals(AskSessions.canonicalSpelling("D:\\stand-tmp\\stand-llm-session-id-wire\\report.md"), expected)
    assertEquals(AskSessions.canonicalSpelling("D:/stand-tmp/stand-llm-session-id-wire/report.md"), expected)
    // 点段拼写不做词法折叠（reparse 反例，身份不可信）—— 与标签身份层同口径：拒绝。
    assertEquals(AskSessions.canonicalSpelling("d:/stand-tmp/./x/../stand-llm-session-id-wire/report.md"), None)
    assertEquals(AskSessions.canonicalSpelling("\\\\?\\D:\\stand-tmp\\stand-llm-session-id-wire\\report.md"), expected)
    assertEquals(AskSessions.canonicalSpelling("//?/D:/stand-tmp/stand-llm-session-id-wire/report.md"), expected)
    assertEquals(AskSessions.canonicalSpelling("report.md"), None) // 相对路径不猜
  }

  // ── K2 会话号 ──────────────────────────────────────────────────────────────

  test("K2a 同一文件的任意拼写别名派生同一会话号") {
    val a = AskSessions.sessionIdFor(AskSessions.canonicalOrSelf("D:\\stand-tmp\\w\\report.md"))
    val b = AskSessions.sessionIdFor(AskSessions.canonicalOrSelf("D:/stand-tmp/w/report.md"))
    val c = AskSessions.sessionIdFor(AskSessions.canonicalOrSelf("\\\\?\\D:\\stand-tmp\\w\\report.md"))
    assertEquals(a, b, clue("正反斜杠必须同会话号"))
    assertEquals(a, c, clue("扩展前缀必须同会话号"))
    assert(a.startsWith("ask-"), clue(a))
  }

  test("K2b 同名不同目录不串（会话号随目录变）") {
    val x = AskSessions.sessionIdFor(AskSessions.canonicalOrSelf("D:/stand-tmp/stand-llm-session-id-wire/report.md"))
    val y = AskSessions.sessionIdFor(AskSessions.canonicalOrSelf("D:/stand-tmp/stand-login-real-e2e/report.md"))
    assertNotEquals(x, y, clue("同名不同目录必须是两个会话"))
  }

  // ── K3 绑定收敛 ────────────────────────────────────────────────────────────

  test("K3 bind(反斜杠) 后 bind(正斜杠) 复用同一绑定，file 收敛到规范拼写") {
    val root = tempRoot()
    val reg = new AskSessionRegistry(root)
    val first = reg.bind("D:\\stand-tmp\\wire\\report.md", "report.md").unsafeRunSync()
    val second = reg.bind("D:/stand-tmp/wire/report.md", "report.md").unsafeRunSync()
    assertEquals(second.id, first.id, clue("两种拼写必须落在同一绑定（同一会话）"))
    assertEquals(second.file, first.file, clue("绑定 file 必须收敛到规范拼写"))
    assertEquals(first.file, "d:/stand-tmp/wire/report.md", clue("规范拼写形态"))
    // 绑定表只有一条：不再出现「一个文件两个身份」。
    val all = reg.all.unsafeRunSync()
    assertEquals(all.size, 1, clue(all))
    // 会话号 = 规范拼写哈希（客户端 askSidFor 同式可命中）。
    assertEquals(first.id, AskSessions.sessionIdFor("d:/stand-tmp/wire/report.md"))
  }

  test("K3b fileName 漂移刷新不改身份") {
    val root = tempRoot()
    val reg = new AskSessionRegistry(root)
    val a = reg.bind("D:\\x\\旧名.md", "旧名.md").unsafeRunSync()
    val b = reg.bind("D:/x/旧名.md", "新名.md").unsafeRunSync()
    assertEquals(b.id, a.id)
    assertEquals(b.fileName, "新名.md")
  }

  // ── K4 存量兼容（旧 id 别名表）─────────────────────────────────────────────

  test("K4 旧 id 绑定：规范 id 查询经别名表命中，旧 id 查询照常命中（转录不迁移）") {
    val root = tempRoot()
    val legacyRaw = "D:\\stand-tmp\\stand-llm-session-id-wire\\report.md"
    val legacyId = "ask-" + legacySid(legacyRaw) // 改前落库形态（现场 ask-0ac18fd0 同族）
    writeLegacyIndex(root, (legacyId, legacyRaw, "report.md"))
    val reg = new AskSessionRegistry(root)
    // 旧 id 直查：命中（历史会话继续可用）。
    val byOld = reg.byId(legacyId).unsafeRunSync()
    assertEquals(byOld.map(_.id), Some(legacyId))
    // 新客户端按规范拼写派生的 id：经别名表命中同一绑定 —— no file binding 不复现。
    val canonicalId = AskSessions.sessionIdFor(AskSessions.canonicalOrSelf(legacyRaw))
    assert(legacyId != canonicalId, clue("旧 id 与规范 id 必须不同（这正是根因）"))
    val byCanonical = reg.byId(canonicalId).unsafeRunSync()
    assertEquals(byCanonical.map(_.id), Some(legacyId), clue("规范 id 必须经别名命中旧绑定"))
    // bind(另一拼写) 也复用旧绑定而不是另立第二会话。
    val rebound = reg.bind("D:/stand-tmp/stand-llm-session-id-wire/report.md", "report.md").unsafeRunSync()
    assertEquals(rebound.id, legacyId, clue("bind 复用旧绑定"))
  }

  test("远端 Ask binding 以 canonical pointer 持久化并可重启恢复，仍兼容旧字段") {
    val root = tempRoot()
    val registry = new AskSessionRegistry(root)
    val bound = registry.bind("/vault/docs/guide.md", "guide.md", device = Some("peer-a")).unsafeRunSync()
    val persisted = io.circe.parser.parse(os.read(root / "ask" / "index.json")).toOption.get
    val entry = persisted.hcursor.downField("bindings").downArray
    assertEquals(entry.downField("pointer").downField("device").as[String].toOption, Some("peer-a"))
    assertEquals(entry.downField("pointer").downField("path").as[String].toOption, Some("/vault/docs/guide.md"))

    val restored = new AskSessionRegistry(root).byId(bound.id).unsafeRunSync().get
    assertEquals(restored.pointer, Some("peer-a" -> "/vault/docs/guide.md"))
    assertEquals(restored.file, "/vault/docs/guide.md")
  }

  test("K7 规范 id 已被真绑定时别名表不建（不遮蔽真绑定）") {
    val root = tempRoot()
    // 盘上两条（改前历史混合形态）：真绑定（规范拼写、规范 id）+ 同文件的旧 id
    // 绑定（别名拼写）。规范 id 已有真绑定 ⇒ 别名表不得指向旧绑定。
    val realFile = "d:/stand-tmp/w/report.md"
    val legacyFile = "D:\\stand-tmp\\w\\report.md"
    val legacyId = "ask-" + legacySid(legacyFile)
    val canonicalId = AskSessions.sessionIdFor(realFile)
    assert(legacyId != canonicalId, clue("同文件两形态必须两个 id（别名表存在的理由）"))
    writeLegacyIndex(
      root,
      (canonicalId, realFile, "report.md"),
      (legacyId, legacyFile, "report.md")
    )
    val reg = new AskSessionRegistry(root)
    assertEquals(reg.byId(canonicalId).unsafeRunSync().map(_.id), Some(canonicalId), clue("规范 id 命中真绑定"))
    assertEquals(reg.byId(legacyId).unsafeRunSync().map(_.id), Some(legacyId), clue("旧 id 命中旧绑定（不串）"))
    // 同文件再 bind（另一拼写形态）⇒ 复用真绑定（规范 id 优先，不并进旧 id）。
    val rebound = reg.bind("//?/D:/stand-tmp/w/report.md", "report.md").unsafeRunSync()
    assertEquals(rebound.id, canonicalId, clue("真绑定在场时复用真绑定"))
  }

  // ── K5 Junction 别名（实盘同文件复用）──────────────────────────────────────

  test("K5 目录 Junction 的链接拼写与目标拼写 bind ⇒ 同一绑定（无权限环境跳过）") {
    assume(scala.util.Properties.isWin, "junction 仅 Windows 可用")
    val root = tempRoot()
    val realDir = root / "real"
    val target = realDir / "report.md"
    os.makeDir.all(realDir)
    os.write(target, "# 内容\n")
    // Junction 只能指向**目录**（指向文件的联接 stat 不解析）：复刻数据根
    // `C:\Users\admin\.stand` → `D:\stand-data` 的形态 —— 目录联接，文件在联接内。
    val linkDir = root / "jlink"
    val res = os
      .proc("cmd", "/c", "mklink", "/J", linkDir.toString, realDir.toString)
      .call(check = false, stderr = os.Pipe, stdout = os.Pipe)
    assume(
      os.exists(linkDir / "report.md"),
      s"junction 不可用（非 Windows / 权限受限）：exit=${res.exitCode} out=${res.out.text().trim} err=${res.err.text().trim}"
    )
    val reg = new AskSessionRegistry(root)
    val viaTarget = reg.bind(target.toString, "report.md").unsafeRunSync()
    val viaLink = reg.bind((linkDir / "report.md").toString, "report.md").unsafeRunSync()
    assertEquals(viaLink.id, viaTarget.id, clue("Junction 两个拼写必须复用同一绑定"))
    assertEquals(reg.all.unsafeRunSync().size, 1)
  }

  // ── K6 冲突闸保留 ──────────────────────────────────────────────────────────

  test("K6 同 id 不同文件依旧拒绑（identity conflict 不放宽）") {
    val root = tempRoot()
    val reg = new AskSessionRegistry(root)
    val a = reg.bind("D:/one/a.md", "a.md").unsafeRunSync()
    val ex = intercept[IllegalArgumentException] {
      reg.bind("D:/two/b.md", "b.md", explicitId = a.id).unsafeRunSync()
    }
    assert(ex.getMessage.contains("identity conflict"), clue(ex))
  }
