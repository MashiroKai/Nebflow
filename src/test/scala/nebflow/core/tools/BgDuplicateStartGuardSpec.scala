package nebflow.core.tools

import cats.effect.IO
import cats.syntax.all.*
import munit.CatsEffectSuite

import scala.concurrent.duration.*

/**
 * bgguard 批（fixbgdup 第 2 阶段 · 裁定 2026-12-01 08:45）护栏 1 红绿测试：
 * **同一会话内，同一条命令仍在后台运行时，再次以后台方式启动同命令必须被确定性拒绝**。
 *
 * 机制依据（第 1 阶段实证，`D:/stand-tmp/stand-fixbgdup/fixture-cases.md` 案例 2/3）：
 * 模型谎报「后台任务已完成」后立刻重发同一条后台命令（甚至 foreground 直跑），
 * 造成同树多轮 check:static / sbt 并发互叠。引擎此前对同命令重复后台启动零防御。
 *
 * 规则（任务书 bgguard.md §护栏 1）：
 *   - 同会话 + 整条 command 去首尾空白后逐字相同 + 仍在运行 ⇒ 结构化拒绝
 *     （运行中 jobId、已运行时长、启动时刻、原命令摘要、提示「等完成通知或先 cancel」）；
 *   - `persistent` 标记不同也算相同；前台命令、`background_job_id` 等待/取消、
 *     跨会话互不影响。
 *
 * 判定面 = `ShellSession` 的在跑任务图（会话私有，天然跨会话隔离）；拒绝文案
 * 与闸门入口 = `BgDuplicateStartGuard`（生产接线在 BashTool 显式后台腿）。
 */
class BgDuplicateStartGuardSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 60.seconds

  private def destroy(sid: String): IO[Unit] = ShellSession.destroySession(sid).attempt.void

  /** 等到该 jobId 不再被判「在跑」（真实进程退出），上限 15s。 */
  private def waitUntilGone(shell: ShellSession, command: String): IO[Unit] =
    BgDuplicateStartGuard
      .gate(shell, command)
      .iterateWhile(_.isDefined)
      .timeoutAndForget(15.seconds)
      .void
      .handleErrorWith(_ => IO.unit)

  test("dup-1: 同命令仍在跑 ⇒ 拒绝（结构化：jobId/已运行时长/启动时刻/命令摘要/提示）") {
    val sid = "bg-dup-1"
    for
      shell <- ShellSession.forSession(sid)
      _ <- shell.executeBackground("sleep 4", description = Some("来源支 check:static（dup 用例）"))
      gate1 <- BgDuplicateStartGuard.gate(shell, "sleep 4")
      gate1b <- BgDuplicateStartGuard.gate(shell, "  sleep 4  ") // 去首尾空白后同命令
      gateDiff <- BgDuplicateStartGuard.gate(shell, "sleep 5")
    yield
      destroy(sid).start.void.unsafeRunAndForget()
      // 拒绝在场
      assert(gate1.isDefined, "same command still running must be refused")
      assert(gate1b.isDefined, "trim-equal command must be refused too (trim rule)")
      assert(gateDiff.isEmpty, "a different command must pass the gate")
      // 结构化字段齐全
      val msg = gate1.getOrElse(fail("expected refusal")).message
      assert(msg.contains("sleep 4"), s"refusal must quote the command summary: $msg")
      assert(msg.contains("已运行"), s"refusal must include elapsed duration: $msg")
      assert(msg.contains("启动于"), s"refusal must include start time: $msg")
      assert(msg.contains("cancel"), s"refusal must hint cancel path: $msg")
      assert(msg.contains("完成通知"), s"refusal must hint waiting for completion notification: $msg")
      // 不起第二个：拒绝后任务图里同命令仍只有一条在跑
  }

  test("dup-2: 前一个已结束 ⇒ 放行（同命令可重跑）") {
    val sid = "bg-dup-2"
    for
      shell <- ShellSession.forSession(sid)
      _ <- shell.executeBackground("sleep 1", description = Some("dup-2 首轮"))
      _ <- waitUntilGone(shell, "sleep 1")
      gate <- BgDuplicateStartGuard.gate(shell, "sleep 1")
    yield
      assert(gate.isEmpty, "after the previous run finished, the same command must be allowed again")
      destroy(sid).start.void.unsafeRunAndForget()
  }

  test("dup-3: 跨会话互不影响（另一会话同命令在跑，本会话放行）") {
    val sidA = "bg-dup-3a"
    val sidB = "bg-dup-3b"
    for
      shellA <- ShellSession.forSession(sidA)
      shellB <- ShellSession.forSession(sidB)
      _ <- shellA.executeBackground("sleep 4", description = Some("dup-3 A 会话"))
      gateB <- BgDuplicateStartGuard.gate(shellB, "sleep 4")
      gateA <- BgDuplicateStartGuard.gate(shellA, "sleep 4")
    yield
      assert(gateA.isDefined, "session A's own running duplicate must be refused")
      assert(gateB.isEmpty, "session B must NOT be blocked by session A's running job")
      destroy(sidA).start.void.unsafeRunAndForget()
      destroy(sidB).start.void.unsafeRunAndForget()
  }

  test("dup-4: persistent 服务同命令二次 ⇒ 同样拒（persistent 标记差异不算新命令）") {
    val sid = "bg-dup-4"
    for
      shell <- ShellSession.forSession(sid)
      _ <- shell.executeBackground(
        "sleep 4",
        description = Some("dup-4 服务型"),
        persistent = true
      )
      gate <- BgDuplicateStartGuard.gate(shell, "sleep 4")
    yield
      assert(
        gate.isDefined,
        "a second (persistent or not) start of the same running command must be refused"
      )
      destroy(sid).start.void.unsafeRunAndForget()
  }
end BgDuplicateStartGuardSpec
