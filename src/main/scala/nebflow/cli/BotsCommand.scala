package nebflow.cli

import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import io.circe.parser.parse as jsonParse
import io.circe.syntax.*
import nebflow.core.project.ProjectDef
import nebflow.core.{BotRecord, BotStore}

/**
 * Resident Bot read-only CLI (`bots list`, `bots show <id>`, `bots doctor`).
 *
 * Aligns with `SecretsCommand`:
 *   - Purely read-only: never mutates `bots.json`, `project.json`, or runtime state.
 *   - Zero secrets: never reads or emits tokens, credentials, or secret values.
 *   - Runtime-first with offline fallback: probes the running gateway (`/api/bots` +
 *     `/api/projects`) first; when the gateway is unreachable or not running, falls
 *     back to reading `<configDir>/bots/bots.json` and `<configDir>/projects/<name>/project.json`
 *     in read-only mode, and explicitly labels `"source": "runtime" | "offline"`.
 */
object BotsCommand extends CliCommand:
  def name = "bots"
  def description = "Inspect resident bots and project binding health (read-only)"
  def subcommands = List(BotsUsage, BotsList, BotsShow, BotsDoctor)

  def examples = List(
    "stand bots list",
    "stand bots list --json",
    "stand bots show bot-12345678",
    "stand bots show bot-12345678 --json",
    "stand bots doctor",
    "stand bots doctor --json"
  )

  override def defaultSubcommand = Some("usage")
end BotsCommand

private[cli] object BotsUsage extends CliSubcommand:
  def name = "usage"
  def description = "Show usage for `stand bots` (bare `stand bots` lands here)"
  def params = Nil

  def run(ctx: CliContext): IO[CliResult] =
    if ctx.json then
      IO.pure(
        CliResult.Json(
          Json.obj(
            "usage" -> Json.arr(
              "stand bots list [--json]       — list bots with projectIds resolution and dangling markers".asJson,
              "stand bots show <id> [--json]  — show one bot's details and bound project resolution".asJson,
              "stand bots doctor [--json]     — scan all bot.projectIds for dangling references".asJson
            )
          )
        )
      )
    else
      IO.pure(
        CliResult.Text(
          List(
            "bots — inspect resident bots and project bindings (read-only)",
            "",
            "Usage:",
            "  stand bots list [--json]       List all bots, projectIds, and dangling markers",
            "  stand bots show <id> [--json]  Show one bot's details and bound project status",
            "  stand bots doctor [--json]     Scan all bot.projectIds for rename/unmount dangling refs"
          )
        )
      )
end BotsUsage

private[cli] object BotsList extends CliSubcommand:
  def name = "list"
  def description = "List resident bots with project resolution and dangling markers"
  def params = Nil

  def run(ctx: CliContext): IO[CliResult] =
    runWith(ctx)

  private[cli] def runWith(
    ctx: CliContext,
    probe: IO[Option[GatewayClient]] = GatewayClient.create,
    fetchRuntime: GatewayClient => IO[(Json, Json)] = BotProjectQuery.defaultFetchRuntime
  ): IO[CliResult] =
    BotProjectQuery.loadSnapshot(ctx, probe, fetchRuntime).map { snap =>
      val botViews = snap.bots.map(b => b -> BotProjectQuery.resolveBotRefs(b, snap))
      val totalDangling = botViews.map(_._2.count(_.dangling)).sum

      if ctx.json then
        CliResult.Json(
          Json.obj(
            "source" -> snap.source.asJson,
            "sourceDetail" -> snap.sourceDetail.asJson,
            "botCount" -> snap.bots.size.asJson,
            "danglingCount" -> totalDangling.asJson,
            "bots" -> botViews.map { case (bot, refs) =>
              val resolved = refs.filterNot(_.dangling)
              val dangling = refs.filter(_.dangling)
              Json.obj(
                "id" -> bot.id.asJson,
                "name" -> bot.name.asJson,
                "isDefault" -> bot.isDefault.asJson,
                "projectIds" -> bot.projectIds.asJson,
                "resolvedProjects" -> resolved.map(BotProjectQuery.refJson).asJson,
                "danglingProjects" -> dangling.map(BotProjectQuery.refJson).asJson,
                "hasDangling" -> dangling.nonEmpty.asJson
              )
            }.asJson
          )
        )
      else if snap.bots.isEmpty then
        CliResult.Text(
          List(
            s"Source: ${snap.source} (${snap.sourceDetail})",
            "No bots found."
          )
        )
      else
        val lines = List.newBuilder[String]
        lines += s"Source: ${snap.source} (${snap.sourceDetail})"
        lines += s"Bots (${snap.bots.size}, dangling refs: $totalDangling):"
        botViews.foreach { case (bot, refs) =>
          val defaultBadge = if bot.isDefault then " [default]" else ""
          val danglingCount = refs.count(_.dangling)
          val healthBadge = if danglingCount > 0 then s" [DANGLING:$danglingCount]" else ""
          lines += s"  ${bot.id}  ${bot.name}$defaultBadge$healthBadge"
          if refs.isEmpty then lines += "    projects: (none)"
          else
            refs.foreach { r =>
              val marker =
                if !r.dangling then s"OK (${r.matchedBy.getOrElse("name")} -> ${r.projectName.getOrElse(r.ref)})"
                else s"DANGLING:${r.status} (${r.category.getOrElse(r.status)})"
              lines += s"    - ${r.ref}: $marker"
            }
        }
        CliResult.Text(lines.result())
      end if
    }
