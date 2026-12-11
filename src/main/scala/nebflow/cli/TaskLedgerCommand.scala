package nebflow.cli

import cats.effect.IO
import nebflow.core.project.TaskLedgerStore

/**
 * `stand task-ledger` —— 统一任务账本（`tasks-v2.json`）的清淤 CLI（账本清淤专项，
 * 作者令 2026-12-10）：
 * - `dredge`: 扫描**open 且无推进证据**的淤积条目（`lastEvidenceAt` 缺失或早于截止线，
 *   且 `updatedAt` 同样早于截止线——排除「仍在被触碰但从没记证据」的边界抖动），
 *   `--apply` 时逐条 `close`（`actor=dredge`，历史留痕；终态 30 天后随 TTL 自然退役，
 *   误关可 `complete` 从 `closed` 提升）。
 * - 默认 dry-run；`--apply` 为显式意图门（账本是单实例文件，无副本回写形态）。
 *
 * 对齐「任务=快变状态、闭环即退役」铁律（TaskList 设计 T2 / 合流设计 §1.1）；与
 * `TaskLedgerDueReminder` 的 stale-evidence 兜底档位互补：提醒器管增量，清淤管存量。
 */
object TaskLedgerCommand extends CliCommand:

  def name = "task-ledger"
  def description = "统一任务账本清淤（open 淤积扫描与批量闭环；默认 dry-run）"
  def subcommands = List(Dredge)

  def examples = List(
    "stand task-ledger dredge",
    "stand task-ledger dredge --older-than-days 30 --limit 500",
    "stand task-ledger dredge --older-than-days 30 --apply"
  )

  private def isFlagSet(ctx: CliContext, key: String): Boolean =
    ctx.args.get(key).exists(v => v == "true" || v.isEmpty)

  private def updatedAtMs(t: nebflow.core.project.TaskEntry): Long =
    t.updatedAt.flatMap(s => scala.util.Try(java.time.Instant.parse(s.trim).toEpochMilli).toOption).getOrElse(0L)

  private object Dredge extends CliSubcommand:
    def name = "dredge"
    def description = "扫描 open 且无推进证据的淤积条目；--apply 时逐条 close（actor=dredge）"

    def params = List(
      CliParam("older-than-days", description = "截止线：updatedAt 与 lastEvidenceAt 都早于 N 天前才算淤积", default = Some("30")),
      CliParam("limit", description = "本次最多处理条数（按 updatedAt 最旧优先）", default = Some("2000")),
      CliParam("apply", description = "实际执行 close（默认 dry-run）", isFlag = true)
    )

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      val days = ctx.args.get("older-than-days").flatMap(_.toLongOption).getOrElse(30L).max(1L)
      val limit = ctx.args.get("limit").flatMap(_.toIntOption).getOrElse(2000).max(1)
      val apply = isFlagSet(ctx, "apply")
      val cutoff = System.currentTimeMillis() - days * 86_400_000L
      val cutoffIso = java.time.Instant.ofEpochMilli(cutoff).toString

      val tasks = TaskLedgerStore.open().allTasksSync()
      val stale = tasks
        .filter { t =>
          t.status == TaskLedgerStore.Status.Open &&
          t.lastEvidenceAt.forall(_ < cutoff) &&
          updatedAtMs(t) < cutoff
        }
        .sortBy(updatedAtMs)
        .take(limit)

      val totalOpen = tasks.count(_.status == TaskLedgerStore.Status.Open)
      val header = List(
        s"Task ledger dredge (${if apply then "APPLY" else "DRY-RUN"}): cutoff=$cutoffIso (${days}d)",
        s"ledger: total=${tasks.size} open=$totalOpen stale-eligible=${stale.size} (limit=$limit)"
      )
      val listing = stale.map { t =>
        val ev = t.lastEvidenceAt.map(ms => java.time.Instant.ofEpochMilli(ms).toString).getOrElse("-")
        val proj = t.project.getOrElse("-")
        s"  #${t.id} [upd=${t.updatedAt.getOrElse("-")} ev=$ev proj=$proj] ${t.title.replaceAll("\\s+", " ").trim.take(90)}"
      }

      if !apply then
        CliResult.Text(header ++ listing ++ List("dry-run only — re-run with --apply to close these entries."))
      else
        val ledger = TaskLedgerStore.open()
        var closed = 0
        val failures = List.newBuilder[String]
        stale.foreach { t =>
          ledger.closeSync(t.id, actor = "dredge") match
            case Right(_) => closed += 1
            case Left(err) => failures += s"#${t.id}: ${err.message.take(160)}"
        }
        val summary = List(
          s"closed=$closed / eligible=${stale.size}",
          if failures.result().isEmpty then "failures: none" else s"failures (${failures.result().size}):"
        ) ++ failures.result().take(20)
        CliResult.Text(header ++ summary)
    }
end TaskLedgerCommand
