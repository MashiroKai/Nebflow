package nebflow.core.plugin

import io.circe.Json
import io.circe.syntax.*
import nebflow.shared.NebflowLogger

import scala.collection.mutable

/**
 * 第二层·**agent 自选插件挂载账本**（dynload-layer2 批，作者令三连 02:22 / 08:12 /
 * 08:27——动态加载的单位是**插件**，不是单个工具）。
 *
 * == 是什么 ==
 * 会话级、进程内的挂载记录表：模型经 `stand plugin mount <name>`（确认卡批准后）
 * 把一个**已安装、派发许可内、本会话未挂载**的插件整包挂进当前会话。记录随会话
 * 存亡（`closeSession` 清理），**会话内单调递增**（只增不删——改令第 1/2 条：本批
 * 不做运行中卸载）。
 *
 * == 挂载带来什么（整插件，不拆包） ==
 *   - 工具：`serverIds`（[[PluginMcpManager.acquire]] 产出，含 `plugin_<p>_engine`
 *     引擎前缀）→ 装配点（buildAllowedToolSet / buildToolPlan 的 sessionId 腿）并入
 *     前缀来源 ⇒ 下一腿 StaticWire 批量进 tools 数组（按腿分流：GLM/OpenAI 面=一次
 *     批量变更付一次 miss；Claude deferred 面=断点后追加零 miss）＋ 执行授权一并；
 *   - MCP 服务：acquire **按需启动**（引用计数、会话终态 release 走既有链）；
 *   - 技能知识：`skills` 入口清单 → 请求尾部上下文（requestOnlyContext，不改
 *     system prefix——改令第 3 条）。
 *
 * == 信任口径（改令第 2 条：不自行放宽） ==
 * 可挂载集 = 本实例已安装（`PluginRegistry.resolve`）∧ 派发许可内
 * （`PluginDispatchPolicy.effective`——既有项目侧许可口径原样复用）∧ 本会话未挂载。
 * 既有许可模型没有「会话中途由 agent 发起挂载」这一维 ⇒ 每次挂载必须经**确认卡**
 * （InteractionHub Permission 卡，复用既有权限卡机制；批准前账本零写入）。
 *
 * == 与第一层的关系 ==
 * 第一层（StaticWire，`dynload.wireGrant`）不动：spawn 即挂载的插件照旧从会话起始
 * 上 wire。本账本只记录**第二层**（会话中途 agent 发起）的挂载；`mountedPluginNames`
 * 的消费方（available 查询）另用装配基线（DynLoadObservation 观测面）判定 spawn 侧
 * 已挂载集。进程内存态（AgentState 同款生命周期）：引擎重启 ⇒ 账本清空 ⇒ 挂载失效
 * （会话历史保留，模型可重新挂载——报告写明）。
 */
