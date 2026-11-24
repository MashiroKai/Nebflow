package nebflow.core.plugin

/** Process-local grant records. Only trusted host code in this package may mutate them.
  * Records are not themselves an execution authorization gate.
  */
private[nebflow] object SessionPluginGrants:
  private[plugin] val live = new SessionPluginGrants

  def closeSession(sessionId: String): Unit = live.close(sessionId)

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
private[plugin] final class SessionPluginGrants:
  import SessionPluginGrants.*

  private var sessions = Map.empty[String, Snapshot]
  private var closed = Set.empty[String]

  def snapshot(sessionId: String): Snapshot = synchronized {
    sessions.getOrElse(sessionId, Snapshot(0L, Set.empty))
  }

  def approve(grant: Grant): Snapshot = synchronized {
    if closed.contains(grant.sessionId) then throw new IllegalStateException("session is closed")
    val old = sessions.getOrElse(grant.sessionId, Snapshot(0L, Set.empty))
    if old.grants.contains(grant) then old
    else
      val next = Snapshot(Math.addExact(old.version, 1L), old.grants + grant)
      sessions = sessions.updated(grant.sessionId, next)
      next
  }

  def close(sessionId: String): Unit = synchronized {
    sessions -= sessionId
    closed += sessionId
  }
