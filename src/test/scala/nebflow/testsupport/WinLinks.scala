package nebflow.testsupport

import java.nio.file.{Files, Path}

/**
 * Windows 特权适配的链接夹具（debt-scala-final 批 2026-12-03；先例 =
 * AskWriteScopeSpec 的 runMklinkJunction 兜底腿）。
 *
 * 非管理员 Windows 无 `createSymbolicLink` 特权（「客户端没有所需的特权」）：
 *   · 目录链接 ⇒ `mklink /J` junction（目录符号链的免特权同物，遍历/解析语义一致）；
 *   · 悬空目录链接 ⇒ 先 junction 到临时目录再删目标（dangling 形态）。
 *   · 文件符号链没有免特权同物（hard link 与目标同 inode，替位写穿透目标字节）——
 *     性质不等价时调用方不要兜底，改用平台能力 assume（PerceptionCoreSpec 先例）。
 */
object WinLinks:

  def runMklinkJunction(link: Path, targetDir: Path): Unit =
    val pb = new ProcessBuilder(
      "cmd.exe",
      "/c",
      "mklink",
      "/J",
      link.toAbsolutePath.toString,
      targetDir.toAbsolutePath.toString
    )
    pb.redirectErrorStream(true)
    val proc = pb.start()
    val out = new String(proc.getInputStream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
    val rc = proc.waitFor()
    assert(rc == 0, s"mklink /J failed ($rc): $out")

  /** 目录链接：符号链优先，免特权主机落 junction。 */
  def linkDirOrJunction(link: Path, targetDir: Path): Unit =
    try Files.createSymbolicLink(link, targetDir)
    catch
      case _: java.nio.file.FileSystemException | _: UnsupportedOperationException =>
        Files.deleteIfExists(link)
        runMklinkJunction(link, targetDir)

  /** 悬空目录链接：junction → 临时目录 → 删目标（dangling 形态）。 */
  def createDanglingDirLink(link: Path): Unit =
    try
      Files.createSymbolicLink(link, link.getParent.resolve("dangling-missing-target"))
      ()
    catch
      case _: java.nio.file.FileSystemException | _: UnsupportedOperationException =>
        val tmpTarget = Files.createTempDirectory(link.getParent, "dangling-target-")
        Files.deleteIfExists(link)
        runMklinkJunction(link, tmpTarget)
        Files.delete(tmpTarget)
