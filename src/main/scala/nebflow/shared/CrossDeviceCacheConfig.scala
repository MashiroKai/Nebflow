package nebflow.shared

import io.circe.Json

import scala.util.Try

/**
 * 跨设备控制台持久缓存配置（B 浏览器访问 A 控制台时由 B 引擎提供设备级持久缓存）。
 *
 * 开关分离（规格 §五）：
 *   - `privateFileCacheEnabled`：P1 私有文件（图片、PDF 等）设备级持久缓存开关（默认关，先在隔离环境启用）
 *   - `messageCacheEnabled`：P2 消息域（Bot 会话历史 / 好友 / Dropbox）设备级持久缓存开关（默认关）
 *   - `diskBudgetBytes`：B 引擎跨设备持久缓存独立磁盘预算（默认 512 MiB，落盘于
 *     `<dataRoot>/cache/cross-device/v1/`，与 `FileOpenCache` 的 512 MiB 独立计算，两者总上限 = 1024 MiB）
 *   - `maxEntryBytes`：单对象最大入缓存尺寸（默认 64 MiB，超大件走 Range 透传）
 *   - `allowedOrigins`：额外允许的控制台 Origin 白名单（用于隔离测试；生产仍仅认官网/中继白名单）
 */
final case class CrossDeviceCacheConfig(
  privateFileCacheEnabled: Boolean = false,
  messageCacheEnabled: Boolean = false,
  diskBudgetBytes: Long = CrossDeviceCacheConfig.DefaultDiskBudgetBytes,
  maxEntryBytes: Long = CrossDeviceCacheConfig.DefaultMaxEntryBytes,
  allowedOrigins: Set[String] = Set.empty
)

object CrossDeviceCacheConfig:
  val DefaultDiskBudgetBytes: Long = 512L * 1024 * 1024
  val DefaultMaxEntryBytes: Long = 64L * 1024 * 1024

  private def propBool(key: String): Option[Boolean] =
    sys.props.get(s"nebflow.crossDeviceCache.$key").flatMap(v => Try(v.trim.toBoolean).toOption)

  private def propLong(key: String): Option[Long] =
    sys.props.get(s"nebflow.crossDeviceCache.$key").flatMap(v => Try(v.trim.toLong).toOption.filter(_ > 0))

  private def propOrigins: Set[String] =
    sys.props
      .get("nebflow.crossDeviceCache.allowedOrigins")
      .map(_.split(",").map(_.trim).filter(_.nonEmpty).toSet)
      .getOrElse(Set.empty)

  /** 从 config.json 原始 `crossDeviceCache` 节点安全加载（缺省/非法均回退默认值，不阻断启动）。 */
  def load(raw: Option[Json]): CrossDeviceCacheConfig =
    val obj = raw.flatMap(_.asObject)
    val cfgFilePrivate = obj.flatMap(_("privateFileCacheEnabled").flatMap(_.asBoolean))
    val cfgFileMsg = obj.flatMap(_("messageCacheEnabled").flatMap(_.asBoolean))
    val cfgBudget = obj.flatMap(_("diskBudgetBytes").flatMap(_.asNumber).flatMap(_.toLong)).filter(_ > 0)
    val cfgMaxEntry = obj.flatMap(_("maxEntryBytes").flatMap(_.asNumber).flatMap(_.toLong)).filter(_ > 0)
    val cfgOrigins = obj
      .flatMap(_("allowedOrigins").flatMap(_.asArray))
      .map(_.flatMap(_.asString).map(_.trim).filter(_.nonEmpty).toSet)
      .getOrElse(Set.empty)

    CrossDeviceCacheConfig(
      privateFileCacheEnabled = propBool("privateFileCacheEnabled").orElse(cfgFilePrivate).getOrElse(false),
      messageCacheEnabled = propBool("messageCacheEnabled").orElse(cfgFileMsg).getOrElse(false),
      diskBudgetBytes = propLong("diskBudgetBytes").orElse(cfgBudget).getOrElse(DefaultDiskBudgetBytes),
      maxEntryBytes = propLong("maxEntryBytes").orElse(cfgMaxEntry).getOrElse(DefaultMaxEntryBytes),
      allowedOrigins = cfgOrigins ++ propOrigins
    )

  def current: CrossDeviceCacheConfig =
    val cfgJson = Try {
      val p = PathUtil.dataRoot / "config.json"
      if os.exists(p) then io.circe.parser.parse(os.read(p)).toOption.flatMap(_.hcursor.downField("crossDeviceCache").as[Json].toOption)
      else None
    }.toOption.flatten
    load(cfgJson)

end CrossDeviceCacheConfig
