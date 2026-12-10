package nebflow.cli

import cats.effect.IO
import io.circe.Json
import nebflow.core.ProfileEngine

/**
 * `stand profile` — 维度画像库原生子命令（原生迁移自 `tools/stand-profile`）。
 * 引擎在 `nebflow.core.ProfileEngine`，提供 `get` / `list` / `match` / `evidence` / `calibrate` / `decide` / `check`。
 */
object ProfileCommand extends CliCommand:

  def name = "profile"
  def description = "维度画像库（stand-profile 原生迁移）：get / list / match / evidence / calibrate / decide / check"
  def subcommands = List(Get, ListCmd, Match, Evidence, Calibrate, Decide, Check)

  def examples = List(
    "stand profile list",
    "stand profile get user.K1",
    "stand profile get user.K1 --field style --json",
    "stand profile match compact",
    "stand profile evidence user.K1",
    "stand profile calibrate",
    "stand profile check"
  )

  private val dataRootParam = CliParam("data-root", None, "覆盖数据根目录（默认当前数据根）")

  private def resolveDataRoot(ctx: CliContext): os.Path =
    ctx.args.get("data-root").map(_.trim).filter(_.nonEmpty).map(os.Path(_, os.pwd)).getOrElse(ctx.configDir)

  private object Get extends CliSubcommand:
    def name = "get"
    def description = "读取维度或字段值"

    def params = List(
      CliParam("field", None, "仅输出指定字段"),
      dataRootParam
    )

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      val dim = ctx.positionalArgs.headOption.map(_.trim).getOrElse("")
      if dim.isEmpty then CliResult.Error("usage: stand profile get <dim> [--field NAME]", 2)
      else
        try
          val dr = resolveDataRoot(ctx)
          val field = ctx.args.get("field").map(_.trim).filter(_.nonEmpty)
          ProfileEngine.get(dr, dim, field, ctx.json) match
            case Left(err) => CliResult.Error(err, 1)
            case Right((true, j: Json)) => CliResult.Json(j)
            case Right((_, lines: List[?])) => CliResult.Text(lines.map(_.toString))
            case Right(_) => CliResult.Success
        catch case e: ProfileEngine.ProfileError => CliResult.Error(e.getMessage, e.exitCode)
    }

  private object ListCmd extends CliSubcommand:
    def name = "list"
    def description = "列出维度总目"

    def params = List(
      CliParam("ns", None, "按命名空间过滤（user | agent-requirements）"),
      dataRootParam
    )

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      try
        val dr = resolveDataRoot(ctx)
        val ns = ctx.args.get("ns").map(_.trim).filter(_.nonEmpty)
        ProfileEngine.list(dr, ns, ctx.json) match
          case (true, j: Json) => CliResult.Json(j)
          case (_, lines: List[?]) => CliResult.Text(lines.map(_.toString))
          case _ => CliResult.Success
      catch case e: ProfileEngine.ProfileError => CliResult.Error(e.getMessage, e.exitCode)
    }

  private object Match extends CliSubcommand:
    def name = "match"
    def description = "按值或 key=val 反向检索维度字段"
    def params = List(dataRootParam)

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      val pat = ctx.positionalArgs.mkString(" ").trim
      if pat.isEmpty then CliResult.Error("usage: stand profile match <pattern>", 2)
      else
        try
          val (hits, note) = ProfileEngine.matchPattern(resolveDataRoot(ctx), pat)
          note.foreach(n => if !ctx.quiet then System.err.println(n))
          if hits.isEmpty then CliResult.Text(List("(no matches)"))
          else CliResult.Text(hits)
        catch case e: ProfileEngine.ProfileError => CliResult.Error(e.getMessage, e.exitCode)
    }

  private object Evidence extends CliSubcommand:
    def name = "evidence"
    def description = "查看维度或维度.字段的证据与追溯命令"
    def params = List(dataRootParam)

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      val target = ctx.positionalArgs.headOption.map(_.trim).getOrElse("")
      if target.isEmpty then CliResult.Error("usage: stand profile evidence <dim|dim.field>", 2)
      else
        try
          ProfileEngine.evidence(resolveDataRoot(ctx), target) match
            case Left(err) => CliResult.Error(err, 1)
            case Right(lines) => CliResult.Text(lines)
        catch case e: ProfileEngine.ProfileError => CliResult.Error(e.getMessage, e.exitCode)
    }

  private object Calibrate extends CliSubcommand:
    def name = "calibrate"
    def description = "列出待裁定观测项"

    def params = List(
      CliParam("ns", None, "按命名空间过滤（user | agent-requirements）"),
      dataRootParam
    )

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      try
        val dr = resolveDataRoot(ctx)
        val ns = ctx.args.get("ns").map(_.trim).filter(_.nonEmpty)
        ProfileEngine.calibrate(dr, ns, ctx.json) match
          case (true, j: Json) => CliResult.Json(j)
          case (_, lines: List[?]) => CliResult.Text(lines.map(_.toString))
          case _ => CliResult.Success
      catch case e: ProfileEngine.ProfileError => CliResult.Error(e.getMessage, e.exitCode)
    }

  private object Decide extends CliSubcommand:
    def name = "decide"
    def description = "裁定入库（分配 D-NNN 决策号并更新维度文件）"

    def params = List(
      CliParam("dim", None, "维度 ID（如 user.K1）", required = true),
      CliParam("field", None, "字段名", required = true),
      CliParam("value", None, "裁定值", required = true),
      CliParam("quote", None, "原文摘录（必填）", required = true),
      CliParam("source", None, "来源：explicit | inferred", default = Some("explicit")),
      CliParam("confidence", None, "置信度：low | medium | high", default = Some("medium")),
      CliParam("certificate", None, "四值证书：verified | supported | contradicted | insufficient"),
      CliParam("note", None, "附加说明"),
      dataRootParam
    )

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      try
        val msg = ProfileEngine.decide(
          dataRoot = resolveDataRoot(ctx),
          dimId = ctx.args.getOrElse("dim", "").trim,
          field = ctx.args.getOrElse("field", "").trim,
          value = ctx.args.getOrElse("value", "").trim,
          quote = ctx.args.getOrElse("quote", ""),
          source = ctx.args.getOrElse("source", "explicit").trim,
          confidence = ctx.args.getOrElse("confidence", "medium").trim,
          certificateOpt = ctx.args.get("certificate").map(_.trim).filter(_.nonEmpty),
          note = ctx.args.get("note").map(_.trim).filter(_.nonEmpty)
        )
        msg match
          case Left(err) => CliResult.Error(err, 1)
          case Right(ok) => CliResult.Text(List(ok))
      catch case e: ProfileEngine.ProfileError => CliResult.Error(e.getMessage, e.exitCode)
    }

  private object Check extends CliSubcommand:
    def name = "check"
    def description = "校验画像库四件套、INDEX.md、CODES.md 与观测 quote"
    def params = List(dataRootParam)

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      try
        val (code, lines) = ProfileEngine.check(resolveDataRoot(ctx))
        if code == 0 then CliResult.Text(lines)
        else CliResult.Exit(code, lines.mkString("\n"))
      catch case e: ProfileEngine.ProfileError => CliResult.Error(e.getMessage, e.exitCode)
    }

end ProfileCommand
