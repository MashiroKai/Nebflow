package nebflow.neblink.attachment

import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import nebflow.shared.NebflowLogger
import nebflow.shared.PathUtil

import java.nio.file.{Files, StandardCopyOption}
import scala.util.Try

/**
 * 统一传输幂等续传（设计件 `unified-transfer-idempotency` §3.3 #1）—— 桌面腿
 * **逻辑上传操作键**的持久化账本。
 *
 * ## 为什么本件存在（键 ≠ 内容哈希，键 = 逻辑操作）
 *
 * E1 幂等键的作用域 = **已认证上传者 + 同一次逻辑上传操作**（设计 §1
 * `^term-idempotency-key`）。键是本端为**一次**逻辑上传生成的 UUIDv4 —— 内容哈希
 * 只是**绑定属性**（定位"是哪一次操作"），**永不冒充**操作 id：同一内容的两次
 * 独立发送在账本里是两条记录、两把键、两个服务端会话（验收 R5 钉住）。
 *
 * ## 跨进程恢复
 *
 * 账本落盘（`dataRoot/attach-uploads/upload-op-keys.json`，原子 tmp+rename，同
 * `PendingAskLedger` 先例）：进程重启后新实例从盘上读回
 * `key ↔ (conversation, name, size, sha256)` 绑定 —— 同一逻辑操作的续传重试以
 * **同键**找回服务端会话（权威偏移 / 已 staged 摘要回显都经它回来）。
 * 实例间不共享任何内存态；跨进程唯一通道 = 这个文件。
 *
 * ## 有界与诚实
 *
 *   * 记录三态：`pending`（在传/未定）→ `completed`（成功，键退役）/
 *     `abandoned`（永久失败——如 409 幂等冲突，键**必须**退役，否则同键重试
 *     永远 409）。终态条目只保留 TTL 窗口（防"已完成操作被第二次发送复用"）。
 *   * 条目上限 [[UploadOpKeyStore.MaxEntries]]，TTL [[UploadOpKeyStore.EntryTtlMillis]]
 *     与服务端 7 天会话 TTL 对齐：过期 pending 丢弃 ⇒ 下次同绑定取**新键**（旧会话
 *     已被服务端清扫，键已消亡）。
 *   * 服务端能力明示（§3.3 #2）也在此按 origin 登记（[[ServerCapability]]）：
 *     进程重启后"该服务端支持幂等建会话"的证据仍在，E1 回执丢失后的同键重试才
 *     有据可依。有效期 [[UploadOpKeyStore.CapabilityTtlMillis]] 封顶证据陈旧
 *     （服务端降级窗口 ≤ 24 h）。
 *   * 盘面读写失败 ⇒ WARN + 内存内继续：账本不可写只降级"跨进程恢复"，**绝不**
 *     让上传因账本失败而失败（诚实降级，不伪装）。
 *
 * 线程模型：单实例（`FriendService` 的 lazy val），全部文件读写走实例锁
 * `synchronized`（同 `PendingAskLedger` 文件面）；频率 = 一次上传几条，无热路径。
 */
final case class UploadOpRecord(
  key: String,
  conversationId: String,
  name: String,
  size: Long,
  sha256: String,
  attachmentId: Option[String],
  state: String, // "pending" | "completed" | "abandoned"
  updatedAt: Long
)

/** 按 origin（服务端 URL）登记的 E1 幂等能力证据。 */
final case class ServerCapability(origin: String, e1IdempotencyAt: Long):
  def fresh(now: Long, ttl: Long): Boolean = now - e1IdempotencyAt <= ttl