end BotsList

private[cli] object BotsShow extends CliSubcommand:
  def name = "show"
  def description = "Show one bot's details, bound projects, and resolution status"

  def params = List(
    CliParam("id", short = Some('i'), description = "Bot ID (or name)", required = true)
  )

  def run(ctx: CliContext): IO[CliResult] =
    runWith(ctx)

  private[cli] def runWith(
    ctx: CliContext,
    probe: IO[Option[GatewayClient]] = GatewayClient.create,
    fetchRuntime: GatewayClient => IO[(Json, Json)] = BotProjectQuery.defaultFetchRuntime
  ): IO[CliResult] =
    val target = ctx.args.get("id").orElse(ctx.positionalArgs.headOption).map(_.trim).getOrElse("")
    if target.isEmpty then IO.pure(CliResult.Error("Missing required parameter: id", 1))
    else
      BotProjectQuery.loadSnapshot(ctx, probe, fetchRuntime).map { snap =>
        snap.bots.find(_.id == target).orElse(snap.bots.find(_.name == target)) match
          case None =>
            CliResult.Error(s"Bot not found: $target (source: ${snap.source})", 1)
          case Some(bot) =>
            val refs = BotProjectQuery.resolveBotRefs(bot, snap)
            val danglingCount = refs.count(_.dangling)
            if ctx.json then
              CliResult.Json(
                Json.obj(
                  "source" -> snap.source.asJson,
                  "sourceDetail" -> snap.sourceDetail.asJson,
                  "bot" -> Json.obj(
                    "id" -> bot.id.asJson,
                    "name" -> bot.name.asJson,
                    "isDefault" -> bot.isDefault.asJson,
                    "intro" -> bot.intro.asJson,
                    "modelRef" -> bot.modelRef.asJson,
                    "plugins" -> bot.plugins.asJson,
                    "projectIds" -> bot.projectIds.asJson,
                    "projects" -> refs.map(BotProjectQuery.refJson).asJson,
                    "danglingCount" -> danglingCount.asJson
                  )
                )
              )
            else
              val lines = List.newBuilder[String]
              lines += s"Source: ${snap.source} (${snap.sourceDetail})"
              lines += s"Bot: ${bot.name} (${bot.id})"
              lines += s"  default: ${bot.isDefault}"
              lines += s"  modelRef: ${bot.modelRef.getOrElse("-")}"
              if bot.intro.nonEmpty then lines += s"  intro: ${bot.intro}"
              lines += s"  plugins: ${if bot.plugins.isEmpty then "(none)" else bot.plugins.mkString(", ")}"
              lines += s"  projects (${refs.size}, dangling: $danglingCount):"
              if refs.isEmpty then lines += "    (none)"
              else
                refs.foreach { r =>
                  val state =
                    if !r.dangling then
                      s"resolved (${r.matchedBy.getOrElse("name")} -> ${r.projectName.getOrElse(r.ref)})"
                    else s"DANGLING [${r.status} / ${r.category.getOrElse(r.status)}] — ${r.suggestion.getOrElse("")}"
                  lines += s"    - ${r.ref}: $state"
                }
              CliResult.Text(lines.result())
      }
