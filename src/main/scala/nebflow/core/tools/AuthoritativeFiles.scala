package nebflow.core.tools

import io.circe.Json
import nebflow.shared.MemoryPaths

import java.nio.file.{Files, Path, Paths}
import java.util.Locale

import scala.util.Try

final case class AuthoritativeFilesConfig(
  extraPatterns: List[String] = Nil,
  includeDefaults: Boolean = true
)

object AuthoritativeFilesConfig:
  val default: AuthoritativeFilesConfig = AuthoritativeFilesConfig()

  /**
   * Fail-safe parser for `authoritativeFiles` in `stand.json` / `nebflow.json`:
   *   - Array of strings: `["/path/to/OWNERS.md", "SECURITY.md"]`
   *   - Object: `{"paths": [...], "includeDefaults": true}`
   * Missing or invalid JSON falls back to [[default]].
   */
  def fromJsonOpt(jsonOpt: Option[Json]): AuthoritativeFilesConfig =
    jsonOpt match
      case None => default
      case Some(json) =>
        json.asArray match
          case Some(arr) =>
            val paths = arr.flatMap(_.asString).map(_.trim).filter(_.nonEmpty).toList
            AuthoritativeFilesConfig(extraPatterns = paths, includeDefaults = true)
          case None =>
            json.asObject match
              case Some(obj) =>
                val rawList = obj("paths")
                  .orElse(obj("extraPaths"))
                  .flatMap(_.asArray)
                  .map(_.flatMap(_.asString).map(_.trim).filter(_.nonEmpty).toList)
                  .getOrElse(Nil)
                val includeDefaults = obj("includeDefaults").flatMap(_.asBoolean).getOrElse(true)
                AuthoritativeFilesConfig(extraPatterns = rawList, includeDefaults = includeDefaults)
              case None => default
end AuthoritativeFilesConfig

/**
 * Generalized human-authoritative file registry (authoritative-diff batch).
 *
 * Defaults:
 *   1. Workspace-root `AGENTS.md` (any repo/worktree root)
 *   2. Root-level persona files `<dataRoot>/Soul.md` and `<dataRoot>/User.md`
 *   3. Root-level case index `<dataRoot>/Memory.md` (resolved via [[MemoryPaths.globalBases]])
 *
 * Matching normalizes separators, resolves symlinks / Windows junctions via
 * `toRealPath` on the deepest existing ancestor, and supports Windows
 * case-insensitive comparison.
 */
