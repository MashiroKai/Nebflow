package nebflow.core.tools

import cats.effect.IO
import io.circe.JsonObject
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.actor.{AgentKind, AgentRecord, AgentStatus}
import nebflow.core.processor.TaskStuckWatcher

import scala.concurrent.duration.*

class BgWaitTailAndWatchdogSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 30.seconds

  test("formatBgWaitTail: 截取最近 20 行、≤2000 chars 截断标注、且掩码密钥") {
    val lines = (1 to 30).map(i =>
      s"line-$i"
    ) :+ "Authorization: Bearer secret-token-abc123" :+ "api_key=sk-proj-1234567890abcdef"
    val tail = BashTool.formatBgWaitTail(lines.mkString("\n"))
    assert(!tail.contains("line-1\n"), s"earlier lines must be trimmed: $tail")
    assert(tail.contains("line-30"), s"recent lines must be kept: $tail")
    assert(!tail.contains("secret-token-abc123"), s"bearer secret must be redacted: $tail")
    assert(!tail.contains("1234567890abcdef"), s"api_key secret must be redacted: $tail")
    assert(tail.contains("<redacted>"), s"redaction marker expected: $tail")

    val longLines = (1 to 25).map(i => s"item-$i: " + ("x" * 150)).mkString("\n")
    val capped = BashTool.formatBgWaitTail(longLines)
    assert(capped.contains("...[truncated]"), s"char truncation marker expected: $capped")
    val bodyOnly = capped.split("\\]:\n", 2).lastOption.getOrElse("")
    assert(bodyOnly.length <= BashTool.BgWaitTailMaxChars, s"tail body exceeded maxChars: ${bodyOnly.length}")
  }

  test("BashTool bgwait 超时附带日志尾 + 连续 >=2 次防循环引导（正常命令后复位）") {
    val sid = "spec-bgwait-tail-loop"
    val jobId = "job-tail-loop-1"
    val baseCtx = ToolContext(projectRoot = ".", sessionId = Some(sid))
    val cfg = baseCtx.bashConfig.copy(
      foregroundWaitBudgetMs = 200L,
      backgroundWaitMinimumMs = 50L
    )
    val ctx = baseCtx.copy(bashConfig = cfg)
    for
      shell <- ShellSession.forSession(sid)
      _ <- shell.executeBackground("sleep 10", jobIdOverride = Some(jobId))
      _ <- BgTaskRegistry.register(jobId, sid, "long build", kind = "local")
      buf <- BgTaskOutputStore.open(jobId)
      _ <- IO {
        (1 to 25).foreach(i => buf.append(s"step-$i-output"))
        buf.append("token=my-secret-value-999")
      }
      // 第 1 次 bgwait 超时：带日志尾，但还没有连续 >=2 次防循环提示
      res1 <- BashTool.call(
        JsonObject("background_job_id" -> jobId.asJson, "timeout" -> 50.asJson),
        ctx
      )
      // 第 2 次连续 bgwait 超时：带日志尾 + 防循环引导
      res2 <- BashTool.call(
        JsonObject("background_job_id" -> jobId.asJson, "timeout" -> 50.asJson),
        ctx
      )
      // 执行普通命令后复位连续计数
      _ <- BashTool.call(JsonObject("command" -> "echo reset".asJson), ctx)
      res3 <- BashTool.call(
        JsonObject("background_job_id" -> jobId.asJson, "timeout" -> 50.asJson),
        ctx
      )
      _ <- shell.cancelBackgroundJob(jobId).attempt.void
      _ <- ShellSession.destroySession(sid).attempt.void
      _ <- BgTaskRegistry.unregister(jobId).attempt.void
      _ <- BgTaskOutputStore.finalizeTask(jobId, "cancelled", None, None).attempt.void
    yield
      val msg1 = res1.getOrElse(fail(s"res1 failed: $res1"))
      assert(msg1.contains("[Background job running]"), msg1)
      assert(msg1.contains("step-25-output"), s"tail output expected in first bgwait: $msg1")
      assert(!msg1.contains("step-1-output"), s"old lines should be trimmed: $msg1")
      assert(!msg1.contains("my-secret-value-999"), s"secret must be redacted in tail: $msg1")
      assert(!msg1.contains("不要循环调用 bgwait"), s"1st bgwait should not trigger >=2 hint: $msg1")

      val msg2 = res2.getOrElse(fail(s"res2 failed: $res2"))
      assert(msg2.contains("step-25-output"), s"tail output expected in second bgwait: $msg2")
      assert(msg2.contains("不要循环调用 bgwait"), s"2nd consecutive bgwait must include anti-loop hint: $msg2")

      val msg3 = res3.getOrElse(fail(s"res3 failed: $res3"))
      assert(!msg3.contains("不要循环调用 bgwait"), s"counter should reset after normal command: $msg3")
    end for
  }

  test("TaskStuckWatcher 对活跃 bgwait 豁免 stuck? 误报；非活跃或进程已死不豁免") {
    val sid = "spec-bgwait-watchdog"
    val jobId = "job-watchdog-1"
    val now = System.currentTimeMillis()
    val rec = AgentRecord(
      sessionId = sid,
      kind = AgentKind.Delegate,
      rootSessionId = sid,
      status = AgentStatus.Processing,
      lastActivityMs = now - 900_000L, // 15min > 10min stuck threshold
      currentToolName = Some("Bash"),
      currentToolStartedAt = now - 900_000L,
      ref = null
    )
    for
      shell <- ShellSession.forSession(sid)
      _ <- shell.executeBackground("sleep 10", jobIdOverride = Some(jobId))
      _ <- BgTaskRegistry.register(jobId, sid, "long test", kind = "local")
      // 未进入 withActiveBgWait 时不豁免
      before <- TaskStuckWatcher.activeAliveBgWaitSessions(List(rec))
      // 进入 withActiveBgWait 且进程存活时豁免
      during <- BashTool.withActiveBgWait(sid, jobId) {
        TaskStuckWatcher.activeAliveBgWaitSessions(List(rec))
      }
      // 退出 withActiveBgWait 后恢复不豁免
      after <- TaskStuckWatcher.activeAliveBgWaitSessions(List(rec))
      _ <- shell.cancelBackgroundJob(jobId).attempt.void
      _ <- ShellSession.destroySession(sid).attempt.void
      _ <- BgTaskRegistry.unregister(jobId).attempt.void
    yield
      assert(!before.contains(sid), "must not exempt when not actively in bgwait")
      assert(!TaskStuckWatcher.waitingForBgWait(rec, before))
      assert(during.contains(sid), "must exempt when actively in bgwait and job is alive")
      assert(TaskStuckWatcher.waitingForBgWait(rec, during))
      assert(!after.contains(sid), "must stop exempting after bgwait returns")
    end for
  }
end BgWaitTailAndWatchdogSpec
