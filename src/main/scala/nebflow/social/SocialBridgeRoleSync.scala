package nebflow.social

import cats.effect.IO
import nebflow.bridge.{BridgeManager, BridgePlugin}
import nebflow.shared.NebflowLogger

/**
 * Unified social-bridge lifecycle coordinator for instance role transitions
 * (boot, hot-reload, demotion to `follower`/`migrating`, and explicit promotion
 * to `primary`/`standalone`).
 */
object SocialBridgeRoleSync:

  private val logger = NebflowLogger.forName("nebflow.social.role")

  /**
   * (demotion-boundary batch) Result of a role sync. On the close arm
   * (follower/migrating) `drainsSettled` answers whether every registered
   * social bridge finished its bounded in-flight drain inside `stop` — a
   * `false` means gate-past receive/send legs were still executing when stop
   * returned, and the mutation caller MUST NOT report the demotion as complete
   * on the channel face. The open arm (standalone/primary) carries no drain
   * semantics and is always settled.
   */
  final case class Outcome(drainsSettled: Boolean)

  def syncAll(
    manager: BridgeManager,
    root: os.Path,
    readBinding: os.Path => Either[String, InstanceRoleStore.DeviceBinding] = InstanceRoleStore.defaultReadBinding,
    feishuFactory: os.Path => BridgePlugin = r =>
      new FeishuBridgePlugin(r, retryPolicy = FeishuBridgePlugin.DefaultRetryPolicy),
    weixinFactory: os.Path => BridgePlugin = r => new WeixinIlinkBridgePlugin(r)
  ): IO[Outcome] =
    IO.blocking(InstanceRoleStore.resolve(root, readBinding)).flatMap { resolution =>
      if resolution.socialChannelsAllowed then
        (
          IO.blocking(writeDrainState(root, settled = true)).attempt *> // promotion clears any pending-unsettled marker
            FeishuBridgePlugin.sync(manager, root, feishuFactory, readBinding) *>
            WeixinIlinkBridgePlugin.sync(manager, root, weixinFactory, readBinding)
        ).as(Outcome(drainsSettled = true))
      else
        // (demotion-boundary batch) Capture the registered instances BEFORE
        // unregister — the drain postcondition is read off the very objects
        // whose stop just ran (unregister removes them from the map, and its
        // error containment must stay untouched).
        //
        // (repeat-demotion fix, #3420 coexist verdict) A REPEATED demote call
        // finds NO registered instances — but that absence is ambiguous: clean
        // state, or a PREVIOUS demotion whose drain never settled. Answering
        // `forall` over an empty set vacuously claims settled=true and masks
        // the still-in-flight residual leg (empirically proven by
        // RepeatDemotionVacuousSuccessSpec). The outcome of the LAST demote
        // arm that actually observed instances is persisted in a sidecar
        // (`instance-drain-state`) and CARRIED by instance-less repeat calls,
        // so no false success is possible; promotion (primary arm) clears it.
        for
          feishuInst <- manager.plugin(FeishuBridgePlugin.Name)
          weixinInst <- manager.plugin(WeixinIlinkBridgePlugin.Name)
          _ <- logger.info(
            s"instance-role: social bridges closed (${resolution.statusWire}: ${resolution.reasonOpt.getOrElse("blocked")})"
          )
          _ <- manager.unregister(FeishuBridgePlugin.Name)
          _ <- manager.unregister(WeixinIlinkBridgePlugin.Name)
          hadInstances = feishuInst.isDefined || weixinInst.isDefined
          drainedNow = feishuInst.forall(_.drainSettled) && weixinInst.forall(_.drainSettled)
          _ <- IO.whenA(hadInstances)(IO.blocking(writeDrainState(root, settled = drainedNow)).attempt.void)
          carried <- IO.blocking(readDrainState(root))
        yield Outcome(
          drainsSettled = (if hadInstances then drainedNow else carried)
        )
    }

  /**
   * Sidecar recording the drain outcome of the last demote arm that actually
   * observed registered instances (`settled` / `unsettled`). Absent file ⇒
   * settled (fresh instance, nothing pending). Read failures fail CLOSED
   * (unsettled) — the defect class this guards against is a FALSE SUCCESS.
   */
  private val DrainStateFileName = "instance-drain-state"

  private def writeDrainState(root: os.Path, settled: Boolean): Unit =
    os.write.over(root / DrainStateFileName, if settled then "settled" else "unsettled", createFolders = true)

  private def readDrainState(root: os.Path): Boolean =
    val p = root / DrainStateFileName
    if !os.exists(p) then true
    else
      try os.read(p).trim == "settled"
      catch case _: Exception => false

end SocialBridgeRoleSync
