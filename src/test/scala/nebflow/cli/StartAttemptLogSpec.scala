package nebflow.cli

import nebflow.shared.PathUtil

/**
 * 启动腿尝试留痕 spec（自启 rc=1 事故批 2026-12-02）：Task Scheduler 等
 * 无控制台宿主里启动面 stdout/stderr 全被丢弃，02:53 的 rc=1 零证据盲查
 * 4h20m —— 本 spec 钉三件事：单行纪律、落盘可读、**best-effort 恒吞**
 * （留痕绝不拦启动主链）。文件面全在临时根（withTempRoot 换根 ⇒ machineRoot
 * 一并被钉，绝不写生产根）。
 */
class StartAttemptLogSpec extends munit.FunSuite:

  private def withTempRoot(f: => Unit): Unit =
    val originalRoot = PathUtil.dataRoot
    val tmp = os.temp.dir(prefix = "start-attempt-spec-")
    try
      PathUtil.setDataRoot(tmp)
      f
    finally
      PathUtil.setDataRoot(originalRoot)
      os.remove.all(tmp)
      StartAttemptLog.pathOverride = None

  test("renderLine folds CR/LF into spaces (single-line log discipline)") {
    assertEquals(
      StartAttemptLog.renderLine("2026-12-02 08:00:00", "a\nb\r\nc\rd"),
      "2026-12-02 08:00:00 a b c d"
    )
  }

  test("append lands one line per call on <machineRoot>/logs/start-attempt.log") {
    withTempRoot {
      StartAttemptLog.append("start: daemon child ready (pid 42, port 39141)")
      StartAttemptLog.append("start refused: foreign occupant on port 6138")
      val f = StartAttemptLog.path
      assert(os.exists(f), s"attempt log must exist at $f")
      val lines = os.read(f).linesIterator.toList
      assertEquals(lines.size, 2, lines.mkString("\n"))
      assert(lines(0).contains("pid 42"), lines(0))
      assert(lines(1).contains("foreign occupant"), lines(1))
      assert(
        lines.forall(l => l.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2} .*")),
        s"every line carries a timestamp prefix: ${lines.mkString(" | ")}"
      )
    }
  }

  test("append never throws on a poisoned path (best-effort iron rule)") {
    val blocker = os.temp.dir(prefix = "start-attempt-poison-")
    try
      // 父级是一个「文件」⇒ makeDir.all 必败 ⇒ append 必须静默吞掉，绝不抛出
      val poisoned = blocker / "logs" / "start-attempt.log"
      os.write.over(blocker / "logs", "x", createFolders = true)
      StartAttemptLog.pathOverride = Some(poisoned)
      StartAttemptLog.append("this line must not blow up")
      // 走到这里 = append 未抛出（never-throw 契约本体）；毒路径下不可能落盘。
      assert(!os.exists(poisoned), "poisoned path stays unwritten")
    finally os.remove.all(blocker)
  }

  test("io leg composes and lands the same line (assembly face)") {
    import cats.effect.unsafe.implicits.global
    withTempRoot {
      StartAttemptLog.io("start: daemon child readiness timeout - destroyed (pid 7)").unsafeRunSync()
      val lines = os.read(StartAttemptLog.path).linesIterator.toList
      assertEquals(lines.size, 1, lines.mkString("\n"))
      assert(lines(0).contains("readiness timeout"), lines(0))
    }
  }
