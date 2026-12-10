// scalafix:off DisableSyntax.return
package nebflow.core.migration

import java.io.{BufferedInputStream, BufferedOutputStream, EOFException, InputStream, OutputStream}
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.zip.{GZIPInputStream, GZIPOutputStream}

/**
 * 零外部依赖的 USTAR + GNU `@LongLink` `.tar.gz` 读写器，供 `stand pack` / `stand apply` 使用。
 * 解包时严格校验归档内相对路径，拒绝绝对路径与 `..` 目录穿越。
 */
object TarGzArchive:

  private val BlockSize = 512
  private val LongLinkName = "././@LongLink"

  final case class ArchiveEntry(relativePath: String, bytes: Array[Byte], mtimeMs: Long = 0L)

  def write(outputPath: os.Path, entries: Seq[ArchiveEntry]): Unit =
    os.makeDir.all(outputPath / os.up)
    val tmp = outputPath / os.up / s".${outputPath.last}.tmp-${java.util.UUID.randomUUID().toString.take(8)}"
    try
      val fos = new BufferedOutputStream(Files.newOutputStream(tmp.toNIO))
      val gzos = new GZIPOutputStream(fos)
      try
        entries.foreach { entry =>
          val cleanPath = normalizeRelPath(entry.relativePath)
          val pathBytes = cleanPath.getBytes(StandardCharsets.UTF_8)
          val mtimeSec = (entry.mtimeMs / 1000L).max(0L)
          if pathBytes.length > 100 then
            val longBytes = pathBytes :+ 0.toByte
            writeHeader(gzos, LongLinkName, longBytes.length.toLong, mtimeSec, typeFlag = 'L'.toByte)
            writePayload(gzos, longBytes)
            val truncated = new String(pathBytes.take(100), StandardCharsets.UTF_8)
            writeHeader(gzos, truncated, entry.bytes.length.toLong, mtimeSec, typeFlag = '0'.toByte)
            writePayload(gzos, entry.bytes)
          else
            writeHeader(gzos, cleanPath, entry.bytes.length.toLong, mtimeSec, typeFlag = '0'.toByte)
            writePayload(gzos, entry.bytes)
        }
        gzos.write(new Array[Byte](BlockSize * 2))
        gzos.finish()
      finally gzos.close()
      Files.move(tmp.toNIO, outputPath.toNIO, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    finally if os.exists(tmp) then os.remove.all(tmp)

  def extractTo(bundlePath: os.Path, targetDir: os.Path): List[String] =
    val fis = new BufferedInputStream(Files.newInputStream(bundlePath.toNIO))
    val gzis = new GZIPInputStream(fis)
    val extracted = List.newBuilder[String]
    var pendingLongName: Option[String] = None
    try
      var done = false
      while !done do
        val header = readExactOrZero(gzis, BlockSize)
        if header.isEmpty || header.forall(_ == 0.toByte) then done = true
        else
          val typeFlag = header(156)
          val size = parseOctal(header, 124, 12)
          val rawName = parseString(header, 0, 100)
          val prefix = parseString(header, 345, 155)
          val headerName =
            if prefix.nonEmpty then s"$prefix/$rawName" else rawName

          val payload = readExact(gzis, size.toInt)
          val rem = (size % BlockSize).toInt
          if rem > 0 then skipExact(gzis, BlockSize - rem)

          if typeFlag == 'L'.toByte then
            val longStr = new String(payload, StandardCharsets.UTF_8).takeWhile(_ != '\u0000')
            pendingLongName = Some(longStr)
          else if typeFlag == '5'.toByte then pendingLongName = None
          else
            val actualName = pendingLongName.getOrElse(headerName)
            pendingLongName = None
            val safeRel = validateSafeRelPath(actualName)
            val dest = targetDir / os.RelPath(safeRel)
            os.makeDir.all(dest / os.up)
            Files.write(dest.toNIO, payload)
            extracted += safeRel
      extracted.result()
    finally gzis.close()

  private def normalizeRelPath(p: String): String =
    val s = p.replace('\\', '/').stripPrefix("./").stripPrefix("/")
    if s.isEmpty || s.split('/').exists(seg => seg == ".." || seg == ".") then
      throw IllegalArgumentException(s"Invalid archive relative path: $p")
    s

  private def validateSafeRelPath(p: String): String =
    val s = p.replace('\\', '/').stripPrefix("./")
    if s.isEmpty || s.startsWith("/") || s.contains(":") || s.split('/').exists(seg => seg == ".." || seg == ".") then
      throw SecurityException(s"Unsafe archive entry path rejected: $p")
    s

  private def writeHeader(
    out: OutputStream,
    name: String,
    size: Long,
    mtimeSec: Long,
    typeFlag: Byte
  ): Unit =
    val header = new Array[Byte](BlockSize)
    val nameBytes = name.getBytes(StandardCharsets.UTF_8)
    System.arraycopy(nameBytes, 0, header, 0, math.min(nameBytes.length, 100))
    writeOctal(header, 100, 8, 0x1a4)
    writeOctal(header, 108, 8, 0)
    writeOctal(header, 116, 8, 0)
    writeOctal(header, 124, 12, size)
    writeOctal(header, 136, 12, mtimeSec)
    java.util.Arrays.fill(header, 148, 156, ' '.toByte)
    header(156) = typeFlag
    val magic = "ustar\u000000".getBytes(StandardCharsets.US_ASCII)
    System.arraycopy(magic, 0, header, 257, 8)
    val checksum = header.foldLeft(0L)((acc, b) => acc + (b & 0xff))
    val chkStr = String.format("%06o\u0000 ", Long.box(checksum))
    val chkBytes = chkStr.getBytes(StandardCharsets.US_ASCII)
    System.arraycopy(chkBytes, 0, header, 148, 8)
    out.write(header)

  private def writePayload(out: OutputStream, bytes: Array[Byte]): Unit =
    if bytes.nonEmpty then out.write(bytes)
    val rem = bytes.length % BlockSize
    if rem > 0 then out.write(new Array[Byte](BlockSize - rem))

  private def writeOctal(buf: Array[Byte], offset: Int, length: Int, value: Long): Unit =
    val fmt = s"%0${length - 1}o\u0000"
    val str = String.format(fmt, Long.box(value))
    val bytes = str.getBytes(StandardCharsets.US_ASCII)
    System.arraycopy(bytes, 0, buf, offset, math.min(bytes.length, length))

  private def parseOctal(buf: Array[Byte], offset: Int, length: Int): Long =
    val str = new String(buf, offset, length, StandardCharsets.US_ASCII)
      .takeWhile(c => c != '\u0000' && c != ' ')
      .trim
    if str.isEmpty then 0L else java.lang.Long.parseLong(str, 8)

  private def parseString(buf: Array[Byte], offset: Int, length: Int): String =
    new String(buf, offset, length, StandardCharsets.UTF_8).takeWhile(_ != '\u0000')

  private def readExactOrZero(in: InputStream, len: Int): Array[Byte] =
    val buf = new Array[Byte](len)
    var read = 0
    while read < len do
      val n = in.read(buf, read, len - read)
      if n < 0 then
        if read == 0 then return Array.emptyByteArray
        else throw new EOFException("Unexpected EOF in tar header")
      read += n
    buf

  private def readExact(in: InputStream, len: Int): Array[Byte] =
    if len == 0 then return Array.emptyByteArray
    val buf = new Array[Byte](len)
    var read = 0
    while read < len do
      val n = in.read(buf, read, len - read)
      if n < 0 then throw new EOFException("Unexpected EOF in tar payload")
      read += n
    buf

  private def skipExact(in: InputStream, len: Int): Unit =
    var remaining = len
    val scratch = new Array[Byte](math.min(len, 512))
    while remaining > 0 do
      val n = in.read(scratch, 0, math.min(remaining, scratch.length))
      if n < 0 then throw new EOFException("Unexpected EOF skipping tar padding")
      remaining -= n

end TarGzArchive
