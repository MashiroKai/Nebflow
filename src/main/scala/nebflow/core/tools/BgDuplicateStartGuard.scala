package nebflow.core.tools

import cats.effect.IO
import cats.syntax.all.*

/**
 * bgguard 批（fixbgdup 第 2 阶段 · 裁定 2026-12-01 08:45）护栏 1：
 * **同一会话内，同一条命令仍在后台运行时，新的后台启动请求被确定性拒绝。**
 *
 * 机制依据（fixbgdup 第 1 阶段实证，夹具 `D:/stand-tmp/stand-fixbgdup/fixture-cases.md`
 * 案例 2/3）：delegate 模型谎报「后台任务已完成」后立刻重发同一条后台命令（甚至前台
 * 直跑），造成同树多轮 check:static / sbt 并发互叠（Windows sbt boot 管道锁冲突即由此
 * 而来）。引擎此前对同命令重复后台启动零防御。
 *
 * 规则（任务书 bgguard.md §护栏 1）：
 *   - 判定面 = 本会话在跑任务图（`ShellSession.findRunningSameCommand`，会话私有
 *     `backgroundJobs`——会话私有即天然跨会话隔离）；「仍在运行」= 任务图条目的
 *     deferred 未落终态（既有单一事实源，与完成回调/消费路径同源）；
 *   - 命令同一性 = 整条 `command` 去首尾空白后逐字相同（不归一化、不比参数语义）；
 *     `persistent` 标记差异不影响判定（同命令即同命令）；
 *   - 拒绝 = 结构化 `ToolError`（渲染成可读工具回执，同 `BgTaskRegistry.gateCreation`
 *     拒绝先例）：运行中 jobId、已运行时长、启动时刻、原命令摘要 + 提示
 *     「等它的完成通知，或先 cancel 再重起」；
 *   - 边界：前台命令（run_in_background 缺省/false）不受影响；`background_job_id`
 *     的等待/取消不受影响；跨会话互不影响；auto-background 收编腿与设备腿不设闸
 *     （它们不是「新起跑同命令」）。接线点 = BashTool 显式后台腿（persistent 与否
 *     都先过闸）。
 *
 * 判定纯度：本对象只读会话任务图、只产回执，零副作用——「拒绝」本身不取消、
 * 不杀任何进程（原任务照跑）。
 */
object BgDuplicateStartGuard:

  /** 闸门入口：命中 ⇒ Some(结构化拒绝回执)；未命中 ⇒ None（调用方照常起跑）。 */
  def gate(shell: ShellSession, command: String): IO[Option[ToolError]] =
    shell.findRunningSameCommand(command).map(_.map(refusal(_)))

  /** 结构化拒绝文案（单点，spec 断言锚）。 */
  def refusal(dup: RunningDuplicate, nowMs: Long = System.currentTimeMillis()): ToolError =
    val elapsedMs = math.max(0L, nowMs - dup.startedAtMs)
    val started = java.time.Instant
      .ofEpochMilli(dup.startedAtMs)
      .atZone(java.time.ZoneId.systemDefault())
      .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"))
    val digest = dup.command.trim.split('\n').headOption.getOrElse(dup.command.trim).take(120)
    ToolError(
      s"""[Background job duplicate refused] 这条命令已在后台运行，未再启动第二个：
         |- 运行中 jobId: ${dup.jobId}
         |- 已运行: ${BgNotifyPayload.formatDuration(elapsedMs)}（启动于 $started）
         |- 命令: $digest
         |等它的完成通知，或先 cancel 再重起（background_job_id + cancel_background_job: true）。""".stripMargin
    )
end BgDuplicateStartGuard
