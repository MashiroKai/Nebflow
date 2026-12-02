package nebflow.neblink

import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import munit.CatsEffectSuite
import nebflow.core.xfer.EgressWhitelist
import nebflow.neblink.misc.*
import nebflow.shared.PathUtil

import java.nio.file.Files

/**
 * list 增量化（方案 C · file-list-incremental 批 2026-12-01）承重断言：
 *   - 摘要锚：全量响应附 `listDigest`（排序后条目序列 name/type/size/mtime 的稳定哈希）；
 *   - 规格①「无变化 → 空响应」：带同值 `ifListDigest` ⇒ `notModified=true`、
 *     **零 entries**（304 语义，~百字节）；
 *   - 规格②「有变化 → 全量」：增/删/改（size 变）任一破摘要 ⇒ 全量 entries +
 *     新摘要（notModified 缺席）；
 *   - 规格③「老对端 → 全量」：不带探针键（旧发起端形态）⇒ 全量语义逐字不破
 *     （additive `listDigest` 字段，旧对端忽略未知键零报错）；stale 摘要 ⇒ 全量
 *     （不报错、不空响应）；
 *   - 规格④「突发 N 次 → 1 次」在前端调度闸（dirRefreshGate.js，node 夹具
 *     evidence/debounce_burst_spec.mjs 直测），此处不重复；
 *   - 传输字节夹具：~200 条目目录 × 半天高频刷新形态（1449 次未变 + 1 次变更），
 *     现状全量形态 vs 增量形态的「请求+响应」总字节对比（报告引用测试日志）。
 *
 * 🔴 执行模型纪律（FileTransferActionListSpec 同款）：副作用统一 `unsafeRunSync`
 * 落定后走纯断言；`share` 用 def（每次现取 uploadsRoot——val 会在类初始化期把
 * **默认 dataRoot** 冻进路径）。
 */