object AuthoritativeFiles:

  enum ProtectedKind(val ruleKey: String):
    case AgentsDoc extends ProtectedKind("agents-md")
    case MemoryFile extends ProtectedKind("memory-md")
    case MemoryIndex extends ProtectedKind("memory-index")
    case Custom extends ProtectedKind("custom-authoritative")

  final case class ProtectedMatch(label: String, kind: ProtectedKind, pattern: String)

  lazy val isWindows: Boolean =
    System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")

  private def expandHome(raw: String): String =
    val t = raw.trim
    if t == "~" then os.home.toString
    else if t.startsWith("~/") || t.startsWith("~\\") then
      os.home.toString.replace("\\", "/").stripSuffix("/") + "/" + t.drop(2)
    else t

  /**
   * Normalize a path to forward slashes, resolving symlinks/junctions on the
   * deepest existing ancestor so non-existent targets (e.g. new files) also
   * resolve any symlinked parent directories.
   */
  def normalizeRealPath(raw: String): String =
    if raw == null || raw.trim.isEmpty then ""
    else
      val expanded = expandHome(raw)
      val resolved = Try {
        val p = Paths.get(expanded).toAbsolutePath.normalize
        resolveDeepestRealPath(p)
      }.getOrElse(expanded)
      resolved.replace('\\', '/').replaceAll("/+$", "")

  private def resolveDeepestRealPath(p: Path): String =
    var cur = p
    var suffix = List.empty[String]
    while cur != null && !Files.exists(cur) do
      val name = Option(cur.getFileName).map(_.toString).getOrElse("")
      if name.nonEmpty then suffix = name :: suffix
      cur = cur.getParent
    val base =
      if cur != null && Files.exists(cur) then Try(cur.toRealPath().toString).getOrElse(cur.toString)
      else p.toString
    if suffix.isEmpty then base
    else
      val b = base.replace('\\', '/').stripSuffix("/")
      s"$b/${suffix.mkString("/")}"

  private def pathEquals(a: String, b: String, caseInsensitive: Boolean): Boolean =
    if caseInsensitive then a.equalsIgnoreCase(b) else a == b

  private def endsWithSegment(normalized: String, segment: String, caseInsensitive: Boolean): Boolean =
    if caseInsensitive then
      normalized.equalsIgnoreCase(segment) || normalized
        .toLowerCase(Locale.ROOT)
        .endsWith("/" + segment.toLowerCase(Locale.ROOT))
    else normalized == segment || normalized.endsWith("/" + segment)

  def matchProtected(
    rawPath: String,
    config: AuthoritativeFilesConfig = AuthoritativeFilesConfig.default,
    caseInsensitive: Boolean = isWindows
  ): Option[ProtectedMatch] =
    if rawPath == null || rawPath.trim.isEmpty then None
    else
      val normalized = normalizeRealPath(rawPath)
      val simpleNorm = rawPath.trim.replace('\\', '/').replaceAll("/+$", "")

      val defaultMatch: Option[ProtectedMatch] =
        if !config.includeDefaults then None
        else if endsWithSegment(simpleNorm, "AGENTS.md", caseInsensitive = true) ||
          endsWithSegment(normalized, "AGENTS.md", caseInsensitive = true)
        then Some(ProtectedMatch("AGENTS.md", ProtectedKind.AgentsDoc, "AGENTS.md"))
        else
          // 根层记忆两文件：数据根精确位（globalBases 归一后比对）命中之外，
          // 文件名末端命中也判 —— 与 AGENTS.md「各仓根都算」对偶：引擎上下文里
          // 直写 Soul.md / User.md 的调用（含相对引用、数据根变体、重命名根）不应
          // 因路径写法不同而漏判；误伤面 = 恰好同名的工作文件，作者可在
          // `authoritativeFiles.includeDefaults=false` 关默认清单。
          if endsWithSegment(simpleNorm, "Memory.md", caseInsensitive = true) ||
            endsWithSegment(normalized, "Memory.md", caseInsensitive = true) ||
            simpleNorm.toLowerCase(Locale.ROOT).endsWith(".stand/memory.md") ||
            normalized.toLowerCase(Locale.ROOT).endsWith(".stand/memory.md")
          then Some(ProtectedMatch("Memory.md", ProtectedKind.MemoryIndex, "Memory.md"))
          else
            val memoryNames = List("Soul.md", "User.md")
            memoryNames.collectFirst {
              case name
                  if endsWithSegment(simpleNorm, name, caseInsensitive = true) ||
                    endsWithSegment(normalized, name, caseInsensitive = true) =>
                ProtectedMatch(name, ProtectedKind.MemoryFile, name)
            }

      defaultMatch.orElse {
        config.extraPatterns.collectFirst {
          case pat if pat.trim.nonEmpty && matchesPattern(simpleNorm, normalized, pat.trim, caseInsensitive) =>
            val label = pat.trim.replace('\\', '/').split('/').lastOption.filter(_.nonEmpty).getOrElse(pat.trim)
            ProtectedMatch(label, ProtectedKind.Custom, pat.trim)
        }
      }

  private def matchesPattern(
    simpleNorm: String,
    realNorm: String,
    pattern: String,
    caseInsensitive: Boolean
  ): Boolean =
    val patSlash = pattern.replace('\\', '/')
    if !patSlash.contains("/") then
      endsWithSegment(simpleNorm, patSlash, caseInsensitive) ||
      endsWithSegment(realNorm, patSlash, caseInsensitive)
    else
      val patReal = normalizeRealPath(pattern)
      val patSimple = expandHome(pattern).replace('\\', '/').replaceAll("/+$", "")
      pathEquals(realNorm, patReal, caseInsensitive) || pathEquals(simpleNorm, patSimple, caseInsensitive)

  /**
   * Check whether an opaque shell command mentions any protected file target.
   * Note: callers MUST combine this with [[CommandRisk.isRisky]] — never gate on
   * filename mention alone.
   */
  def commandMentionsProtected(
    command: String,
    config: AuthoritativeFilesConfig = AuthoritativeFilesConfig.default
  ): Option[ProtectedMatch] =
    allCommandMentionsProtected(command, config).headOption

  /** Return all protected file targets mentioned in an opaque shell command. */
  def allCommandMentionsProtected(
    command: String,
    config: AuthoritativeFilesConfig = AuthoritativeFilesConfig.default
  ): List[ProtectedMatch] =
    if command == null || command.trim.isEmpty then Nil
    else
      val lower = command.replace('\\', '/').toLowerCase(Locale.ROOT)
      val defaults =
        if !config.includeDefaults then Nil
        else
          List(
            if lower.contains("agents.md") then Some(ProtectedMatch("AGENTS.md", ProtectedKind.AgentsDoc, "AGENTS.md"))
            else None,
            if lower.contains("memory.md") then
              Some(ProtectedMatch("Memory.md", ProtectedKind.MemoryIndex, "Memory.md"))
            else None,
            if lower.contains("soul.md") then Some(ProtectedMatch("Soul.md", ProtectedKind.MemoryFile, "Soul.md"))
            else None,
            if lower.contains("user.md") then Some(ProtectedMatch("User.md", ProtectedKind.MemoryFile, "User.md"))
            else None
          ).flatten
      val extras = config.extraPatterns.collect {
        case pat
            if pat.trim.nonEmpty && lower.contains(
              expandHome(pat.trim).replace('\\', '/').toLowerCase(Locale.ROOT)
            ) =>
          val label = pat.trim.replace('\\', '/').split('/').lastOption.filter(_.nonEmpty).getOrElse(pat.trim)
          ProtectedMatch(label, ProtectedKind.Custom, pat.trim)
      }
      defaults ::: extras

end AuthoritativeFiles
