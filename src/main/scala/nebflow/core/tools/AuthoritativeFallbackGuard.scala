package nebflow.core.tools

import cats.effect.IO
import cats.syntax.all.*
import nebflow.shared.{MemoryPaths, NebflowLogger, PathUtil, ToolCall, ToolExecResult}

import java.nio.charset.StandardCharsets
import java.nio.file.attribute.FileTime
import java.nio.file.{Files, Path, Paths}
import java.security.MessageDigest
import java.util.Locale
import scala.util.Try

/**
 * 权威文件守卫第二层（事后兜底）：
 * 凡命令正文里提到了受保护权威文件、但事前门控未弹卡放行的，
 * 执行前记录候选文件的内容摘要（SHA-256）、修改时间与字节副本；
 * 执行后比对权威文件变化并回滚。Memory.md 另校验 case 格式，非法内容恢复快照并写审计；
 * 对无法解析的 shell 路径形态不构成绝对隔离保证。
 */
object AuthoritativeFallbackGuard:

  private val MaxSnapshotBytes: Long = 10L * 1024L * 1024L

  final case class FileSnapshot(
    path: Path,
    protectedMatch: AuthoritativeFiles.ProtectedMatch,
    sha256: String,
    mtimeMs: Long,
    content: Array[Byte]
  )

  final case class RollbackEvent(
    path: String,
    protectedLabel: String,
    beforeSha256: String,
    afterSha256: Option[String],
    beforeMtimeMs: Long,
    afterMtimeMs: Option[Long],
    deleted: Boolean,
    message: String
  )

  def sha256Hex(bytes: Array[Byte]): String =
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    digest.map(b => f"${b & 0xff}%02x").mkString

  def captureBeforeExecution(
    call: ToolCall,
    config: AuthoritativeFilesConfig,
    cwdOpt: Option[String],
    projectRoot: Option[String],
    dataRootOpt: Option[os.Path] = None
  ): IO[List[FileSnapshot]] =
    if call.name != "Bash" then IO.pure(Nil)
    else
      call.input("command").flatMap(_.asString).filter(_.trim.nonEmpty) match
        case None => IO.pure(Nil)
        case Some(cmd) =>
          val mentions = AuthoritativeFiles.allCommandMentionsProtected(cmd, config)
          if mentions.isEmpty then IO.pure(Nil)
          else
            IO.blocking {
              val candidates = resolveCandidateFiles(cmd, mentions, cwdOpt, projectRoot, dataRootOpt)
              candidates.flatMap { case (path, pm) =>
                Try {
                  if Files.isRegularFile(path) && Files.size(path) <= MaxSnapshotBytes then
                    val bytes = Files.readAllBytes(path)
                    val mtime = Files.getLastModifiedTime(path).toMillis
                    Some(FileSnapshot(path, pm, sha256Hex(bytes), mtime, bytes))
                  else None
                }.toOption.flatten
              }
            }

  private def resolveCandidateFiles(
    command: String,
    mentions: List[AuthoritativeFiles.ProtectedMatch],
    cwdOpt: Option[String],
    projectRoot: Option[String],
    dataRootOpt: Option[os.Path]
  ): List[(Path, AuthoritativeFiles.ProtectedMatch)] =
    val bases = List(cwdOpt, projectRoot).flatten.map(_.trim).filter(_.nonEmpty).distinct
    val dataBases: List[String] =
      val explicit = dataRootOpt.map(_.toString).toList
      val fallback = Try(PathUtil.dataRoot.toString).toOption.toList
      val globals = Try(MemoryPaths.globalBases.map(_.toString)).getOrElse(Nil)
      (explicit ::: fallback ::: globals).distinct
    val rawTokens = command
      .replace('\\', '/')
      .split("""[\s'"`;|&()<>]+""")
      .iterator
      .map(_.trim)
      .filter(_.nonEmpty)
      .toList

    val seen = scala.collection.mutable.LinkedHashMap.empty[String, (Path, AuthoritativeFiles.ProtectedMatch)]

    def addCandidate(rawPath: String, pm: AuthoritativeFiles.ProtectedMatch): Unit =
      Try {
        val p = Paths.get(rawPath).toAbsolutePath.normalize
        val real = if Files.exists(p) then Try(p.toRealPath()).getOrElse(p) else p
        val key =
          if AuthoritativeFiles.isWindows then real.toString.toLowerCase(Locale.ROOT)
          else real.toString
        if Files.isRegularFile(real) && !seen.contains(key) then seen.put(key, (real, pm))
      }

    mentions.foreach { pm =>
      pm.kind match
        case AuthoritativeFiles.ProtectedKind.AgentsDoc =>
          bases.foreach(b => addCandidate(Paths.get(b, "AGENTS.md").toString, pm))
          rawTokens.filter(_.toLowerCase(Locale.ROOT).endsWith("agents.md")).foreach { tok =>
            val p = Paths.get(tok)
            if p.isAbsolute then addCandidate(p.toString, pm)
            else bases.foreach(b => addCandidate(Paths.get(b).resolve(tok).toString, pm))
          }
        case AuthoritativeFiles.ProtectedKind.MemoryFile | AuthoritativeFiles.ProtectedKind.MemoryIndex =>
          (dataBases ::: bases).foreach(b => addCandidate(Paths.get(b, pm.label).toString, pm))
          rawTokens.filter(_.toLowerCase(Locale.ROOT).endsWith(pm.label.toLowerCase(Locale.ROOT))).foreach { tok =>
            val p = Paths.get(tok)
            if p.isAbsolute then addCandidate(p.toString, pm)
            else (bases ::: dataBases).foreach(b => addCandidate(Paths.get(b).resolve(tok).toString, pm))
          }
        case AuthoritativeFiles.ProtectedKind.Custom =>
          val pat = pm.pattern.trim
          if pat.nonEmpty then
            val normPat = AuthoritativeFiles.normalizeRealPath(pat)
            if normPat.nonEmpty then addCandidate(normPat, pm)
            bases.foreach(b => addCandidate(Paths.get(b).resolve(pat).toString, pm))
    }

    seen.values.toList

  def verifyAndRollback(
    snapshots: List[FileSnapshot],
    sessionId: String,
    agentName: String,
    onRollback: RollbackEvent => IO[Unit] = _ => IO.unit
  ): IO[List[RollbackEvent]] =
    if snapshots.isEmpty then IO.pure(Nil)
    else
      snapshots
        .traverse { snap =>
          IO.blocking {
            if !Files.exists(snap.path) then
              Try(Option(snap.path.getParent).foreach(p => Files.createDirectories(p)))
              Files.write(snap.path, snap.content)
              Try(Files.setLastModifiedTime(snap.path, FileTime.fromMillis(snap.mtimeMs)))
              val msg =
                s"会话 $agentName ($sessionId) 在未审批命令中删除/移除了权威文件 ${snap.protectedMatch.label}（${snap.path}），已撤回（从执行前副本恢复）。"
              Some(
                RollbackEvent(
                  path = snap.path.toString,
                  protectedLabel = snap.protectedMatch.label,
                  beforeSha256 = snap.sha256,
                  afterSha256 = None,
                  beforeMtimeMs = snap.mtimeMs,
                  afterMtimeMs = None,
                  deleted = true,
                  message = msg
                )
              )
            else
              val afterBytes = Files.readAllBytes(snap.path)
              val afterSha = sha256Hex(afterBytes)
              val afterMtime = Files.getLastModifiedTime(snap.path).toMillis
              val invalidMemoryIndex =
                snap.protectedMatch.kind == AuthoritativeFiles.ProtectedKind.MemoryIndex &&
                  MemoryDirectWriteGuard.validateIndex(new String(afterBytes, StandardCharsets.UTF_8)).isLeft
              if afterSha != snap.sha256 || afterMtime != snap.mtimeMs || invalidMemoryIndex then
                if afterSha != snap.sha256 then Files.write(snap.path, snap.content)
                Try(Files.setLastModifiedTime(snap.path, FileTime.fromMillis(snap.mtimeMs)))
                val msg =
                  if invalidMemoryIndex then
                    s"会话 $agentName ($sessionId) 的 Bash 命令写入了非法 Memory.md（${snap.path}），case 校验失败，已回滚并记审计。"
                  else
                    s"会话 $agentName ($sessionId) 在未审批命令中修改了权威文件 ${snap.protectedMatch.label}（${snap.path}），已撤回（从执行前副本恢复）。"
                Some(
                  RollbackEvent(
                    path = snap.path.toString,
                    protectedLabel = snap.protectedMatch.label,
                    beforeSha256 = snap.sha256,
                    afterSha256 = Some(afterSha),
                    beforeMtimeMs = snap.mtimeMs,
                    afterMtimeMs = Some(afterMtime),
                    deleted = false,
                    message = msg
                  )
                )
              else None
          }.flatMap {
            case None => IO.pure(None)
            case Some(ev) =>
              val auditIo = IO(
                NebflowLogger
                  .forName("nebflow.audit")
                  .warn(
                    s"[authoritative-guard-rollback] session=$sessionId agent=$agentName file=${ev.protectedLabel} path=${ev.path} deleted=${ev.deleted} beforeSha=${ev.beforeSha256} afterSha=${ev.afterSha256.getOrElse("deleted")}"
                  )
              ).handleErrorWith(_ => IO.unit)
              auditIo *> onRollback(ev).handleErrorWith(_ => IO.unit) *> IO.pure(Some(ev))
          }
        }
        .map(_.flatten)

  def wrapExecution(
    call: ToolCall,
    role: AuthoritativeWritePolicy.SessionRole,
    gateDecision: AuthoritativeWritePolicy.WritePolicyDecision,
    config: AuthoritativeFilesConfig,
    cwdOpt: Option[String],
    projectRoot: Option[String],
    sessionId: String,
    agentName: String,
    onRollback: RollbackEvent => IO[Unit],
    dataRootOpt: Option[os.Path] = None
  )(exec: IO[ToolExecResult]): IO[ToolExecResult] =
    if role == AuthoritativeWritePolicy.SessionRole.HumanConsole then exec
    else
      gateDecision match
        case AuthoritativeWritePolicy.WritePolicyDecision.RequireCard(_) |
            AuthoritativeWritePolicy.WritePolicyDecision.AllowWithAudit(_) =>
          exec
        case AuthoritativeWritePolicy.WritePolicyDecision.Allow =>
          for
            snaps <- captureBeforeExecution(call, config, cwdOpt, projectRoot, dataRootOpt)
            outcome <- exec.attempt
            rollbacks <- verifyAndRollback(snaps, sessionId, agentName, onRollback)
            result <- outcome match
              case Right(r) =>
                if rollbacks.isEmpty then IO.pure(r)
                else
                  val notice = rollbacks.map(ev => s"[权威文件守卫兜底] ${ev.message}").mkString("\n")
                  val combined = if r.content.trim.isEmpty then notice else s"${r.content}\n\n$notice"
                  IO.pure(r.copy(content = combined, isError = true))
              case Left(err) =>
                IO.raiseError(err)
          yield result

end AuthoritativeFallbackGuard
