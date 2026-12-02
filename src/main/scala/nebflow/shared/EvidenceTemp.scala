package nebflow.shared

import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax.*

import java.nio.file.{Files, LinkOption, Path, StandardCopyOption, StandardOpenOption}
import java.security.MessageDigest
import java.time.format.DateTimeFormatter
import java.time.{Instant, LocalDate, ZoneOffset}
import java.util.{HexFormat, UUID}

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/** Short-lived evidence isolated from the repository; never treats system temp as durable storage. */
object EvidenceTemp:
  private val Namespace = "stand-evidence"
  private val TtlMillis = 7L * 24 * 60 * 60 * 1000
  private val DateFormat = DateTimeFormatter.BASIC_ISO_DATE
  private val SafeSegment = "[A-Za-z0-9][A-Za-z0-9._-]{0,79}".r

  private def validSegment(value: String): Boolean = value != "." && value != ".." && SafeSegment.matches(value)
  private def tempRoot: Path = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath.normalize()
  private val owner = UUID.randomUUID().toString
  private val ownedRoots = scala.collection.mutable.Map.empty[Path, (Path, AnyRef)]

  /**
   * 进程内根的身份：POSIX 用 fileKey（dev/ino，防符号链接换体）；Windows NTFS 的 fileKey()
   * 返回 null，退化用 real-path 字符串（同一 JVM 内该目录身份已由 toRealPath 固定）。修复
   * 基点缺陷：Windows 上 createBatch 因 fileKey 恒 null 而全线不可用（EvidenceTempSpec 7/8 红）。
   */
  private def identityOf(path: Path, attrs: java.nio.file.attribute.BasicFileAttributes): AnyRef =
    val key = attrs.fileKey()
    if key != null then key else path.toString

  private def ownedRoot(create: Boolean): Option[Path] = synchronized {
    val tmp = tempRoot
    def createRoot(): Option[Path] =
      Files.createDirectories(tmp)
      val root = Files.createTempDirectory(tmp, s"$Namespace-process-").toRealPath()
      val key = identityOf(
        root,
        Files.readAttributes(root, classOf[java.nio.file.attribute.BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
      )
      ownedRoots.put(tmp, (root, key))
      Some(root)
    ownedRoots.get(tmp) match
      case Some((root, key)) =>
        val attrs = scala.util
          .Try(
            Files.readAttributes(root, classOf[java.nio.file.attribute.BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
          )
          .toOption
        // 修复基点缺陷：失效命中（根被外部清走/身份不符）原实现直接产出 None，
        // 此后的 createBatch 恒「evidence root unavailable」——改为清缓存后重建。
        attrs.collect { case a if a.isDirectory && identityOf(root, a) == key => root } match
          case Some(valid)    => Some(valid)
          case None if create => ownedRoots.remove(tmp); createRoot()
          case None           => None
      case None if create => createRoot()
      case None           => None
    end match
  }

  private def namespacePath: Path =
    ownedRoot(false).getOrElse(throw new IllegalArgumentException("no owned evidence root"))

  /** Create a unique batch under the process platform temp directory. */
  def createBatch(project: String, task: String): Path =
    require(validSegment(project), "invalid evidence project segment")
    require(validSegment(task), "invalid evidence task segment")
    Files.createDirectories(tempRoot)
    val namespace = ownedRoot(true).getOrElse(throw new IllegalStateException("evidence root unavailable"))
    val namespaceReal = namespace.toRealPath()
    val projectRoot = namespaceReal.resolve(project)
    Files.createDirectories(projectRoot)
    require(Files.isDirectory(projectRoot, LinkOption.NOFOLLOW_LINKS), "evidence project must not be a symlink")
    val projectReal = projectRoot.toRealPath()
    require(projectReal.getParent == namespaceReal, "evidence project escaped namespace")
    val batch = s"$task-${UUID.randomUUID()}"
    val day = projectReal.resolve(batch).resolve(LocalDate.now(ZoneOffset.UTC).format(DateFormat))
    Files.createDirectories(day)
    val dayReal = day.toRealPath()
    require(dayReal.startsWith(projectReal) && dayReal != projectReal, "evidence batch escaped namespace")
    val manifest = Json.obj(
      "createdAt" -> Instant.now().toString.asJson,
      "project" -> project.asJson,
      "batch" -> batch.asJson,
      "owner" -> owner.asJson
    )
    Files.writeString(
      dayReal.resolve("manifest.json"),
      manifest.noSpaces + "\n",
      StandardOpenOption.CREATE_NEW,
      StandardOpenOption.WRITE
    )
    Files.writeString(dayReal.resolve(".active"), "active\n", StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
    dayReal

  end createBatch

  /** Mark a completed batch inactive. A missing/invalid manifest is never eligible for sweep. */
  def finishBatch(batchDir: Path): Unit =
    val real = checkedBatch(batchDir)
    Files.deleteIfExists(real.resolve(".active"))

  /** Explicit, caller-authorized promotion; a sibling JSON records provenance and integrity. */
  def promote(batchDir: Path, relativeName: String, destination: Path, retentionReason: String): Path =
    require(retentionReason.trim.nonEmpty, "retention reason is required")
    val source = checkedFile(batchDir, relativeName)
    val batch = checkedBatch(batchDir)
    val target = destination.toAbsolutePath.normalize()
    require(!target.startsWith(namespacePath), "promotion destination must be durable and outside temp evidence")
    Option(target.getParent).foreach(p => Files.createDirectories(p))
    Files.copy(source, target, StandardCopyOption.COPY_ATTRIBUTES)
    val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(target)))
    val metadata = Json.obj(
      "sourceBatch" -> batch.getParent.getFileName.toString.asJson,
      "sourceProject" -> batch.getParent.getParent.getFileName.toString.asJson,
      "sourceFile" -> source.getFileName.toString.asJson,
      "sha256" -> digest.asJson,
      "promotedAt" -> Instant.now().toString.asJson,
      "retentionReason" -> retentionReason.trim.asJson
    )
    Files.writeString(
      Path.of(target.toString + ".meta.json"),
      metadata.noSpaces + "\n",
      StandardOpenOption.CREATE_NEW,
      StandardOpenOption.WRITE
    )
    target

  end promote

  private def checkedBatch(batchDir: Path): Path =
    val base = batchDir.toAbsolutePath.normalize().toRealPath()
    val root = namespacePath.toRealPath()
    require(base.startsWith(root) && base != root, "batch outside evidence namespace")
    val manifest = base.resolve("manifest.json")
    require(Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS), "batch manifest missing")
    val cursor = parse(Files.readString(manifest)).toOption.map(_.hcursor)
    require(
      base.getNameCount == root.getNameCount + 3 && cursor.exists(c =>
        c.get[String]("project").toOption.contains(base.getParent.getParent.getFileName.toString) &&
          c.get[String]("batch").toOption.contains(base.getParent.getFileName.toString) &&
          c.get[String]("owner").toOption.contains(owner)
      ),
      "batch ownership mismatch"
    )
    base

  end checkedBatch

  private def checkedFile(batchDir: Path, relativeName: String): Path =
    val rel = Path.of(relativeName)
    require(!rel.isAbsolute && !rel.iterator().asScala.exists(_.toString == ".."), "invalid evidence relative path")
    val base = checkedBatch(batchDir)
    val target = base.resolve(rel).normalize()
    require(target.startsWith(base) && target != base, "evidence path escaped batch")
    val real = target.toRealPath()
    require(
      real.startsWith(base) && Files.isRegularFile(real, LinkOption.NOFOLLOW_LINKS),
      "evidence target is not a contained regular file"
    )
    real

  /** Best-effort, fail-closed cleanup of old, inactive batches with valid manifests. */
  def sweep(nowMillis: Long = System.currentTimeMillis()): Int =
    val namespace = ownedRoot(false)
    if namespace.isEmpty then 0
    else
      val root = namespace.get
      val stream = Files.list(root)
      try
        stream
          .iterator()
          .asScala
          .filter(p => Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))
          .map { project =>
            try
              val projectReal = project.toRealPath()
              if projectReal.getParent != root then 0
              else
                val batches = Files.list(projectReal)
                try
                  batches
                    .iterator()
                    .asScala
                    .map { batch =>
                      try
                        if !Files.isDirectory(batch, LinkOption.NOFOLLOW_LINKS) then 0
                        else
                          val batchReal = batch.toRealPath()
                          if batchReal.getParent != projectReal then 0
                          else
                            val dates = Files.list(batchReal)
                            try
                              dates
                                .iterator()
                                .asScala
                                .map { date =>
                                  try
                                    if !Files.isDirectory(date, LinkOption.NOFOLLOW_LINKS) || Files.exists(
                                        date.resolve(".active"),
                                        LinkOption.NOFOLLOW_LINKS
                                      )
                                    then 0
                                    else
                                      val dateReal = date.toRealPath()
                                      val manifest = dateReal.resolve("manifest.json")
                                      if dateReal.getParent != batchReal || !Files.isRegularFile(
                                          manifest,
                                          LinkOption.NOFOLLOW_LINKS
                                        )
                                      then 0
                                      else
                                        val json = parse(Files.readString(manifest)).toOption.map(_.hcursor)
                                        val belongs = json.exists(c =>
                                          c.get[String]("project")
                                            .toOption
                                            .contains(projectReal.getFileName.toString) &&
                                            c.get[String]("batch").toOption.contains(batchReal.getFileName.toString) &&
                                            c.get[String]("owner").toOption.contains(owner)
                                        )
                                        val created = json
                                          .flatMap(_.get[String]("createdAt").toOption)
                                          .flatMap(s => scala.util.Try(Instant.parse(s).toEpochMilli).toOption)
                                        created
                                          .filter(t => belongs && t <= nowMillis - TtlMillis && t <= nowMillis)
                                          .map { _ =>
                                            deleteTree(dateReal); 1
                                          }
                                          .getOrElse(0)
                                      end if
                                  catch case NonFatal(_) => 0
                                }
                                .sum
                            finally dates.close()
                            end try
                          end if
                      catch case NonFatal(_) => 0
                    }
                    .sum
                finally batches.close()
                end try
              end if
            catch case NonFatal(_) => 0
          }
          .sum
      finally stream.close()

      end try

    end if

  end sweep

  private def deleteTree(root: Path): Unit =
    val walk = Files.walk(root)
    try walk.iterator().asScala.toList.sortBy(_.getNameCount).reverse.foreach(Files.deleteIfExists(_))
    finally walk.close()
end EvidenceTemp
