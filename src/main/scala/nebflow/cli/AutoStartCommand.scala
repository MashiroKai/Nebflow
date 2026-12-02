package nebflow.cli

import cats.effect.IO
import io.circe.syntax.given
import nebflow.core.{AutoStartAudit, AutoStartService}

object AutoStartCommand extends CliCommand:
  def name = "autostart"
  def description = "Enable or disable auto-start on boot"
  def subcommands = List(AutoStartEnable, AutoStartDisable, AutoStartStatus, AutoStartAuditSub)

  def examples =
    List("stand autostart enable", "stand autostart disable", "stand autostart status", "stand autostart audit")

  // Core logic lives in core/AutoStartService (shared with the gateway
  // settings-panel WS toggle, F2). The CLI is a thin shell over it.

  private object AutoStartEnable extends CliSubcommand:
    def name = "enable"
    def description = "Enable auto-start on boot"
    def params = Nil

    def run(ctx: CliContext): IO[CliResult] =
      AutoStartService.enable().map(toCliResult)

  private object AutoStartDisable extends CliSubcommand:
    def name = "disable"
    def description = "Disable auto-start on boot"
    def params = Nil

    def run(ctx: CliContext): IO[CliResult] =
      AutoStartService.disable().map(toCliResult)

  private object AutoStartStatus extends CliSubcommand:
    def name = "status"
    def description = "Check if auto-start is enabled"
    def params = Nil

    def run(ctx: CliContext): IO[CliResult] =
      AutoStartService.status().map { st =>
        if ctx.json then
          CliResult.Json(
            io.circe.Json.obj(
              "enabled" -> st.enabled.asJson,
              "supported" -> st.supported.asJson,
              "reason" -> st.reason.asJson
            )
          )
        else if !st.supported then
          CliResult.text(
            "Auto-start: unavailable",
            st.reason.getOrElse("")
          )
        else CliResult.text(if st.enabled then "Auto-start: enabled" else "Auto-start: disabled")
      }

  end AutoStartStatus

  /**
   * `stand autostart audit` —— 自启登记自检面（宿主保护第一期 · 任务书③；接手
   * r2 追加非产品登录自启任务告警）。**纯读**：只查不删不改，给派发席的删除/
   * 重登记命令只是输出文本。Windows 实机查询面；非 Windows 平台如实报告
   * 「本阶段未实现」（枚举腿是 PowerShell/schtasks）。
   */
  private object AutoStartAuditSub extends CliSubcommand:
    def name = "audit"
    def description = "Read-only self-check of the auto-start registration and logon tasks"
    def params = Nil

    def run(ctx: CliContext): IO[CliResult] =
      // static-layers-fix 批（2026-12-02）：平台判定改读 shared.OsFamily 单源——
      // 原经 gateway.WindowsProcs 读 isWindows 是 cli→gateway 反向边（scala-layers 闸红）。
      if nebflow.shared.OsFamily.isWindows then
        IO.blocking {
          val (findings, notes) = AutoStartAudit.run()
          if ctx.json then
            import io.circe.syntax.*
            CliResult.Json(
              io.circe.Json.obj(
                "notes" -> notes.asJson,
                "findings" -> findings
                  .map(f =>
                    io.circe.Json.obj(
                      "severity" -> f.severity.asJson,
                      "task" -> f.taskName.asJson,
                      "message" -> f.message.asJson,
                      "command" -> f.command.asJson
                    )
                  )
                  .asJson,
                "reregisterCommand" -> "stand autostart enable".asJson
              )
            )
          else CliResult.text(AutoStartAudit.render(findings, notes)*)
        }
      else
        IO.pure(
          CliResult.text(
            "autostart audit: 本阶段只实现了 Windows 查询面（schtasks/PowerShell）；",
            "当前平台的登记状态见 stand autostart status"
          )
        )

  end AutoStartAuditSub

  private def toCliResult(res: AutoStartService.OpResult): CliResult =
    if res.ok then CliResult.text((res.message :: res.detail)*)
    else CliResult.Error(res.message)

end AutoStartCommand
