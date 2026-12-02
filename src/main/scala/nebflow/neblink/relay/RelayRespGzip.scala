package nebflow.neblink.relay

import io.circe.JsonObject

import java.nio.charset.StandardCharsets.UTF_8
import java.util.Base64

/**
 * B3（压缩降流量方案 B 批，契约 v1.4 §2.16）：`relay_response` 输出压缩通道的
 * **协议单点**——请求方声明键、标记形态、阈值、编码与解码全部只住在这里
 * （发送端＝[[nebflow.neblink.relay.NeblinkRelayTunnel]] 应答面；接收端＝
 * [[nebflow.neblink.core.NeblinkClient]] relayExec 面；两侧共用本对象，禁第二份）。
 *
 * 为什么骑在 `output` 字符串里而不是给 relay_response 加帧字段（契约 §2.16 的
 * 核实结论）：server 端 exec HTTP 聚合会把应答帧拆解重组为 `{output, error}`
 * （生产 link-server `routes.rs` relay_exec 的 oneshot 面核实）——新增帧字段会被
 * server **静默丢弃**；`output` 字符串则 device → server → HTTP 调用方逐字透传。
 * 因此 v1.4 把压缩形态定义为 output 的自描述形式：
 *   output = "NEBGZ1:" + base64(gzip(output_utf8))
 *
 * 混版矩阵（契约 §2.16）：旧应答端不认识声明键（params 原样回放进工具入参，工具
 * 忽略未知键）⇒ 恒 raw，声明方读到无标记字符串原样通过；旧请求方从不声明 ⇒ 新
 * 应答端永不发标记；两侧都新且全门通过 ⇒ 标记形态。解码失败＝协议错：整请求报
 * 错，绝不投半截数据。
 *
 * `error` 字段永不压缩（保持可读；非空 error 时 output 本为空串，也过不了阈值门
 * ——调用面仍显式带 error 空 gate，见 NeblinkRelayTunnel）。
 */