class FileTransferActionIncrementalSpec extends CatsEffectSuite:

  private var savedRoot: os.Path = null
  private var tmp: os.Path = null

  override def beforeEach(context: munit.BeforeEach): Unit =
    savedRoot = PathUtil.dataRoot
    tmp = os.Path(Files.createTempDirectory("nb-fta-incr"))
    PathUtil.setDataRoot(tmp)
    seedShare()

  override def afterEach(context: munit.AfterEach): Unit =
    PathUtil.setDataRoot(savedRoot)
    os.remove.all(tmp)

  private def share = EgressWhitelist.uploadsRoot / "incr-fixture"

  private def seedShare(): Unit =
    os.makeDir.all(share / "zsub")
    os.write.over(share / "a.txt", "hello")
    os.write.over(share / "m.md", "# doc")
    os.write.over(share / "b.bin", "x" * 32)

  /** 一次 direction=list 调用（extra 为 additive 参数键）。 */
  private def listWith(extra: (String, Json)*): Either[String, Json] =
    val base: Seq[(String, Json)] = Seq(
      "direction" -> "list".asJson,
      "path" -> share.toString.asJson,
      "scope" -> "browse".asJson
    )
    FileTransferAction
      .handle(JsonObject.fromIterable(base ++ extra))
      .unsafeRunSync()

  private def digestOf(json: Json): String =
    json.hcursor.downField("listDigest").as[String].getOrElse("")

  private def fullOrFail(json: Json): JsonObject =
    json.hcursor.downField("entries").as[Vector[Json]] match
      case Right(rows) if rows.nonEmpty => json.asObject.get
      case _                            => fail(s"expected full listing, got: $json")

  // ── 规格①：无变化 → 空响应 ────────────────────────────────────────────

  test("digest anchor: full listing carries a stable listDigest") {
    val first = listWith().fold(l => fail(s"list failed: $l"), x => x)
    val second = listWith().fold(l => fail(s"list failed: $l"), x => x)
    val d1 = digestOf(first)
    assert(d1.nonEmpty, "full listing must carry listDigest")
    assertEquals(digestOf(second), d1, "digest must be stable across identical listings")
  }

  test("spec1 unchanged listing + matching ifListDigest => notModified, ZERO entries") {
    val full = listWith().fold(l => fail(s"list failed: $l"), x => x)
    val d = digestOf(full)
    assert(d.nonEmpty)
    val again = listWith("ifListDigest" -> d.asJson).fold(l => fail(s"probe failed: $l"), x => x)
    assertEquals(again.hcursor.downField("notModified").as[Boolean].getOrElse(false), true, "must be a 304-style reply")
    assertEquals(again.hcursor.downField("listDigest").as[String].getOrElse(""), d, "digest echoed unchanged")
    assertEquals(again.hcursor.downField("entries").focus.isEmpty, true, "304 must carry NO entries (zero listing bytes)")
    assertEquals(again.hcursor.downField("content").focus.isEmpty, true, "zero byte flow stays an invariant")
  }

  // ── 规格②：有变化 → 全量 ─────────────────────────────────────────────

  test("spec2 changed (file added) => full listing + fresh digest, notModified absent") {
    val d0 = digestOf(listWith().fold(l => fail(s"list failed: $l"), x => x))
    os.write.over(share / "new.txt", "fresh")
    val again = listWith("ifListDigest" -> d0.asJson).fold(l => fail(s"probe failed: $l"), x => x)
    assertEquals(again.hcursor.downField("notModified").focus.isEmpty, true, "stale digest must NOT 304")
    val rows = fullOrFail(again)
    val names = rows("entries").get.asArray.get.map(_.hcursor.downField("name").as[String].getOrElse("?"))
    assert(names.contains("new.txt"), "added file must appear in the full listing")
    assert(digestOf(again) != d0, "digest must move after a change")
  }

  test("spec2 changed (file removed) => full listing") {
    val d0 = digestOf(listWith().fold(l => fail(s"list failed: $l"), x => x))
    os.remove(share / "b.bin")
    val again = listWith("ifListDigest" -> d0.asJson).fold(l => fail(s"probe failed: $l"), x => x)
    assertEquals(again.hcursor.downField("notModified").focus.isEmpty, true)
    val rows = fullOrFail(again)
    val names = rows("entries").get.asArray.get.map(_.hcursor.downField("name").as[String].getOrElse("?"))
    assert(!names.contains("b.bin"), "removed file must be gone")
  }

  test("spec2 changed (content rewrite moves size) => full listing") {
    val d0 = digestOf(listWith().fold(l => fail(s"list failed: $l"), x => x))
    os.write.over(share / "a.txt", "hello-now-longer")
    val again = listWith("ifListDigest" -> d0.asJson).fold(l => fail(s"probe failed: $l"), x => x)
    assertEquals(again.hcursor.downField("notModified").focus.isEmpty, true)
    fullOrFail(again)
  }

  // ── 规格③：老对端 → 全量（兼容双形态）────────────────────────────────

  test("spec3 legacy caller (no probe key) => full listing, byte-identical shape + additive digest") {
    val result = listWith().fold(l => fail(s"list failed: $l"), x => x)
    assertEquals(result.hcursor.downField("notModified").focus.isEmpty, true, "no probe key must never 304")
    val rows = fullOrFail(result)
    // legacy 键集逐字不破：path/entries 形状与排序同 FileTransferActionListSpec 锚。
    val names = rows("entries").get.asArray.get.map(_.hcursor.downField("name").as[String].getOrElse("?"))
    assertEquals(names.toList, List("zsub", "a.txt", "b.bin", "m.md")) // 目录先、其后名次典序
    assert(digestOf(result).nonEmpty, "additive listDigest for new callers")
  }

  test("spec3 stale probe digest => full listing, explicit and error-free") {
    val again = listWith("ifListDigest" -> "deadbeef".asJson).fold(l => fail(s"probe failed: $l"), x => x)
    assertEquals(again.hcursor.downField("notModified").focus.isEmpty, true)
    fullOrFail(again)
  }

  test("spec3 legacy caller on a missing directory still fails explicitly (unchanged error leg)") {
    val result = FileTransferAction
      .handle(
        JsonObject(
          "direction" -> "list".asJson,
          "path" -> (share / "nope").toString.asJson,
          "scope" -> "browse".asJson,
          "ifListDigest" -> "whatever".asJson
        )
      )
      .unsafeRunSync()
    assert(result.left.exists(_.contains("not found")))
  }

  // ── 传输字节夹具：半天高频刷新形态 ────────────────────────────────────

  test("traffic fixture: half-day refresh burst (1449 unchanged + 1 changed) before/after wire bytes") {
    // ~200 条目目录（分布报告 §4.2 的 15–45KB/次 中值假设即按百级条目估）。
    val busy = share / "busy"
    os.makeDir.all(busy)
    (0 until 198).foreach { i =>
      os.write.over(busy / f"note-$i%03d.md", s"# note $i\n" + ("body " * (i % 7 + 1)))
    }
    val busyPath = busy.toString

    def wireBytes(probe: Option[String], calls: Int): Long =
      var req = 0L
      var res = 0L
      (0 until calls).foreach { _ =>
        val extra = probe.map(d => Seq("ifListDigest" -> d.asJson)).getOrElse(Seq.empty)
        val params = JsonObject.fromIterable(
          Seq[(String, Json)](
            "direction" -> "list".asJson,
            "path" -> busyPath.asJson,
            "scope" -> "browse".asJson
          ) ++ extra
        )
        req += params.asJson.noSpaces.getBytes("UTF-8").length.toLong
        FileTransferAction.handle(params).unsafeRunSync() match
          case Right(json) => res += json.noSpaces.getBytes("UTF-8").length.toLong
          case Left(err)   => fail(s"fixture list failed: $err")
      }
      req + res

    // 改前形态：现状全量（发起端从不带探针键），1449 次（分布报告 §4.2 半天计数）。
    val before = wireBytes(None, 1449)
    // 改后形态：首次全量取摘要，其后 1448 次带同值探针（目录未变 → 304 空响应），
    // 末次写入变更 → 1 次全量。
    val firstParams = JsonObject("direction" -> "list".asJson, "path" -> busyPath.asJson, "scope" -> "browse".asJson)
    val d = FileTransferAction
      .handle(firstParams)
      .unsafeRunSync()
      .fold(l => fail(s"seed list failed: $l"), j => digestOf(j))
    val unchanged = wireBytes(Some(d), 1448)
    os.write.over(busy / "note-007.md", "# rewritten note 7\n" + ("body " * 40))
    val changed = wireBytes(Some(d), 1)
    val after = unchanged + changed
    val saved = 100.0 * (before - after) / before
    println(
      s"[file-list-incremental] half-day fixture: before=$before B, after=$after B " +
        s"(unchangedLeg=$unchanged B, changedLeg=$changed B), saved=${"%.1f".format(saved)}%"
    )
    println(
      s"[file-list-incremental] per-call avg: before=${before / 1449} B/call, after=${after / 1450} B/call"
    )
    assert(after * 10 < before, s"incremental leg must save >90% wire bytes (before=$before, after=$after)")
  }

end FileTransferActionIncrementalSpec
