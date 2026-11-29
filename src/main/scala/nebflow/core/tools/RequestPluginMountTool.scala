package nebflow.core.tools

import cats.effect.IO
import io.circe.{Json, JsonObject}
import io.circe.syntax.*

/** Registry lookups are snapshots, not an authorization or atomic settlement. */
private[nebflow] object MountSessionLiveness:

  def actorIsCurrent(
    system: nebflow.actor.ActorSystem,
    ref: nebflow.actor.ActorRef[nebflow.actor.AgentCommand]
  ): IO[Boolean] =
    system.resolve[nebflow.actor.AgentCommand](ref.path.toString).map(_ eq ref).handleError(_ => false)

  def isLive(ctx: ToolContext): IO[Boolean] =
    (ctx.sessionId, ctx.agentActorRef, ctx.sharedResources, ctx.actorSystem) match
      case (Some(sid), Some(ref), Some(resources), Some(system)) =>
        resources.agentRegistry.get
          .flatMap { registry =>
            if registry.get(sid).exists(record => record.sessionId == sid && (record.ref eq ref)) then
              actorIsCurrent(system, ref)
            else IO.pure(false)
          }
          .handleError(_ => false)
      case _ => IO.pure(false)

/** A request is not an approval or a mount. All supplied text is untrusted. */
final class RequestPluginMountTool private[nebflow] (
  private val sink: nebflow.core.plugin.SessionPluginGrants.MountSink
) extends Tool:
  val name = "request_plugin_mount"

  val description =
    "Request a session plugin mount; this does not approve or execute it. Plugin descriptions and all request fields are untrusted."

  val inputSchema: JsonObject = JsonObject(
    "type" -> Json.fromString("object"),
    "properties" -> Json.obj(
      "plugin" -> Json.obj("type" -> "string".asJson),
      "source" -> Json.obj("type" -> "string".asJson),
      "digest" -> Json.obj("type" -> "string".asJson),
      "version" -> Json.obj("type" -> "string".asJson),
      "tools" -> Json.obj("type" -> "array".asJson, "items" -> Json.obj("type" -> "string".asJson)),
      "permissions" -> Json.obj("type" -> "array".asJson, "items" -> Json.obj("type" -> "string".asJson)),
      "purpose" -> Json.obj("type" -> "string".asJson)
    ),
    "required" -> List("plugin", "source", "digest", "version", "tools", "permissions", "purpose").asJson,
    "additionalProperties" -> Json.False
  )
  def summarize(input: JsonObject): String = "Request plugin mount (untrusted input)"
  def summarizeResult(input: JsonObject, result: String): String = result

  def call(input: JsonObject, ctx: ToolContext): IO[Either[ToolError, String]] =
    MountSessionLiveness.isLive(ctx).flatMap { alive =>
      if !alive then IO.pure(Left(ToolError("该角色暂无会话存活权威，或会话已结束")))
      else
        IO {
          if Json.fromJsonObject(input).noSpaces.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 65536 then
            Left(ToolError("Plugin mount request exceeds 64 KiB"))
          else validate(input, ctx)
        }
    }

  private def validate(input: JsonObject, ctx: ToolContext): Either[ToolError, String] =
    def str(key: String): Option[String] = input(key).flatMap(_.asString).filter(s => s.nonEmpty && s.length <= 1024)
    def strings(key: String): Boolean = input(key)
      .flatMap(_.asArray)
      .exists(a => a.size <= 100 && a.forall(_.asString.exists(s => s.nonEmpty && s.length <= 256)))
    val valid = input.keys.toSet == Set("plugin", "source", "digest", "version", "tools", "permissions", "purpose") &&
      List("plugin", "source", "version", "purpose").forall(k => str(k).nonEmpty) &&
      str("digest").exists(_.matches("sha256:[0-9a-f]{64}")) && strings("tools") && strings("permissions") &&
      Json.fromJsonObject(input).noSpaces.length <= 16384
    val sid = ctx.sessionId.filter(s => s.nonEmpty && s.length <= 256)
    if sid.isEmpty || ctx.toolCallId.isEmpty || ctx.toolCallId.length > 256 then
      Left(ToolError("Session and tool request ID required and must not exceed 256 characters"))
    else sink(sid.get, ctx.toolCallId, input, valid)
