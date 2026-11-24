package nebflow.core.plugin

/** Process-local grant records. Only trusted host code in this package may mutate them.
  * Records are not themselves an execution authorization gate.
  */
private[nebflow] object SessionPluginGrants:
  private[plugin] val live = new SessionPluginGrants

  final case class RequestStateConfig(maxRejectionsPerSession: Int = 32):
    require(maxRejectionsPerSession > 0)
  private val requestStateConfig = RequestStateConfig() // Default pending author decision.
  private var rejectionHistory = Map.empty[String, Vector[(String, String, Long)]]
  private var requestRecords = Map.empty[(String, String), (String, Either[nebflow.core.tools.ToolError, String])]
  private var closedRequests = Set.empty[String]

  private def recordRequest(sessionId: String, requestId: String, input: io.circe.JsonObject, valid: Boolean): Either[nebflow.core.tools.ToolError, String] = synchronized {
    import nebflow.core.tools.ToolError
    val key = (sessionId, requestId)
    val bytes = io.circe.Json.fromJsonObject(input).noSpaces.getBytes(java.nio.charset.StandardCharsets.UTF_8)
    val fingerprint = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString
    def reject(reason: String): Either[ToolError, String] =
      val entries = rejectionHistory.getOrElse(sessionId, Vector.empty) :+ ((requestId, reason, System.currentTimeMillis()))
      rejectionHistory = rejectionHistory.updated(sessionId, entries.takeRight(requestStateConfig.maxRejectionsPerSession))
      Left(ToolError(reason))
    if closedRequests.contains(sessionId) then Left(ToolError("Session is closed"))
    else requestRecords.get(key) match
      case Some((previous, result)) if previous == fingerprint => result
      case Some(_) => reject("Request ID conflict")
      case None =>
        val result = if valid then Right("Pending: this request has not been delivered to the author and no grant has been issued; independent approval is not yet available.")
          else reject("Invalid or oversized plugin mount request")
        requestRecords = requestRecords.updated(key, (fingerprint, result))
        result
  }

  private[nebflow] def validationRejections(sessionId: String, requestId: String): Vector[(String, String)] = synchronized {
    rejectionHistory.getOrElse(sessionId, Vector.empty).collect { case (`requestId`, reason, _) => "validation-rejected" -> reason }
  }

  sealed trait MountSink:
    def apply(sessionId: String, requestId: String, input: io.circe.JsonObject, valid: Boolean): Either[nebflow.core.tools.ToolError, String]

  private val requestSink: MountSink = new MountSink:
    def apply(sessionId: String, requestId: String, input: io.circe.JsonObject, valid: Boolean): Either[nebflow.core.tools.ToolError, String] =
      recordRequest(sessionId, requestId, input, valid)

  private val mountedTool: nebflow.core.tools.Tool = new nebflow.core.tools.RequestPluginMountTool(requestSink)
  def requestPluginMountTool: nebflow.core.tools.Tool = mountedTool

  def closeSession(sessionId: String): Unit = synchronized {
    live.close(sessionId)
    requestRecords = requestRecords.filterNot(_._1._1 == sessionId)
    rejectionHistory -= sessionId
    closedRequests += sessionId
  }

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
  private var closed = Set.empty[String]

  def snapshot(sessionId: String): Snapshot = synchronized {
    sessions.getOrElse(sessionId, Snapshot(0L, Set.empty))
  }

  /** No grant may be written until the host approval path is connected. */
  private[SessionPluginGrants] def settlePluginGrant(requestId: String, decision: PluginGrantSettlement.Decision): Either[String, Snapshot] =
    Left("plugin approval settlement unavailable")

  def close(sessionId: String): Unit = synchronized {
    sessions -= sessionId
    closed += sessionId
  }
