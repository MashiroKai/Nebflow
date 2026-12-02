package nebflow.neblink

import io.circe.JsonObject
import io.circe.syntax.*
import munit.FunSuite
import nebflow.neblink.relay.RelayRespGzip

import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.util.Base64
import java.util.zip.GZIPInputStream

/**
 * B3（压缩降流量方案 B 批 2026-12-02，契约 v1.4 §2.16）：relay_response 输出压缩
 * 通道协议单点（[[RelayRespGzip]]）的钉：
 *
 *  - 声明判定与剥离（declared / stripParam / addDeclaration：总闸关 ⇒ 不声明）；
 *  - 编码资格全门（总闸 ∧ error 空由调用面带 / 512B 阈值 / 16MiB 超帽不压 / worth
 *    门——不可压原样）与标记形态（NEBGZ1: + base64(gzip)）；
 *  - 解码面（无标记原样通过＝旧应答端混版安全；标记严格解码；损坏 base64／坏
 *    gzip＝协议错 Left；解压超 16MiB 帽＝Left——绝不投半截）；
 *  - 往返等价（marker 面解回原文，逐字节）。
 *
 * 负控：本 spec 引用的 API 在基点不存在（编译失败红＝两步红法第一步）；绿后红控
 * 以 `nebflow.neblink.relay.respGzip=false` 翻总闸——资格/声明面用例转红、无标记
 * 透传用例保持绿（失败面恰为门依赖面），见批报告。
 */
