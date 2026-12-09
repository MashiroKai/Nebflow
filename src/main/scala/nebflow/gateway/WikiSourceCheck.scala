package nebflow.gateway

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import nebflow.shared.PathUtil
import nebflow.core.project.{ProjectDef, ProjectStore}
import java.nio.file.{AccessDeniedException, Files, NoSuchFileException, Path}
import java.util.UUID
import scala.util.Using

/**
 * Source preflight for Canvas document/path mentions (`POST /api/wiki/source/check`).
 *
 * Validates against ProjectStore-authoritative roots (never trusting arbitrary client roots),
 * resolves symlinks via `toRealPath()`, enforces `NfFilePolicy` credential & hardlink denial,
 * and probes actual readability instead of `stat`-only checks.
 */
private[gateway] object WikiSourceCheck:

  final case class Request(
    project: Option[String],
    rel: Option[String],
    path: Option[String],
    basePath: Option[String]
  )

  private def resultJson(
    status: String,
    allowed: Boolean,
    canReveal: Boolean,
    message: String,
    project: Option[String] = None,
    resolvedPath: Option[String] = None,
    handle: Option[String] = None
  ): Json =
    val base = List(
      "status" -> status.asJson,
      "allowed" -> allowed.asJson,
      "canReveal" -> canReveal.asJson,
      "message" -> message.asJson
    )
    val opt = List(
      project.map("project" -> _.asJson),
      resolvedPath.map("resolvedPath" -> _.asJson),
      handle.map("handle" -> _.asJson)
    ).flatten
    Json.obj((base ++ opt)*)

  private def expandHome(raw: String): String =
    val trimmed = raw.trim
    if trimmed == "~" || trimmed.startsWith("~/") || trimmed.startsWith("~\\") then
      val home = Option(System.getProperty("user.home")).getOrElse("")
      if home.nonEmpty then home + trimmed.drop(1) else trimmed
    else trimmed

  private def stripAnchor(raw: String): String =
    val hashIdx = raw.indexOf('#')
    val caretIdx = raw.indexOf('^')
    val cut = (hashIdx, caretIdx) match
      case (h, c) if h >= 0 && c >= 0 => math.min(h, c)
      case (h, _) if h >= 0           => h
      case (_, c) if c >= 0           => c
      case _                          => -1
    if cut > 0 then raw.substring(0, cut) else raw

  private def realRoot(p: os.Path): Option[Path] =
    val nio = p.toNIO.toAbsolutePath.normalize()
    if Files.exists(nio) then scala.util.Try(nio.toRealPath()).toOption else Some(nio)

  private def allowedRootsFor(pd: ProjectDef): List[Path] =
    val ws = os.Path(pd.workspace, PathUtil.dataRoot)
    val candidates = List(
      ProjectStore.ledgerDocsDir(pd.name),
      ProjectStore.localVault(pd),
      ws
    ).distinct
    candidates.flatMap(realRoot).distinct

  private def isRemoteProject(pd: ProjectDef): Boolean =
    pd.device.exists(d => d.trim.nonEmpty && !d.trim.equalsIgnoreCase("local"))

  private def resolveCandidates(
    rawInput: String,
    pd: ProjectDef,
    roots: List[Path],
    basePath: Option[String]
  ): List[Path] =
    val cleaned = stripAnchor(expandHome(rawInput)).trim
    if cleaned.isEmpty then return Nil
    val parsedOpt = scala.util.Try(Path.of(cleaned)).toOption
    parsedOpt match
      case None => Nil
      case Some(p) if p.isAbsolute =>
        List(p.toAbsolutePath.normalize())
      case Some(relP) =>
        val baseDirOpt = basePath
          .map(expandHome)
          .flatMap(b => scala.util.Try(Path.of(b).toAbsolutePath.normalize()).toOption)
          .filter(bp => roots.exists(r => bp.startsWith(r)))
          .flatMap(bp => Option(bp.getParent))
        val bases = baseDirOpt.toList ++ roots
        bases.distinct.map(b => b.resolve(relP).normalize())

  def check(
    req: Request,
    projectsIO: IO[List[ProjectDef]] = ProjectStore.list(),
    policy: NfFilePolicy.NfPathPolicy = NfFilePolicy.NfPathPolicy.current()
  ): IO[Json] =
    val rawTarget = req.rel.filter(_.trim.nonEmpty).orElse(req.path.filter(_.trim.nonEmpty))
    rawTarget match
      case None =>
        IO.pure(resultJson("not_found", allowed = false, canReveal = false, "缺少来源路径"))
      case Some(target) =>
        projectsIO.flatMap { projects =>
          IO.blocking {
            val targetProjects = req.project.map(_.trim).filter(_.nonEmpty) match
              case Some(name) => projects.filter(_.name == name)
              case None       => projects

            if req.project.exists(_.trim.nonEmpty) && targetProjects.isEmpty then
              resultJson("outside_scope", allowed = false, canReveal = false, "来源项目未挂载或不存在")
            else
              val remoteOnly = targetProjects.nonEmpty && targetProjects.forall(isRemoteProject)
              if remoteOnly then
                resultJson("indeterminate", allowed = false, canReveal = false, "远端设备来源暂无法在本机预检")
              else
                val localProjects = targetProjects.filterNot(isRemoteProject)
                evaluateLocalProjects(target, req.basePath, localProjects, policy)
          }
        }

  private def evaluateLocalProjects(
    target: String,
    basePath: Option[String],
    projects: List[ProjectDef],
    policy: NfFilePolicy.NfPathPolicy
  ): Json =
    scala.util.boundary:
      var sawOutside = false
      var sawDenied = false
      var sawNotFound = false

      for pd <- projects do
        val roots = allowedRootsFor(pd)
        val candidates = resolveCandidates(target, pd, roots, basePath)
        for cand <- candidates do
          if !Files.exists(cand) then
            sawNotFound = true
          else
            val realTry = scala.util.Try(cand.toRealPath())
            realTry.toOption match
              case None => sawNotFound = true
              case Some(real) =>
                if !Files.isRegularFile(real) then
                  sawOutside = true
                else if !roots.exists(r => real.startsWith(r)) then
                  sawOutside = true
                else if NfFilePolicy.nfVerdictForReal(real, policy).isDefined then
                  sawOutside = true
                else
                  val readAttempt = scala.util.Try {
                    Using.resource(Files.newInputStream(real))(_.read())
                  }
                  readAttempt match
                    case scala.util.Success(_) =>
                      scala.util.boundary.break(
                        resultJson(
                          status = "allowed",
                          allowed = true,
                          canReveal = true,
                          message = "ok",
                          project = Some(pd.name),
                          resolvedPath = Some(real.toString),
                          handle = Some(UUID.randomUUID().toString)
                        )
                      )
                    case scala.util.Failure(_: NoSuchFileException) =>
                      sawNotFound = true
                    case scala.util.Failure(_: AccessDeniedException | _: SecurityException) =>
                      sawDenied = true
                    case scala.util.Failure(_) =>
                      sawDenied = true

      if sawOutside then
        resultJson("outside_scope", allowed = false, canReveal = false, "来源路径不可访问")
      else if sawDenied then
        resultJson("permission_denied", allowed = false, canReveal = false, "无权读取该来源文件")
      else if sawNotFound then
        resultJson("not_found", allowed = false, canReveal = false, "来源文件不存在")
      else
        resultJson("outside_scope", allowed = false, canReveal = false, "来源路径不可访问")
end WikiSourceCheck
