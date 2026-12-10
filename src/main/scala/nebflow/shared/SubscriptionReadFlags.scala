package nebflow.shared

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Independent feature toggles for unified subscription read optimizations.
 * Each optimization can be disabled independently for fallback verification.
 */
object SubscriptionReadFlags:

  private val snapshotWeakEtag = new AtomicBoolean(
    !sys.props.get("stand.subscription.snapshotWeakEtag").contains("false")
  )

  private val snapshotFastPath = new AtomicBoolean(
    !sys.props.get("stand.subscription.snapshotFastPath").contains("false")
  )

  private val remoteLogStream = new AtomicBoolean(
    !sys.props.get("stand.subscription.remoteLogStream").contains("false")
  )

  def snapshotWeakEtagEnabled: Boolean = snapshotWeakEtag.get()
  def setSnapshotWeakEtagEnabled(enabled: Boolean): Unit = snapshotWeakEtag.set(enabled)

  def snapshotFastPathEnabled: Boolean = snapshotFastPath.get()
  def setSnapshotFastPathEnabled(enabled: Boolean): Unit = snapshotFastPath.set(enabled)

  def remoteLogStreamEnabled: Boolean = remoteLogStream.get()
  def setRemoteLogStreamEnabled(enabled: Boolean): Unit = remoteLogStream.set(enabled)

  def resetDefaults(): Unit =
    snapshotWeakEtag.set(!sys.props.get("stand.subscription.snapshotWeakEtag").contains("false"))
    snapshotFastPath.set(!sys.props.get("stand.subscription.snapshotFastPath").contains("false"))
    remoteLogStream.set(!sys.props.get("stand.subscription.remoteLogStream").contains("false"))

end SubscriptionReadFlags
