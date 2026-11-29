package nebflow.core.plugin

/**
 * Process-local grant records. Only trusted host code in this package may mutate them.
 * Records are not themselves an execution authorization gate.
 */
private[nebflow] object SessionPluginGrants:
  private[plugin] val live = new SessionPluginGrants

  final case class RequestStateConfig(maxRejectionsPerSession: Int = 32, maxClosedSessions: Int = 1024):
    require(maxRejectionsPerSession > 0 && maxClosedSessions > 0)

  private[plugin] def requestStateConfigFrom(
    value: Option[String],
    closedValue: Option[String] = None
  ): RequestStateConfig =
    RequestStateConfig(
      value.flatMap(_.toIntOption).filter(_ > 0).getOrElse(32),
      closedValue.flatMap(_.toIntOption).filter(_ > 0).getOrElse(1024)
    )

  // Default is Spider's ruling, pending author confirmation; fixed at process startup.
  private case class RequestRecord(
    id: String,
    fingerprint: String,
    result: Either[nebflow.core.tools.ToolError, String],
    reasons: Vector[(String, Long)]
  )

  sealed trait MountSink:

    def apply(
      sessionId: String,
      requestId: String,
      input: io.circe.JsonObject,
      valid: Boolean
    ): Either[nebflow.core.tools.ToolError, String]

  private final class RequestState(config: RequestStateConfig) extends MountSink:
    private var requestRecords = Map.empty[String, Vector[RequestRecord]]
    private var closedRequests = Vector.empty[String]

    def apply(
      sessionId: String,
      requestId: String,
      input: io.circe.JsonObject,
      valid: Boolean
    ): Either[nebflow.core.tools.ToolError, String] = synchronized {
      import nebflow.core.tools.ToolError
      val bytes = io.circe.Json.fromJsonObject(input).noSpaces.getBytes(java.nio.charset.StandardCharsets.UTF_8)
      val fingerprint =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString
      val entries = requestRecords.getOrElse(sessionId, Vector.empty)
      entries.find(_.id == requestId) match
        case Some(previous) if previous.fingerprint == fingerprint => previous.result
        case Some(previous) =>
          val reason = "Request ID conflict"
          val updated = previous.copy(reasons =
            (previous.reasons :+ (reason -> System.currentTimeMillis())).takeRight(config.maxRejectionsPerSession)
          )
          requestRecords = requestRecords.updated(sessionId, entries.map(r => if r.id == requestId then updated else r))
          Left(ToolError(reason))
        case None =>
          val reason = "Invalid or oversized plugin mount request"
          val result =
            if valid then
              Right(
                "Pending: this request has not been delivered to the author and no grant has been issued; independent approval is not yet available."
              )
            else Left(ToolError(reason))
          val reasons = if valid then Vector.empty else Vector(reason -> System.currentTimeMillis())
          requestRecords = requestRecords.updated(
            sessionId,
            (entries :+ RequestRecord(requestId, fingerprint, result, reasons)).takeRight(
              config.maxRejectionsPerSession
            )
          )
          result
    }

    def rejections(sessionId: String, requestId: String): Vector[(String, String)] = synchronized {
      requestRecords.getOrElse(sessionId, Vector.empty).find(_.id == requestId).toVector.flatMap(_.reasons).map {
        case (reason, _) => "validation-rejected" -> reason
      }
    }

    def close(sessionId: String): Unit = synchronized {
      requestRecords -= sessionId
      closedRequests = (closedRequests.filterNot(_ == sessionId) :+ sessionId).takeRight(config.maxClosedSessions)
    }

    def closedAudit: Vector[String] = synchronized { closedRequests }

  private val requestState = new RequestState(
    requestStateConfigFrom(
      sys.props.get("nebflow.plugin.mount.maxSessionRecords"),
      sys.props.get("nebflow.plugin.mount.maxClosedSessions")
    )
  )
  private val mountedTool: nebflow.core.tools.Tool = new nebflow.core.tools.RequestPluginMountTool(requestState)
  def assembleMountRequestTool(): nebflow.core.tools.Tool = mountedTool

  private[nebflow] def validationRejections(sessionId: String, requestId: String): Vector[(String, String)] =
    requestState.rejections(sessionId, requestId)

  def closeSession(sessionId: String): Unit =
    live.close(sessionId)
    requestState.close(sessionId)

  final case class Grant(
    sessionId: String,
    pluginId: String,
    digest: String,
    capabilities: Set[String],
    pluginVersion: String
  ):
    require(sessionId.nonEmpty && pluginId.nonEmpty && digest.nonEmpty && pluginVersion.nonEmpty)
    require(capabilities.nonEmpty && capabilities.forall(_.nonEmpty))

  final case class Snapshot(version: Long, grants: Set[Grant])

/** All changes and snapshots are serialized under one monitor. Closing a session is final. */
private[plugin] object PluginGrantSettlement:
  final class Decision private[PluginGrantSettlement] ()

private[plugin] final class SessionPluginGrants private (initial: Map[String, SessionPluginGrants.Snapshot]):
  import SessionPluginGrants.*

  def this() = this(Map.empty)

  private var sessions = initial

  def snapshot(sessionId: String): Snapshot = synchronized {
    sessions.getOrElse(sessionId, Snapshot(0L, Set.empty))
  }

  /** No grant may be written until the host approval path is connected. */
  private[SessionPluginGrants] def settlePluginGrant(
    requestId: String,
    decision: PluginGrantSettlement.Decision
  ): Either[String, Snapshot] =
    Left("plugin approval settlement unavailable")

  def close(sessionId: String): Unit = synchronized {
    sessions -= sessionId
  }
