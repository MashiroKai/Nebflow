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
    feishuFactory: os.Path => BridgePlugin = r => new FeishuBridgePlugin(r, retryPolicy = FeishuBridgePlugin.DefaultRetryPolicy),
    weixinFactory: os.Path => BridgePlugin = r => new WeixinIlinkBridgePlugin(r)
  ): IO[Outcome] =
    IO.blocking(InstanceRoleStore.resolve(root, readBinding)).flatMap { resolution =>
      if resolution.socialChannelsAllowed then
        (
          FeishuBridgePlugin.sync(manager, root, feishuFactory, readBinding) *>
            WeixinIlinkBridgePlugin.sync(manager, root, weixinFactory, readBinding)
        ).as(Outcome(drainsSettled = true))
      else
        // (demotion-boundary batch) Capture the registered instances BEFORE
        // unregister — the drain postcondition is read off the very objects
        // whose stop just ran (unregister removes them from the map, and its
        // error containment must stay untouched).
        for
          feishuInst <- manager.plugin(FeishuBridgePlugin.Name)
          weixinInst <- manager.plugin(WeixinIlinkBridgePlugin.Name)
          _ <- logger.info(
            s"instance-role: social bridges closed (${resolution.statusWire}: ${resolution.reasonOpt.getOrElse("blocked")})"
          )
          _ <- manager.unregister(FeishuBridgePlugin.Name)
          _ <- manager.unregister(WeixinIlinkBridgePlugin.Name)
        yield Outcome(
          drainsSettled = feishuInst.forall(_.drainSettled) && weixinInst.forall(_.drainSettled)
        )
    }

end SocialBridgeRoleSync
