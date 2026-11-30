package nebflow.core.xfer

import java.security.MessageDigest
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * xfer 摘要与落名单源（#3491 M2 层修复）。
 *
 * 原成员居于 `nebflow.dropbox.ChunkedTransfer`（摘要工具节）与
 * `nebflow.dropbox.DropboxUtil`（finalNameCandidate / occupyConflictFreeName）——
 * dropbox 层高于 core ⇒ core.tools 反向引用违规。本批把纯成员**逐字上提**至 core
 * 单源；dropbox 侧经 Scala 3 `export` 保持 API 逐字节不变（dropbox→core 向下合法）。
 * 零功能变更；算名点保持单源（禁第二份算名逻辑）。
 */
object XferDigest:

  // ===== 摘要工具（原 ChunkedTransfer 摘要工具节，逐字搬运）=====

  def sha256Hex(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"$b%02x").mkString

  def sha256Hex(text: String): String = sha256Hex(text.getBytes("UTF-8"))

  def newDigest: MessageDigest = MessageDigest.getInstance("SHA-256")

  def digestHex(d: MessageDigest): String = d.digest().map(b => f"$b%02x").mkString

  /** 流式算一个文件（或文件前 n 字节）的 sha256 —— 有界内存，禁整件读入。 */
  def hashFileStreaming(path: os.Path, limit: Long = -1L): String =
    val digest = newDigest
    if os.exists(path) then
      val in = os.read.inputStream(path)
      try
        val buf = new Array[Byte](64 * 1024)
        var remaining = if limit < 0 then Long.MaxValue else limit
        var n = if remaining > 0 then in.read(buf) else -1
        while n > 0 do
          val take = math.min(n.toLong, remaining).toInt
          digest.update(buf, 0, take)
          remaining -= take
          n = if remaining > 0 then in.read(buf) else -1
      finally in.close()
    digestHex(digest)
  end hashFileStreaming

  // ===== 落名（原 DropboxUtil.finalNameCandidate / occupyConflictFreeName，逐字搬运）=====

  def finalNameCandidate(fileName: String, k: Int, now: ZonedDateTime): String =
    if k == 0 then fileName
    else
      val dot = fileName.lastIndexOf('.')
      val (base, ext) = if dot > 0 then (fileName.substring(0, dot), fileName.substring(dot)) else (fileName, "")
      val ts = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss").format(now)
      if k == 1 then s"${base}_$ts$ext" else s"${base}_${ts}_$k$ext"

  /**
   * 撞名时的**改名落点**（单次请求内可用的原子占据；调用方随后把内容写进去）。
   * 名字仍由 [[finalNameCandidate]] 一处生成 ⇒ **不新增算名点**。
   * 用于 legacy 整件 put 的「撞已有件 ⇒ 改名保留新件、原件零损」。
   */
  def occupyConflictFreeName(
    dir: os.Path,
    fileName: String,
    now: ZonedDateTime,
    maxTries: Int = 64
  ): Either[String, os.Path] =
    def tryAt(k: Int): Either[String, os.Path] =
      if k >= maxTries then Left(s"cannot reserve a unique name for '$fileName' in $dir after $maxTries tries")
      else
        val cand = dir / finalNameCandidate(fileName, k, now)
        try
          java.nio.file.Files
            .newByteChannel(
              cand.toNIO,
              java.nio.file.StandardOpenOption.CREATE_NEW,
              java.nio.file.StandardOpenOption.WRITE
            )
            .close()
          Right(cand)
        catch
          case _: java.nio.file.FileAlreadyExistsException => tryAt(k + 1)
          case e: java.io.IOException =>
            Left(
              s"cannot occupy a conflict-free name for '$fileName' in $dir: ${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)}"
            )
        end try
    tryAt(0)

  end occupyConflictFreeName
end XferDigest
