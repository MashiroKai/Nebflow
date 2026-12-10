package nebflow.cli

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import nebflow.core.wiki.{TermDetail, TermRecord, TermsEngine}

/**
 * `stand terms` — 词条索引库原生子命令（原生迁移自 `tools/stand-terms`）。
 * 复用 `nebflow.core.wiki.TermDb` 与 `TermsEngine`，提供 `rebuild` / `list` / `show` / `doc` / `refs` / `stats`。
 */
object TermsCommand extends CliCommand:

  def name = "terms"
  def description = "词条索引库（stand-terms 原生迁移）：rebuild / list / show / search / doc / refs / stats"
  def subcommands = List(Rebuild, ListCmd, Show, Search, Doc, Refs, Stats)

  def examples = List(
    "stand terms rebuild",
    "stand terms list --project stand --limit 20",
    "stand terms show <term>",
    "stand terms search <keyword>",
    "stand terms doc <target>",
    "stand terms refs <term>",
    "stand terms stats"
  )

  private val commonParams: List[CliParam] = List(
    CliParam("db", None, "覆盖 terms.db SQLite 路径"),
    CliParam("root", None, "指定单 vault 目录（默认扫描 dataRoot/projects）"),
    CliParam("data-root", None, "覆盖数据根目录（默认当前数据根）")
  )

  private def resolveDataRoot(ctx: CliContext): os.Path =
    ctx.args.get("data-root").map(_.trim).filter(_.nonEmpty).map(os.Path(_, os.pwd)).getOrElse(ctx.configDir)

  private def resolveDb(ctx: CliContext): os.Path =
    TermsEngine.resolveDbPath(resolveDataRoot(ctx), ctx.args.get("db"))

  private object Rebuild extends CliSubcommand:
    def name = "rebuild"
    def description = "全量重建词条索引库"

    def params = List(
      CliParam("project", None, "仅重建指定项目"),
      CliParam("scripts", None, "指定 check_wiki_docs.py 所在目录")
    ) ++ commonParams

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      try
        val dr = resolveDataRoot(ctx)
        val db = TermsEngine.resolveDbPath(dr, ctx.args.get("db"))
        val st = TermsEngine.rebuild(
          dataRoot = dr,
          dbPath = db,
          project = ctx.args.get("project").map(_.trim).filter(_.nonEmpty),
          rootVault = ctx.args.get("root").map(_.trim).filter(_.nonEmpty).map(os.Path(_, os.pwd)),
          scriptsOverride = ctx.args.get("scripts").map(_.trim).filter(_.nonEmpty).map(os.Path(_, os.pwd))
        )
        if ctx.json then CliResult.Json(st.asJson)
        else
          val summary =
            s"rebuilt ${st.dbPath}: ${st.vaults} vault(s), ${st.documents} docs, ${st.terms} terms, " +
              s"${st.aliases} aliases, ${st.tags} tags, ${st.refs} refs"
          val skipLine =
            if st.skippedVaults.isEmpty then Nil
            else List(s"skipped empty vaults (${st.skippedVaults.size}): ${st.skippedVaults.mkString(", ")}")
          CliResult.Text(List(summary) ++ skipLine ++ st.warnings)
      catch case e: TermsEngine.TermsError => CliResult.Error(e.getMessage, e.exitCode)
    }

  private object ListCmd extends CliSubcommand:
    def name = "list"
    def description = "列出词条"

    def params = List(
      CliParam("project", None, "按项目标签过滤"),
      CliParam("topic", None, "按主题标签过滤"),
      CliParam("source", None, "按来源过滤（glossary | doc | document_summary）"),
      CliParam("limit", None, "最大条数（0 表示不限，默认 50）", default = Some("50"))
    ) ++ commonParams

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      try
        val db = resolveDb(ctx)
        val limit = ctx.args
          .getOrElse("limit", "50")
          .trim
          .toIntOption
          .getOrElse(
            throw TermsEngine.TermsError("invalid --limit", 2)
          )
        val res = TermsEngine.list(
          dbPath = db,
          project = ctx.args.get("project").map(_.trim).filter(_.nonEmpty),
          topic = ctx.args.get("topic").map(_.trim).filter(_.nonEmpty),
          source = ctx.args.get("source").map(_.trim).filter(_.nonEmpty),
          limit = limit
        )
        if ctx.json then CliResult.Json(res.asJson)
        else if res.terms.isEmpty then CliResult.Text(List("(no matching terms)"))
        else CliResult.Text(renderTermTable(res.terms, res.total))
      catch case e: TermsEngine.TermsError => CliResult.Error(e.getMessage, e.exitCode)
    }

  private object Show extends CliSubcommand:
    def name = "show"
    def description = "查看词条详情与原文档信息"

    def params = List(
      CliParam("fuzzy", None, "启用模糊子串匹配", isFlag = true)
    ) ++ commonParams

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      val name = ctx.positionalArgs.mkString(" ").trim
      if name.isEmpty then CliResult.Error("usage: stand terms show <name> [--fuzzy]", 2)
      else
        try
          val db = resolveDb(ctx)
          val fuzzy = ctx.args.get("fuzzy").contains("true")
          val hits = TermsEngine.show(db, name, fuzzy)
          if hits.isEmpty then CliResult.Error(s"term not found: $name", 1)
          else if ctx.json then
            CliResult.Json(Json.obj("count" -> hits.size.asJson, "results" -> Json.arr(hits.map(_.asJson)*)))
          else CliResult.Text(hits.flatMap(renderDetail))
        catch case e: TermsEngine.TermsError => CliResult.Error(e.getMessage, e.exitCode)
    }

  private object Search extends CliSubcommand:
    def name = "search"
    def description = "按关键词搜索词条（覆盖名称、别名与定义内文，支持中英文子串）"

    def params = List(
      CliParam("project", None, "按项目标签过滤"),
      CliParam("topic", None, "按主题标签过滤"),
      CliParam("source", None, "按来源过滤（glossary | doc | document_summary）"),
      CliParam("limit", None, "最大条数（0 表示不限，默认 50）", default = Some("50"))
    ) ++ commonParams

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      val query = ctx.positionalArgs.mkString(" ").trim
      if query.isEmpty then CliResult.Error("usage: stand terms search <keyword> [--project <name>] [--limit <n>]", 2)
      else
        try
          val db = resolveDb(ctx)
          val limit = ctx.args
            .getOrElse("limit", "50")
            .trim
            .toIntOption
            .getOrElse(
              throw TermsEngine.TermsError("invalid --limit", 2)
            )
          val res = TermsEngine.search(
            dbPath = db,
            query = query,
            project = ctx.args.get("project").map(_.trim).filter(_.nonEmpty),
            topic = ctx.args.get("topic").map(_.trim).filter(_.nonEmpty),
            source = ctx.args.get("source").map(_.trim).filter(_.nonEmpty),
            limit = limit
          )
          if ctx.json then CliResult.Json(res.asJson)
          else if res.terms.isEmpty then CliResult.Text(List("(no matching terms)"))
          else CliResult.Text(renderTermTable(res.terms, res.total))
        catch case e: TermsEngine.TermsError => CliResult.Error(e.getMessage, e.exitCode)
    }

  private object Doc extends CliSubcommand:
    def name = "doc"
    def description = "查看指定文档关联的所有词条"

    def params = List(
      CliParam("project", None, "限定项目名")
    ) ++ commonParams

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      val target = ctx.positionalArgs.mkString(" ").trim
      if target.isEmpty then CliResult.Error("usage: stand terms doc <target> [--project <name>]", 2)
      else
        try
          val db = resolveDb(ctx)
          val res = TermsEngine.doc(db, target, ctx.args.get("project").map(_.trim).filter(_.nonEmpty))
          if ctx.json then CliResult.Json(res.asJson)
          else
            val header =
              s"${res.project}/${res.rel} (${res.title}) [${res.docType}/${res.status}] — ${res.terms.size} term(s)"
            CliResult.Text(header :: renderTermTable(res.terms, res.terms.size))
        catch case e: TermsEngine.TermsError => CliResult.Error(e.getMessage, e.exitCode)
    }

  private object Refs extends CliSubcommand:
    def name = "refs"
    def description = "查看引用指定词条的文档位置"

    def params = List(
      CliParam("fuzzy", None, "启用模糊子串匹配", isFlag = true)
    ) ++ commonParams

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      val name = ctx.positionalArgs.mkString(" ").trim
      if name.isEmpty then CliResult.Error("usage: stand terms refs <name> [--fuzzy]", 2)
      else
        try
          val db = resolveDb(ctx)
          val fuzzy = ctx.args.get("fuzzy").contains("true")
          val hits = TermsEngine.show(db, name, fuzzy)
          if hits.isEmpty then CliResult.Error(s"term not found: $name", 1)
          else if ctx.json then
            CliResult.Json(Json.obj("count" -> hits.size.asJson, "results" -> Json.arr(hits.map(_.asJson)*)))
          else
            val lines = hits.flatMap { d =>
              val head =
                s"${d.term.name} (${d.term.doc.project}/${d.term.doc.rel}:${d.term.line}) — ${d.refs.size} ref(s)"
              val refLines =
                if d.refs.isEmpty then List("  (no refs)")
                else d.refs.map(r => s"  ${r.fromRel}:${r.line} | ${r.raw} | resolved=${r.resolved}")
              head :: refLines
            }
            CliResult.Text(lines)
        catch case e: TermsEngine.TermsError => CliResult.Error(e.getMessage, e.exitCode)
    }

  private object Stats extends CliSubcommand:
    def name = "stats"
    def description = "查看词条库统计信息"
    def params = commonParams

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      try
        val db = resolveDb(ctx)
        val st = TermsEngine.stats(db)
        if ctx.json then CliResult.Json(st.asJson)
        else
          val lines = List(
            s"db: ${st.base.dbPath} (schema v${st.base.schemaVersion}, last_rebuild=${st.base.lastRebuild})",
            s"totals: ${st.base.documents} docs, ${st.base.terms} terms, ${st.base.aliases} aliases, " +
              s"${st.base.tags} tags, ${st.base.refs} refs (${st.base.refsResolved} resolved)",
            s"projects: ${st.base.projects.map { case (k, v) => s"$k=$v" }.mkString(", ")}",
            s"by_source: ${st.bySource.map { case (k, v) => s"$k=$v" }.mkString(", ")}"
          )
          CliResult.Text(lines)
      catch case e: TermsEngine.TermsError => CliResult.Error(e.getMessage, e.exitCode)
    }

  private def renderTermTable(terms: List[TermRecord], total: Int): List[String] =
    val header = s"NAME | SOURCE | PROJECT | DOC | LINE | DEFINITION (showing ${terms.size}/$total)"
    val rows = terms.map { t =>
      val d = t.definition.replaceAll("""\s+""", " ").trim
      val shortDef = if d.length > 80 then d.take(77) + "..." else d
      s"${t.name} | ${t.source} | ${t.doc.project} | ${t.doc.rel} | ${t.line} | $shortDef"
    }
    header :: rows

  private def renderDetail(d: TermDetail): List[String] =
    val t = d.term
    val aliases = if t.aliases.isEmpty then "-" else t.aliases.mkString(", ")
    val refs = d.refs.map(r => s"  ref: ${r.fromRel}:${r.line} (${r.raw}, resolved=${r.resolved})")
    List(
      s"== ${t.name} ==",
      s"  source: ${t.source} | doc: ${t.doc.project}/${t.doc.rel}:${t.line} (${t.doc.absPath})",
      s"  title: ${t.doc.title} [${t.doc.docType}/${t.doc.status}]",
      s"  aliases: $aliases",
      s"  definition: ${t.definition}"
    ) ++ refs

end TermsCommand