end BotsShow

private[cli] object BotsDoctor extends CliSubcommand:
  def name = "doctor"
  def description = "Scan all bot.projectIds for dangling references (rename/unmount/archived)"
  def params = Nil

  def run(ctx: CliContext): IO[CliResult] =
    runWith(ctx)

  private[cli] def runWith(
    ctx: CliContext,
    probe: IO[Option[GatewayClient]] = GatewayClient.create,
    fetchRuntime: GatewayClient => IO[(Json, Json)] = BotProjectQuery.defaultFetchRuntime
  ): IO[CliResult] =
    BotProjectQuery.loadSnapshot(ctx, probe, fetchRuntime).map { snap =>
      val issues = for
        bot <- snap.bots
        ref <- BotProjectQuery.resolveBotRefs(bot, snap)
        if ref.dangling
      yield BotProjectQuery.DanglingIssue(
        botId = bot.id,
        botName = bot.name,
        ref = ref.ref,
        matchedProject = ref.projectName,
        status = ref.status,
        category = ref.category.getOrElse("rename_or_missing"),
        suggestion = ref.suggestion.getOrElse(s"Remove or update '$ref' in bot '${bot.id}'")
      )

      val totalRefs = snap.bots.map(_.projectIds.size).sum
      val renameOrMissing = issues.count(_.category == "rename_or_missing")
      val unmountGhost = issues.count(_.category == "unmount_ghost")
      val archivedCount = issues.count(_.category == "archived")
      val healthy = issues.isEmpty

      if ctx.json then
        val payload = Json.obj(
          "source" -> snap.source.asJson,
          "sourceDetail" -> snap.sourceDetail.asJson,
          "healthy" -> healthy.asJson,
          "scannedBots" -> snap.bots.size.asJson,
          "scannedRefs" -> totalRefs.asJson,
          "danglingCount" -> issues.size.asJson,
          "summary" -> Json.obj(
            "renameOrMissing" -> renameOrMissing.asJson,
            "unmountGhost" -> unmountGhost.asJson,
            "archived" -> archivedCount.asJson
          ),
          "issues" -> issues.map { i =>
            Json.obj(
              "botId" -> i.botId.asJson,
              "botName" -> i.botName.asJson,
              "ref" -> i.ref.asJson,
              "matchedProject" -> i.matchedProject.asJson,
              "status" -> i.status.asJson,
              "category" -> i.category.asJson,
              "suggestion" -> i.suggestion.asJson
            )
          }.asJson
        )
        if healthy then CliResult.Json(payload)
        else CliResult.Exit(1, payload.spaces2)
      else if healthy then
        CliResult.Text(
          List(
            s"Source: ${snap.source} (${snap.sourceDetail})",
            s"OK: no dangling bot project references (scanned ${snap.bots.size} bots, $totalRefs refs)."
          )
        )
      else
        val lines = List.newBuilder[String]
        lines += s"Source: ${snap.source} (${snap.sourceDetail})"
        lines += s"FAIL: found ${issues.size} dangling project reference(s) across ${snap.bots.size} bots " +
          s"(renameOrMissing=$renameOrMissing, unmountGhost=$unmountGhost, archived=$archivedCount):"
        issues.foreach { i =>
          lines += s"  - bot=${i.botId} (${i.botName}) ref='${i.ref}' status=${i.status} category=${i.category}"
          lines += s"    fix: ${i.suggestion}"
        }
        CliResult.Exit(1, lines.result().mkString("\n"))
      end if
    }
end BotsDoctor

