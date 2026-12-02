package nebflow.shared

import java.nio.charset.StandardCharsets

/**
 * 子进程输出的字符集判定单源（static-layers-fix 批 2026-12-02 自 cli.DetachedApply
 * 下沉；GBK 控制台批 2026-12-01 · #3606 阶段二引入）：**严格 UTF-8 探测 → GBK →
 * ISO-8859-1（永不抛）**。中文 Windows 的 schtasks/netstat 控制台文案是 OEM
 * 936/GBK 字节，旧实现按 UTF-8 严格解码直接抛 MalformedInputException，把 rc=0
 * 的成功误判成注册失败（#3605 事故缺陷一）。判定口径与
 * `nebflow.core.tools.shell` 的 detectCharset 同源（严格探测优先，防「GBK 可解码
 * 的 UTF-8」误判）；本处整段字节一次判定，无探测切片截断，故不需要 shell.scala
 * 的切半尾字容忍。
 *
 * 下沉原因（层级）：core/AutoStartService（boot 对账，经 AutoStartAudit）与
 * cli/DetachedApply（apply runner）两侧共用同一判定链——cli 层不再是 core 的
 * 合法上游，单源落 shared 底层（shared/Config.configFilePort 下沉同款先例）。
 */
object ChildProcOutput:

  def decodeChildOutput(bytes: Array[Byte]): String =
    if bytes.isEmpty then ""
    else if isStrictUtf8(bytes) then new String(bytes, StandardCharsets.UTF_8)
    else
      try new String(bytes, "GBK")
      catch case _: Throwable => new String(bytes, StandardCharsets.ISO_8859_1)

  /**
   * 通过 `ProcessBuilder` 执行子进程并合并 stdout/stderr，再用 `decodeChildOutput` 解码输出。
   * 禁止对 `schtasks` 等 Windows 控制台工具使用 `scala.sys.process..!!`（UTF-8 默认解码在中文
   * Windows OEM 936/GBK 下会抛 `MalformedInputException`）。
   */
  def runAndDecode(cmd: Seq[String]): (Int, String) =
    val pb = new java.lang.ProcessBuilder(cmd*)
    pb.redirectErrorStream(true)
    val proc = pb.start()
    val raw =
      try proc.getInputStream.readAllBytes()
      catch
        case e: Throwable =>
          proc.destroyForcibly()
          throw e
    val rc = proc.waitFor()
    (rc, decodeChildOutput(raw))

  private def isStrictUtf8(bytes: Array[Byte]): Boolean =
    try
      java.nio.charset.Charset
        .forName("UTF-8")
        .newDecoder()
        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        .decode(java.nio.ByteBuffer.wrap(bytes))
      true
    catch case _: java.nio.charset.CharacterCodingException => false

end ChildProcOutput
