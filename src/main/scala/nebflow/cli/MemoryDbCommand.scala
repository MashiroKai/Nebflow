package nebflow.cli

import cats.effect.{IO, Ref}
import io.circe.Json
import io.circe.syntax.*
import nebflow.core.memory.{MemoryIndexSeed, StructuredMemoryStore}
import nebflow.llm.memory.{MemoryBackfillRunner, SmallLlmMemoryExtractor}
import nebflow.shared.PathUtil

/**
 * `stand memory-db` —— 结构化记忆库（`structured-memory.db`）与 `Memory.md` 索引的 CLI 管理面：
 * - `stats`: 只读体积与条目读数（库不存在时为零，不建库）
 * - `backfill`: 对 `memory.db` 副本按窗口幂等回填结构化记忆库（默认 `--dry-run`，支持 `--limit`/`--batch-size`/`--interval-ms`/`--ascending`）
 * - `init-index`: 幂等初始化或补齐 `Memory.md` 15+4 起始 case（绝不覆盖用户自定义条目，默认 `--dry-run`）
 * - `proposed-list` / `proposed-approve` / `proposed-reject`: `proposed_cases` 待审队列查看与人工审批（审批通过经守卫写入索引）
 */
object MemoryDbCommand extends CliCommand:

  def name = "memory-db"
  def description = "结构化记忆库（structured-memory.db）读数、副本回填、Memory.md 起始索引与 proposedCases 审批"
  def subcommands = List(Stats, Backfill, InitIndex, ProposedList, ProposedApprove, ProposedReject)

  def examples = List(
    "stand memory-db stats",
    "stand memory-db --json stats",
    "stand memory-db backfill --recall-db /tmp/copy/memory.db --data-root /tmp/copy --dry-run",
    "stand memory-db init-index --file /tmp/copy/Memory.md --apply",
    "stand memory-db proposed-list --data-root /tmp/copy",
    "stand memory-db proposed-approve --id 1 --data-root /tmp/copy --index-file /tmp/copy/Memory.md --apply",
    "stand memory-db proposed-reject --id 1 --data-root /tmp/copy"
  )

  private def resolvePath(raw: String): os.Path =
    val p = java.nio.file.Paths.get(raw).toAbsolutePath.normalize()
    os.Path(p)

  private def isFlagSet(ctx: CliContext, key: String): Boolean =
    ctx.args.get(key).exists(v => v == "true" || v.isEmpty)

  private def isSamePath(a: os.Path, b: os.Path): Boolean =
    a.toNIO.toAbsolutePath.normalize() == b.toNIO.toAbsolutePath.normalize()

  private object Stats extends CliSubcommand:
    def name = "stats"
    def description = "体积与条目读数（只读；库不存在时为零，不建库）"
    def params = Nil

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      val v = StructuredMemoryStore.volume(PathUtil.dataRoot)
      if ctx.json then CliResult.Json(StructuredMemoryStore.volumeJson(v))
      else CliResult.Text(StructuredMemoryStore.renderVolume(v).linesIterator.toList)
    }

  private object Backfill extends CliSubcommand:
    def name = "backfill"
    def description = "对 memory.db 副本按窗口幂等回填结构化记忆库（默认 dry-run；写生产根需显式 --force-live）"

    def params = List(
      CliParam("recall-db", description = "源 memory.db 副本路径（默认 <data-root>/memory-db/memory.db）"),
      CliParam("data-root", description = "目标数据根目录（structured-memory.db 所在目录，默认当前 dataRoot）"),
      CliParam("dry-run", description = "仅演练统计，不调用 LLM 且不落盘（默认开启，除非传 --apply）", isFlag = true),
      CliParam("apply", description = "实际执行提炼并写入 structured-memory.db", isFlag = true),
      CliParam("force-live", description = "允许写入当前生产 dataRoot（安全门：默认拒绝）", isFlag = true),
      CliParam("limit", description = "本次最多扫描消息条数", default = Some("500")),
      CliParam("batch-size", description = "每窗口消息数", default = Some("40")),
      CliParam("interval-ms", description = "批间休眠毫秒数", default = Some("0")),
      CliParam("ascending", description = "按时间正序回填（默认倒序优先近期）", isFlag = true),
      CliParam("session", description = "可选：仅回填指定 sessionId"),
      CliParam("reset-cursor", description = "重置断点水位线从头扫描（仍受 windowKey 幂等保护）", isFlag = true)
    )

    def run(ctx: CliContext): IO[CliResult] =
      val dataRoot = ctx.args.get("data-root").map(resolvePath).getOrElse(PathUtil.dataRoot)
      val recallDb = ctx.args.get("recall-db").map(resolvePath).getOrElse(dataRoot / "memory-db" / "memory.db")
      val explicitDryRun = isFlagSet(ctx, "dry-run")
      val explicitApply = isFlagSet(ctx, "apply")
      val dryRun = explicitDryRun || !explicitApply
      val forceLive = isFlagSet(ctx, "force-live")

      if !dryRun && isSamePath(dataRoot, PathUtil.dataRoot) && !forceLive then
        IO.pure(
          CliResult.Error(
            "安全门拦截：未传 --force-live 时禁止向生产 dataRoot 写入回填数据。请使用 --data-root <副本目录> 或 --dry-run。"
          )
        )
      else
        val limit = ctx.args.get("limit").flatMap(_.toIntOption).getOrElse(500).max(1)
        val batchSize = ctx.args.get("batch-size").flatMap(_.toIntOption).getOrElse(40).max(1)
        val intervalMs = ctx.args.get("interval-ms").flatMap(_.toLongOption).getOrElse(0L).max(0L)
        val ascending = isFlagSet(ctx, "ascending")
        val resetCursor = isFlagSet(ctx, "reset-cursor")
        val sessionFilter = ctx.args.get("session").map(_.trim).filter(_.nonEmpty)

        val config = MemoryBackfillRunner.BackfillConfig(
          recallDb = recallDb,
          dataRoot = dataRoot,
          dryRun = dryRun,
          limit = limit,
          batchSize = batchSize,
          batchIntervalMs = intervalMs,
          reverseChronological = !ascending,
          sessionFilter = sessionFilter,
          resetCursor = resetCursor
        )

        val runIo =
          if dryRun then
            val noopTurn: SmallLlmMemoryExtractor.SmallLlmTurn =
              (_, _) => IO.pure(SmallLlmMemoryExtractor.SmallLlmTurnResult("", Nil))
            MemoryBackfillRunner.run(config, noopTurn)
          else
            Ref.of[IO, Map[String, nebflow.llm.ModelCandidate]](Map.empty).flatMap { overridesRef =>
              nebflow.llm.LlmInterface.createLlm(overridesRef).flatMap { case (_, registry, _, release) =>
                val turn = SmallLlmMemoryExtractor.fromRegistry(registry, sessionFilter, None)
                MemoryBackfillRunner.run(config, turn).guarantee(release)
              }
            }

        runIo.map { stats =>
          if ctx.json then CliResult.Json(stats.toJson)
          else CliResult.Text(stats.renderText)
        }

  private object InitIndex extends CliSubcommand:
    def name = "init-index"
    def description = "幂等初始化或补齐 Memory.md（15+4 起始 case，绝不覆盖用户既有条目；默认 dry-run）"

    def params = List(
      CliParam("file", description = "目标 Memory.md 路径（默认 <dataRoot>/Memory.md）"),
      CliParam("dry-run", description = "仅预览差异，不写盘（默认开启，除非传 --apply）", isFlag = true),
      CliParam("apply", description = "实际写入目标文件", isFlag = true),
      CliParam("force-live", description = "允许写入生产 Memory.md（安全门：默认拒绝）", isFlag = true)
    )

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      val liveTarget = PathUtil.dataRoot / "Memory.md"
      val target = ctx.args.get("file").map(resolvePath).getOrElse(liveTarget)
      val dryRun = isFlagSet(ctx, "dry-run") || !isFlagSet(ctx, "apply")
      val forceLive = isFlagSet(ctx, "force-live")

      if !dryRun && isSamePath(target, liveTarget) && !forceLive then
        CliResult.Error("安全门拦截：未传 --force-live 时禁止直接修改生产 Memory.md。请指定 --file <副本路径> 或 --dry-run。")
      else
        MemoryIndexSeed.initOrMerge(target, dryRun = dryRun) match
          case Left(err) => CliResult.Error(err)
          case Right(res) =>
            if ctx.json then CliResult.Json(res.toJson)
            else
              CliResult.Text(
                List(
                  s"Memory.md init-index (${if res.dryRun then "DRY-RUN" else "APPLIED"}): ${res.targetPath}",
                  s"  existing=${res.existingCount}, added=${res.addedCount}, skipped=${res.skippedCount}, total=${res.totalCount}"
                ) ++ res.addedLines.map(l => s"  + $l")
              )
    }

  private object ProposedList extends CliSubcommand:
    def name = "proposed-list"
    def description = "列出待审 proposed_cases 队列"

    def params = List(
      CliParam("data-root", description = "数据根目录（默认当前 dataRoot）"),
      CliParam("limit", description = "最多返回条数", default = Some("50"))
    )

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      val dataRoot = ctx.args.get("data-root").map(resolvePath).getOrElse(PathUtil.dataRoot)
      val limit = ctx.args.get("limit").flatMap(_.toIntOption).getOrElse(50).max(1)
      val list = MemoryIndexSeed.listPendingProposedCases(dataRoot, limit)
      if ctx.json then
        CliResult.Json(
          Json.obj(
            "count" -> list.size.asJson,
            "items" -> list.map { c =>
              Json.obj(
                "caseId" -> c.caseId.asJson,
                "trigger" -> c.trigger.asJson,
                "source" -> c.source.asJson,
                "reason" -> c.reason.asJson,
                "status" -> c.status.asJson,
                "windowKey" -> c.windowKey.asJson,
                "appliedAt" -> c.appliedAt.asJson
              )
            }.asJson
          )
        )
      else if list.isEmpty then CliResult.Text(List("No pending proposed cases."))
      else
        CliResult.Text(
          s"Pending proposed cases (${list.size}):" :: list.map { c =>
            s"  #${c.caseId}: - ${c.trigger} → ${c.source} (${c.reason})"
          }
        )
    }

  private object ProposedApprove extends CliSubcommand:
    def name = "proposed-approve"
    def description = "审批通过指定 proposed_case（经守卫白名单校验后合入 Memory.md）"

    def params = List(
      CliParam("id", description = "待审 caseId", required = true),
      CliParam("data-root", description = "数据根目录（默认当前 dataRoot）"),
      CliParam("index-file", description = "目标 Memory.md 路径（默认 <dataRoot>/Memory.md）"),
      CliParam("dry-run", description = "仅演练校验，不写盘（默认开启，除非传 --apply）", isFlag = true),
      CliParam("apply", description = "实际合入并标记 approved", isFlag = true),
      CliParam("force-live", description = "允许修改生产库与生产 Memory.md", isFlag = true)
    )

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      ctx.args.get("id").flatMap(_.toLongOption) match
        case None => CliResult.Error("Missing or invalid --id <caseId>")
        case Some(caseId) =>
          val dataRoot = ctx.args.get("data-root").map(resolvePath).getOrElse(PathUtil.dataRoot)
          val indexFile = ctx.args.get("index-file").map(resolvePath).getOrElse(dataRoot / "Memory.md")
          val dryRun = isFlagSet(ctx, "dry-run") || !isFlagSet(ctx, "apply")
          val forceLive = isFlagSet(ctx, "force-live")
          val touchesLive =
            isSamePath(dataRoot, PathUtil.dataRoot) || isSamePath(indexFile, PathUtil.dataRoot / "Memory.md")

          if !dryRun && touchesLive && !forceLive then CliResult.Error("安全门拦截：未传 --force-live 时禁止直接修改生产库或生产 Memory.md。")
          else
            MemoryIndexSeed.approveProposedCase(dataRoot, indexFile, caseId, dryRun = dryRun) match
              case Left(err) => CliResult.Error(err)
              case Right(res) =>
                if ctx.json then CliResult.Json(res.toJson)
                else
                  CliResult.Text(
                    List(s"Approved #${res.caseId} (${if res.dryRun then "DRY-RUN" else "APPLIED"}): ${res.caseLine}")
                  )
    }

  private object ProposedReject extends CliSubcommand:
    def name = "proposed-reject"
    def description = "拒绝指定 proposed_case（标记为 rejected，不写入 Memory.md）"

    def params = List(
      CliParam("id", description = "待审 caseId", required = true),
      CliParam("data-root", description = "数据根目录（默认当前 dataRoot）"),
      CliParam("force-live", description = "允许修改生产库", isFlag = true)
    )

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      ctx.args.get("id").flatMap(_.toLongOption) match
        case None => CliResult.Error("Missing or invalid --id <caseId>")
        case Some(caseId) =>
          val dataRoot = ctx.args.get("data-root").map(resolvePath).getOrElse(PathUtil.dataRoot)
          if isSamePath(dataRoot, PathUtil.dataRoot) && !isFlagSet(ctx, "force-live") then
            CliResult.Error("安全门拦截：未传 --force-live 时禁止直接修改生产库。")
          else
            MemoryIndexSeed.rejectProposedCase(dataRoot, caseId) match
              case Left(err) => CliResult.Error(err)
              case Right(_) =>
                if ctx.json then CliResult.Json(Json.obj("caseId" -> caseId.asJson, "status" -> "rejected".asJson))
                else CliResult.Text(List(s"Rejected proposed_case #$caseId."))
    }

end MemoryDbCommand