/** Shared read-only query & resolution engine for `stand bots` and `stand projects`. */
private[cli] object BotProjectQuery:

  final case class ProjectEntry(
    id: Option[String],
    name: String,
    workspace: String,
    description: String,
    device: String,
    local: Boolean,
    unmounted: Boolean,
    archived: Boolean,
    unmountedAt: Option[Long],
    botIds: List[String],
    botNames: List[String],
    bots: List[BotRef]
  )

  final case class BotRef(id: String, name: String, isDefault: Boolean)

  final case class Snapshot(
    source: String,
    sourceDetail: String,
    bots: List[BotRecord],
    projects: List[ProjectEntry],
    unmounted: List[ProjectEntry],
    archived: List[ProjectEntry]
  )

  final case class ResolvedProjectRef(
    ref: String,
    projectName: Option[String],
    projectId: Option[String],
    matchedBy: Option[String],
    status: String,
    category: Option[String],
    dangling: Boolean,
    suggestion: Option[String]
  )

  final case class DanglingIssue(
    botId: String,
    botName: String,
    ref: String,
    matchedProject: Option[String],
    status: String,
    category: String,
    suggestion: String
  )

  def defaultFetchRuntime(client: GatewayClient): IO[(Json, Json)] =
    (client.get("/api/bots"), client.get("/api/projects")).parTupled

  def loadSnapshot(
    ctx: CliContext,
    probe: IO[Option[GatewayClient]] = GatewayClient.create,
    fetchRuntime: GatewayClient => IO[(Json, Json)] = defaultFetchRuntime
  ): IO[Snapshot] =
    val clientOptIO = ctx.client match
      case some @ Some(_) => IO.pure(some)
      case None => probe

    clientOptIO.flatMap {
      case Some(client) =>
        fetchRuntime(client).attempt.flatMap {
          case Right((botsJson, projectsJson)) =>
            IO.pure(parseRuntimeSnapshot(botsJson, projectsJson))
          case Left(_) =>
            loadOfflineSnapshot(ctx.configDir, "local-readonly (gateway unreachable)")
        }
      case None =>
        loadOfflineSnapshot(ctx.configDir, "local-readonly")
    }

  private[cli] def parseRuntimeSnapshot(botsJson: Json, projectsJson: Json): Snapshot =
    val bots = botsJson.hcursor.downField("bots").as[List[BotRecord]].getOrElse(Nil)
    val mounted = projectsJson.hcursor
      .downField("projects")
      .as[List[Json]]
      .getOrElse(Nil)
      .flatMap(parseProjectRow(_, unmounted = false))
    val unmounted = projectsJson.hcursor
      .downField("unmounted")
      .as[List[Json]]
      .getOrElse(Nil)
      .flatMap(parseProjectRow(_, unmounted = true))
    Snapshot(
      source = "runtime",
      sourceDetail = "gateway",
      bots = bots,
      projects = mounted,
      unmounted = unmounted,
      archived = Nil
    )

  private def parseProjectRow(j: Json, unmounted: Boolean): Option[ProjectEntry] =
    val c = j.hcursor
    c.downField("name").as[String].toOption.map { pName =>
      val botObjs = c.downField("bots").as[List[Json]].getOrElse(Nil).flatMap { bj =>
        val bc = bj.hcursor
        for
          id <- bc.downField("id").as[String].toOption
          name <- bc.downField("name").as[String].toOption
        yield BotRef(id, name, bc.downField("isDefault").as[Boolean].getOrElse(false))
      }
      ProjectEntry(
        id = c.downField("id").as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty),
        name = pName,
        workspace = c.downField("workspace").as[String].getOrElse(""),
        description = c.downField("description").as[String].getOrElse(""),
        device = c.downField("device").as[String].getOrElse("self"),
        local = c.downField("local").as[Boolean].getOrElse(true),
        unmounted = unmounted,
        archived = false,
        unmountedAt = c.downField("unmountedAt").as[Option[Long]].toOption.flatten,
        botIds = c.downField("botIds").as[List[String]].getOrElse(botObjs.map(_.id)),
        botNames = c.downField("botNames").as[List[String]].getOrElse(botObjs.map(_.name)),
        bots = botObjs
      )
    }

  private[cli] def loadOfflineSnapshot(dataRoot: os.Path, detail: String): IO[Snapshot] =
    for
      bots <- new BotStore(dataRoot / "bots" / "bots.json").list
      rawProjects <- readProjectsReadOnly(dataRoot / "projects")
    yield
      val botsByProject = bots
        .flatMap(b => b.projectIds.map(pid => pid -> b))
        .groupMap(_._1)(_._2)

      def toEntry(pd: ProjectDef, rawId: Option[String]): ProjectEntry =
        val keys = List(Some(pd.name), rawId).flatten.distinct
        val matchingBots = keys.flatMap(k => botsByProject.getOrElse(k, Nil)).distinctBy(_.id)
        ProjectEntry(
          id = rawId,
          name = pd.name,
          workspace = pd.workspace,
          description = pd.description.getOrElse(""),
          device = pd.origin.map(_.device).getOrElse("self"),
          local = pd.origin.forall(_.device == "self"),
          unmounted = pd.unmounted.contains(true),
          archived = pd.archived.contains(true),
          unmountedAt = pd.unmountedAt,
          botIds = matchingBots.map(_.id),
          botNames = matchingBots.map(_.name),
          bots = matchingBots.map(b => BotRef(b.id, b.name, b.isDefault))
        )

      val entries = rawProjects.map { case (pd, rawId) => toEntry(pd, rawId) }
      val mounted = entries.filterNot(p => p.archived || p.unmounted)
      val unmounted = entries.filter(p => p.unmounted && !p.archived).sortBy(p => -p.unmountedAt.getOrElse(0L))
      val archived = entries.filter(_.archived)

      Snapshot(
        source = "offline",
        sourceDetail = detail,
        bots = bots,
        projects = mounted,
        unmounted = unmounted,
        archived = archived
      )

  private def readProjectsReadOnly(projectsDir: os.Path): IO[List[(ProjectDef, Option[String])]] =
    IO.blocking {
      if !os.isDir(projectsDir) then Nil
      else
        os.list(projectsDir)
          .filter(os.isDir)
          .sortBy(_.last)
          .toList
          .flatMap { sub =>
            val pJson = sub / "project.json"
            if !os.isFile(pJson) then None
            else
              try
                jsonParse(os.read(pJson)).toOption.flatMap { j =>
                  val rawId =
                    j.hcursor.downField("id").as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty)
                  j.as[ProjectDef].toOption.map(pd => pd -> rawId)
                }
              catch case _: Exception => None
          }
    }

  def resolveBotRefs(bot: BotRecord, snap: Snapshot): List[ResolvedProjectRef] =
    val allKnown = snap.projects ++ snap.unmounted ++ snap.archived
    bot.projectIds.map { ref =>
      val byId = allKnown.find(_.id.contains(ref)).map(p => ("id", p))
      val byName = allKnown.find(_.name == ref).map(p => ("name", p))
      byId.orElse(byName) match
        case Some((matchedBy, p)) if !p.archived && !p.unmounted =>
          ResolvedProjectRef(
            ref = ref,
            projectName = Some(p.name),
            projectId = p.id,
            matchedBy = Some(matchedBy),
            status = "resolved",
            category = None,
            dangling = false,
            suggestion = None
          )
        case Some((matchedBy, p)) if p.unmounted && !p.archived =>
          ResolvedProjectRef(
            ref = ref,
            projectName = Some(p.name),
            projectId = p.id,
            matchedBy = Some(matchedBy),
            status = "unmounted",
            category = Some("unmount_ghost"),
            dangling = true,
            suggestion =
              Some(s"Project '${p.name}' is unmounted; remount it or remove '$ref' from bot '${bot.id}' projectIds")
          )
        case Some((matchedBy, p)) =>
          ResolvedProjectRef(
            ref = ref,
            projectName = Some(p.name),
            projectId = p.id,
            matchedBy = Some(matchedBy),
            status = "archived",
            category = Some("archived"),
            dangling = true,
            suggestion = Some(s"Project '${p.name}' is archived; remove '$ref' from bot '${bot.id}' projectIds")
          )
        case None =>
          ResolvedProjectRef(
            ref = ref,
            projectName = None,
            projectId = None,
            matchedBy = None,
            status = "missing",
            category = Some("rename_or_missing"),
            dangling = true,
            suggestion = Some(
              s"Project '$ref' not found (possibly renamed or deleted); update or remove '$ref' in bot '${bot.id}' projectIds"
            )
          )
    }

  def refJson(r: ResolvedProjectRef): Json =
    Json.obj(
      "ref" -> r.ref.asJson,
      "projectName" -> r.projectName.asJson,
      "projectId" -> r.projectId.asJson,
      "matchedBy" -> r.matchedBy.asJson,
      "status" -> r.status.asJson,
      "category" -> r.category.asJson,
      "dangling" -> r.dangling.asJson,
      "suggestion" -> r.suggestion.asJson
    )
end BotProjectQuery