object SessionPluginMounts:

  private val logger = NebflowLogger.forName("nebflow.plugin.mount")

  /** 挂载记录里的技能入口（阶段 2 尾部上下文消费）。 */
  final case class SkillEntry(id: String, name: String, description: String, path: String)

  /** 一次挂载的完整记录（账本值；不可变）。 */
  final case class MountRecord(
    sessionId: String,
    pluginName: String,
    /** acquire 产出的 serverId 全集（含 `plugin_<p>_engine` 引擎前缀，若插件声明）。 */
    serverIds: List[String],
    /** 插件声明的引擎工具（已过 EngineToolWhitelist 装载层过滤）。 */
    engineTools: List[String],
    /** 插件授予的 builtin 工具（过 BuiltinToolWhitelist 白名单——纵深防御同装配点）。 */
    builtinTools: List[String],
    /** 技能入口（尾部上下文的技能知识段数据源）。 */
    skills: List[SkillEntry],
    mountedAt: Long
  ):
    def toolNames: List[String] = engineTools ++ builtinTools

  sealed trait MountOutcome:
    def record: MountRecord

  /** 新挂载成功（账本增长）。 */
  final case class Mounted(override val record: MountRecord) extends MountOutcome

  /** 幂等命中：该插件已在账本（重复挂载 no-op，返回既有记录——R1 判据）。 */
  final case class AlreadyMounted(override val record: MountRecord) extends MountOutcome

  // ── 账本（进程内、按会话键、synchronized）────────────────────────────

  private val mounts = mutable.Map.empty[String, Vector[MountRecord]]

  /** 该会话的第二层挂载记录（插入序——单调性的可见面）。 */
  def mounted(sessionId: String): List[MountRecord] = synchronized {
    mounts.getOrElse(sessionId, Vector.empty).toList
  }

  /** 该会话经第二层挂载的插件名集（available 查询的「已挂载」判据腿一）。 */
  def mountedPluginNames(sessionId: String): Set[String] = synchronized {
    mounts.getOrElse(sessionId, Vector.empty).map(_.pluginName).toSet
  }

  /**
   * 记账（幂等、单调）：同名已挂 ⇒ AlreadyMounted（原记录原样返回，零变更——
   * R1/R2 判据）；新名 ⇒ 追加到记录尾（插入序 = 单调序）。
   */
  def record(rec: MountRecord): MountOutcome = synchronized {
    val cur = mounts.getOrElse(rec.sessionId, Vector.empty)
    cur.find(_.pluginName == rec.pluginName) match
      case Some(existing) => AlreadyMounted(existing)
      case None =>
        mounts(rec.sessionId) = cur :+ rec
        Mounted(rec)
  }

  /** 会话终态清理（与 SessionPluginGrants.closeSession 同一调用点接线）。 */
  def closeSession(sessionId: String): Unit = synchronized {
    mounts -= sessionId
  }

  /** 按当前授权插件集合裁剪会话挂载记录（用于 Bot 插件配置更新后的即时同步）。 */
  def retainForSession(sessionId: String, keepPlugins: Set[String]): Unit = synchronized {
    mounts.get(sessionId).foreach { cur =>
      val next = cur.filter(r => keepPlugins.contains(r.pluginName))
      if next.isEmpty then mounts -= sessionId
      else mounts(sessionId) = next
    }
  }

  // ── 守门链（纯函数面，spec 直读）────────────────────────────────────

  /**
   * 挂载守门（改令第 2 条的判据单点，全部显式失败、给可读原因）：
   *   1. 总开关 `dynload.agentLoad.enabled`（关 ⇒ 拒——「全关＝逐字节回现行」）；
   *   2. 插件已安装（resolve Right）且内容面受信（trust.trusted——在位即信任 ∧
   *      未封禁）；
   *   3. 派发许可内（`PluginDispatchPolicy.effective`——既有项目侧口径，**不放宽**）；
   *   4. 未挂载（幂等命中在调用点判——本函数只守「能不能」，重复挂载由 [[record]]
   *      幂等吸收）。
   *
   * @param resolved  resolve 结果（Left = 未安装/拒载原因）
   * @param agentLoadOn 第二层开关读数
   */
  def guard(
    resolved: Either[String, PluginRegistry.PluginDef],
    agentLoadOn: Boolean
  ): Either[String, PluginRegistry.PluginDef] =
    if !agentLoadOn then
      Left(
        "dynamic plugin loading is disabled (dynload.agentLoad.enabled=false) — tools are managed by static grants only"
      )
    else
      resolved.flatMap { p =>
        if !p.trust.trusted then Left(s"plugin '${p.name}' is not trusted (blocked or rejected at load)")
        else if !PluginDispatchPolicy.effective(p.name, trusted = p.trust.trusted) then
          Left(
            s"plugin '${p.name}' is not dispatchable in this instance (plugins.dispatch disabled) — " +
              "an agent-initiated mount cannot widen the project-side grant"
          )
        else Right(p)
      }

  /** 从 PluginDef 抽挂载记录（engineTools / 白名单 builtin / 技能入口）。 */
  def recordFrom(sessionId: String, p: PluginRegistry.PluginDef, serverIds: List[String]): MountRecord =
    MountRecord(
      sessionId = sessionId,
      pluginName = p.name,
      serverIds = serverIds,
      engineTools = p.engineTools,
      builtinTools = p.toolsExtension.filter(PluginRegistry.BuiltinToolWhitelist.contains),
      skills = p.skills.map(s => SkillEntry(s.id, s.name, s.description, s.path)),
      mountedAt = System.currentTimeMillis()
    )

  // ── 装配消费面（buildAllowedToolSet / buildToolPlan 的 sessionId 腿）────────

  /**
   * 该会话第二层挂载贡献的 serverId 全集（并回 agentDef.pluginMcpServers 的判据腿：
   * MCP 前缀 / engineGrantFor 都吃它——与 spawn 侧同一判据形状，零新机制）。
   */
  def serverIdsFor(sessionId: Option[String]): List[String] =
    sessionId match
      case Some(sid) => mounted(sid).flatMap(_.serverIds).distinct
      case None => Nil

  /** 该会话第二层挂载贡献的白名单 builtin 工具名（并回 pluginTools 判据腿）。 */
  def builtinToolsFor(sessionId: Option[String]): List[String] =
    sessionId match
      case Some(sid) => mounted(sid).flatMap(_.builtinTools).distinct
      case None => Nil

  // ── 尾部上下文（改令第 3 条：技能知识进请求尾部，不改 system prefix）────────

  /**
   * 该会话第二层挂载的技能知识段（requestOnlyContext 尾巴；无挂载 ⇒ Nil——
   * 无挂载会话请求面逐字节不变）。文本形态 = system-reminder 尾块，逐插件列
   * 工具与技能入口（名称 + 一行描述 + SKILL.md 路径）。
   */
  def tailContextFor(sessionId: Option[String]): List[nebflow.shared.Message] =
    tailContextFor(sessionId, authorizedPlugins = None)

  def tailContextFor(
    sessionId: Option[String],
    authorizedPlugins: Option[Set[String]]
  ): List[nebflow.shared.Message] =
    sessionId match
      case Some(sid) =>
        val recs = authorizedPlugins match
          case Some(allowed) => mounted(sid).filter(r => allowed.contains(r.pluginName))
          case None => mounted(sid)
        recs match
          case Nil => Nil
          case nonEmpty =>
            val sb = new StringBuilder
            sb.append("<system-reminder>\n")
            sb.append(
              "Plugins mounted in this session via `stand plugin mount` (tools are in this request's tools array from this turn; skills are listed below):\n"
            )
            nonEmpty.foreach { r =>
              sb.append(s"- plugin ${r.pluginName}: tools ${
                  if r.toolNames.isEmpty then "(provider-side MCP)" else r.toolNames.mkString(",")
                }\n")
              r.skills.foreach { s =>
                sb.append(s"  - skill ${s.id}: ${s.description}\n")
                sb.append(s"    SKILL.md: ${s.path}\n")
              }
            }
            sb.append("</system-reminder>")
            List(nebflow.shared.Message(nebflow.shared.MessageRole.User, Left(sb.toString)))
      case None => Nil

  // ── 审计（既有 plugin-dispatch.jsonl 同族——append-only，best-effort）────────

  /** 落一条挂载审计事件（复用阶段 1 观测面出口——query/mount-* 事件同文件）。 */
  def audit(kind: String, sessionId: String, plugin: String, detail: Map[String, String] = Map.empty): Unit =
    DynLoadObservation.event(kind, sessionId, Map("plugin" -> plugin) ++ detail)

  // ── 查询面（`stand plugin available`；纯函数，spec 直读）────────────────────

  /**
   * 插件 p 是否被 serverId 集覆盖（**精确匹配** [[PluginMcpManager.serverIdFor]]——
   * 引擎前缀（`plugin_<p>_engine`）或任一 MCP server 前缀；零字符串解析，不猜）。
   */
  def isPluginCoveredBy(p: PluginRegistry.PluginDef, serverIds: Set[String]): Boolean =
    (p.engineTools.nonEmpty &&
      serverIds.contains(PluginMcpManager.serverIdFor(p.name, PluginRegistry.EngineServerName))) ||
      p.mcpServers.keys.exists(s => serverIds.contains(PluginMcpManager.serverIdFor(p.name, s)))

  /**
   * available 条目计算（改令第 1 条的纯函数面）：输入 = 注册表全量 + 该会话的
   * spawn 基线 serverId 集（DynLoadObservation.lastObservedServerIds）+ 第二层账本
   * 插件名集；输出 = 每插件一条（名称/版本/一句话描述/能力面/挂载态），**只列**
   * 受信 ∧ 派发许可内的包（`mounted` 标记如实区分已挂/可挂）。
   *
   * @param sessionKnown false = 查询无会话（人的终端手敲形态）——照列全局清单，
   *   但每条标 `mountable: false` 并提示加载必须带会话（`stand plugin mount` 无
   *   会话标识一律拒绝，改令第 1 条）。
   */
  def availableEntries(
    defs: List[PluginRegistry.PluginDef],
    sessionServerIds: Set[String],
    layer2Names: Set[String],
    sessionKnown: Boolean
  ): List[Json] =
    defs
      .filter(_.trust.trusted)
      .filter(p => PluginDispatchPolicy.effective(p.name, trusted = p.trust.trusted))
      .sortBy(_.name)
      .map { p =>
        val covered = isPluginCoveredBy(p, sessionServerIds) || layer2Names.contains(p.name)
        Json.obj(
          "name" -> p.name.asJson,
          "version" -> p.version.asJson,
          "description" -> p.description.asJson,
          "builtin" -> PluginRegistry.isBuiltin(p.name).asJson,
          "useWhen" -> p.useWhen.asJson,
          "tools" -> Json.obj(
            "engine" -> p.engineTools.asJson,
            "builtinGrants" -> p.toolsExtension.filter(PluginRegistry.BuiltinToolWhitelist.contains).asJson
          ),
          "mcpServers" -> p.mcpServers.keys.toList.sorted.asJson,
          "skills" -> p.skills.map(s => Json.obj("id" -> s.id.asJson, "description" -> s.description.asJson)).asJson,
          "mounted" -> covered.asJson,
          "mountable" -> (!covered && sessionKnown).asJson
        )
      }

end SessionPluginMounts
