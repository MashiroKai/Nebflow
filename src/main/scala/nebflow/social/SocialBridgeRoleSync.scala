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
        val store = nebflow.core.BotStore(root / "bots" / "bots.json")
        store.list.flatMap { bots =>
          val syncFeishu =
            if bots.nonEmpty then FeishuBridgePlugin.syncAll(manager, root, store, readBinding)
            else FeishuBridgePlugin.sync(manager, root, feishuFactory, readBinding)
          (
            IO.blocking(writeDrainState(root, settled = true))
              .attempt *> // promotion clears any pending-unsettled marker
              syncFeishu *>
              WeixinIlinkBridgePlugin.sync(manager, root, weixinFactory, readBinding)
          ).as(Outcome(drainsSettled = true))
        }
      else
        import cats.syntax.all.*
        for
          regNames <- manager.registeredNames
          targetNames = regNames.toList.filter(n =>
            n == FeishuBridgePlugin.Name || n
              .startsWith(s"${FeishuBridgePlugin.Name}:") || n == WeixinIlinkBridgePlugin.Name
          )
          insts <- targetNames.traverse(manager.plugin).map(_.flatten)
          _ <- logger.info(
            s"instance-role: social bridges closed (${resolution.statusWire}: ${resolution.reasonOpt.getOrElse("blocked")})"
          )
          _ <- targetNames.traverse_(manager.unregister)
          hadInstances = insts.nonEmpty
          drainedNow = insts.forall(_.drainSettled)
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
