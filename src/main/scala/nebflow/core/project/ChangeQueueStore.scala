package nebflow.core.project

import io.circe.*
import io.circe.parser.decode
import io.circe.syntax.*
import nebflow.core.project.ChangeQueueModels.*

import java.nio.channels.{FileChannel, FileLock, OverlappingFileLockException}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardCopyOption, StandardOpenOption}
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

import scala.util.Try

final class ChangeQueueStore(val root: Path):
  private val baseDir: Path = root.toAbsolutePath.normalize.resolve(".stand/change-queue")
  private val bindingsDir: Path = baseDir.resolve("bindings")
  private val changesDir: Path = baseDir.resolve("changes")
  private val queuesDir: Path = baseDir.resolve("queues")
  private val attemptsDir: Path = baseDir.resolve("attempts")
  private val intentsDir: Path = baseDir.resolve("intents")
  private val cleanupDir: Path = baseDir.resolve("cleanup")
  private val cacheDir: Path = baseDir.resolve("cache")
  private val locksDir: Path = baseDir.resolve("locks")
  private val receiptsFile: Path = baseDir.resolve("receipts.jsonl")

  private def safeKey(raw: String): String =
    val digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8))
    digest.take(12).map("%02x".format(_)).mkString

  private def sanitizeId(raw: String): String =
    raw.replaceAll("[^A-Za-z0-9._-]", "_")

  private def writeAtomic[A: Encoder](path: Path, value: A): Either[String, Unit] =
    try
      Files.createDirectories(path.getParent)
      val tmp = Files.createTempFile(path.getParent, ".tmp-", ".json")
      Files.writeString(tmp, value.asJson.spaces2, StandardCharsets.UTF_8)
      try Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
      catch case _: Exception => Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING)
      Right(())
    catch case e: Exception => Left(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))

  private def readJson[A: Decoder](path: Path): Option[A] =
    if !Files.isRegularFile(path) then None
    else Try(Files.readString(path, StandardCharsets.UTF_8)).toOption.flatMap(s => decode[A](s).toOption)

  private def listJson[A: Decoder](dir: Path): List[A] =
    if !Files.isDirectory(dir) then Nil
    else
      val stream = Files.list(dir)
      try
        stream.toArray
          .map(_.asInstanceOf[Path])
          .filter(p => p.getFileName.toString.endsWith(".json") && !p.getFileName.toString.startsWith(".tmp-"))
          .toList
          .flatMap(readJson[A])
      finally stream.close()

  private[project] def saveBinding(binding: TaskBinding): Either[String, Unit] =
    writeAtomic(bindingsDir.resolve(s"${sanitizeId(binding.taskId)}.json"), binding)

  def getBinding(taskId: String): Option[TaskBinding] =
    readJson[TaskBinding](bindingsDir.resolve(s"${sanitizeId(taskId)}.json"))

  def listBindings(): List[TaskBinding] =
    listJson[TaskBinding](bindingsDir)

  def findBindingByDelegate(delegateAddress: String): Option[TaskBinding] =
    val norm = delegateAddress.trim
    if norm.isEmpty then None
    else listBindings().find(b => b.delegate == norm || b.delegate == s"delegate:$norm")

  def saveChange(change: ChangeRequest): Either[String, Unit] =
    writeAtomic(changesDir.resolve(s"${sanitizeId(change.changeId)}.json"), change)

  def getChange(changeId: String): Option[ChangeRequest] =
    readJson[ChangeRequest](changesDir.resolve(s"${sanitizeId(changeId)}.json"))

  def listChanges(): List[ChangeRequest] =
    listJson[ChangeRequest](changesDir)

  def saveQueue(queue: TargetQueue): Either[String, Unit] =
    writeAtomic(queuesDir.resolve(s"${safeKey(queue.queueKey)}.json"), queue)

  def getQueue(queueKey: String): Option[TargetQueue] =
    readJson[TargetQueue](queuesDir.resolve(s"${safeKey(queueKey)}.json"))

  def saveAttempt(attempt: Attempt): Either[String, Unit] =
    writeAtomic(attemptsDir.resolve(s"${sanitizeId(attempt.attemptId)}.json"), attempt)

  def listAttempts(changeId: String): List[Attempt] =
    listJson[Attempt](attemptsDir).filter(_.changeId == changeId)

  def saveLandIntent(intent: LandIntent): Either[String, Unit] =
    writeAtomic(intentsDir.resolve(s"${sanitizeId(intent.intentId)}.json"), intent)

  def getLandIntent(intentId: String): Option[LandIntent] =
    readJson[LandIntent](intentsDir.resolve(s"${sanitizeId(intentId)}.json"))

  def listPendingLandIntents(): List[LandIntent] =
    listJson[LandIntent](intentsDir).filter { i =>
      i.status == LandIntentStatus.Pending ||
      i.status == LandIntentStatus.RefUpdated ||
      i.status == LandIntentStatus.ReceiptWritten
    }

  def appendReceipt(receipt: DeliveryReceipt): Either[String, Unit] =
    try
      Files.createDirectories(receiptsFile.getParent)
      Files.writeString(
        receiptsFile,
        receipt.asJson.noSpaces + "\n",
        StandardCharsets.UTF_8,
        StandardOpenOption.CREATE,
        StandardOpenOption.APPEND
      )
      Right(())
    catch case e: Exception => Left(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))

  def listReceipts(): List[DeliveryReceipt] =
    if !Files.isRegularFile(receiptsFile) then Nil
    else
      Try(Files.readAllLines(receiptsFile, StandardCharsets.UTF_8)).toOption.toList.flatMap { lines =>
        lines.toArray.toList.flatMap(l => decode[DeliveryReceipt](l.toString).toOption)
      }

  def saveCleanupJob(job: CleanupJob): Either[String, Unit] =
    writeAtomic(cleanupDir.resolve(s"${sanitizeId(job.jobId)}.json"), job)

  def getCleanupJob(jobId: String): Option[CleanupJob] =
    readJson[CleanupJob](cleanupDir.resolve(s"${sanitizeId(jobId)}.json"))

  def listCleanupJobs(): List[CleanupJob] =
    listJson[CleanupJob](cleanupDir)

  def saveBaselineCache(entry: BaselineCacheEntry): Either[String, Unit] =
    val key = safeKey(s"${entry.targetBaseSha}|${entry.gateVersion}|${entry.toolchainEnv}|${entry.scope}")
    writeAtomic(cacheDir.resolve(s"$key.json"), entry)

  def getBaselineCache(
    targetBaseSha: String,
    gateVersion: String,
    toolchainEnv: String,
    scope: String,
    nowEpochMs: Long
  ): Option[BaselineCacheEntry] =
    val key = safeKey(s"$targetBaseSha|$gateVersion|$toolchainEnv|$scope")
    readJson[BaselineCacheEntry](cacheDir.resolve(s"$key.json")).filter { e =>
      e.targetBaseSha == targetBaseSha &&
      e.gateVersion == gateVersion &&
      e.toolchainEnv == toolchainEnv &&
      e.scope == scope &&
      e.expiresAtEpochMs > nowEpochMs
    }

  /**
   * OS-level exclusive writer lock per (repoId, fullTargetRef).
   * Process-bound by OS FileChannel.tryLock; cannot be stolen by deleting lock files.
   */
  def withTargetWriterLock[A](queueKey: String)(fn: => Either[String, A]): Either[String, A] =
    Files.createDirectories(locksDir)
    val lockPath = locksDir.resolve(s"${safeKey(queueKey)}.lock").toAbsolutePath.normalize
    val jvmLock = ChangeQueueStore.jvmLocks.computeIfAbsent(lockPath, _ => new ReentrantLock())
    if !jvmLock.tryLock() then Left("WRITER_LOCK_HELD")
    else
      try
        val channel = FileChannel.open(
          lockPath,
          StandardOpenOption.CREATE,
          StandardOpenOption.READ,
          StandardOpenOption.WRITE
        )
        var fileLock: FileLock = null
        try
          fileLock =
            try channel.tryLock()
            catch case _: OverlappingFileLockException => null
          if fileLock == null then Left("WRITER_LOCK_HELD")
          else fn
        finally
          if fileLock != null then Try(fileLock.release())
          Try(channel.close())
      finally jvmLock.unlock()

object ChangeQueueStore:
  private val jvmLocks = new ConcurrentHashMap[Path, ReentrantLock]()
