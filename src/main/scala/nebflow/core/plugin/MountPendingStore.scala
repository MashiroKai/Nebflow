package nebflow.core.plugin

import cats.effect.IO
import io.circe.Json
import nebflow.db.format.PendingRecord
import nebflow.db.{DbHandle, PendingStream}

/** Durable mount records; ledger is not an authority. No card is emitted here. */
private[nebflow] object MountPendingStore:
  // Spider default, pending author confirmation. Shared deadline integration is separate.
  val ApprovalLifetimeMillis: Long = 30L * 60L * 1000L

  enum Terminal:
    case Approved, Rejected, Expired, Superseded

  def open(db: DbHandle, requestId: String, root: String, session: String, agent: String, payload: Json): IO[Long] =
    db.openPending(
      PendingRecord.PendingCard(requestId, PendingRecord.KindPluginMount, root, session, agent, "Plugin mount", payload)
    )

  def close(db: DbHandle, requestId: String, terminal: Terminal, now: Long): IO[Boolean] =
    db.closePending(
      PendingStream.Permission,
      requestId,
      "mount-approval",
      terminal.toString.toLowerCase(java.util.Locale.ROOT),
      now
    )
