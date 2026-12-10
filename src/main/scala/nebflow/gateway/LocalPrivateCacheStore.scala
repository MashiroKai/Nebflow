package nebflow.gateway

import cats.effect.{Deferred, IO, Ref}
import io.circe.Json
import io.circe.parser.decode
import io.circe.syntax.*
import nebflow.shared.{CrossDeviceCacheConfig, NebflowLogger, PathUtil}

import java.io.BufferedOutputStream
import java.nio.file.{Files, Path, StandardCopyOption}
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

import scala.collection.mutable
import scala.util.Try

/**
 * B 引擎侧跨设备私有对象持久存储（P1 · 设备级持久缓存）。
 *
 * 目录结构：`<dataRoot>/cache/cross-device/v1/`
 *   - `index.json`（0600，tmp + atomic move）
 *   - `blobs/<keyHash>.bin`（0600，keyHash = sha256(规范键) 前 32 hex，不含路径明文）
 *   - `tmp/`（流式写入临时文件；启动/加载时自动清理孤儿 `.tmp`）
 *
 * 规范键（5 元组）：`(authorityId, accountSub, resourceId, representation, sha256)`
 * 绝不以临时 URL 或仅内容哈希作为读键；跨账号、跨权威、跨表示完全隔离。
 */
final class LocalPrivateCacheStore(
  rootDir: => os.Path = LocalPrivateCacheStore.defaultRootDir,
  budgetBytes: => Long = CrossDeviceCacheConfig.current.diskBudgetBytes,
  maxEntryBytes: => Long = CrossDeviceCacheConfig.current.maxEntryBytes
):
  import LocalPrivateCacheStore.*

  private val logger = NebflowLogger.forName("nebflow.gateway.local-private-cache")

  private val lock = new Object
  private val index = mutable.LinkedHashMap[String, CacheMeta]() // 插入序 = LRU 序
  private var totalBytes: Long = 0L
  private var loadedRoot: os.Path = null
  private val inFlightPuts = mutable.HashMap[String, Deferred[IO, Either[String, CacheMeta]]]()

  private val cDiskHits = AtomicLong(0)
  private val cDiskHitBytes = AtomicLong(0)
  private val cDiskMisses = AtomicLong(0)
  private val cPuts = AtomicLong(0)
  private val cPutBytes = AtomicLong(0)
  private val cRejectedCorrupt = AtomicLong(0)
  private val cEvictions = AtomicLong(0)
  private val cCoalescedPuts = AtomicLong(0)

  private def blobsDir(root: os.Path): os.Path = root / "blobs"
  private def tmpDir(root: os.Path): os.Path = root / "tmp"
  private def indexFile(root: os.Path): os.Path = root / "index.json"

  def statsSnapshot: Stats = lock.synchronized {
    ensureLoadedLocked()
    Stats(
      diskHits = cDiskHits.get(),
      diskHitBytes = cDiskHitBytes.get(),
      diskMisses = cDiskMisses.get(),
      puts = cPuts.get(),
      putBytes = cPutBytes.get(),
      rejectedCorrupt = cRejectedCorrupt.get(),
      evictions = cEvictions.get(),
      coalescedPuts = cCoalescedPuts.get(),
      entryCount = index.size,
      totalBytes = totalBytes
    )
  }

  private def ensureLoadedLocked(): os.Path =
    val root = rootDir
    if loadedRoot == null || loadedRoot != root then
      loadedRoot = root
      index.clear()
      totalBytes = 0L
      Try {
        os.makeDir.all(blobsDir(root))
        os.makeDir.all(tmpDir(root))
        // 清理崩溃/中断遗留的孤儿临时文件
        os.list(tmpDir(root)).foreach(p => Try(os.remove(p)))
        val idx = indexFile(root)
        if os.exists(idx) then
          setPerms0600(idx)
          decode[Json](os.read(idx)) match
            case Right(js) =>
              js.hcursor.downField("entries").as[Vector[Json]].getOrElse(Vector.empty).foreach { e =>
                parseMeta(e).foreach { m =>
                  val blob = blobsDir(root) / m.file
                  if os.exists(blob) && os.size(blob) == m.size then
                    index(m.canonicalKey) = m
                    totalBytes += m.size
                }
              }
            case Left(err) =>
              logger.warn(s"[local-private-cache] index corrupt, rebuilding empty: ${err.getMessage}")
        // 清理账外孤儿 blob
        val knownFiles = index.values.map(_.file).toSet
        os.list(blobsDir(root)).foreach { f =>
          if !knownFiles.contains(f.last) then Try(os.remove(f))
        }
      }.failed.foreach(err => logger.warn(s"[local-private-cache] init degraded: ${err.getMessage}"))
    end if
    root
  end ensureLoadedLocked

  private def saveIndexLocked(root: os.Path): Unit =
    Try {
      val json = Json.obj("v" -> 1.asJson, "entries" -> index.values.toVector.map(metaToJson).asJson)
      val tmp = indexFile(root) / os.up / s"index.json.tmp-${System.nanoTime()}"
      os.write.over(tmp, json.noSpaces.getBytes("UTF-8"))
      Files.move(tmp.toNIO, indexFile(root).toNIO, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
      setPerms0600(indexFile(root))
    }.failed.foreach { err =>
      logger.warn(s"[local-private-cache] index save failed: ${err.getMessage}")
    }

  private def evictIfNeededLocked(root: os.Path, incomingBytes: Long): Unit =
    val cap = math.max(1L, budgetBytes)
    while index.nonEmpty && (totalBytes + incomingBytes > cap) do
      val (oldestKey, oldestMeta) = index.head
      index.remove(oldestKey)
      totalBytes = math.max(0L, totalBytes - oldestMeta.size)
      Try(os.remove(blobsDir(root) / oldestMeta.file))
      cEvictions.incrementAndGet()

  /** 批量检查命中（不读正文，只核索引与磁盘文件存在及尺寸一致）。 */
  def checkBatch(keys: List[CacheKey]): IO[Set[String]] = IO.blocking {
    lock.synchronized {
      val root = ensureLoadedLocked()
      keys.flatMap { k =>
        val ck = k.canonical
        index.get(ck) match
          case Some(m) =>
            val blob = blobsDir(root) / m.file
            if os.exists(blob) && os.size(blob) == m.size then Some(ck)
            else
              index.remove(ck)
              totalBytes = math.max(0L, totalBytes - m.size)
              Try(os.remove(blob))
              saveIndexLocked(root)
              None
          case None => None
      }.toSet
    }
  }

  /** 从 B 引擎持久层读取已授权且版本匹配的对象（命中记 diskHits + diskHitBytes）。 */
  def get(key: CacheKey): IO[Option[(CacheMeta, fs2.Stream[IO, Byte])]] = IO.blocking {
    lock.synchronized {
      val root = ensureLoadedLocked()
      val ck = key.canonical
      index.get(ck) match
        case None =>
          cDiskMisses.incrementAndGet()
          None
        case Some(m) =>
          val blob = blobsDir(root) / m.file
          if os.exists(blob) && os.size(blob) == m.size then
            // LRU touch
            index.remove(ck)
            val updated = m.copy(lastAccessedAt = System.currentTimeMillis())
            index(ck) = updated
            saveIndexLocked(root)
            cDiskHits.incrementAndGet()
            cDiskHitBytes.addAndGet(m.size)
            val stream =
              fs2.io.file.Files[IO].readAll(fs2.io.file.Path(blob.toString), 64 * 1024, fs2.io.file.Flags.Read)
            Some((updated, stream))
          else
            // 磁盘文件损坏/丢失：立即清理条目，绝不返回半件
            index.remove(ck)
            totalBytes = math.max(0L, totalBytes - m.size)
            Try(os.remove(blob))
            saveIndexLocked(root)
            cRejectedCorrupt.incrementAndGet()
            cDiskMisses.incrementAndGet()
            None
    }
  }

  /**
   * 流式写入临时文件 → 校验完整 SHA-256 与长度 → 原子发布。
   * 并发同键合并写：首个写者流式落盘，后续同键等待同一结果。
   */
  def putStream(
    key: CacheKey,
    expectedSize: Long,
    mimeType: String,
    body: fs2.Stream[IO, Byte]
  ): IO[Either[String, CacheMeta]] =
    if !key.sha256.matches("^[0-9a-f]{64}$") then IO.pure(Left("invalid-sha256"))
    else if expectedSize <= 0L || expectedSize > maxEntryBytes || expectedSize > budgetBytes then
      IO.pure(Left("size-out-of-budget"))
    else
      val ck = key.canonical
      // 如果已在盘且完整，直接命中返回
      val existingOpt = lock.synchronized {
        val root = ensureLoadedLocked()
        index.get(ck).filter { m =>
          val blob = blobsDir(root) / m.file
          os.exists(blob) && os.size(blob) == m.size
        }
      }
      existingOpt match
        case Some(m) => IO.pure(Right(m))
        case None =>
          Deferred[IO, Either[String, CacheMeta]].flatMap { myDef =>
            enum PutRole:
              case Leader
              case Follower(d: Deferred[IO, Either[String, CacheMeta]])
              case AlreadyDone(m: CacheMeta)
            val role = lock.synchronized {
              val root = ensureLoadedLocked()
              index
                .get(ck)
                .filter(m => os.exists(blobsDir(root) / m.file) && os.size(blobsDir(root) / m.file) == m.size) match
                case Some(m) => PutRole.AlreadyDone(m)
                case None =>
                  inFlightPuts.get(ck) match
                    case Some(existingDef) =>
                      cCoalescedPuts.incrementAndGet()
                      PutRole.Follower(existingDef)
                    case None =>
                      inFlightPuts(ck) = myDef
                      PutRole.Leader
            }
            role match
              case PutRole.AlreadyDone(m) => IO.pure(Right(m))
              case PutRole.Follower(d) =>
                body.compile.drain.attempt *> d.get
              case PutRole.Leader =>
                executeStreamWrite(key, ck, expectedSize, mimeType, body).attempt.flatMap {
                  case Right(res) =>
                    lock.synchronized { inFlightPuts.remove(ck) }
                    myDef.complete(res) *> IO.pure(res)
                  case Left(err) =>
                    lock.synchronized { inFlightPuts.remove(ck) }
                    val failRes = Left(Option(err.getMessage).getOrElse("stream-error"))
                    myDef.complete(failRes) *> IO.pure(failRes)
                }
          }

  private def executeStreamWrite(
    key: CacheKey,
    ck: String,
    expectedSize: Long,
    mimeType: String,
    body: fs2.Stream[IO, Byte]
  ): IO[Either[String, CacheMeta]] =
    val root = lock.synchronized { ensureLoadedLocked() }
    val fileName = blobFileName(ck)
    val tmpFile = tmpDir(root) / s"$fileName.tmp-${System.nanoTime()}"
    val finalBlob = blobsDir(root) / fileName

    IO.blocking {
      val md = MessageDigest.getInstance("SHA-256")
      val out = new BufferedOutputStream(Files.newOutputStream(tmpFile.toNIO), 64 * 1024)
      var written = 0L
      (out, md, written)
    }.bracketCase { case (out, md, _) =>
      body.chunks
        .evalMap { chunk =>
          IO.blocking {
            val arr = chunk.toArray
            writtenSizeCheck(arr.length, expectedSize, out, md, tmpFile, arr)
          }
        }
        .compile
        .fold(0L) { (acc, n) =>
          val next = acc + n
          if next > expectedSize then throw new IllegalStateException("size-exceeded")
          next
        }
        .flatMap { actualSize =>
          IO.blocking {
            out.flush()
            out.close()
            if actualSize != expectedSize then
              Try(os.remove(tmpFile))
              cRejectedCorrupt.incrementAndGet()
              Left(s"size-mismatch:expected=$expectedSize,actual=$actualSize")
            else
              val actualSha = md.digest().map(b => "%02x".format(b & 0xff)).mkString
              if actualSha != key.sha256 then
                Try(os.remove(tmpFile))
                cRejectedCorrupt.incrementAndGet()
                Left("sha256-mismatch")
              else
                lock.synchronized {
                  ensureLoadedLocked()
                  evictIfNeededLocked(root, actualSize)
                  Files.move(
                    tmpFile.toNIO,
                    finalBlob.toNIO,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                  )
                  setPerms0600(finalBlob)
                  val now = System.currentTimeMillis()
                  val meta = CacheMeta(
                    key = key,
                    canonicalKey = ck,
                    file = fileName,
                    size = actualSize,
                    mimeType = mimeType,
                    createdAt = now,
                    lastAccessedAt = now
                  )
                  index.remove(ck).foreach(old => totalBytes = math.max(0L, totalBytes - old.size))
                  index(ck) = meta
                  totalBytes += actualSize
                  saveIndexLocked(root)
                  cPuts.incrementAndGet()
                  cPutBytes.addAndGet(actualSize)
                  Right(meta)
                }
          }
        }
    } { case ((out, _, _), exitCase) =>
      IO.blocking {
        Try(out.close())
        exitCase match
          case cats.effect.kernel.Outcome.Succeeded(_) => ()
          case _ => Try(os.remove(tmpFile))
      }
    }.recover { case err =>
      Try(os.remove(tmpFile))
      cRejectedCorrupt.incrementAndGet()
      Left(Option(err.getMessage).getOrElse("write-failed"))
    }

  private def writtenSizeCheck(
    len: Int,
    expectedSize: Long,
    out: BufferedOutputStream,
    md: MessageDigest,
    tmpFile: os.Path,
    arr: Array[Byte]
  ): Int =
    if len > 0 then
      out.write(arr)
      md.update(arr)
    len

  /** 按账号清除分区（登出/撤权/手动清除后不可恢复读取）。 */
  def purgeAccount(accountSub: String): IO[Int] = IO.blocking {
    lock.synchronized {
      val root = ensureLoadedLocked()
      val targets = index.filter { case (_, m) => m.key.accountSub == accountSub }.keys.toList
      targets.foreach { ck =>
        index.remove(ck).foreach { m =>
          totalBytes = math.max(0L, totalBytes - m.size)
          Try(os.remove(blobsDir(root) / m.file))
        }
      }
      if targets.nonEmpty then saveIndexLocked(root)
      targets.size
    }
  }

  /** 清空全部跨设备缓存分区。 */
  def purgeAll(): IO[Int] = IO.blocking {
    lock.synchronized {
      val root = ensureLoadedLocked()
      val count = index.size
      index.values.foreach(m => Try(os.remove(blobsDir(root) / m.file)))
      index.clear()
      totalBytes = 0L
      saveIndexLocked(root)
      count
    }
  }

end LocalPrivateCacheStore

object LocalPrivateCacheStore:

  final case class CacheKey(
    authorityId: String,
    accountSub: String,
    resourceId: String,
    representation: String,
    sha256: String
  ):
    def canonical: String = s"$authorityId\u0000$accountSub\u0000$resourceId\u0000$representation\u0000$sha256"

  final case class CacheMeta(
    key: CacheKey,
    canonicalKey: String,
    file: String,
    size: Long,
    mimeType: String,
    createdAt: Long,
    lastAccessedAt: Long
  )

  final case class Stats(
    diskHits: Long,
    diskHitBytes: Long,
    diskMisses: Long,
    puts: Long,
    putBytes: Long,
    rejectedCorrupt: Long,
    evictions: Long,
    coalescedPuts: Long,
    entryCount: Int,
    totalBytes: Long
  )

  def defaultRootDir: os.Path = PathUtil.dataRoot / "cache" / "cross-device" / "v1"

  private def blobFileName(canonicalKey: String): String =
    val md = MessageDigest.getInstance("SHA-256")
    md.digest(canonicalKey.getBytes("UTF-8")).map(b => f"${b & 0xff}%02x").mkString.take(32) + ".bin"

  private def isWindows: Boolean = System.getProperty("os.name", "").toLowerCase.contains("win")

  private def setPerms0600(p: os.Path): Unit =
    if !isWindows then Try(os.perms.set(p, "rw-------"))

  private def parseMeta(e: Json): Option[CacheMeta] =
    val c = e.hcursor
    for
      auth <- c.downField("authorityId").as[String].toOption
      acct <- c.downField("accountSub").as[String].toOption
      res <- c.downField("resourceId").as[String].toOption
      rep <- c.downField("representation").as[String].toOption
      sha <- c.downField("sha256").as[String].toOption
      file <- c.downField("file").as[String].toOption
      size <- c.downField("size").as[Long].toOption
      mime <- Right(c.downField("mimeType").as[String].toOption.getOrElse("application/octet-stream")).toOption
      created <- c.downField("createdAt").as[Long].toOption
      last <- c.downField("lastAccessedAt").as[Long].toOption
      key = CacheKey(auth, acct, res, rep, sha)
    yield CacheMeta(key, key.canonical, file, size, mime, created, last)

  private def metaToJson(m: CacheMeta): Json = Json.obj(
    "authorityId" -> m.key.authorityId.asJson,
    "accountSub" -> m.key.accountSub.asJson,
    "resourceId" -> m.key.resourceId.asJson,
    "representation" -> m.key.representation.asJson,
    "sha256" -> m.key.sha256.asJson,
    "file" -> m.file.asJson,
    "size" -> m.size.asJson,
    "mimeType" -> m.mimeType.asJson,
    "createdAt" -> m.createdAt.asJson,
    "lastAccessedAt" -> m.lastAccessedAt.asJson
  )

  lazy val memoized: LocalPrivateCacheStore = new LocalPrivateCacheStore()
end LocalPrivateCacheStore
