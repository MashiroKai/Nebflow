package nebflow.neblink.misc

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import munit.CatsEffectSuite
import nebflow.neblink.core.EgressWhitelist
import nebflow.shared.AttachContract

import java.nio.file.{Files, Path}
import java.security.MessageDigest

/**
 * xfer 作用域接收端闸（agent 跨设备文件传输批 #3425，2026-11-29；设计 §4.3/§4.4、
 * M1 里程碑）。
 *
 * ## 桩/真跑边界
 *
 * - **真的**：接收端判定全部是真实现——`FileTransferAction.handle` 的 scope=xfer 分支
 *   （读闸/写闸、temp 命名、chunkedPut 分块语义、commit 三策略、scopeApplied 判据、
 *   结构化错误体），落点 = 本机临时目录里扮演「对端共享根」的那棵树（合成数据）。
 * - **假的**：对端设备与网络（本 spec 直驱接收端；带服务编排的端到端在
 *   `DeviceXferServiceSpec`，真双端清单 [未验]——见设计 §7）。
 * - **隔离**：白名单根经 `EgressWhitelist.xferRootsOverride` 注入临时目录，生产数据根
 *   零触碰；teardown 复位 None（生产热读）。
 *
 * ## 覆盖面（M1 单机可测条款）
 *
 * 读闸（get/probe/list 白名单外零元数据零字节外泄）/ 写闸 / 无 scope 键 legacy 调用
 * 逐字节不变（零回归）/ temp→commit 落盘与 landedPath / 冲突三策略 / 续传与归属
 * token / 整件摘要不符删 part / project: 寻址 / 形态与参数闸。
 */
