package nebflow.core

import io.circe.Json
import nebflow.core.project.{ProjectDef, ProjectStore}

/**
 * 统一 Canvas 标签页项目归属解析器（前后端对齐单一真源）。
 *
 * 优先级：
 *   1. 显式 `project` 参数；
 *   2. 路径匹配已挂载项目工作区（最长前缀优先）或 `<dataRoot>/projects/<project>/`
 *      （兼容 Windows/POSIX 分隔符、盘符大小写、`\\?\` 扩展前缀、`.stand/worktrees/...`
 *      与跨设备 `device` + `workspace` 匹配）；
 *   3. 会话 / Bot 归属推断（`uploads/<sessionId>/...` 或 Bot 会话绑定单项目）；
 *   4. 无归属则返回 None（前端归入统一兜底分组 `UNASSIGNED_PROJECT_KEY`）。
 */
object CanvasTabProjectResolver:

  private val extUncRx = """^(?i)(?://\?/|\\\\\?\\)UNC[\\/](.*)$""".r
  private val extDriveRx = """^(?://\?/|\\\\\?\\)([a-zA-Z]:[\\/].*)$""".r
  private val winDriveRx = """^([a-zA-Z]:[\\/])(.*)$""".r
  private val uncRx = """^\\\\([^\\/]+)[\\/]([^\\/]+)(.*)$""".r
  private val winDriveRootRx = """^[a-z]:/$""".r
  private val uploadsSessionRx = """(?i)(?:^|/)uploads/([^/]+)/""".r

  private def normalizeSegments(prefix: String, rest: String): String =
    val out = scala.collection.mutable.ArrayBuffer.empty[String]
    for part <- rest.split('/') do
      if part.nonEmpty && part != "." then
        if part == ".." then
          if out.nonEmpty then out.remove(out.length - 1)
        else out.addOne(part)
    prefix + out.mkString("/")

  def normalizeWorkspacePath(raw: String): String =
    val trimmed = if raw == null then "" else raw.trim
    if trimmed.isEmpty then ""
    else
      val s = trimmed match
        case extUncRx(rest) => "\\\\" + rest
        case extDriveRx(drive) => drive
        case other => other
      val normOpt = s match
        case winDriveRx(prefix, rest) =>
          Some(normalizeSegments(prefix.replace('\\', '/').toLowerCase, rest.replace('\\', '/').toLowerCase))
        case uncRx(host, share, rest) =>
          val h = host.toLowerCase
          val sh = share.toLowerCase
          val cleanedRest = rest.replace('\\', '/').toLowerCase
          if cleanedRest.isEmpty || cleanedRest == "/" then Some(s"//$h/$sh")
          else Some(normalizeSegments(s"//$h/$sh/", cleanedRest))
        case _ if s.startsWith("/") && !s.startsWith("//?/") =>
          val p = normalizeSegments("/", s.drop(1))
          Some(if p.isEmpty then "/" else p)
        case _ => None
      normOpt match
        case None => ""
        case Some(n) =>
          if n.length > 1 && n.endsWith("/") && winDriveRootRx.findFirstIn(n).isEmpty then n.dropRight(1)
          else n

  private def pathMatchesPrefix(normPath: String, normPrefix: String): Boolean =
    if normPath.isEmpty || normPrefix.isEmpty then false
    else
      val prefix = if normPrefix.endsWith("/") then normPrefix else normPrefix + "/"
      normPath == normPrefix || normPath.startsWith(prefix)

  private def projectMatchesDevice(p: ProjectDef, reqDevice: Option[String]): Boolean =
    reqDevice match
      case Some(dev) =>
        ProjectStore.effectiveDevice(p) == dev ||
        p.origin.exists(_.device == dev) ||
        (dev == "self" && ProjectStore.isLocalDevice(p))
      case None =>
        ProjectStore.isLocalDevice(p)

  private def extractDataRootProjectSubdir(normPath: String, normDataRoot: String): Option[String] =
    if normDataRoot.nonEmpty then
      val projBase = (if normDataRoot.endsWith("/") then normDataRoot else normDataRoot + "/") + "projects/"
      if normPath.startsWith(projBase) then
        val rest = normPath.drop(projBase.length)
        val seg = rest.takeWhile(_ != '/')
        if seg.nonEmpty then return Some(seg)
    // Legacy/junction ~/.stand/projects/<name>/ or ~/.nebflow/projects/<name>/
    val markerStand = "/.stand/projects/"
    val markerNeb = "/.nebflow/projects/"
    val idxStand = normPath.indexOf(markerStand)
    if idxStand >= 0 then
      val seg = normPath.drop(idxStand + markerStand.length).takeWhile(_ != '/')
      if seg.nonEmpty then return Some(seg)
    val idxNeb = normPath.indexOf(markerNeb)
    if idxNeb >= 0 then
      val seg = normPath.drop(idxNeb + markerNeb.length).takeWhile(_ != '/')
      if seg.nonEmpty then return Some(seg)
    None

  def matchProjectByPath(
    rawPath: String,
    projects: List[ProjectDef],
    dataRoot: os.Path,
    device: Option[String] = None
  ): Option[String] =
    val normPath = normalizeWorkspacePath(rawPath)
    if normPath.isEmpty || projects.isEmpty then None
    else
      val reqDev = device.map(_.trim).filter(_.nonEmpty)
      val mounted =
        projects.filter(p => !p.archived.contains(true) && !p.unmounted.contains(true) && p.name.trim.nonEmpty)
      var bestName: Option[String] = None
      var bestLen = -1

      for p <- mounted if projectMatchesDevice(p, reqDev) do
        val normWs = normalizeWorkspacePath(p.workspace)
        if normWs.nonEmpty && pathMatchesPrefix(normPath, normWs) && normWs.length > bestLen then
          bestLen = normWs.length
          bestName = Some(p.name.trim)

      // Match <dataRoot>/projects/<project>/ and ~/.stand/projects/<project>/ for local paths
      if reqDev.isEmpty then
        val normRoot = normalizeWorkspacePath(dataRoot.toString)
        extractDataRootProjectSubdir(normPath, normRoot).foreach { dirName =>
          mounted.find(p => p.name.trim.equalsIgnoreCase(dirName)).foreach { p =>
            val matchLen =
              if normRoot.nonEmpty && normPath.startsWith(s"$normRoot/projects/") then
                s"$normRoot/projects/$dirName".length
              else dirName.length + 17
            if matchLen > bestLen then
              bestLen = matchLen
              bestName = Some(p.name.trim)
          }
        }

      bestName

  def extractUploadsSessionId(rawPath: String): Option[String] =
    val norm = normalizeWorkspacePath(rawPath)
    if norm.isEmpty then None
    else
      uploadsSessionRx.findFirstMatchIn(norm).map(_.group(1)).filter(s => s.nonEmpty && !s.equalsIgnoreCase("pickups"))

  def matchBySessionOrBot(
    path: Option[String],
    sessionId: Option[String],
    projects: List[ProjectDef],
    bots: List[BotRecord]
  ): Option[String] =
    val sidOpt = sessionId.map(_.trim).filter(_.nonEmpty).orElse(path.flatMap(extractUploadsSessionId))
    sidOpt.flatMap { sid =>
      val mounted =
        projects.filter(p => !p.archived.contains(true) && !p.unmounted.contains(true) && p.name.trim.nonEmpty)
      bots.find(b => (b.sessionId.nonEmpty && b.sessionId == sid) || s"bot-sess-${b.id}" == sid).flatMap { bot =>
        val matched = mounted.filter(p => bot.projectIds.exists(ref => ProjectStore.matchesProjectRef(p, ref)))
        if matched.size == 1 then Some(matched.head.name.trim) else None
      }
    }

  def resolve(
    explicitProject: Option[String],
    path: Option[String],
    device: Option[String],
    sessionId: Option[String],
    projects: List[ProjectDef],
    dataRoot: os.Path,
    bots: List[BotRecord]
  ): Option[String] =
    explicitProject
      .map(_.trim)
      .filter(_.nonEmpty)
      .orElse(path.flatMap(p => matchProjectByPath(p, projects, dataRoot, device)))
      .orElse(matchBySessionOrBot(path, sessionId, projects, bots))

  /**
   * 幂等批量回填 `canvas_tabs.json` 中缺失 `project` 的存量标签页。
   * 返回 `(updatedJson, changed)`。
   */
  def backfillTabsJson(
    archive: Json,
    projects: List[ProjectDef],
    dataRoot: os.Path,
    bots: List[BotRecord]
  ): (Json, Boolean) =
    val hc = archive.hcursor
    hc.downField("tabs").as[Vector[Json]] match
      case Left(_) => (archive, false)
      case Right(tabs) =>
        var changed = false
        val updatedTabs = tabs.map { tab =>
          val thc = tab.hcursor
          val existingProj = thc.downField("project").as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty)
          if existingProj.isDefined then tab
          else
            val pointerPath = thc.downField("pointer").downField("path").as[Option[String]].toOption.flatten
            val pointerDev = thc.downField("pointer").downField("device").as[Option[String]].toOption.flatten
            val absPath = thc.downField("absPath").as[Option[String]].toOption.flatten
            val filePath = thc.downField("filePath").as[Option[String]].toOption.flatten
            val remotePath = thc.downField("remotePath").as[Option[String]].toOption.flatten
            val dev =
              thc.downField("device").as[Option[String]].toOption.flatten.orElse(pointerDev).filter(_.trim.nonEmpty)
            val candidatePath = absPath.orElse(filePath).orElse(remotePath).orElse(pointerPath).filter(_.trim.nonEmpty)
            resolve(None, candidatePath, dev, None, projects, dataRoot, bots) match
              case Some(proj) =>
                changed = true
                tab.deepMerge(Json.obj("project" -> Json.fromString(proj)))
              case None => tab
        }
        if !changed then (archive, false)
        else (archive.deepMerge(Json.obj("tabs" -> Json.fromValues(updatedTabs))), true)
