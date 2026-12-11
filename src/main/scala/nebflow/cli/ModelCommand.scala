package nebflow.cli

import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import nebflow.shared.PathUtil

object ModelCommand extends CliCommand:
  def name = "model"
  def description = "Manage models"
  def subcommands = List(ModelList, ModelSet)

  /**
   * Bot 默认模型槽的 REST 面（正式名 = `bot-default`，单点 = `ModelRoles.BotDefaultSlot`）。
   *
   * 历史面 `/api/agents/Nebula/model` 仍是**兼容别名**（网关侧归一到同一槽目录），但
   * CLI 自己必须说规范名——否则「CLI 在写 Nebula、面板在读 bot-default」的第二个真相
   * 面会永远留在代码里。
   */
  private val DefaultSlotPath: String =
    s"/api/agents/${nebflow.core.ModelRoles.BotDefaultSlot}/model"

  def examples = List(
    "stand model list",
    "stand model set anthropic/claude-sonnet-4-6"
  )

  private object ModelList extends CliSubcommand:
    def name = "list"
    def description = "List available models"

    def params = List(
      CliParam("session", Some('s'), "Session ID (for session-specific models)", required = false)
    )

    def run(ctx: CliContext): IO[CliResult] =
      ctx.client match
        case None => IO.pure(CliResult.Error("Gateway not running"))
        case Some(client) =>
          val sessionId = ctx.args.getOrElse("session", "")
          client
            .command(
              Json.obj(
                "type" -> "getModelOptions".asJson,
                "sessionId" -> sessionId.asJson
              )
            )
            .map { resp =>
              if ctx.json then CliResult.Json(resp)
              else
                val models = resp.hcursor.downField("models").as[List[Json]].getOrElse(Nil)
                val current = resp.hcursor.downField("current").as[Option[String]].toOption.flatten.getOrElse("default")
                val lines = models.map { m =>
                  val ref = m.hcursor.downField("ref").as[String].getOrElse("")
                  val label = m.hcursor.downField("label").as[String].getOrElse(ref)
                  val desc = m.hcursor.downField("description").as[Option[String]].toOption.flatten
                  val marker = if ref == current then "  * " else "    "
                  val main = s"$marker$ref  ($label)"
                  desc.map(d => s"$main  — $d").getOrElse(main)
                }
                CliResult.Text(s"Current: $current" :: "Available:" :: lines)
            }

  end ModelList

  private object ModelSet extends CliSubcommand:
    def name = "set"
    def description = "Set the Bot default chain head or a session model"

    def params = List(
      CliParam("model-ref", None, "Model reference (provider/model)", required = true),
      CliParam("session", Some('s'), "Session ID (sets session-level model)", required = false)
    )

    def run(ctx: CliContext): IO[CliResult] =
      ctx.client match
        case None => IO.pure(CliResult.Error("Gateway not running"))
        case Some(client) =>
          // A3: the named form `--model-ref` was accepted by the parser but
          // ignored by the body, so only the positional form worked.
          val modelRef = ctx.positionalArgs.headOption.orElse(ctx.args.get("model-ref")).getOrElse("")
          val sessionId = ctx.args.getOrElse("session", "")
          if modelRef.isEmpty then
            IO.pure(CliResult.Error("Model reference required (e.g. anthropic/claude-sonnet-4-6)"))
          else if sessionId.isEmpty then
            // Default-model write: reads the Bot 默认模型槽的链, swaps its
            // preferred model and writes the chain back (fallbacks survive).
            // 槽名 = `bot-default`（正式面；`Nebula` / `main` 是兼容别名）。
            client
              .get(nebflow.cli.ModelCommand.DefaultSlotPath)
              .flatMap { resp =>
                val chain = resp.hcursor.downField("chain").focus
                val effChain = resp.hcursor.downField("effectiveChain").focus
                val base = chain.orElse(effChain).flatMap(_.as[nebflow.shared.AgentModelConfig].toOption)
                val fallbacks = base.map(_.fallbacks).getOrElse(Nil)
                val updated = nebflow.shared.AgentModelConfig(Some(modelRef), fallbacks)
                client
                  .put(
                    nebflow.cli.ModelCommand.DefaultSlotPath,
                    Json.obj("model" -> updated.asJson)
                  )
                  .flatMap { r =>
                    r.hcursor.downField("error").as[String] match
                      case Right(err) =>
                        IO.pure(CliResult.Error(s"Failed to set default model: $err"))
                      case Left(_) =>
                        IO.pure(CliResult.text(s"Default model set to $modelRef (bot-default chain)"))
                  }
              }
              .handleErrorWith(e => IO.pure(CliResult.Error(s"Failed to set default model: ${e.getMessage}")))
          else
            // Set session model
            client
              .command(
                Json.obj(
                  "type" -> "setSessionModel".asJson,
                  "sessionId" -> sessionId.asJson,
                  "modelRef" -> modelRef.asJson
                )
              )
              .as(CliResult.text(s"Session model set to $modelRef"))

          end if

  end ModelSet