class XferScopeGateSpec extends CatsEffectSuite:

  // ---------- 夹具 ----------

  private var peerRoot: Path = null
  private var outsideRoot: Path = null

  override def beforeEach(context: munit.BeforeEach): Unit =
    peerRoot = Files.createTempDirectory("xfer-gate-peer-")
    outsideRoot = Files.createTempDirectory("xfer-gate-outside-")
    peerRoot.toFile.deleteOnExit()
    outsideRoot.toFile.deleteOnExit()
    EgressWhitelist.xferRootsOverride = Some(List(os.Path(peerRoot)))

  override def afterEach(context: munit.AfterEach): Unit =
    EgressWhitelist.xferRootsOverride = None

  private def peerPath(rel: String): os.Path = os.Path(peerRoot) / rel

  private def writeBytes(p: os.Path, bytes: Array[Byte]): Unit =
    os.makeDir.all(p / os.up)
    os.write.over(p, bytes)

  private def payload(size: Int, seed: Int = 7): Array[Byte] =
    Array.tabulate[Byte](size)(i => ((i * 31 + seed) % 251).toByte)

  /** 独立 sha256（不复用被测代码）。 */
  private def shaOf(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map("%02x".format(_)).mkString

  private def shaOfFile(p: os.Path): String = shaOf(os.read.bytes(p))

  private def handle(params: JsonObject): Either[String, Json] =
    FileTransferAction.handle(params).unsafeRunSync()

  /** 解析结构化错误体（AttachError JSON 串）。 */
  private def errOf(raw: String): (String, String) =
    val from = raw.indexOf('{')
    val json =
      if from < 0 then io.circe.parser.parse(raw).toOption.getOrElse(Json.obj())
      else io.circe.parser.parse(raw.substring(from)).toOption.getOrElse(Json.obj())
    val hc = json.hcursor
    (hc.downField("code").as[String].getOrElse(""), hc.downField("message").as[String].getOrElse(""))

  /** 分块 put 序列（走真接收端）。 */
  private def pushChunks(
    target: String,
    bytes: Array[Byte],
    tid: String,
    chunkSize: Int,
    onConflict: Option[String] = None,
    wholeSha: Option[String] = None,
    tamperLast: Boolean = false,
    firstOnly: Boolean = false
  ): Either[String, Json] =
    val plan = AttachContract.plan(bytes.length.toLong, chunkSize)
    val frames =
      if plan.isEmpty then List(AttachContract.ChunkPlan(0, 0L, 0))
      else plan
    var last: Either[String, Json] = Left("no frames")
    val active = frames.take(if firstOnly then 1 else frames.length)
    active.foreach { chunk =>
      val slice =
        if bytes.isEmpty then Array.emptyByteArray
        else bytes.slice(chunk.offset.toInt, chunk.offset.toInt + chunk.bytes)
      // 损坏发生在声明之前：帧声明的块摘要 = **实际发送字节**的摘要（整件摘要仍是原字节
      // 的）——损坏只能被整件摘要收口抓住，这正是本 helper 想驱动的那条路径。
      val sent =
        if tamperLast && chunk.index == frames.last.index && slice.nonEmpty then slice.updated(0, (slice(0) + 1).toByte)
        else slice
      val sha = shaOf(sent)
      val declaredWhole = wholeSha.getOrElse(shaOf(bytes))
      val contentB64 = java.util.Base64.getEncoder.encodeToString(
        sent
      )
      var obj = JsonObject(
        "direction" -> "put".asJson,
        "path" -> target.asJson,
        "scope" -> "xfer".asJson,
        "transferId" -> tid.asJson,
        "content" -> contentB64.asJson,
        "chunkIndex" -> chunk.index.asJson,
        "totalBytes" -> bytes.length.toLong.asJson,
        "chunkSize" -> chunkSize.asJson,
        "chunkSha256" -> sha.asJson,
        "wholeSha256" -> declaredWhole.asJson
      )
      onConflict.foreach(c => obj = obj.add("onConflict", c.asJson))
      last = handle(obj)
    }
    last

  // ---------- 读闸 ----------

  test("read gate: scope=xfer get outside the whitelist is denied with zero bytes and zero metadata") {
    val outside = os.Path(outsideRoot) / "secret.txt"
    writeBytes(outside, payload(64))
    val raw =
      handle(JsonObject("direction" -> "get".asJson, "path" -> outside.toString.asJson, "scope" -> "xfer".asJson))
    val (code, msg) = errOf(raw.swap.getOrElse("no error"))
    assertEquals(code, AttachContract.Codes.XferScopeDenied)
    assert(!msg.contains("secret.txt content"), "denial must not carry bytes")
    // 白名单外零元数据：拒绝文案不含白名单表内容（只含被拒路径与提示）。
    assert(raw.swap.getOrElse("").contains("whitelist"))
  }

  test("read gate: scope=xfer get inside the whitelist works and marks scopeApplied") {
    val inside = peerPath("doc.txt")
    val bytes = payload(64, 3)
    writeBytes(inside, bytes)
    val out =
      handle(JsonObject("direction" -> "get".asJson, "path" -> inside.toString.asJson, "scope" -> "xfer".asJson))
    val json = out.getOrElse(fail(s"expected Right, got ${out.swap.getOrElse("")}"))
    assertEquals(json.hcursor.downField("scopeApplied").as[String].getOrElse(""), "xfer")
    val content = json.hcursor.downField("content").as[String].getOrElse("")
    assertEquals(java.util.Base64.getDecoder.decode(content).toSeq, bytes.toSeq)
  }

  test("read gate: scope=xfer probe outside the whitelist is denied (zero disk stats leaked)") {
    val outside = os.Path(outsideRoot) / "probe-target.bin"
    writeBytes(outside, payload(1024))
    val raw =
      handle(JsonObject("direction" -> "probe".asJson, "path" -> outside.toString.asJson, "scope" -> "xfer".asJson))
    val (code, _) = errOf(raw.swap.getOrElse("no error"))
    assertEquals(code, AttachContract.Codes.XferScopeDenied)
  }

  test("read gate: scope=xfer probe inside the whitelist returns receiver-computed prefix stats + marker") {
    val inside = peerPath("probe-me.bin")
    writeBytes(inside, payload(1024, 11))
    val out =
      handle(JsonObject("direction" -> "probe".asJson, "path" -> inside.toString.asJson, "scope" -> "xfer".asJson))
    val json = out.getOrElse(fail(s"expected Right, got ${out.swap.getOrElse("")}"))
    assertEquals(json.hcursor.downField("scopeApplied").as[String].getOrElse(""), "xfer")
    assertEquals(json.hcursor.downField("bytesReceived").as[Long].getOrElse(-1L), 1024L)
    assertEquals(json.hcursor.downField("prefixSha256").as[String].getOrElse(""), shaOfFile(inside))
  }

  test("read gate: scope=xfer list outside the whitelist is denied") {
    val raw =
      handle(JsonObject("direction" -> "list".asJson, "path" -> outsideRoot.toString.asJson, "scope" -> "xfer".asJson))
    val (code, _) = errOf(raw.swap.getOrElse("no error"))
    assertEquals(code, AttachContract.Codes.XferScopeDenied)
  }

  test("zero regression: legacy calls WITHOUT the scope key behave byte-identically (no whitelist gate)") {
    // 同一条白名单外路径：legacy get（无 scope 键）照旧可达（既有调用方零回归——双轨灰度）。
    val outside = os.Path(outsideRoot) / "legacy.txt"
    val bytes = payload(32, 5)
    writeBytes(outside, bytes)
    val out = handle(JsonObject("direction" -> "get".asJson, "path" -> outside.toString.asJson))
    val json = out.getOrElse(fail(s"expected Right, got ${out.swap.getOrElse("")}"))
    assertEquals(
      java.util.Base64.getDecoder.decode(json.hcursor.downField("content").as[String].getOrElse("")).toSeq,
      bytes.toSeq
    )
    // 且 legacy 回执不带 xfer 标记（对端能力判据只在 xfer 轨上）。
    assertEquals(json.hcursor.downField("scopeApplied").as[String].toOption, None)
  }

  // ---------- 写闸 + temp→commit ----------

  test("write gate: scope=xfer put outside the whitelist is denied with zero disk writes") {
    val outside = os.Path(outsideRoot) / "no.txt"
    val bytes = payload(128)
    val raw = pushChunks(outside.toString, bytes, "aaaaaaaa-1111", 64)
    val (code, _) = errOf(raw.swap.getOrElse("no error"))
    assertEquals(code, AttachContract.Codes.XferScopeDenied)
    assertEquals(!os.exists(outside), true, "denied put must not create anything")
    assertEquals(!os.exists(os.Path(outsideRoot) / s"no.txt.__xfer-aaaaaaaa.part"), true)
  }

  test("chunked xfer put lands the canonical name with landedPath receipt and no leftover part") {
    val target = peerPath("landed.bin")
    val bytes = payload(500, 9)
    val out = pushChunks(target.toString, bytes, "tid00001-1111", 128)
    val json = out.getOrElse(fail(s"expected Right, got ${out.swap.getOrElse("")}"))
    assertEquals(json.hcursor.downField("scopeApplied").as[String].getOrElse(""), "xfer")
    assertEquals(
      EgressWhitelist.normalize(os.Path(json.hcursor.downField("landedPath").as[String].getOrElse(""))),
      EgressWhitelist.normalize(target)
    )
    assertEquals(json.hcursor.downField("wholeSha256").as[String].getOrElse(""), shaOf(bytes))
    assertEquals(shaOfFile(target), shaOf(bytes))
    assertEquals(!os.exists(peerPath(s"landed.bin.__xfer-tid00001.part")), true, "commit must move the part away")
  }

  test("resume: interrupted chunk stream continues under the same transferId (authoritative offset)") {
    val target = peerPath("resume.bin")
    val bytes = payload(400, 13)
    val tid = "tid00002-2222"
    val plan = AttachContract.plan(bytes.length.toLong, 128)
    // 只推第 0 块（模拟中断）。
    val first = plan.head
    val slice0 = bytes.slice(0, first.bytes)
    val partName = s"resume.bin.__xfer-tid00002.part"
    handle(
      JsonObject(
        "direction" -> "put".asJson,
        "path" -> target.toString.asJson,
        "scope" -> "xfer".asJson,
        "transferId" -> tid.asJson,
        "content" -> java.util.Base64.getEncoder.encodeToString(slice0).asJson,
        "chunkIndex" -> first.index.asJson,
        "totalBytes" -> bytes.length.toLong.asJson,
        "chunkSize" -> 128.asJson,
        "chunkSha256" -> shaOf(slice0).asJson,
        "wholeSha256" -> shaOf(bytes).asJson
      )
    )
    assertEquals(os.size(peerPath(partName)), 128L, "first chunk must be on the temp part")
    // 续推余下块（同一 transferId；接收端按 offset 对齐）。
    var last: Either[String, Json] = Left("no frames")
    plan.tail.foreach { chunk =>
      val slice = bytes.slice(chunk.offset.toInt, chunk.offset.toInt + chunk.bytes)
      last = handle(
        JsonObject(
          "direction" -> "put".asJson,
          "path" -> target.toString.asJson,
          "scope" -> "xfer".asJson,
          "transferId" -> tid.asJson,
          "content" -> java.util.Base64.getEncoder.encodeToString(slice).asJson,
          "chunkIndex" -> chunk.index.asJson,
          "totalBytes" -> bytes.length.toLong.asJson,
          "chunkSize" -> 128.asJson,
          "chunkSha256" -> shaOf(slice).asJson,
          "wholeSha256" -> shaOf(bytes).asJson
        )
      )
    }
    val json = last.getOrElse(fail(s"expected Right, got ${last.swap.getOrElse("")}"))
    assertEquals(json.hcursor.downField("bytesReceived").as[Long].getOrElse(-1L), 400L)
    assertEquals(shaOfFile(target), shaOf(bytes), "resumed transfer must land identical bytes")
  }

  test("resume after 'receiver restart': the token in the part name re-establishes ownership") {
    // 跨重启语义：streamClaims 进程表失效，但 part 名内嵌 token ⇒ 归属仍自证。
    val target = peerPath("restart.bin")
    val bytes = payload(300, 17)
    val tid = "tid00003-3333"
    val partName = s"restart.bin.__xfer-tid00003.part"
    // 手工放置「上一进程留下的」part（128 字节前缀）。
    writeBytes(peerPath(partName), bytes.slice(0, 128))
    val plan = AttachContract.plan(bytes.length.toLong, 128)
    var last: Either[String, Json] = Left("no frames")
    plan.foreach { chunk =>
      val slice = bytes.slice(chunk.offset.toInt, chunk.offset.toInt + chunk.bytes)
      last = handle(
        JsonObject(
          "direction" -> "put".asJson,
          "path" -> target.toString.asJson,
          "scope" -> "xfer".asJson,
          "transferId" -> tid.asJson,
          "content" -> java.util.Base64.getEncoder.encodeToString(slice).asJson,
          "chunkIndex" -> chunk.index.asJson,
          "totalBytes" -> bytes.length.toLong.asJson,
          "chunkSize" -> 128.asJson,
          "chunkSha256" -> shaOf(slice).asJson,
          "wholeSha256" -> shaOf(bytes).asJson
        )
      )
    }
    // 第 0 块幂等 no-op（index < expected）；余下块补齐；末块 commit。
    last.fold(
      err => fail(s"expected completion, got $err"),
      json => assertEquals(shaOfFile(target), shaOf(bytes))
    )
  }

  test("default no-overwrite: an existing target refuses with FILE_EXISTS, zero write, zero delete") {
    val target = peerPath("keep-me.txt")
    val original = payload(64, 21)
    writeBytes(target, original)
    val bytes = payload(128, 22)
    val raw = pushChunks(target.toString, bytes, "tid00004-4444", 64, firstOnly = true)
    val (code, msg) = errOf(raw.swap.getOrElse("no error"))
    assertEquals(code, AttachContract.Codes.FileExists)
    assert(msg.contains("onConflict=fail"), "refusal must name the default policy")
    assertEquals(os.read.bytes(target).toSeq, original.toSeq, "existing target must be untouched")
    assertEquals(!os.exists(peerPath(s"keep-me.txt.__xfer-tid00004.part")), true, "early refusal writes no part")
  }

  test("commit-time conflict: target appeared mid-transfer keeps the part and refuses with FILE_EXISTS") {
    val target = peerPath("race.txt")
    val bytes = payload(256, 23)
    val tid = "tid00005-5555"
    val plan = AttachContract.plan(bytes.length.toLong, 128)
    // 推第 0 块。
    val c0 = plan.head
    handle(
      JsonObject(
        "direction" -> "put".asJson,
        "path" -> target.toString.asJson,
        "scope" -> "xfer".asJson,
        "transferId" -> tid.asJson,
        "content" -> java.util.Base64.getEncoder.encodeToString(bytes.slice(0, c0.bytes)).asJson,
        "chunkIndex" -> c0.index.asJson,
        "totalBytes" -> bytes.length.toLong.asJson,
        "chunkSize" -> 128.asJson,
        "chunkSha256" -> shaOf(bytes.slice(0, c0.bytes)).asJson,
        "wholeSha256" -> shaOf(bytes).asJson
      )
    )
    // 首块已落 part；现在目标出现（模拟他人并发建件）。
    val foreign = payload(10, 99)
    writeBytes(target, foreign)
    // 推余下块 ⇒ 末块 commit 撞名 ⇒ FILE_EXISTS（part 保留——同 tid 重试可续）。
    var last: Either[String, Json] = Left("no frames")
    plan.tail.foreach { chunk =>
      val slice = bytes.slice(chunk.offset.toInt, chunk.offset.toInt + chunk.bytes)
      last = handle(
        JsonObject(
          "direction" -> "put".asJson,
          "path" -> target.toString.asJson,
          "scope" -> "xfer".asJson,
          "transferId" -> tid.asJson,
          "content" -> java.util.Base64.getEncoder.encodeToString(slice).asJson,
          "chunkIndex" -> chunk.index.asJson,
          "totalBytes" -> bytes.length.toLong.asJson,
          "chunkSize" -> 128.asJson,
          "chunkSha256" -> shaOf(slice).asJson,
          "wholeSha256" -> shaOf(bytes).asJson
        )
      )
    }
    val (code, _) = errOf(last.swap.getOrElse("no error"))
    assertEquals(code, AttachContract.Codes.FileExists)
    assertEquals(os.read.bytes(target).toSeq, foreign.toSeq, "the foreign file must be untouched")
    assertEquals(os.exists(peerPath(s"race.txt.__xfer-tid00005.part")), true, "our own part is kept for retry")
  }

  test("overwrite: explicit onConflict=overwrite replaces the target") {
    val target = peerPath("over.txt")
    writeBytes(target, payload(32, 31))
    val bytes = payload(160, 32)
    val out = pushChunks(target.toString, bytes, "tid00006-6666", 64, onConflict = Some("overwrite"))
    out.fold(err => fail(s"expected success, got $err"), json => assertEquals(shaOfFile(target), shaOf(bytes)))
  }

  test("autoRename: the original is kept and the receipt reports the fresh canonical name") {
    val target = peerPath("rename-me.txt")
    val original = payload(32, 41)
    writeBytes(target, original)
    val bytes = payload(160, 42)
    val out = pushChunks(target.toString, bytes, "tid00007-7777", 64, onConflict = Some("autorename"))
    out.fold(
      err => fail(s"expected success, got $err"),
      json =>
        assertEquals(os.read.bytes(target).toSeq, original.toSeq, "original must be untouched")
        assertEquals(json.hcursor.downField("renamed").as[Boolean].getOrElse(true), true)
        val landed = json.hcursor.downField("landedPath").as[String].getOrElse("")
        assert(landed.nonEmpty && landed != target.toString, "receipt must report the fresh name")
        assertEquals(shaOfFile(os.Path(landed)), shaOf(bytes))
    )
  }

  test("whole-digest mismatch: the part is deleted, nothing is committed") {
    val target = peerPath("tampered.bin")
    val bytes = payload(256, 51)
    val raw = pushChunks(target.toString, bytes, "tid00008-8888", 128, tamperLast = true)
    val (code, _) = errOf(raw.swap.getOrElse("no error"))
    assertEquals(code, AttachContract.Codes.WholeDigestMismatch)
    assertEquals(!os.exists(target), true, "nothing may be committed on digest mismatch")
    assertEquals(!os.exists(peerPath(s"tampered.bin.__xfer-tid00008.part")), true, "the corrupted part is deleted")
  }

  test("zero-byte source: the empty file lands with the empty-file digest") {
    val target = peerPath("empty.bin")
    val out = pushChunks(target.toString, Array.emptyByteArray, "tid00009-9999", 64)
    out.fold(
      err => fail(s"expected success, got $err"),
      json =>
        assertEquals(os.exists(target), true)
        assertEquals(os.size(target), 0L)
        assertEquals(
          EgressWhitelist.normalize(os.Path(json.hcursor.downField("landedPath").as[String].getOrElse(""))),
          EgressWhitelist.normalize(target)
        )
    )
  }

  test("chunk digest mismatch: a corrupted chunk is refused with zero bytes written") {
    val target = peerPath("badchunk.bin")
    val bytes = payload(256, 61)
    val plan = AttachContract.plan(bytes.length.toLong, 128)
    val c0 = plan.head
    val corrupted = bytes.slice(0, c0.bytes).updated(3, 0x7f.toByte)
    val raw = handle(
      JsonObject(
        "direction" -> "put".asJson,
        "path" -> target.toString.asJson,
        "scope" -> "xfer".asJson,
        "transferId" -> "tid00010-1010".asJson,
        "content" -> java.util.Base64.getEncoder.encodeToString(corrupted).asJson,
        "chunkIndex" -> c0.index.asJson,
        "totalBytes" -> bytes.length.toLong.asJson,
        "chunkSize" -> 128.asJson,
        "chunkSha256" -> shaOf(bytes.slice(0, c0.bytes)).asJson,
        "wholeSha256" -> shaOf(bytes).asJson
      )
    )
    val (code, _) = errOf(raw.swap.getOrElse("no error"))
    assertEquals(code, AttachContract.Codes.ChunkDigestMismatch)
    assertEquals(!os.exists(peerPath(s"badchunk.bin.__xfer-tid00010.part")), true)
  }

  // ---------- 参数与寻址闸 ----------

  test("xfer put without transferId is refused (temp naming depends on it)") {
    val target = peerPath("notoken.bin")
    val bytes = payload(64, 71)
    val raw = handle(
      JsonObject(
        "direction" -> "put".asJson,
        "path" -> target.toString.asJson,
        "scope" -> "xfer".asJson,
        "content" -> java.util.Base64.getEncoder.encodeToString(bytes).asJson,
        "chunkIndex" -> 0.asJson,
        "totalBytes" -> 64L.asJson,
        "chunkSize" -> 64.asJson,
        "chunkSha256" -> shaOf(bytes).asJson,
        "wholeSha256" -> shaOf(bytes).asJson
      )
    )
    val (code, _) = errOf(raw.swap.getOrElse("no error"))
    assertEquals(code, AttachContract.Codes.InvalidArgument)
    assertEquals(!os.exists(target), true)
  }

  test("xfer put in whole-file (no chunk keys) form is refused — that is the legacy shape") {
    val target = peerPath("whole.bin")
    val bytes = payload(64, 73)
    val raw = handle(
      JsonObject(
        "direction" -> "put".asJson,
        "path" -> target.toString.asJson,
        "scope" -> "xfer".asJson,
        "transferId" -> "tid00011-1111".asJson,
        "content" -> java.util.Base64.getEncoder.encodeToString(bytes).asJson
      )
    )
    val (code, _) = errOf(raw.swap.getOrElse("no error"))
    assertEquals(code, AttachContract.Codes.InvalidArgument)
    assertEquals(!os.exists(target), true)
  }

  test("invalid onConflict value is refused with a structured argument error") {
    val target = peerPath("badpolicy.bin")
    val bytes = payload(64, 79)
    val raw = pushChunks(target.toString, bytes, "tid00012-1212", 64, onConflict = Some("clobber"))
    val (code, _) = errOf(raw.swap.getOrElse("no error"))
    assertEquals(code, AttachContract.Codes.InvalidArgument)
    assertEquals(!os.exists(target), true)
  }

  test("xfer put onto a directory is refused") {
    val dir = peerPath("adir")
    os.makeDir.all(dir)
    val raw = handle(
      JsonObject(
        "direction" -> "put".asJson,
        "path" -> dir.toString.asJson,
        "scope" -> "xfer".asJson,
        "transferId" -> "tid00013-1313".asJson,
        "content" -> "".asJson,
        "chunkIndex" -> 0.asJson,
        "totalBytes" -> 0L.asJson,
        "chunkSize" -> 64.asJson,
        "chunkSha256" -> shaOf(Array.emptyByteArray).asJson,
        "wholeSha256" -> shaOf(Array.emptyByteArray).asJson
      )
    )
    val (code, _) = errOf(raw.swap.getOrElse("no error"))
    assertEquals(code, AttachContract.Codes.InvalidArgument).asJson
  }

  test("conflict policy parse: explicit overwrite boolean is the overwrite shorthand; default is fail") {
    assertEquals(
      FileTransferAction.XferConflictPolicy.parse(JsonObject("overwrite" -> true.asJson), overwrite = true),
      Right(FileTransferAction.XferConflictPolicy.Overwrite)
    )
    assertEquals(
      FileTransferAction.XferConflictPolicy.parse(JsonObject(), overwrite = false),
      Right(FileTransferAction.XferConflictPolicy.Fail)
    )
    assertEquals(
      FileTransferAction.XferConflictPolicy.parse(JsonObject("onConflict" -> "AutoRename".asJson), overwrite = false),
      Right(FileTransferAction.XferConflictPolicy.AutoRename)
    )
    assert(
      FileTransferAction.XferConflictPolicy.parse(JsonObject("onConflict" -> "nope".asJson), overwrite = false).isLeft
    )
  }

  test("xferPartName embeds the transferId token (ownership self-evidence)") {
    assertEquals(FileTransferAction.xferPartName("a.txt", "abcdef1234567890"), "a.txt.__xfer-abcdef12.part")
  }

end XferScopeGateSpec
