package nebflow.cli

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*

/**
 * Projects read-only CLI (`projects list`).
 *
 * Aligns with `SecretsCommand` and `Mounted Projects` context injection:
 *   - Purely read-only: never mutates `project.json` or `bots.json`.
 *   - Zero secrets: never reads or emits tokens or secret values.
 *   - Runtime-first with offline fallback via `BotProjectQuery.loadSnapshot`.
 */
object ProjectsCommand extends CliCommand:
  def name = "projects"
  def description = "Inspect mounted/unmounted projects and responsible bots (read-only)"
  def subcommands = List(ProjectsUsage, ProjectsList)

  def examples = List(
    "stand projects list",
    "stand projects list --json"
  )

  override def defaultSubcommand = Some("usage")
end ProjectsCommand

private[cli] object ProjectsUsage extends CliSubcommand:
  def name = "usage"
  def description = "Show usage for `stand projects` (bare `stand projects` lands here)"
  def params = Nil

  def run(ctx: CliContext): IO[CliResult] =
    if ctx.json then
      IO.pure(
        CliResult.Json(
          Json.obj(
            "usage" -> Json.arr(
              "stand projects list [--json]  — list mounted and unmounted projects with responsible bots".asJson
            )
          )
        )
      )
    else
      IO.pure(
        CliResult.Text(
          List(
            "projects — inspect mounted projects and responsible bots (read-only)",
            "",
            "Usage:",
            "  stand projects list [--json]  List mounted (and unmounted) projects with responsible bots"
          )
        )
      )
end ProjectsUsage

private[cli] object ProjectsList extends CliSubcommand:
  def name = "list"
  def description = "List mounted projects (and unmounted if present) with responsible bots"
  def params = Nil

  def run(ctx: CliContext): IO[CliResult] =
    runWith(ctx)

  private[cli] def runWith(
    ctx: CliContext,
    probe: IO[Option[GatewayClient]] = GatewayClient.create,
    fetchRuntime: GatewayClient => IO[(Json, Json)] = BotProjectQuery.defaultFetchRuntime
  ): IO[CliResult] =
    BotProjectQuery.loadSnapshot(ctx, probe, fetchRuntime).map { snap =>
      def projectJson(p: BotProjectQuery.ProjectEntry, includeUnmountedAt: Boolean): Json =
        val base = List(
          "name" -> p.name.asJson,
          "workspace" -> p.workspace.asJson,
          "description" -> p.description.asJson,
          "device" -> p.device.asJson,
          "local" -> p.local.asJson,
          "botIds" -> p.botIds.asJson,
          "botNames" -> p.botNames.asJson,
          "bots" -> p.bots
            .map(b => Json.obj("id" -> b.id.asJson, "name" -> b.name.asJson, "isDefault" -> b.isDefault.asJson))
            .asJson
        )
        val withId = p.id.map(id => "id" -> id.asJson).toList ++ base
        val withUnmountedAt =
          if includeUnmountedAt then withId :+ ("unmountedAt" -> p.unmountedAt.getOrElse(0L).asJson)
          else withId
        Json.fromFields(withUnmountedAt)

      if ctx.json then
        CliResult.Json(
          Json.obj(
            "source" -> snap.source.asJson,
            "sourceDetail" -> snap.sourceDetail.asJson,
            "mountedCount" -> snap.projects.size.asJson,
            "unmountedCount" -> snap.unmounted.size.asJson,
            "projects" -> snap.projects.map(projectJson(_, includeUnmountedAt = false)).asJson,
            "unmounted" -> snap.unmounted.map(projectJson(_, includeUnmountedAt = true)).asJson
          )
        )
      else
        val lines = List.newBuilder[String]
        lines += s"Source: ${snap.source} (${snap.sourceDetail})"
        lines += s"Mounted Projects (${snap.projects.size}):"
        if snap.projects.isEmpty then lines += "  (none)"
        else
          snap.projects.foreach { p =>
            val botsSummary =
              if p.bots.isEmpty then "(unassigned)"
              else p.bots.map(b => s"${b.name} (${b.id})${if b.isDefault then "*" else ""}").mkString(", ")
            lines += s"  ${p.name}  [${p.device}]  ${p.workspace}"
            lines += s"    bots: $botsSummary"
          }
        if snap.unmounted.nonEmpty then
          lines += s"Unmounted Projects (${snap.unmounted.size}):"
          snap.unmounted.foreach { p =>
            val botsSummary =
              if p.bots.isEmpty then "(none)"
              else p.bots.map(b => s"${b.name} (${b.id})").mkString(", ")
            lines += s"  ${p.name}  [unmounted]  ${p.workspace}"
            lines += s"    bots: $botsSummary"
          }
        CliResult.Text(lines.result())
      end if
    }
end ProjectsList
