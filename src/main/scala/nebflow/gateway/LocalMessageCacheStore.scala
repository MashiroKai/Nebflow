package nebflow.gateway

import cats.effect.IO
import io.circe.Json
import io.circe.parser.decode
import io.circe.syntax.*
import nebflow.shared.{NebflowLogger, PathUtil}

import java.nio.file.{Files, StandardCopyOption}
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

import scala.collection.mutable
import scala.util.Try

/**
 * B 引擎侧分消息域持久缓存（P2：Bot 会话历史 / 好友消息 / Dropbox）。
 *
 * 目录：`<dataRoot>/cache/cross-device/v1/messages/`
 * 分区键：`(authorityId, accountSub, domain, scopeId, pageKey)`
 * 与私有文件缓存共享跨设备治理（按账号清除、登出禁读、0600 权限、LRU 淘汰）。
 */
final class LocalMessageCacheStore(
  rootDir: => os.Path = LocalMessageCacheStore.defaultRootDir,
  budgetBytes: => Long = 64L * 1024 * 1024
):
  import LocalMessageCacheStore.*

  private val logger = NebflowLogger.forName("nebflow.gateway.local-msg-cache")
  private val lock = new Object
  private val index = mutable.LinkedHashMap[String, MsgPageMeta]()
  private var totalBytes: Long = 0L
  private var loadedRoot: os.Path = null

  private val cHits = AtomicLong(0)
  private val cHitBytes = AtomicLong(0)
  private val cMisses = AtomicLong(0)
  private val cPuts = AtomicLong(0)

  private def pagesDir(root: os.Path): os.Path = root / "pages"
  private def indexFile(root: os.Path): os.Path = root / "index.json"

  def statsSnapshot: MsgStats = lock.synchronized {
    ensureLoadedLocked()
    MsgStats(cHits.get(), cHitBytes.get(), cMisses.get(), cPuts.get(), index.size, totalBytes)
  }

  private def ensureLoadedLocked(): os.Path =
    val root = rootDir
    if loadedRoot == null || loadedRoot != root then
      loadedRoot = root
      index.clear()
      totalBytes = 0L
      Try {
        os.makeDir.all(pagesDir(root))
        val idx = indexFile(root)
        if os.exists(idx) then
          setPerms0600(idx)
          decode[Json](os.read(idx)) match
            case Right(js) =>
              js.hcursor.downField("entries").as[Vector[Json]].getOrElse(Vector.empty).foreach { e =>
                parseMeta(e).foreach { m =>
                  val f = pagesDir(root) / m.file
                  if os.exists(f) && os.size(f) == m.bytes then
                    index(m.canonicalKey) = m
                    totalBytes += m.bytes
                }
              }
            case Left(err) =>
              logger.warn(s"[local-msg-cache] index corrupt, rebuilding: ${err.getMessage}")
        val known = index.values.map(_.file).toSet
        os.list(pagesDir(root)).foreach { f =>
          if !known.contains(f.last) then Try(os.remove(f))
        }
      }.failed.foreach(err => logger.warn(s"[local-msg-cache] init degraded: ${err.getMessage}"))
    end if
    root

  private def saveIndexLocked(root: os.Path): Unit =
    Try {
      val json = Json.obj("v" -> 1.asJson, "entries" -> index.values.toVector.map(metaToJson).asJson)
      val tmp = indexFile(root) / os.up / s"index.json.tmp-${System.nanoTime()}"
      os.write.over(tmp, json.noSpaces.getBytes("UTF-8"))
      Files.move(tmp.toNIO, indexFile(root).toNIO, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
      setPerms0600(indexFile(root))
    }.failed.foreach(err => logger.warn(s"[local-msg-cache] index save failed: ${err.getMessage}"))

  private def evictIfNeededLocked(root: os.Path, incoming: Long): Unit =
    val cap = math.max(1L, budgetBytes)
    while index.nonEmpty && (totalBytes + incoming > cap) do
      val (k, m) = index.head
      index.remove(k)
      totalBytes = math.max(0L, totalBytes - m.bytes)
      Try(os.remove(pagesDir(root) / m.file))

  def getPage(key: MsgKey): IO[Option[Json]] = IO.blocking {
    lock.synchronized {
      val root = ensureLoadedLocked()
      val ck = key.canonical
      index.get(ck) match
        case None =>
          cMisses.incrementAndGet()
          None
        case Some(m) =>
          val f = pagesDir(root) / m.file
          if os.exists(f) then
            decode[Json](os.read(f)).toOption match
              case Some(js) =>
                index.remove(ck)
                index(ck) = m.copy(lastAccessedAt = System.currentTimeMillis())
                saveIndexLocked(root)
                cHits.incrementAndGet()
                cHitBytes.addAndGet(m.bytes)
                Some(js)
              case None =>
                index.remove(ck)
                totalBytes = math.max(0L, totalBytes - m.bytes)
                Try(os.remove(f))
                saveIndexLocked(root)
                cMisses.incrementAndGet()
                None
          else
            index.remove(ck)
            totalBytes = math.max(0L, totalBytes - m.bytes)
            saveIndexLocked(root)
            cMisses.incrementAndGet()
            None
    }
  }

  def putPage(key: MsgKey, versionTag: String, watermark: Long, payload: Json): IO[Unit] = IO.blocking {
    val envelope = Json.obj(
      "authorityId" -> key.authorityId.asJson,
      "accountSub" -> key.accountSub.asJson,
      "domain" -> key.domain.asJson,
      "scopeId" -> key.scopeId.asJson,
      "pageKey" -> key.pageKey.asJson,
      "versionTag" -> versionTag.asJson,
      "watermark" -> watermark.asJson,
      "payload" -> payload
    )
    val bytes = envelope.noSpaces.getBytes("UTF-8")
    if bytes.length <= budgetBytes then
      lock.synchronized {
        val root = ensureLoadedLocked()
        val ck = key.canonical
        val fileName = pageFileName(ck)
        val tmp = pagesDir(root) / s"$fileName.tmp-${System.nanoTime()}"
        val dest = pagesDir(root) / fileName
        evictIfNeededLocked(root, bytes.length.toLong)
        os.write.over(tmp, bytes)
        Files.move(tmp.toNIO, dest.toNIO, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        setPerms0600(dest)
        val now = System.currentTimeMillis()
        val meta = MsgPageMeta(key, ck, fileName, bytes.length.toLong, versionTag, watermark, now)
        index.remove(ck).foreach(old => totalBytes = math.max(0L, totalBytes - old.bytes))
        index(ck) = meta
        totalBytes += bytes.length.toLong
        saveIndexLocked(root)
        cPuts.incrementAndGet()
      }
  }

  def purgeScope(authorityId: String, accountSub: String, domain: String, scopeId: String): IO[Int] = IO.blocking {
    lock.synchronized {
      val root = ensureLoadedLocked()
      val targets = index
        .filter { case (_, m) =>
          m.key.authorityId == authorityId && m.key.accountSub == accountSub &&
          m.key.domain == domain && m.key.scopeId == scopeId
        }
        .keys
        .toList
      targets.foreach { ck =>
        index.remove(ck).foreach { m =>
          totalBytes = math.max(0L, totalBytes - m.bytes)
          Try(os.remove(pagesDir(root) / m.file))
        }
      }
      if targets.nonEmpty then saveIndexLocked(root)
      targets.size
    }
  }

  def purgeAccount(accountSub: String): IO[Int] = IO.blocking {
    lock.synchronized {
      val root = ensureLoadedLocked()
      val targets = index.filter { case (_, m) => m.key.accountSub == accountSub }.keys.toList
      targets.foreach { ck =>
        index.remove(ck).foreach { m =>
          totalBytes = math.max(0L, totalBytes - m.bytes)
          Try(os.remove(pagesDir(root) / m.file))
        }
      }
      if targets.nonEmpty then saveIndexLocked(root)
      targets.size
    }
  }

  def purgeAll(): IO[Int] = IO.blocking {
    lock.synchronized {
      val root = ensureLoadedLocked()
      val count = index.size
      index.values.foreach(m => Try(os.remove(pagesDir(root) / m.file)))
      index.clear()
      totalBytes = 0L
      saveIndexLocked(root)
      count
    }
  }

end LocalMessageCacheStore

object LocalMessageCacheStore:

  final case class MsgKey(
    authorityId: String,
    accountSub: String,
    domain: String,
    scopeId: String,
    pageKey: String
  ):
    def canonical: String = s"$authorityId\u0000$accountSub\u0000$domain\u0000$scopeId\u0000$pageKey"

  final case class MsgPageMeta(
    key: MsgKey,
    canonicalKey: String,
    file: String,
    bytes: Long,
    versionTag: String,
    watermark: Long,
    lastAccessedAt: Long
  )

  final case class MsgStats(
    hits: Long,
    hitBytes: Long,
    misses: Long,
    puts: Long,
    entryCount: Int,
    totalBytes: Long
  )

  def defaultRootDir: os.Path = PathUtil.dataRoot / "cache" / "cross-device" / "v1" / "messages"

  private def pageFileName(canonicalKey: String): String =
    val md = MessageDigest.getInstance("SHA-256")
    md.digest(canonicalKey.getBytes("UTF-8")).map(b => f"${b & 0xff}%02x").mkString.take(32) + ".json"

  private def isWindows: Boolean = System.getProperty("os.name", "").toLowerCase.contains("win")

  private def setPerms0600(p: os.Path): Unit =
    if !isWindows then Try(os.perms.set(p, "rw-------"))

  private def parseMeta(e: Json): Option[MsgPageMeta] =
    val c = e.hcursor
    for
      auth <- c.downField("authorityId").as[String].toOption
      acct <- c.downField("accountSub").as[String].toOption
      dom <- c.downField("domain").as[String].toOption
      scp <- c.downField("scopeId").as[String].toOption
      pk <- c.downField("pageKey").as[String].toOption
      f <- c.downField("file").as[String].toOption
      by <- c.downField("bytes").as[Long].toOption
      vt <- Right(c.downField("versionTag").as[String].toOption.getOrElse("")).toOption
      wm <- Right(c.downField("watermark").as[Long].toOption.getOrElse(0L)).toOption
      la <- c.downField("lastAccessedAt").as[Long].toOption
      k = MsgKey(auth, acct, dom, scp, pk)
    yield MsgPageMeta(k, k.canonical, f, by, vt, wm, la)

  private def metaToJson(m: MsgPageMeta): Json = Json.obj(
    "authorityId" -> m.key.authorityId.asJson,
    "accountSub" -> m.key.accountSub.asJson,
    "domain" -> m.key.domain.asJson,
    "scopeId" -> m.key.scopeId.asJson,
    "pageKey" -> m.key.pageKey.asJson,
    "file" -> m.file.asJson,
    "bytes" -> m.bytes.asJson,
    "versionTag" -> m.versionTag.asJson,
    "watermark" -> m.watermark.asJson,
    "lastAccessedAt" -> m.lastAccessedAt.asJson
  )

  lazy val memoized: LocalMessageCacheStore = new LocalMessageCacheStore()
end LocalMessageCacheStore