end ModelCommand

object ThinkingCommand extends CliCommand:
  def name = "thinking"
  def description = "Control thinking mode"
  def subcommands = List(ThinkingOn, ThinkingOff, ThinkingStatus)
  def examples = List("stand thinking on", "stand thinking off")

  private object ThinkingOn extends CliSubcommand:
    def name = "on"
    def description = "Enable thinking mode"
    def params = List(CliParam("budget", Some('b'), "Budget tokens", required = false))

    def run(ctx: CliContext): IO[CliResult] =
      setThinking(ctx, enabled = true)

  private object ThinkingOff extends CliSubcommand:
    def name = "off"
    def description = "Disable thinking mode"
    def params = Nil

    def run(ctx: CliContext): IO[CliResult] =
      setThinking(ctx, enabled = false)

  private object ThinkingStatus extends CliSubcommand:
    def name = "status"
    def description = "Show thinking mode status"
    def params = Nil

    def run(ctx: CliContext): IO[CliResult] =
      ctx.client match
        case None => IO.pure(CliResult.Error("Gateway not running"))
        case Some(client) =>
          IO.blocking {
            val configPath = PathUtil.configJsonReadPath(PathUtil.dataRoot)
            if os.exists(configPath) then
              io.circe.parser
                .parse(os.read(configPath))
                .toOption
                .flatMap(_.hcursor.downField("thinkingConfig").as[io.circe.Json].toOption)
            else None
          }.map {
            case Some(cfg) =>
              val enabled = cfg.hcursor.downField("enabled").as[Boolean].getOrElse(true)
              val budget = cfg.hcursor.downField("budgetTokens").as[Int].getOrElse(32000)
              // thinking-config 批（2026-10-28）：effort 档位（可选新字段）随行显示。
              val effort = cfg.hcursor.downField("effort").as[String].toOption
              val effortTxt = effort.map(e => s", effort: $e").getOrElse("")
              if ctx.json then CliResult.Json(cfg)
              else
                CliResult.text(
                  s"Thinking: ${if enabled then "ON" else "OFF"} (budget: $budget tokens$effortTxt)"
                )
            case None =>
              CliResult.text("Thinking: default (enabled)")
          }

  end ThinkingStatus

  private def setThinking(ctx: CliContext, enabled: Boolean): IO[CliResult] =
    ctx.client match
      case None => IO.pure(CliResult.Error("Gateway not running"))
      case Some(client) =>
        val budget = ctx.args.getOrElse("budget", "32000").toIntOption.getOrElse(32000)
        client
          .command(
            Json.obj(
              "type" -> "setThinking".asJson,
              "thinking" -> Json.obj("enabled" -> enabled.asJson, "budgetTokens" -> budget.asJson)
            )
          )
          .as(CliResult.text(s"Thinking mode ${if enabled then "enabled" else "disabled"}"))
end ThinkingCommand