object RelayRespGzip:

  /** 声明键：relay_request.params 里的 `respEnc: "gzip"`（server Box<RawValue> 原样回放，零 relay 改动）。 */
  val ParamKey: String = "respEnc"

  /** 声明值（唯一 v1.4 值）。 */
  val ParamValue: String = "gzip"

  /** 标记前缀：编码与版本一个原子自我描述（契约 §2.16）。 */
  val Marker: String = "NEBGZ1:"

  /**
   * 小载不压阈值（契约 §4 参考值 512B）。env `NEBLINK_RESP_COMPRESS_MIN_BYTES`
   * 覆写，钳位 [1, [[MaxBytes]]]。
   */
  val MinBytes: Int =
    val raw = sys.env.get("NEBLINK_RESP_COMPRESS_MIN_BYTES").map(_.trim).filter(_.nonEmpty).flatMap(_.toIntOption)
    math.max(1, math.min(raw.getOrElse(512), MaxBytes))

  /**
   * 解压帽（契约 §4：16 MiB——exec 输出是本链路最大文本载荷，帽比 body_frame 宽），
   * 同时是发送端资格上限（超帽不压）与接收端拒收面（解压超帽=协议错）——两面同钳。
   * env `NEBLINK_RESP_GZIP_MAX_BYTES` 覆写，钳位 [64KiB, 64MiB]。
   */
  val MaxBytes: Int =
    val raw = sys.env.get("NEBLINK_RESP_GZIP_MAX_BYTES").map(_.trim).filter(_.nonEmpty).flatMap(_.toIntOption)
    math.max(64 * 1024, math.min(raw.getOrElse(16 * 1024 * 1024), 64 * 1024 * 1024))

  /**
   * 总闸（与 [[nebflow.shared.Defaults.RelayFrameGzipEnabled]] 同款样式）：prop
   * `nebflow.neblink.relay.respGzip`，缺省 **true**（声明门控本就缺省不发，总闸
   * 只作运维回退面）。def 而非 val：每次现读，测试/运维可即时翻转。
   */
  def enabled: Boolean = sys.props.getOrElse("nebflow.neblink.relay.respGzip", "true").toBoolean

  /** 请求方声明判定（接收端与发送端同一判据，单点）。 */
  def declared(params: JsonObject): Boolean =
    params(ParamKey).flatMap(_.asString).exists(_.trim.equalsIgnoreCase(ParamValue))

  /** 声明键剥离：工具入参只应看到工具自己的参数（cwd/seatCwd 同款纪律）。 */
  def stripParam(params: JsonObject): JsonObject = params.remove(ParamKey)

  /**
   * 请求方在 relayExec 发送面加声明（params 不可变 ⇒ add 返回新对象，调用方原值
   * 不动）；总闸关 ⇒ 原样（无声明 ⇒ 对端永不压）。
   */
  def addDeclaration(params: JsonObject): JsonObject =
    if enabled then params.add(ParamKey, io.circe.Json.fromString(ParamValue)) else params

  /**
   * 应答端编码（契约 §2.16 资格全门）：总闸 ∧ error 空 ∧ 512B ≤ UTF-8 字节 ≤ 16MiB
   * ∧ gzip 严格更小 ⇒ `Marker + base64(gzip)`；任一不过 ⇒ None（调用方用原串）。
   */
  def encode(output: String): Option[String] =
    if !enabled then None
    else
      val raw = output.getBytes(UTF_8)
      if raw.length < MinBytes || raw.length > MaxBytes then None
      else
        val gz = gzipBytes(raw)
        if gz.length < raw.length then Some(Marker + Base64.getEncoder.encodeToString(gz))
        else None // worth 门：不划算不压

  /**
   * 请求端解码：无标记 ⇒ 原样通过（旧应答端/未压缩合法面）；有标记 ⇒ 严格解码
   * （RFC 4648 标准 base64＋gzip 成员流＋输出 ≤ [[MaxBytes]]），任何失败 = Left
   * 协议错——调用方整请求报错，绝不投半截。
   */
  def decode(output: String): Either[String, String] =
    if !output.startsWith(Marker) then Right(output)
    else
      val b64 = output.substring(Marker.length)
      try
        val gz = Base64.getDecoder.decode(b64)
        // 严格 base64（canoncial re-encode check，对齐 codec 的 jsonBase64 纪律）
        if Base64.getEncoder.encodeToString(gz) != b64 then Left("marker payload is not canonical base64")
        else
          gunzipBytes(gz, MaxBytes).map(new String(_, UTF_8))
      catch case _: IllegalArgumentException => Left("marker payload is not valid base64")

  /** gzip 压缩（JDK GZIPOutputStream，级别为实现常量非契约值）。 */
  private def gzipBytes(bytes: Array[Byte]): Array[Byte] =
    val out = new java.io.ByteArrayOutputStream(math.max(64, bytes.length / 4))
    val gz = new java.util.zip.GZIPOutputStream(out)
    gz.write(bytes)
    gz.close()
    out.toByteArray

  /**
   * gzip 解压（帽内读：超出即 fail——gzip 炸弹防线，wire 字节受传输钳制而解压字节
   * 不受，两面必须同钳）。任何 IOException（非魔数/deflate 损坏/CRC 尾码错/截断）
   * ⇒ Left。
   */
  private def gunzipBytes(bytes: Array[Byte], maxBytes: Int): Either[String, Array[Byte]] =
    try
      val in = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(bytes))
      val out = new java.io.ByteArrayOutputStream(math.max(64, bytes.length * 2))
      val buf = new Array[Byte](16 * 1024)
      var total = 0L
      var over = false
      var eof = false
      while !eof && !over do
        val n = in.read(buf)
        if n < 0 then eof = true
        else
          total += n
          if total > maxBytes.toLong then over = true else out.write(buf, 0, n)
      in.close()
      if over then Left(s"gzip decompressed over cap (max=$maxBytes, wire=${bytes.length})")
      else Right(out.toByteArray)
    catch case e: java.io.IOException => Left(s"gzip decode failed (${e.getClass.getSimpleName})")

end RelayRespGzip
