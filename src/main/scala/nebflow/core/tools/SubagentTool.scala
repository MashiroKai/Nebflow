package nebflow.core.tools

import cats.effect.IO
import io.circe.JsonObject
import io.circe.syntax.*

/**
 * SubagentTool — synchronous blocking sub-agent entry.
 *
 * - `mode="readonly"` (default): reconnaissance sub-agent (`subagent`, 6 tools).
 * - `mode="worker"`: writable worker sub-agent (`subagent-worker`, 8 tools:
 *   `BaseTools + WebSearch + WebFetch`), with `isolation="workspace"` (default,
 *   per-workspace write mutex) or `isolation="worktree"` (parallel git worktree).
 */
object SubagentTool extends Tool:
  val name = "Subagent"

  val description =
    """Run a blocking sub-agent to completion and get its result as THIS tool's output.
- `mode="readonly"` (default): reconnaissance specialist (Read/Glob/Grep/WebSearch/WebFetch/Bash).
- `mode="worker"`: writable worker (Read/Write/Edit/Glob/Grep/Bash/WebSearch/WebFetch); cannot spawn recursive Subagent, AskUserQuestion/AskHost, or Delegate/Mail/orchestration tools.
  - `isolation="workspace"` (default): runs in the shared workspace serialized by a per-workspace write mutex.
  - `isolation="worktree"`: creates an isolated git worktree under `.stand/worktrees/subagent-<id>` for parallel edits; auto-cleans if unchanged, or keeps and reports diff summary in `[Subagent hand-back]`.

**When to use:** lookups, codebase surveys (`mode="readonly"`), or bounded local implementation/verification tasks (`mode="worker"`). For long-running asynchronous tasks or multi-node workflows, use `Delegate` instead.

**Parameters:**
- `prompt` (required): self-contained task or question (the sub-agent has none of your context).
- `description` (optional): short UI label for the sub-agent panel row.
- `mode` (optional, `"readonly"` | `"worker"`, default `"readonly"`): sub-agent mode.
- `isolation` (optional, `"workspace"` | `"worktree"`, default `"workspace"`): workspace isolation for `mode="worker"` (ignored in `"readonly"`).

**Semantics:** this call BLOCKS until the sub-agent finishes (120s liveness + 15min hard cap). Its final text comes back as the tool result."""

  def inputSchema = JsonObject.fromIterable(
    List(
      "type" -> "object".asJson,
      "properties" -> io.circe.Json.obj(
        "prompt" -> io.circe.Json.obj(
          "type" -> "string".asJson,
          "description" -> "Self-contained question or task: what to find or implement, where to start (absolute paths), what counts as done.".asJson
        ),
        "description" -> io.circe.Json.obj(
          "type" -> "string".asJson,
          "description" -> "Short label for the sub-agent panel row.".asJson
        ),
        "mode" -> io.circe.Json.obj(
          "type" -> "string".asJson,
          "enum" -> io.circe.Json.arr("readonly".asJson, "worker".asJson),
          "description" -> "Sub-agent mode: 'readonly' (default, recon) or 'worker' (writable execution).".asJson
        ),
        "isolation" -> io.circe.Json.obj(
          "type" -> "string".asJson,
          "enum" -> io.circe.Json.arr("workspace".asJson, "worktree".asJson),
          "description" -> "Isolation for mode='worker': 'workspace' (default, per-workspace write mutex) or 'worktree' (isolated git worktree).".asJson
        )
      ),
      "required" -> io.circe.Json.arr("prompt".asJson)
    )
  )

  def summarize(input: JsonObject): String =
    val label =
      input("description").flatMap(_.asString).orElse(input("prompt").flatMap(_.asString).map(_.take(40))).getOrElse("")
    val modeTag = input("mode").flatMap(_.asString).map(_.trim.toLowerCase).filter(_ == "worker") match
      case Some(_) => "[worker]"
      case None    => ""
    s"Subagent$modeTag($label)"

  def summarizeResult(input: JsonObject, result: String): String =
    if result.length > 200 then result.take(197) + "..." else result

  def call(input: JsonObject, ctx: ToolContext): IO[Either[ToolError, String]] =
    val prompt = input("prompt").flatMap(_.asString).getOrElse("")
    val modeRaw = input("mode").flatMap(_.asString).map(_.trim.toLowerCase).filter(_.nonEmpty)
    val isolationRaw = input("isolation").flatMap(_.asString).map(_.trim.toLowerCase).filter(_.nonEmpty)
    val defaultDesc = if modeRaw.contains("worker") then "worker" else "recon"
    val description = input("description").flatMap(_.asString).map(_.trim).filter(_.nonEmpty).getOrElse(defaultDesc)

    if prompt.trim.isEmpty then
      IO.pure(Left(ToolError("Missing required parameter: prompt — give the sub-agent a self-contained question.")))
    else
      val parsedMode = modeRaw match
        case None | Some("readonly") => Right(SubagentMode.Readonly)
        case Some("worker")          => Right(SubagentMode.Worker)
        case Some(other) =>
          Left(ToolError(s"Invalid mode '$other': expected 'readonly' or 'worker'."))

      val parsedIsolation = isolationRaw match
        case None | Some("workspace") => Right(SubagentIsolation.Workspace)
        case Some("worktree")         => Right(SubagentIsolation.Worktree)
        case Some(other) =>
          Left(ToolError(s"Invalid isolation '$other': expected 'workspace' or 'worktree'."))

      (parsedMode, parsedIsolation) match
        case (Left(err), _) => IO.pure(Left(err))
        case (_, Left(err)) => IO.pure(Left(err))
        case (Right(mode), Right(isolation)) =>
          BlockingSubagent.runWithOptions(prompt, description, ctx, mode = mode, isolation = isolation)
end SubagentTool
