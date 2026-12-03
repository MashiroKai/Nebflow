package nebflow.testsupport

import scala.jdk.CollectionConverters.*

import java.nio.file.Files

/**
 * Windows-safe cleanup for per-test data roots（debt-scala-final 批 2026-12-03）。
 *
 * 三个 Windows-only 清理面，全部是「测试修稳」而非断言变化：
 *
 *   1. 进程级句柄未放：`DelegateIndex` 单连接（`delegate-index/delegates.db`）与
 *      `DbHost` 句柄（`INSTANCE.lock` FileChannel + db 文件）在测试体结束后仍开着。
 *      POSIX 允许删除打开中的文件，Windows 报「另一个程序正在使用此文件，进程无法
 *      访问」⇒ 删树前先放掉两类句柄（生产关闭面 = `DelegateIndex.close()` /
 *      `DbHost.closeAll()`，均幂等；顺序测试 JVM 里此时只有本测试的根是活的）。
 *   2. 只读文件删不掉：git 夹具（pin clone）把 pack/idx 写成只读，Windows 删只读
 *      文件报 AccessDeniedException ⇒ 删前清只读位（仅 NTFS DOS 视图）。
 *   3. 释放与后台 fiber 收尾之间的微小竞态 ⇒ 有界重试（2s 窗口）。
 */
object SpecCleanup:

  def removeTree(root: os.Path): Unit =
    releaseHandles()
    var last: Option[Throwable] = None
    var removed = false
    for i <- 1 to 5 if !removed do
      try
        os.remove.all(root)
        removed = true
      catch
        case e: Throwable =>
          last = Some(e)
          clearReadOnlyRec(root)
          if i < 5 then Thread.sleep(200L * i.toLong)
    if !removed then throw last.getOrElse(new java.io.IOException(s"removeTree failed: $root"))

  /** 放掉进程级文件句柄（幂等；无句柄时为 no-op）。 */
  def releaseHandles(): Unit =
    try nebflow.core.delegate.DelegateIndex.close()
    catch case _: Throwable => ()
    try nebflow.db.DbHost.closeAll()
    catch case _: Throwable => ()

  private def clearReadOnlyRec(root: os.Path): Unit =
    try
      if Files.exists(root.toNIO) then
        os.walk(root).foreach(clearReadOnly)
        clearReadOnly(root)
    catch case _: Throwable => ()

  private def clearReadOnly(p: os.Path): Unit =
    try
      val file = p.toNIO
      if Files.isRegularFile(file) then
        val view = Files.getFileAttributeView(file, classOf[java.nio.file.attribute.DosFileAttributeView])
        if view != null then view.setReadOnly(false)
    catch case _: Throwable => ()
