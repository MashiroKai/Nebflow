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

  def syncAll(
    manager: BridgeManager,
    root: os.Path,
    readBinding: os.Path => Either[String, InstanceRoleStore.DeviceBinding] = InstanceRoleStore.defaultReadBinding,
    feishuFactory: os.Path => BridgePlugin = r => new FeishuBridgePlugin(r, retryPolicy = FeishuBridgePlugin.DefaultRetryPolicy),
    weixinFactory: os.Path => BridgePlugin = r => new WeixinIlinkBridgePlugin(r)
  ): IO[Unit] =
    IO.blocking(InstanceRoleStore.resolve(root, readBinding)).flatMap { resolution =>
      if resolution.socialChannelsAllowed then
        FeishuBridgePlugin.sync(manager, root, feishuFactory, readBinding) *>
          WeixinIlinkBridgePlugin.sync(manager, root, weixinFactory, readBinding)
      else
        logger.info(
          s"instance-role: social bridges closed (${resolution.statusWire}: ${resolution.reasonOpt.getOrElse("blocked")})"
        ) *>
          manager.unregister(FeishuBridgePlugin.Name) *>
          manager.unregister(WeixinIlinkBridgePlugin.Name)
    }

end SocialBridgeRoleSync
