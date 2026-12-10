package nebflow.neblink.core

import cats.effect.IO
import io.circe.syntax.*
import io.circe.{Json, parser}

/**
 * 与 `neblink-server` 对齐的账号级配置与密钥服务端托管同步契约模型与传输抽象。
 *
 * 精确请求与响应契约（沿用既有 `Authorization: Bearer <token>` 鉴权，零独立主密码）：
 *
 * 1. 拉取快照 / 增量（`GET /api/v1/account/sync?mode=managed[&since=<cursor>][&family=<family>]`，可选 `If-None-Match: <etag>`）
 *    - `304 Not Modified`：无变更，沿用本地缓存。
 *    - `200 OK`：
 *      ```json
 *      {
 *        "mode": "managed",
 *        "etag": "W/\"...\"",
 *        "serverTime": 1796875000000,
 *        "items": [
 *          {
 *            "family": "llm_config" | "secrets",
 *            "itemKey": "llm:provider:<providerId>" | "account:<name>" | "device:<deviceId>:<name>",
 *            "mode": "managed",
 *            "payload": { ... },
 *            "deleted": false,
 *            "updatedAt": 1796875000000,
 *            "deviceId": "<deviceId>",
 *            "idem": "<idempotencyKey>",
 *            "revision": 1
 *          }
 *        ]
 *      }
 *      ```
 *
 * 2. 推送本地增量 / 墓碑（`PUT /api/v1/account/sync`）
 *    - 请求体：
 *      ```json
 *      {
 *        "mode": "managed",
 *        "items": [
 *          {
 *            "family": "llm_config" | "secrets",
 *            "itemKey": "llm:provider:<providerId>" | "account:<name>" | "device:<deviceId>:<name>",
 *            "mode": "managed",
 *            "payload": { ... },
 *            "deleted": false,
 *            "updatedAt": 1796875000000,
 *            "deviceId": "<deviceId>",
 *            "idem": "<idempotencyKey>"
 *          }
 *        ]
 *      }
 *      ```
 *    - 响应体 `200 OK`：
 *      ```json
 *      {
 *        "mode": "managed",
 *        "etag": "W/\"...\"",
 *        "serverTime": 1796875000000,
 *        "applied": 2
 *      }
 *      ```
 *    - 服务端负责传输后加密托管落库；客户端严禁在日志、错误或测试输出中打印 `payload` 明文。
 */
final case class CloudSyncItem(
  family: String,
  itemKey: String,
  payload: Option[Json],
  deleted: Boolean,
  updatedAt: Long,
  deviceId: String,
  idem: String,
  revision: Long = 0L
)

final case class CloudSyncPullResult(
  notModified: Boolean,
  etag: Option[String],
  serverTime: Long,
  items: List[CloudSyncItem]
)

final case class CloudSyncPushItem(
  family: String,
  itemKey: String,
  payload: Option[Json],
  deleted: Boolean,
  updatedAt: Long,
  deviceId: String,
  idem: String
)

final case class CloudSyncPushResult(
  etag: Option[String],
  serverTime: Long,
  appliedCount: Int
)

trait CloudSyncTransport:

  def syncPull(
    since: Option[String] = None,
    family: Option[String] = None,
    ifNoneMatch: Option[String] = None
  ): IO[Either[String, CloudSyncPullResult]]

  def syncPush(items: List[CloudSyncPushItem]): IO[Either[String, CloudSyncPushResult]]

object CloudSyncCodec:

  val SyncModeManaged: String = "managed"
  val SyncEndpointPath: String = "/api/v1/account/sync"
  val AllowedFamilies: Set[String] = Set("llm_config", "secrets", "favorites", "panel")

  def decodeSyncItem(j: Json): Option[CloudSyncItem] =
    val c = j.hcursor
    for
      family <- c.downField("family").as[String].toOption.filter(_.nonEmpty)
      itemKey <- c.downField("itemKey").as[String].toOption.filter(_.nonEmpty)
    yield
      val payloadOpt = c.downField("payload").focus.filterNot(_.isNull).flatMap { p =>
        if p.isString then p.asString.flatMap(s => parser.parse(s).toOption)
        else Some(p)
      }
      CloudSyncItem(
        family = family,
        itemKey = itemKey,
        payload = payloadOpt,
        deleted = c.downField("deleted").as[Boolean].toOption.getOrElse(false),
        updatedAt = c.downField("updatedAt").as[Long].toOption.getOrElse(0L),
        deviceId = c.downField("deviceId").as[String].toOption.getOrElse(""),
        idem = c.downField("idem").as[String].toOption.getOrElse(""),
        revision = c.downField("revision").as[Long].toOption.getOrElse(0L)
      )

  def decodePullResult(body: String, headerEtag: Option[String]): Either[String, CloudSyncPullResult] =
    parser.parse(body).left.map(e => s"Invalid sync pull JSON: ${e.message}").map { j =>
      val c = j.hcursor
      val etag = c.downField("etag").as[String].toOption.filter(_.nonEmpty).orElse(headerEtag)
      val serverTime = c.downField("serverTime").as[Long].toOption.getOrElse(System.currentTimeMillis())
      val items = c.downField("items").as[List[Json]].getOrElse(Nil).flatMap(decodeSyncItem)
      CloudSyncPullResult(notModified = false, etag = etag, serverTime = serverTime, items = items)
    }

  def encodePushRequest(items: List[CloudSyncPushItem]): String =
    val arr = items.filter(i => AllowedFamilies.contains(i.family)).map { i =>
      Json.obj(
        "family" -> i.family.asJson,
        "itemKey" -> i.itemKey.asJson,
        "mode" -> SyncModeManaged.asJson,
        "payload" -> i.payload.getOrElse(Json.Null),
        "deleted" -> i.deleted.asJson,
        "updatedAt" -> i.updatedAt.asJson,
        "deviceId" -> i.deviceId.asJson,
        "idem" -> i.idem.asJson
      )
    }
    Json.obj("mode" -> SyncModeManaged.asJson, "items" -> Json.arr(arr*)).noSpaces

  def decodePushResult(body: String, headerEtag: Option[String], sentCount: Int): Either[String, CloudSyncPushResult] =
    if body.isBlank then Right(CloudSyncPushResult(headerEtag, System.currentTimeMillis(), sentCount))
    else
      parser.parse(body).left.map(e => s"Invalid sync push JSON: ${e.message}").map { j =>
        val c = j.hcursor
        val etag = c.downField("etag").as[String].toOption.filter(_.nonEmpty).orElse(headerEtag)
        val serverTime = c.downField("serverTime").as[Long].toOption.getOrElse(System.currentTimeMillis())
        val applied = c.downField("applied").as[Int].toOption.getOrElse(sentCount)
        CloudSyncPushResult(etag = etag, serverTime = serverTime, appliedCount = applied)
      }

end CloudSyncCodec
