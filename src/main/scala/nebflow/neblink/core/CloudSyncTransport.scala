package nebflow.neblink.core

import cats.effect.IO
import io.circe.{Json, parser}
import io.circe.syntax.*

/**
 * 与 `neblink-server` 对齐的云端 E2EE 盲密文同步契约模型与传输抽象（M1）。
 *
 * 端点契约：
 *   - `GET /api/account/sync/dek` → `{ initialized, meta: { kdfSalt, kdfIterations, kekVersion, wrappedDekB64, dekNonceB64, updatedAt } | null }`
 *   - `PUT /api/account/sync/dek` → `{ kdfSalt, kdfIterations, kekVersion, wrappedDekB64, dekNonceB64 }`
 *   - `DELETE /api/account/sync/dek` → 原子清空云端 `meta` 与全部 `blobs`
 *   - `GET /api/account/sync`（`?since=&family=`，`If-None-Match` 304）→ `{ etag, serverTime, items: [...] }`
 *   - `PUT /api/account/sync` → `{ items: [...] }`
 */
final case class CloudDekMeta(
  kdfSalt: String,
  kdfIterations: Int,
  kekVersion: Int,
  wrappedDekB64: String,
  dekNonceB64: String,
  updatedAt: Long = 0L
)

final case class CloudDekResponse(
  initialized: Boolean,
  meta: Option[CloudDekMeta]
)

final case class CloudDekPutRequest(
  kdfSalt: String,
  kdfIterations: Int,
  kekVersion: Int,
  wrappedDekB64: String,
  dekNonceB64: String
)

final case class CloudSyncItem(
  family: String,
  itemKey: String,
  ciphertextB64: String,
  nonceB64: String,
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
  ciphertextB64: String,
  nonceB64: String,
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
  def syncDekGet(): IO[Either[String, CloudDekResponse]]
  def syncDekPut(req: CloudDekPutRequest): IO[Either[String, CloudDekMeta]]
  def syncDekDelete(): IO[Either[String, Unit]]
  def syncPull(
    since: Option[String] = None,
    family: Option[String] = None,
    ifNoneMatch: Option[String] = None
  ): IO[Either[String, CloudSyncPullResult]]
  def syncPush(items: List[CloudSyncPushItem]): IO[Either[String, CloudSyncPushResult]]

object CloudSyncCodec:

  val AllowedFamilies: Set[String] = Set("llm_config", "secrets", "favorites", "panel")

  def decodeDekMeta(json: Json): Option[CloudDekMeta] =
    val c = json.hcursor
    for
      salt <- c.downField("kdfSalt").as[String].toOption.filter(_.nonEmpty)
      iters <- c.downField("kdfIterations").as[Int].toOption.filter(_ > 0)
      ver <- c.downField("kekVersion").as[Int].toOption.filter(_ > 0)
      wrapped <- c.downField("wrappedDekB64").as[String].toOption.filter(_.nonEmpty)
      nonce <- c.downField("dekNonceB64").as[String].toOption.filter(_.nonEmpty)
    yield CloudDekMeta(
      kdfSalt = salt,
      kdfIterations = iters,
      kekVersion = ver,
      wrappedDekB64 = wrapped,
      dekNonceB64 = nonce,
      updatedAt = c.downField("updatedAt").as[Long].toOption.getOrElse(0L)
    )

  def decodeDekResponse(body: String): Either[String, CloudDekResponse] =
    parser.parse(body).left.map(e => s"Invalid DEK response JSON: ${e.message}").map { j =>
      val c = j.hcursor
      val initialized = c.downField("initialized").as[Boolean].toOption.getOrElse(false)
      val meta = c.downField("meta").focus.filterNot(_.isNull).flatMap(decodeDekMeta)
      CloudDekResponse(initialized = initialized || meta.isDefined, meta = meta)
    }

  def encodeDekPut(req: CloudDekPutRequest): String =
    Json
      .obj(
        "kdfSalt" -> req.kdfSalt.asJson,
        "kdfIterations" -> req.kdfIterations.asJson,
        "kekVersion" -> req.kekVersion.asJson,
        "wrappedDekB64" -> req.wrappedDekB64.asJson,
        "dekNonceB64" -> req.dekNonceB64.asJson
      )
      .noSpaces

  def decodeSyncItem(j: Json): Option[CloudSyncItem] =
    val c = j.hcursor
    for
      family <- c.downField("family").as[String].toOption.filter(_.nonEmpty)
      itemKey <- c.downField("itemKey").as[String].toOption.filter(_.nonEmpty)
    yield CloudSyncItem(
      family = family,
      itemKey = itemKey,
      ciphertextB64 = c.downField("ciphertextB64").as[String].toOption.getOrElse(""),
      nonceB64 = c.downField("nonceB64").as[String].toOption.getOrElse(""),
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
        "ciphertextB64" -> i.ciphertextB64.asJson,
        "nonceB64" -> i.nonceB64.asJson,
        "deleted" -> i.deleted.asJson,
        "updatedAt" -> i.updatedAt.asJson,
        "deviceId" -> i.deviceId.asJson,
        "idem" -> i.idem.asJson
      )
    }
    Json.obj("items" -> Json.arr(arr*)).noSpaces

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