class UploadOpKeyStore(private val path: os.Path):

  private val logger = NebflowLogger.forName("nebflow.neblink.attachment.UploadOpKeyStore")

  /**
   * 解析一个逻辑上传操作的操作键：账本里有**活着的 pending** 条目且绑定五元组
   * 全等（conversation/name/size/sha256）⇒ 复用其键（同一逻辑操作）；否则生成
   * 新 UUIDv4 并登记。同内容不同绑定（如改名）= 不同操作 = 不同键。
   */
  def resolveOpKey(conversationId: String, name: String, size: Long, sha256: String): IO[String] =
    IO.blocking {
      synchronized {
        val now = System.currentTimeMillis()
        val records = purge(readRecords(), now)
        records.find(r =>
          r.state == UploadOpKeyStore.StatePending &&
            r.conversationId == conversationId && r.name == name &&
            r.size == size && r.sha256 == sha256
        ) match
          case Some(hit) =>
            val touched = hit.copy(updatedAt = now)
            writeRecords(records.map(r => if r.key == hit.key then touched else r), now)
            logger.info(s"upload op key reused for '$name' (same logical operation): ${hit.key.take(8)}…")
            hit.key
          case None =>
            val fresh = UploadOpRecord(
              key = java.util.UUID.randomUUID().toString,
              conversationId = conversationId,
              name = name,
              size = size,
              sha256 = sha256,
              attachmentId = None,
              state = UploadOpKeyStore.StatePending,
              updatedAt = now
            )
            writeRecords(fresh +: records, now)
            logger.info(s"upload op key minted for '$name': ${fresh.key.take(8)}…")
            fresh.key
      }
    }.handleErrorWith { e =>
      logger.warn(s"upload op key resolve fell back to a volatile key: ${e.getMessage}")
      IO.pure(java.util.UUID.randomUUID().toString)
    }

  /** 成功收口：键退役（completed），TTL 窗口后这条绑定再次发送 = 新操作。 */
  def markCompleted(key: String): IO[Unit] = retire(key, UploadOpKeyStore.StateCompleted)

  /** 永久失败收口（409 冲突等）：键退役（abandoned），重试必须取新键。 */
  def markAbandoned(key: String): IO[Unit] = retire(key, UploadOpKeyStore.StateAbandoned)

  /** 该 origin 的 E1 幂等能力证据是否仍新鲜（§3.3 #2 的重试门）。 */
  def capabilityKnown(origin: String): IO[Boolean] =
    IO.blocking {
      synchronized {
        readServers()
          .get(origin)
          .exists(_.fresh(System.currentTimeMillis(), UploadOpKeyStore.CapabilityTtlMillis))
      }
    }.handleError(_ => false)

  /** 登记一次"亲眼所见"的能力明示（任一 E1 响应携带能力头即记）。 */
  def noteCapability(origin: String): IO[Unit] =
    IO.blocking {
      synchronized {
        val now = System.currentTimeMillis()
        val servers = readServers() + (origin -> ServerCapability(origin, now))
        writeDoc(readRecords(), servers, now)
      }
    }.handleErrorWith(e =>
      IO(logger.warn(s"capability note failed (degraded to in-process only): ${e.getMessage}")).void
    )

  // ── 文件面（原子 tmp+rename，PendingAskLedger 先例）────────────────────

  private def retire(key: String, state: String): IO[Unit] =
    IO.blocking {
      synchronized {
        val now = System.currentTimeMillis()
        val records = readRecords()
        writeRecords(
          records.map(r => if r.key == key then r.copy(state = state, updatedAt = now) else r),
          now
        )
      }
    }.handleErrorWith(e => IO(logger.warn(s"op key retire failed (stays pending): ${e.getMessage}")))
      .void

  /** TTL 清扫 + 条目上限：过期条目丢弃；超限时先丢最老的终态、再丢最老的 pending。 */
  private def purge(records: List[UploadOpRecord], now: Long): List[UploadOpRecord] =
    val fresh = records.filter(r => now - r.updatedAt <= UploadOpKeyStore.EntryTtlMillis)
    if fresh.size <= UploadOpKeyStore.MaxEntries then fresh
    else
      val (terminal, pending) = fresh.partition(r => r.state != UploadOpKeyStore.StatePending)
      val dropCount = fresh.size - UploadOpKeyStore.MaxEntries
      val (dropT, keepT) = terminal.splitAt(dropCount)
      val stillOver = dropT.lengthCompare(dropCount) < 0 // terminal 不够丢
      if stillOver then
        val remaining = dropCount - dropT.length
        val (dropP, keepP) = pending.sortBy(_.updatedAt).splitAt(remaining)
        keepT ++ (pending diff dropP).sortBy(_.updatedAt)
      else keepT ++ pending

  private def readRecords(): List[UploadOpRecord] =
    Try(os.read(path)).toOption
      .flatMap(raw => io.circe.parser.parse(raw).toOption)
      .map(_.hcursor)
      .map { c =>
        c.downField("ops").values.fold(List.empty[io.circe.Json])(_.toList).flatMap { j =>
          val h = j.hcursor
          for
            key <- h.get[String]("key").toOption
            conv <- h.get[String]("conversationId").toOption
            name <- h.get[String]("name").toOption
            size <- h.get[Long]("size").toOption
            sha <- h.get[String]("sha256").toOption
            state <- h.get[String]("state").toOption
            at <- h.get[Long]("updatedAt").toOption
          yield UploadOpRecord(key, conv, name, size, sha, h.get[String]("attachmentId").toOption, state, at)
        }
      }
      .getOrElse(Nil)

  private def readServers(): Map[String, ServerCapability] =
    Try(os.read(path)).toOption
      .flatMap(raw => io.circe.parser.parse(raw).toOption)
      .map(_.hcursor)
      .map { c =>
        c.downField("servers")
          .focus
          .flatMap(_.asObject)
          .map { obj =>
            obj.toIterable.flatMap { case (origin, j) =>
              j.hcursor.get[Long]("e1IdempotencyAt").toOption.map(at => origin -> ServerCapability(origin, at))
            }.toMap
          }
          .getOrElse(Map.empty)
      }
      .getOrElse(Map.empty)

  private def writeRecords(records: List[UploadOpRecord], now: Long): Unit =
    writeDoc(records, readServers(), now)

  private def writeDoc(records: List[UploadOpRecord], servers: Map[String, ServerCapability], now: Long): Unit =
    val payload = Json.obj(
      "version" -> Json.fromInt(1),
      "updatedAt" -> Json.fromLong(now),
      "ops" -> records.map { r =>
        Json.obj(
          "key" -> r.key.asJson,
          "conversationId" -> r.conversationId.asJson,
          "name" -> r.name.asJson,
          "size" -> r.size.asJson,
          "sha256" -> r.sha256.asJson,
          "attachmentId" -> r.attachmentId.asJson,
          "state" -> r.state.asJson,
          "updatedAt" -> r.updatedAt.asJson
        )
      }.asJson,
      "servers" -> Json.fromFields(servers.values.map { s =>
        s.origin -> Json.obj("e1IdempotencyAt" -> s.e1IdempotencyAt.asJson)
      }.toList)
    )
    val tmp = path / os.up / s".${path.last}.tmp-${java.util.UUID.randomUUID().toString.take(8)}"
    try
      os.write.over(tmp, payload.spaces2 + "\n", createFolders = true)
      Files.move(tmp.toNIO, path.toNIO, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    finally
      try Files.deleteIfExists(tmp.toNIO)
      catch case _: Throwable => ()

end UploadOpKeyStore

object UploadOpKeyStore:

  /** 记录状态词表（封闭集）。 */
  val StatePending: String = "pending"
  val StateCompleted: String = "completed"
  val StateAbandoned: String = "abandoned"

  /**
   * 条目 TTL：与服务端 7 天会话清扫（`ATTACHMENT_TTL_SECS_DEFAULT` = 604_800 s）
   * 对齐——过期 pending 丢弃，同绑定下次取新键（旧键已在服务端消亡）。
   */
  val EntryTtlMillis: Long = 7L * 24 * 3600 * 1000

  /** 能力证据有效期：服务端降级窗口的上界（设计未定值，取一天的工程保守值）。 */
  val CapabilityTtlMillis: Long = 24L * 3600 * 1000

  /** 条目上限（条）：一次上传一条，256 条远超个人量级；盘面文件随之有界。 */
  val MaxEntries: Int = 256

  /**
   * 触发键退役（abandoned）的失败词表（`AttachUpload.errorCode` 产物）：
   * 这些失败**重试无意义且可能有毒**（409 同键冲突重试永远 409；摘要不符/越界
   * 偏移/关系与参数永久拒绝）——键必须退役，重试取新键。瞬态（rate_limited /
   * upstream_error / upload_failed）与取消不在表内 ⇒ 记录保持 pending，同键续传。
   */
  val abandonCodeWords: Set[String] = Set(
    "idempotency_key_mismatch",
    "whole_digest_mismatch",
    "invalid_attachment",
    "forbidden",
    "attachment_unsupported",
    "attach_too_large"
  )

  /** 默认落点 = `dataRoot/attach-uploads/upload-op-keys.json`（与网页腿暂存同目录）。 */
  def atDefault: UploadOpKeyStore =
    new UploadOpKeyStore(PathUtil.dataRoot / "attach-uploads" / "upload-op-keys.json")

end UploadOpKeyStore