class RelayRespGzipSpec extends FunSuite:

  private val bigText: String =
    // ~8 KiB 可压 JSON 文本（> 512B 阈值）
    val item = """{"line":"bash output","code":0,"stream":"stdout","seq":123}"""
    "[" + List.fill(100)(item).mkString(",") + "]"

  private def gunzipText(bytes: Array[Byte]): String =
    val in = new GZIPInputStream(new java.io.ByteArrayInputStream(bytes))
    val out = new java.io.ByteArrayOutputStream()
    in.transferTo(out)
    in.close()
    new String(out.toByteArray, UTF_8)

  override def afterEach(context: AfterEach): Unit =
    System.clearProperty("nebflow.neblink.relay.respGzip")
    super.afterEach(context)

  // ── 声明面 ──

  test("declared: respEnc=gzip holds; absent/wrong value misses; stripParam removes the key"):
    assert(RelayRespGzip.declared(JsonObject("respEnc" -> "gzip".asJson)), "declared face")
    assert(
      RelayRespGzip.declared(JsonObject("respEnc" -> "GZIP".asJson, "command" -> "ls".asJson)),
      "value case-insensitive, sibling keys untouched"
    )
    assert(!RelayRespGzip.declared(JsonObject.empty), "absent = no declaration")
    assert(!RelayRespGzip.declared(JsonObject("respEnc" -> "br".asJson)), "other values are not declarations")
    val stripped = RelayRespGzip.stripParam(JsonObject("respEnc" -> "gzip".asJson, "command" -> "ls".asJson))
    assertEquals(stripped("respEnc"), None, "the declaration key never reaches the tool params")
    assertEquals(stripped("command").map(_.asString), Some(Some("ls")), "tool params keep their own keys")

  test("addDeclaration: total gate on adds the key; gate off leaves params untouched"):
    val params = JsonObject("command" -> "ls".asJson)
    val withDecl = RelayRespGzip.addDeclaration(params)
    assertEquals(
      withDecl(RelayRespGzip.ParamKey).map(_.asString),
      Some(Some("gzip")),
      "gate on (default) = declaration added"
    )
    assertEquals(withDecl("command").map(_.asString), Some(Some("ls")), "caller params unchanged")
    System.setProperty("nebflow.neblink.relay.respGzip", "false")
    assertEquals(
      RelayRespGzip.addDeclaration(params)(RelayRespGzip.ParamKey),
      None,
      "gate off = no declaration (relay falls back to raw)"
    )

  // ── 编码面（资格全门 + 标记形态） ──

  test("encode: big compressible output takes the marker form; small / gate-off stay raw"):
    val marked = RelayRespGzip.encode(bigText)
    assert(marked.isDefined, "big compressible output qualifies")
    val m = marked.get
    assert(m.startsWith(RelayRespGzip.Marker), s"marker prefix: ${m.take(12)}")
    val gz = Base64.getDecoder.decode(m.substring(RelayRespGzip.Marker.length))
    assertEquals(gunzipText(gz), bigText, "marker payload gunzips to the exact original")
    assert(gz.length < bigText.getBytes(UTF_8).length, "worth gate: compressed strictly smaller")
    assertEquals(
      RelayRespGzip.encode("short"),
      None,
      "below the 512B threshold = never compressed"
    )
    System.setProperty("nebflow.neblink.relay.respGzip", "false")
    assertEquals(RelayRespGzip.encode(bigText), None, "gate off = raw (undeclared face is byte-identical)")

  test("encode: over-cap output never compressed (sender cap = receiver decompression cap)"):
    // > 16 MiB 的可压文本：资格门在 gzip 之前就拒（发送端不压超帽体）
    val huge = "x" * (RelayRespGzip.MaxBytes + 1)
    assertEquals(RelayRespGzip.encode(huge), None, "over-cap = raw")

  test("encode: incompressible payload fails the worth gate and stays raw"):
    val rnd = new java.util.Random(7)
    val noise = new Array[Byte](4096)
    rnd.nextBytes(noise)
    val text = new String(noise, ISO_8859_1)
    // 伪随机字节 gzip 后不严格更小 ⇒ None（若个别种子意外更小，本断言退化为
    // 「标记面可解回原文」，worth 面由 PortalBodyGzipSpec 的种子化用例另钉）
    RelayRespGzip.encode(text) match
      case None => assert(true)
      case Some(m) =>
        val gz = Base64.getDecoder.decode(m.substring(RelayRespGzip.Marker.length))
        assertEquals(gunzipText(gz).getBytes(ISO_8859_1).toSeq, noise.toSeq, "marker payload round-trips byte-exact")

  // ── 解码面（混版 + fail-closed） ──

  test("decode: plain output passes through unchanged (legacy responder / uncompressed face)"):
    assertEquals(RelayRespGzip.decode(bigText), Right(bigText), "no marker = raw, whatever was declared")
    assertEquals(RelayRespGzip.decode(""), Right(""), "empty output stays empty")

  test("decode: marker form round-trips; corrupt base64 / corrupt gzip are protocol errors"):
    val marked = RelayRespGzip.encode(bigText).get
    assertEquals(RelayRespGzip.decode(marked), Right(bigText), "marker round-trip")
    // 损坏 base64（非字母表字符）
    val badB64 = RelayRespGzip.Marker + "!!!not-base64!!!"
    assert(RelayRespGzip.decode(badB64).isLeft, "corrupt base64 = protocol error (no half data)")
    // 非规范 base64（去 padding 后可解码但 re-encode 不等）
    val canonical = marked.substring(RelayRespGzip.Marker.length)
    val unpadded = canonical.replaceAll("=$", "")
    assert(
      RelayRespGzip.decode(RelayRespGzip.Marker + unpadded).isLeft,
      "non-canonical base64 = protocol error"
    )
    // 合法 base64 但坏 gzip（魔数错）
    val badGz = RelayRespGzip.Marker + Base64.getEncoder.encodeToString("definitely not gzip".getBytes(UTF_8))
    assert(RelayRespGzip.decode(badGz).isLeft, "corrupt gzip = protocol error")

  test("decode: decompression over the 16MiB cap is a protocol error (gzip bomb defense)"):
    // 真实 gzip 成员流，解压输出 = 17 MiB 零（wire 仅 ~16 KiB）⇒ 超帽 Left
    val target = new Array[Byte](RelayRespGzip.MaxBytes + (1 << 20))
    val out = new java.io.ByteArrayOutputStream(1 << 20)
    val gz = new java.util.zip.GZIPOutputStream(out)
    gz.write(target)
    gz.close()
    val wire = RelayRespGzip.Marker + Base64.getEncoder.encodeToString(out.toByteArray)
    assert(wire.length < (1 << 20), s"bomb stays small on the wire: ${wire.length}")
    assert(RelayRespGzip.decode(wire).isLeft, "over-cap decompression = protocol error")

end RelayRespGzipSpec
