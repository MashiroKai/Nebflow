package nebflow.core.plugin

import cats.effect.IO
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.AtomicJson
import nebflow.shared.{NebflowLogger, PathUtil}

/**
 * 插件**归属项目作用域**持久化策略（`nebflow.json → plugins.projects.<name>`）。
 *
 * 语义：
 * - 非 Bot 插件若无归属项目（未配置或空列表 `[]`）= **通用插件**：各项目 Delegate 时
 *   plugin allocator 均可见；
 * - 非 Bot 插件若配置了 ≥1 个归属项目（支持 >1 个）= **项目型插件**：仅当 Delegate 目标项目
 *   命中归属项目集合（大小写不敏感）时才对 allocator 可见；Delegate 到其他项目或无项目时不可见；
 * - `plugins.projects.<name>` 在场时覆盖 manifest `plugin.json` 中的默认 `projects` 声明
 *   （包括显式置为 `[]` 恢复通用）。
 */
object PluginProjectScopePolicy:

  private val logger = NebflowLogger.forName("nebflow.plugin.projects")

  /** 规范化项目名列表：去空白、去空串、大小写不敏感去重并保序。 */
  def normalize(projects: Seq[String]): List[String] =
    val seen = scala.collection.mutable.HashSet[String]()
    val out = scala.collection.mutable.ListBuffer[String]()
    projects.foreach { raw =>
      val trimmed = raw.trim
      if trimmed.nonEmpty then
        val key = trimmed.toLowerCase(java.util.Locale.ROOT)
        if seen.add(key) then out += trimmed
    }
    out.toList

  /** 读 `plugins.projects` 覆盖表（热读 `nebflow.json`；缺失/非法 → 空表）。 */
  def readTable(): Map[String, List[String]] =
    val configPath = PathUtil.configJsonReadPath(PathUtil.dataRoot)
    if !os.exists(configPath) then Map.empty
    else
      io.circe.parser
        .parse(os.read(configPath))
        .toOption
        .flatMap(_.hcursor.downField("plugins").downField("projects").as[Map[String, List[String]]].toOption)
        .map(_.view.mapValues(normalize).toMap)
        .getOrElse(Map.empty)

  /** 计算插件有效归属项目列表：持久配置覆盖 manifest 默认值。 */
  def effectiveProjects(name: String, manifestProjects: List[String]): List[String] =
    readTable().getOrElse(name, normalize(manifestProjects))

  /** 判断某插件在目标项目上下文下是否对 allocator 可见（非 Bot 校验由调用方保证）。 */
  def matchesProject(configuredProjects: List[String], targetProject: Option[String]): Boolean =
    if configuredProjects.isEmpty then true
    else
      targetProject
        .map(_.trim)
        .filter(_.nonEmpty)
        .exists(tp => configuredProjects.exists(_.equalsIgnoreCase(tp)))

  /** 持久化设置插件归属项目列表（空列表 = 恢复为通用插件），并失效注册表扫描缓存。 */
  def setProjects(name: String, projects: Seq[String], by: String = "panel/rest"): IO[Either[String, List[String]]] =
    val normalized = normalize(projects)
    IO.blocking {
      mutateProjects(name, normalized).map { _ =>
        PluginRegistry.invalidateCache()
        normalized
      }
    }.flatMap { res =>
      (res match
        case Right(ps) =>
          IO(
            logger.infoSync(
              s"Plugin '$name' project scope updated by $by: ${if ps.isEmpty then "<general>" else ps.mkString(", ")}"
            )
          )
        case Left(e) =>
          IO(logger.warnSync(s"Plugin '$name' project scope update refused: $e"))
      ).as(res)
    }

  private def mutateProjects(name: String, projects: List[String]): Either[String, Unit] =
    val configPath = PathUtil.configJsonReadPath(PathUtil.dataRoot)
    val writePath = PathUtil.configJsonWritePath(PathUtil.dataRoot)
    if !os.exists(configPath) then
      val fresh = Json.obj("plugins" -> Json.obj("projects" -> Json.obj(name -> projects.asJson)))
      AtomicJson.writeSyncRestricted(writePath, fresh.noSpaces)
      Right(())
    else
      io.circe.parser.parse(os.read(configPath)) match
        case Left(err) =>
          Left(s"config file unparseable — refusing to rewrite for project scope update: ${err.message}")
        case Right(root) =>
          val plugins = root.hcursor.downField("plugins").focus.getOrElse(Json.obj())
          val projectsObj = plugins.hcursor.downField("projects").focus.getOrElse(Json.obj())
          val newProjects = Json.fromJsonObject(
            projectsObj.asObject.getOrElse(JsonObject.empty).add(name, projects.asJson)
          )
          val newPlugins = Json.fromJsonObject(
            plugins.asObject.getOrElse(JsonObject.empty).add("projects", newProjects)
          )
          val out = Json.fromJsonObject(
            root.asObject.getOrElse(JsonObject.empty).add("plugins", newPlugins)
          )
          AtomicJson.writeSyncRestricted(writePath, out.noSpaces)
          Right(())

end PluginProjectScopePolicy
