package nebflow.core.plugin

import cats.effect.IO
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.AtomicJson
import nebflow.shared.*

import java.security.MessageDigest

import scala.collection.mutable
import scala.util.matching.Regex

/**
 * PluginRegistry —— 插件注册表与信任门（阶段 2b §B.2/§B.3，蓝图唯一权威；
 * 20260904 协议符合度批对齐 Agent Plugins 1.0.0 官方 spec 全文）。
 *
 * 目录格式（Agent Plugins 1.0.0，§B.2）：
 * {{{
 * ~/.nebflow/plugins/<name>/
 *   plugin.json            根级 manifest：闭合 schema 十字段（§5.2）——$schema（必填，
 *                          canonical = https://agent-plugins.org/schemas/1.0.0/plugin.schema.json）、
 *                          name（必填，§5.5 命名约束）、version/description/author(object)/
 *                          homepage/repository/license/keywords/extensions
 *   skills/<skill>/SKILL.md  可选——skill id = <plugin>/<skill>；frontmatter 须含
 *                          name+description（agentskills.io，§7.1 不符 → skip+告警）
 *   mcp.json               可选——{"$schema":<canonical mcp>,"mcpServers":{...}}（§7.2.1
 *                          闭合 schema；server entry type ∈ stdio|streamable-http|sse）
 *   org.nebflow/tools.json 可选——nebflow 扩展命名空间：{"tools":["WebSearch",...]}
 *   org.nebflow/viewers.json 可选——canvas-media 批（2026-10-05，OD-3=K-1）：
 *                          viewer 贡献声明（小体积控制面 JSON）。声明文件名可经
 *                          manifest `extensions["org.nebflow/viewers"]` 指定（与
 *                          org.nebflow/tools 同形态：字符串 = 命名空间内文件名）；
 *                          未声明时回落 org.nebflow/viewers.json。内容经
 *                          GET /api/plugins 内联下发（OD-2=V-C，仅受信包）；执行体
 *                          资产（wasm/渲染脚本等大件）另走令牌化静态路由
 *                          /api/plugin-assets/<name>/…（StaticRoutes.pluginAssetsRoutes）。
 * }}}
 *
 * 装载校验（裁定 12 / §B.8-7）：skills/ 与 mcp.json 至少其一，全无 → 拒载+告警；
 * manifest 缺 name / 缺 $schema / 非 canonical $schema / name 违反 §5.5 /
 * 已知字段类型违规 → 拒载（§5.2/§5.3 fatal）；未知字段/未知目录 → 宽容忽略+告警
 * （§B.8-5 前向兼容）。mcp.json 级违规 → MCP 组件整体 invalid（插件继续装载，
 * §6.2）；单 server entry 违规 → 仅该 entry skip+告警（§7.2.2 隔离边界）。
 * 路径围栏（§4.1）：plugin.json/SKILL.md/tools.json/sse 之外被读路径解析符号链接
 * 后必须仍在插件根内，越界 → 拒绝/跳过。
 *
 * 官方身份校验（P0-3 身份脚手架，基线 §2.4；判定实现在 [[OfficialPackages]]）：
 * `nebflow-` 前缀 = 官方保留 namespace —— 该前缀的包**必须在分发内置官方允许列表中且目录
 * 内容 digest 逐字相等**，否则拒载（`OFFICIAL_IMPERSONATION`，登记在 digest 之后、内容面判定
 * 之前）。非保留前缀的包不经本闸。拒载走**同一**装载错误面（WARN / 段尾缺席注记 / 健康摘要
 * `[load-failed]` / `listWithRejected`），不新增第四种错误面。
 *
 * 内容面判定（**无审批批 2026-09-13**，作者令「装了就是信任」）：**在位即信任**
 * （default-allow）+ **点名封禁**（deny-list）。判定顺序（[[PluginRegistry.loadPlugin]]
 * 末尾，勿交换）：① 命中 `nebflow.json → plugins.revoked.<name> = {at, by, reason}`
 * ⇒ `TrustStatus.Blocked`（不进目录 / 拒装载 / 在飞 MCP 停）；② 否则 ⇒
 * `TrustStatus.Trusted`（扫到即受信）。
 *
 * 审批记录 `plugins.trust.<name> = {"sha256":<目录内容树 digest>,"approvedAt":..,
 * "scope":"all","files":{relPath:sha256}}` **不再决定装载**，只剩两个用途：① 审计
 * （面板「变更摘要」逐文件 diff 的数据源）；② **seed 覆盖仲裁基准**
 * （[[PluginRegistry.trustRecordDigest]] ⇒ `SeedService.reconcilePlugin` 的「干净快照」
 * 判据）。**12 条存量记录零改写、零迁移**（本批不做任何数据动作）。
 *
 * 内容变更（目录 digest ≠ 记录 digest）**不再拦装载** ⇒ 降级为**非拦截可见性**
 * （`PluginDef.contentChanged`）：① REST `GET /plugins` 字段 `contentChanged`；
 * ② 目录段尾注记（[[PluginRegistry.renderCatalog]]）；③ 启动/重扫健康摘要
 * （[[PluginRegistry.healthSummary]]）。
 * 被封禁的包：不进目录、`resolve` 返 Left（闸 A/B/C/E 拒）、在飞 MCP ≤30s 停（闸 D）。
 *
 * 扫描节奏（§B.3）：进程内 mtime 缓存——目录树任一 mtime 变化即全量重扫
 * （对齐 skill「改后即时生效」机制）；spawn/NodeEdit 校验路径每次走 list/resolve
 * 天然新鲜。⚠️ 封禁表在 `nebflow.json` 里（不在 plugins/ 树内）⇒ 封禁/解封写面必须
 * 显式失效该缓存（[[PluginBlockPolicy]] 已接）。
 *
 * 装载可见性（可见性批 2026-09-10，P1 静默缩容；无审批批 2026-09-13 口径更新）：
 * 装载失败 / 封禁都会让包从 Plugin Catalog 消失，此前只有逐包 WARN、目录静默缩容。
 * 现在两条聚合出口：①目录段尾缺席注记（[[PluginRegistry.renderCatalog]] 单点，分发器
 * 注入段与 REST GET /plugins/catalog 同字节）；②启动/重扫健康摘要
 * （[[PluginRegistry.healthSummary]] / [[PluginRegistry.logHealthSummary]]）。两者都只加
 * 可见性——装载校验与内容面判定语义不受影响。
 */
object PluginRegistry:

  private val logger = NebflowLogger.forName("nebflow.plugin")

  /** 插件根目录（rebrand/测试 setDataRoot 均生效）。 */
  private def pluginsDir: os.Path = PathUtil.dataRoot / "plugins"

  /**
   * §B.6 固定安全集：plugin 只能授予既有 builtin 工具且限于白名单——
   * 不能发明新工具、不能授予编排类（Mail/NodeEdit 等永不进白名单，
   * 角色边界由 §C.1 静态矩阵守住）。R2「一个 Mail 统一」（2026-09-12）后
   * 原举例的 `Task` 已退役、`Mail` 是唯一消息原语——本条覆盖此前相关指令。
   *
   * 2026-09-10 作者裁定（Pop 收归 Nebula 专属）：Pop 移出白名单——插件再授予
   * 通道关闭（否则「第三方包声明 org.nebflow/tools:["Pop"]」可绕过
   * AgentCore.NebulaExclusiveTools 的剥离面，把 Pop 发回任意节点）。实测对既有
   * 插件零影响：全部 plugin.json 与 org.nebflow/tools.json 无一授予 builtin
   * 工具（证据见 pop-nebula-exclusive 批 plugin-tools-scan 留档）。
   */
  val BuiltinToolWhitelist: Set[String] = Set("WebSearch", "WebFetch", "Curl")

  /**
   * 引擎工具分发白名单（browser-verbs-p0 插件分发裁定，作者 2026-11-22）：插件经
   * `extensions["org.nebflow/engine-tools"]` 声明的引擎侧工具（实现在引擎内，如浏览器
   * 九动词）。仅白名单内名字被采纳；越界名字装载层告警并丢弃（同 BuiltinToolWhitelist
   * 的防声明逃逸语义）。授权 = 项目派发挂载该插件（PluginMcpManager.acquire 产出的
   * `plugin_<p>_engine` 前缀来源），不进 agent 默认工具面。
   */
  /**
   * 按插件分域的引擎工具表（单点）：插件名 → 允许它声明的引擎工具集。授权按**挂载的那个插件**
   * 逐个落地——挂载 browser-use 只得浏览器九动词，挂载 computer-use 只得桌面动词
   * （观测六动词＋写类五动词＋录制两动词，cu-write-gate 批 2026-12-02／cu-stage2 P2；
   * 写类执行前另有写类门：确认卡/审计/熔断/全局开关默认关，见 DesktopWriteGate），互不串授。
   * （分域修复回灌自 feat/desktop-observe-p0 8f3521b6a，修 engineGrantFor 整表串授。）
   */
  val EngineToolsByPlugin: Map[String, Set[String]] = Map(
    "browser-use" -> nebflow.core.tools.BrowserVerbNames.All.toSet,
    "computer-use" ->
      (nebflow.core.tools.DesktopVerbNames.All ++ nebflow.core.tools.DesktopWriteVerbNames.All ++
        nebflow.core.tools.DesktopRecordVerbNames.All).toSet
  )

  /** 全部引擎工具名（并集；仅作参考，授权一律经 [[engineGrantFor]] 按插件）。 */
  val EngineToolWhitelist: Set[String] = EngineToolsByPlugin.values.flatten.toSet

  /** 引擎工具前缀来源的保留服务名（serverId = `plugin_<p>_engine`，无子进程）。 */
  val EngineServerName: String = "engine"

  /**
   * 挂载态授权判据（单点，纯函数）：会话的 plugin 前缀来源含 `plugin_<p>_engine` ⇒ 授予该插件
   * 在 [[EngineToolsByPlugin]] 中的工具集；未挂载或插件未登记 ⇒ 空集（默认工具面无引擎工具名）。
   */
  def engineGrantFor(pluginServerIds: List[String]): Set[String] =
    val suffix = "_" + EngineServerName
    pluginServerIds.iterator
      .filter(_.endsWith(suffix))
      .flatMap(id => EngineToolsByPlugin.get(id.stripPrefix("plugin_").stripSuffix(suffix)))
      .flatten
      .toSet

  /**
   * §5.2 canonical manifest $schema（Agent Plugins 1.0.0）。缺失/非 canonical
   * → 拒载（required + 客户端只识别 canonical 值，§5.2/§5.3）。
   */
  val CanonicalSchema = "https://agent-plugins.org/schemas/1.0.0/plugin.schema.json"

  /**
   * §7.2.1 canonical mcp.json $schema。缺失/非 canonical → MCP 组件 invalid
   * （插件继续装载其余组件，§6.2 边界）。
   */
  val CanonicalMcpSchema = "https://agent-plugins.org/schemas/1.0.0/mcp.schema.json"

  /**
   * canvas-media 批（2026-10-05，OD-2=V-C）：viewer 贡献声明是**小体积控制面**——
   * 超过该字节上限就不再内联（降级 warn + viewerContributions=None，插件继续装载）。
   * 大件（wasm/渲染脚本）必须走执行体资产路由 /api/plugin-assets/<name>/…，
   * 禁撑大 GET /api/plugins（前端每 6s 轮询一次，重传面随声明体积线性涨）。
   */
  val MaxViewerDeclarationBytes: Int = 32 * 1024

  /**
   * §5.2 闭合 schema 十一字段（capability 系 dispatcher-ctx 批新增后注释未同步，
   * 2026-09-10 顺手修正；其余能力走 extensions 命名空间）。描述单源批
   * （作者 2026-09-10 09:30 裁定）：`capability` 键转 deprecated——登记在本集合
   * 使存量包仍带该键不报错、不触发 unknown-field 告警（向后兼容），但读取/承载/
   * 渲染逻辑全部退役（PluginDef 无此字段），description 是唯一描述源。
   */
  private val KnownManifestKeys = Set(
    "$schema",
    "name",
    "version",
    "description",
    "type",
    "projects",
    "capability",
    "author",
    "homepage",
    "repository",
    "license",
    "keywords",
    "useWhen",
    "extensions"
  )

  /**
   * §9.1 客户端必须注入 stdio 子进程的两个占位变量；plugin mcp.json env 声明
   * 同名键 → entry invalid（schema propertyNames.not）。
   */
  val PluginPlaceholderEnvKeys: Set[String] = Set("PLUGIN_ROOT", "PLUGIN_DATA")

  /**
   * mcp.json 单个 server entry 的**已知字段集**（unknown-field 告警的白名单）。
   *
   * 缺陷②（2026-11-02）：此集此前只有 `type/command/args/env/cwd/url/headers`，
   * 于是 `timeoutMs`（本引擎 R3 扩展字段，= [[nebflow.shared.McpServerConfig.timeoutMs]]
   * 的 per-server tools/call 上限）在装载层被 report-and-ignore 丢掉 /api/plugins
   * 报 `unknown field 'timeoutMs' ignored`，插件面永远拿不到 600s 调用预算。
   * `timeoutMs` 自此为受控的引擎扩展键：解析 + 透传（见 validateServerEntry），
   * 其余未知键仍是 report-and-ignore。
   */
  val McpEntryKnownFields: Set[String] =
    Set("type", "command", "args", "env", "cwd", "url", "headers", "timeoutMs")

  /**
   * §B.3 红标启发式：凭据类 env 键名（仅红标提示，不拒载——信任门审批清单的
   * 「审什么」辅助，非装载规则）。
   */
  val CredentialKeyPattern: Regex = "(?i)(passw(or)?d|secret|token|api.?key|access.?key|private.?key|credential|auth)".r

  /**
   * §B.3 红标启发式：command 指向 shell / 网络类可执行（设计文档「command 指向
   * curl|sh 类」）。
   */
  val ShellLikeCommands: Set[String] =
    Set(
      "sh",
      "bash",
      "zsh",
      "dash",
      "ksh",
      "csh",
      "tcsh",
      "pwsh",
      "powershell",
      "cmd",
      "curl",
      "wget",
      "nc",
      "ncat",
      "netcat",
      "telnet",
      "ssh"
    )

  // ── 数据模型 ──────────────────────────────────────────────

  enum PluginType(val wireName: String):
    case Project extends PluginType("project")
    case Bot extends PluginType("bot")

  object PluginType:

    def parse(raw: String): Option[PluginType] =
      raw.trim.toLowerCase match
        case "project" => Some(Project)
        case "bot" => Some(Bot)
        case _ => None

  final case class PluginSkill(
    id: String, // <plugin>/<skill>
    name: String,
    description: String,
    path: String // SKILL.md 绝对路径
  )

  /**
   * 内容面可用性（2026-09-13 作者令「装了就是信任」后**唯一**的两个取值）：
   * - [[TrustStatus.Trusted]] = **在位即信任**（`loadPlugin` 扫到即受信）+ 未被封禁；
   * - [[TrustStatus.Blocked]] = 命中封禁面（`plugins.revoked.<name>`，deny-list）。
   * 全部下游闸（A/B/C/E/D）、目录过滤链、面板清单都只问 [[TrustStatus.trusted]]，
   * 故「在位即信任」与「点名封禁」两件事共用这一条链、零分叉。
   */
  sealed trait TrustStatus extends Product with Serializable:
    def trusted: Boolean

  object TrustStatus:

    /**
     * `approvedAt` = 审批记录时刻（无记录 ⇒ 0——记录**不再决定装载**，只作审计；
     * seed 覆盖仲裁基准走 `trustRecordDigest`，与这里无关）。
     */
    final case class Trusted(approvedAt: Long, digest: String) extends TrustStatus:
      val trusted = true

    /** 封禁（deny-list）：`at`/`by`/`reason` 来自 `plugins.revoked.<name>`。 */
    final case class Blocked(at: Long, by: String, reason: String) extends TrustStatus:
      val trusted = false

  /**
   * 注册表条目（§B.3 产出结构）。author 为渲染字符串（§5.4 author object 的
   * name/email/url 摘要）；homepage/repository/license/keywords 为 §5.4 元数据
   * 字段（协议符合度批新增，供审批清单完整渲染）。描述单源批（2026-09-10）：
   * PluginDef 不再承载 capability（字段退役，manifest 键 deprecated 容忍见
   * KnownManifestKeys）——description 是唯一描述源。
   */
  final case class PluginDef(
    name: String,
    version: String,
    description: String,
    author: String,
    homepage: String = "",
    repository: String = "",
    license: String = "",
    keywords: List[String] = Nil,
    /**
     * 双模式批（2026-10-28 · 设计 §7 插件三层规范）：description 增量键——
     * 「何时该用本包」的一句陈述，分配问对面（CatalogEntry 行）随行渲染。
     * **容忍读法**：缺键 = None（旧行逐字节）；值类型错 = 忽略（非 fatal，
     * 装载不受扰——增量键永不变成拒载面）。
     */
    useWhen: Option[String] = None,
    skills: List[PluginSkill],
    mcpServers: Map[String, McpServerConfig],
    toolsExtension: List[String],
    /**
     * canvas-media 批（2026-10-05，OD-3=K-1）：org.nebflow/viewers.json 的解析内容
     * （原样 JSON object，schema 归前端渲染器注册表面——服务端不做深校验）。
     * 声明了但解析失败 / 非 object / 超 [[MaxViewerDeclarationBytes]] ⇒ None +
     * 告警（组件级降级，插件继续装载，与 mcp.json 组件 invalid 同一 §6.2 边界）；
     * 未声明且无默认文件 ⇒ None（非错误）。
     */
    viewerContributions: Option[Json] = None,
    digest: String,
    fileCount: Int,
    warnings: List[String],
    trust: TrustStatus,
    dir: String,
    /**
     * **非拦截可见性**（2026-09-13 无审批批）：目录内容与审批记录 digest 不符
     * （= 「内容已变更」）。**不拦装载**（在位即信任），只喂三处可见性：API 字段
     * `contentChanged` / 目录段尾注记 / 启动健康摘要。无审批记录 ⇒ false
     * （无可比对基准，不是「变更」）。
     */
    contentChanged: Boolean = false,
    /**
     * browser-verbs-p0 插件分发（作者 2026-11-22）：插件声明的引擎侧工具（已经
     * [[EngineToolWhitelist]] 过滤）。非空 ⇒ 挂载该插件即授予这些工具（经
     * `plugin_<p>_engine` 前缀来源），缺键 = Nil（旧插件逐字节不变）。
     */
    engineTools: List[String] = Nil,
    /** Bot 型插件分类（2026-12-07）：`Project`（默认，向后兼容所有老插件）或 `Bot`（专用于创建/分配给 Bot）。 */
    pluginType: PluginType = PluginType.Project,
    /** Bot 型插件专用提示词声明（`extensions["org.nebflow/bot"].prompt`）。 */
    botPrompt: Option[String] = None,
    /** Bot 型插件专用能力声明列表（`extensions["org.nebflow/bot"].capabilities`）。 */
    botCapabilities: List[String] = Nil,
    /** manifest `plugin.json` 中声明的默认归属项目列表（缺省 Nil = 通用插件）。 */
    manifestProjects: List[String] = Nil,
    /**
     * 有效归属项目列表（持久化 `plugins.projects.<name>` 优先，否则回落 `manifestProjects`；
     * 非 Bot 插件空列表 = 通用插件，非空 = 项目型插件）。
     */
    projects: List[String] = Nil
  )

  /** 插件作用域标识：`bot` | `project` | `general`。 */
  def scopeOf(p: PluginDef): String =
    if p.pluginType == PluginType.Bot then "bot"
    else if p.projects.nonEmpty then "project"
    else "general"

  /**
   * 审批清单条目（§B.3 面板渲染数据源）：元信息 + §5.4 元数据 + skills 摘要 +
   * mcp（env 键名打码值）+ tools 申请 + 信任状态 + 红标项（flags）+ 变更摘要
   * （changeSummary，与上次审批版本逐文件 diff——§B.3 审批清单格式表后两行）。
   */
  /**
   * Mechanistic built-in origin check (no hardcoded package list):
   * true iff the package is shipped in the built-in `seed/plugins/` resource tree
   * (`OfficialPackages.allowlist()`) OR its provenance ledger records
   * `kind == official` / `via == seed | official`.
   */
  def isBuiltin(name: String): Boolean =
    OfficialPackages.allowlist().contains(name) ||
      (PluginSourceLedger.query(name) match
        case PluginSourceLedger.Known(entry) =>
          entry.kind == PluginSourceLedger.Kind.Official ||
          entry.via == PluginSourceLedger.Via.Seed ||
          entry.via == PluginSourceLedger.Via.Official
        case PluginSourceLedger.UnknownSource(_) => false)

  def approvalManifest(p: PluginDef): Json =
    Json.obj(
      "name" -> p.name.asJson,
      "version" -> p.version.asJson,
      "description" -> p.description.asJson,
      "builtin" -> isBuiltin(p.name).asJson,
      "type" -> p.pluginType.wireName.asJson,
      "projects" -> p.projects.asJson,
      "scope" -> scopeOf(p).asJson,
      "author" -> p.author.asJson,
      "homepage" -> p.homepage.asJson,
      "repository" -> p.repository.asJson,
      "license" -> p.license.asJson,
      "keywords" -> p.keywords.asJson,
      "useWhen" -> p.useWhen.asJson,
      "digest" -> p.digest.asJson,
      "fileCount" -> p.fileCount.asJson,
      // 无审批批（2026-09-13）三字段（面板/CLI/复核共用契约）：
      //  - `trusted` = 内容面可用（在位即信任 ∧ 未被封禁）——无记录包首扫即 true；
      //  - `blocked` = 命中封禁面（deny-list，独立命名空间 `plugins.revoked`）；
      //  - `contentChanged` = 内容与审批记录不符（**非拦截**，仅可见性）。
      "trusted" -> p.trust.trusted.asJson,
      "blocked" -> (p.trust match
        case TrustStatus.Blocked(_, _, _) => true
        case _ => false
      ).asJson,
      "contentChanged" -> p.contentChanged.asJson,
      "trust" -> (p.trust match
        case TrustStatus.Trusted(at, d) =>
          Json.obj("status" -> "trusted".asJson, "approvedAt" -> at.asJson, "digest" -> d.asJson)
        case TrustStatus.Blocked(at, by, reason) =>
          Json.obj(
            "status" -> "blocked".asJson,
            "blockedAt" -> at.asJson,
            "blockedBy" -> by.asJson,
            "reason" -> reason.asJson
          )),
      // 令 1 拆面（2026-09-12）：派发面状态随清单下发——面板开关据此渲染
      // （`enabled=false` 只是「禁未来派发」，不是内容未受信）。
      "dispatch" -> Json.obj(
        "enabled" -> PluginDispatchPolicy.effective(p.name, p.trust.trusted).asJson,
        "authorEnabled" -> PluginDispatchPolicy.authorEnabled(p.name).asJson,
        "transitionActive" -> PluginDispatchPolicy.transitionActive(p.name, System.currentTimeMillis()).asJson,
        "reason" -> (if !p.trust.trusted then
                       "Plugin is blocked (deny-list) — unblock it to use it again: POST /api/plugins/" + p.name + "/unblock."
                     else if PluginDispatchPolicy.effective(p.name, trusted = true) then ""
                     else
                       "Disabled for new dispatches by the author — in-flight nodes keep their plugin grant. " +
                         s"Re-enable via the panel switch, POST /api/plugins/${p.name}/enable, or CLI 'stand plugin enable ${p.name}'."
        ) .asJson
      ),
      "skills" -> p.skills
        .map(s =>
          Json.obj("id" -> s.id.asJson, "description" -> s.description.asJson, "preview" -> previewLines(s.path).asJson)
        )
        .asJson,
      "mcpServers" -> p.mcpServers.map { case (n, c) =>
        Json.obj(
          "server" -> n.asJson,
          "transport" -> (if c.command.isDefined then "stdio"
                          else if c.url.isDefined then "streamable-http"
                          else "none") .asJson,
          "command" -> c.command.asJson,
          "args" -> c.args.asJson,
          "url" -> c.url.asJson,
          "envKeys" -> c.env.map(_.keys.toList).getOrElse(Nil).asJson // 值打码：只出键名（§B.3 红标项）
        )
      }.asJson,
      "toolsExtension" -> p.toolsExtension.asJson,
      "engineTools" -> p.engineTools.asJson,
      "bot" -> (if p.pluginType == PluginType.Bot || p.botPrompt.isDefined || p.botCapabilities.nonEmpty then
                  Json.obj("prompt" -> p.botPrompt.asJson, "capabilities" -> p.botCapabilities.asJson)
                else Json.Null),
      // canvas-media 批（2026-10-05，OD-2=V-C）：viewer 贡献声明（小体积控制面）
      // 随本清单**内联**下发；执行体资产另走令牌化静态路由
      // /api/plugin-assets/<name>/…（StaticRoutes.pluginAssetsRoutes，token 必带）。
      // 封禁包**永不内联**（fail-closed：第三方面内容不发给已点名封禁的包）——
      // 前端按 `blocked` 字段过滤的既有面（B5）不变，这里是服务端同向兜底。
      "viewerContributions" -> (if p.trust.trusted then p.viewerContributions.asJson else Json.Null),
      "warnings" -> p.warnings.asJson,
      "flags" -> approvalFlags(p).asJson,
      "changeSummary" -> changeSummary(p)
    )

  /**
   * §B.3 审批清单红标项：无 author / 无 version（元信息行）；env 凭据类键名、
   * command 指向 shell|curl 类（mcp 行）。skills 提示词启发式扫描为设计文档
   * 「后续可加」项——非 1.0.0 必需，不实现（对照表申报）。
   * 安全批（2026-10-29 ④a）：凭据类键名的红标启发对 **`${secret:…}` 指针形态**
   * 不触发——值是 secrets 库的引用不是明文凭据（红标降为兜底：非指针明文值照旧
   * 红标）；malformed 半截指针已在装载层拒（不达此处）。
   */
  private def approvalFlags(p: PluginDef): List[String] =
    val fs = mutable.ListBuffer[String]()
    if p.version.isEmpty then fs += "manifest has no version field"
    if p.author.isEmpty then fs += "manifest has no author field"
    p.mcpServers.foreach { case (n, c) =>
      c.env.getOrElse(Map.empty).toList.sortBy(_._1).foreach { (k, v) =>
        val isSecretPointer = SecretEnvPointer.matches(v)
        if CredentialKeyPattern.findFirstIn(k).isDefined && !isSecretPointer then
          fs += s"mcp server '$n': env key '$k' looks like a credential — review carefully"
        if isSecretPointer then
          fs += s"mcp server '$n': env key '$k' resolves from the secrets store at start (name-only here)"
      }
      c.command.foreach { cmd =>
        val base = cmd.split('/').last
        if ShellLikeCommands.contains(base) then
          fs += s"mcp server '$n': command '$base' is a shell/network binary — review carefully"
      }
    }
    fs.toList

  end approvalFlags

  /**
   * §B.3 变更摘要：与上次审批版本的逐文件 diff（首审 = new-install；已审批且
   * 未变 = unchanged；有变化 = changed + added/removed/modified）。审批记录无
   * files 快照（协议符合度批之前的旧记录）→ 降级为 digest 级比对并注明。
   */
  private def changeSummary(p: PluginDef): Json =
    trustRecord(p.name) match
      case None => Json.obj("kind" -> "new-install".asJson)
      case Some(rec) =>
        val current = fileManifest(os.Path(p.dir))
        rec.files match
          case None =>
            Json.obj(
              "kind" -> "changed".asJson,
              "note" -> "approval record predates file-level snapshots — digest-level comparison only".asJson,
              "digestMatches" -> (rec.sha256 == p.digest).asJson
            )
          case Some(approved) =>
            val added = (current.keySet -- approved.keySet).toList.sorted
            val removed = (approved.keySet -- current.keySet).toList.sorted
            val modified = approved.keySet
              .intersect(current.keySet)
              .toList
              .sorted
              .filter(k => approved(k) != current(k))
            if added.isEmpty && removed.isEmpty && modified.isEmpty then Json.obj("kind" -> "unchanged".asJson)
            else
              Json.obj(
                "kind" -> "changed".asJson,
                "added" -> added.asJson,
                "removed" -> removed.asJson,
                "modified" -> modified.asJson
              )

        end match

  private val skillPreviewCache = new java.util.concurrent.ConcurrentHashMap[String, (Long, String)]()

  private def previewLines(path: String, n: Int = 20): String =
    try
      val p = os.Path(path)
      val mtime = os.mtime(p)
      val key = s"$path:$n"
      val cached = skillPreviewCache.get(key)
      if cached != null && cached._1 == mtime then cached._2
      else
        val raw = os.read(p)
        val body =
          if raw.trim.startsWith("---") then
            raw.trim.indexOf("---", 3) match
              case i if i > 0 => raw.trim.substring(i + 3).trim
              case _ => raw
          else raw
        val lines = body.linesIterator.toList
        val res = if lines.size <= n then body else lines.take(n).mkString("\n") + "\n…"
        skillPreviewCache.put(key, (mtime, res))
        res
    catch case _: Exception => "(unreadable)"

  // ── digest（目录内容树，确定性）────────────────────────────

  /**
   * SHA-256 目录内容树 digest：按相对 POSIX 路径排序，逐文件喂入
   * "relPath\0<bytes>\0"。路径含文件名字段（manifest name 不参与判定——改
   * plugin.json 任何字段都会变 digest，version bump 即重审）。
   */
  def computeDigest(dir: os.Path): Either[String, (String, Int)] =
    if !os.isDir(dir) then Left(s"not a directory: $dir")
    else
      try
        val files = os.walk(dir).filter(os.isFile).toList.sortBy(relPath(dir, _))
        val md = MessageDigest.getInstance("SHA-256")
        files.foreach { f =>
          md.update(s"${relPath(dir, f)}\u0000".getBytes("UTF-8"))
          md.update(os.read.bytes(f))
          md.update("\u0000".getBytes("UTF-8"))
        }
        Right((md.digest().map("%02x".format(_)).mkString, files.size))
      catch case e: Exception => Left(s"digest computation failed: ${e.getMessage}")

  /** §B.3 变更摘要用的逐文件 sha256 快照（relPath → hex）。 */
  private def fileManifest(dir: os.Path): Map[String, String] =
    try
      os.walk(dir)
        .filter(os.isFile)
        .toList
        .flatMap { f =>
          try Some(relPath(dir, f) -> sha256Hex(os.read.bytes(f)))
          catch case _: Exception => None
        }
        .toMap
    catch case _: Exception => Map.empty

  private def sha256Hex(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map("%02x".format(_)).mkString

  private def relPath(root: os.Path, f: os.Path): String =
    f.relativeTo(root).toString

  /**
   * §4.1 路径围栏：路径解析符号链接后必须仍在插件根内（越界 → false）。
   * 用于所有「按插件作者提供的路径读文件」的入口。不存在的路径无 symlink
   * 逃逸面（toRealPath 会 NoSuchFile）→ 降级为词法归一判定（E2E 取证修复：
   * 声明式 extensions 路径先存在性后围栏，不可把缺失文件误判为逃逸）。
   *
   * canvas-media 批（2026-10-05）起 public：gateway 的 /api/plugin-assets
   * 静态资产路由的**终防围栏**复用这同一条判定（单一 judge，禁第二套实现）。
   */
  def containedUnder(root: os.Path, p: os.Path): Boolean =
    try
      val real = java.nio.file.Paths.get(p.toString).toRealPath()
      val rootReal = java.nio.file.Paths.get(root.toString).toRealPath()
      real.startsWith(rootReal)
    catch
      case _: java.nio.file.NoSuchFileException =>
        try
          val norm = java.nio.file.Paths.get(p.toString).normalize()
          val rootNorm = java.nio.file.Paths.get(root.toString).normalize()
          norm.startsWith(rootNorm)
        catch case _: Exception => false
      case _: Exception => false

  /**
   * §5.5 插件名约束：1-64 字符；a-z 0-9 - . ；首尾必须是字母数字；禁止
   * 连续 `--` 或 `..`。
   */
  def validPluginName(n: String): Boolean =
    n.nonEmpty && n.length <= 64 &&
      n.forall(c => c.isDigit || (c >= 'a' && c <= 'z') || c == '-' || c == '.') &&
      n.headOption.exists(c => c.isDigit || (c >= 'a' && c <= 'z')) &&
      n.lastOption.exists(c => c.isDigit || (c >= 'a' && c <= 'z')) &&
      !n.contains("--") && !n.contains("..")

  // ── 扫描 ──────────────────────────────────────────────

  /**
   * mtime 缓存（进程内）：目录树（根 + 子树全部目录**与文件**）的绝对路径 mtime
   * 快照。文件内容修改只变文件自身 mtime（父目录 mtime 不动）→ 签名必须含文件，
   * 否则「改动即重审」（§B.8-3）会在缓存命中路径上漏检。键 = 绝对路径。
   */
  private case class Cache(sig: List[(String, Long)], removed: Set[String], snapshot: Snapshot)
  private val cache = new java.util.concurrent.atomic.AtomicReference[Option[Cache]](None)

  /**
   * 一次全量扫描的完整产出：可装载条目（含**被封禁**项——面板/审计需要看到 deny-list
   * 命中者及其 block 元数据；无审批批 2026-09-13 后条目面不再有「待审」形态，受信与否
   * 只取决于「盘上在位 ∧ 未被封禁」）+ 拒载清单（§B.2 左值）。可见性批（2026-09-10 P1
   * 静默缩容）：拒载清单与条目同缓存，目录缺席注记 / 启动健康摘要 / 渲染共用同一次扫描
   * （单点、零重复装载）。
   */
  private final case class Snapshot(plugins: List[PluginDef], rejected: List[(String, String)])

  private val TreeSigSkipDirs = Set(
    "plugins-backups",
    ".git",
    "node_modules",
    "__pycache__",
    ".venv",
    "venv",
    "target",
    ".stand"
  )

  private def treeSig(dir: os.Path): List[(String, Long)] =
    try
      val root = dir.toNIO
      if !java.nio.file.Files.isDirectory(root) then Nil
      else
        val buf = List.newBuilder[(String, Long)]
        java.nio.file.Files.walkFileTree(
          root,
          new java.nio.file.SimpleFileVisitor[java.nio.file.Path]:
            override def preVisitDirectory(
              d: java.nio.file.Path,
              attrs: java.nio.file.attribute.BasicFileAttributes
            ): java.nio.file.FileVisitResult =
              val name = Option(d.getFileName).map(_.toString).getOrElse("")
              if d != root && (TreeSigSkipDirs.contains(name) || name.startsWith(".")) then
                java.nio.file.FileVisitResult.SKIP_SUBTREE
              else
                buf += ((d.toString, attrs.lastModifiedTime().toMillis))
                java.nio.file.FileVisitResult.CONTINUE

            override def visitFile(
              file: java.nio.file.Path,
              attrs: java.nio.file.attribute.BasicFileAttributes
            ): java.nio.file.FileVisitResult =
              buf += ((file.toString, attrs.lastModifiedTime().toMillis))
              java.nio.file.FileVisitResult.CONTINUE

            override def visitFileFailed(
              file: java.nio.file.Path,
              exc: java.io.IOException
            ): java.nio.file.FileVisitResult = java.nio.file.FileVisitResult.CONTINUE
        )
        buf.result().sortBy(_._1)
    catch case _: Exception => Nil

  /**
   * 全量扫描唯一实现（缓存：目录树 mtime 签名未变则复用上次产出）。
   *
   * 卸载出册过滤（2026-10-29 卸载批）：`plugins.removed` 命中者**整体消失**——
   * 不在 plugins 也不在 rejected（卸载 = 移除出册，不是拒载也不是封禁；面板/CLI/
   * 目录/resolve 全部视同未安装）。`nebflow.json` 的变化不在目录树 mtime 签名内
   * ⇒ 写面（[[PluginRemovePolicy]]）负责失效缓存，读面每次扫描现读表（廉价）。
   * 过滤在拒载 WARN 打点之前 ⇒ 已卸载包不再刷「rejected」日志（出册 = 零声音）。
   *
   * 扫描器加固（插件分发与生命周期协议升级草案 §9 A 行，2026-11-16）：**点目录与
   * `plugins-backups` 排除**（[[scanExcluded]]——备份不是候选，整体隐身：不进 plugins
   * 也不进 rejected）；**重复身份全拒**（两个目录同 manifest 名 ⇒ 双双拒载点名全部
   * 冲突目录，他包不受牵连）。排除先于装载 ⇒ 备份里的同名拷贝不形成第二候选。
   *
   * standref 指针面（切换封口批 2026-11-30）：`<stem>.standref` 指针文件指向
   * plugins-versions 下完整版本树——同名真目录影没（不构成第二候选）；悬空/坏
   * 指针/stem 错配 = 显式拒载列名（绝不静默跳过）；缓存签名含可解析目标树（版本
   * 树在 plugins/ 之外 ⇒ 签名追加段，翻转/变动即重扫）。协议标记见
   * [[ensureProtocolMarker]]（引擎写、CLI 只读——缺标记 = CLI 走 legacy 两步 rename）。
   *
   * provenance 回填挂载点（P1 源引用批，§2.4）：**首次扫描产出**后跑一次存量回填
   * （[[runProvenanceBackfill]]，一次性闸；幂等——已记账零改写、绝不改包目录字节）。
   * 挂在这里而不是 boot 主流程：扫描是所有读面（catalog / 面板 / resolve / 健康摘要）的
   * 共同入口，且此刻 `plugins/` 已解析出全部包与 digest（回填输入齐备）。一次性闸保证
   * 进程内只跑一次（缓存命中路径同样经过本挂钩，CAS 消耗后即 no-op）；空盘（plugins/
   * 缺席且零包）**不消耗闸**——首次真实读到包清单的那次扫描才是回填时机。
   * 回填失败绝不阻塞读面（异常吞掉 + WARN，同「损坏账本降级不崩」纪律）。
   */
  private def snapshot(): IO[Snapshot] =
    IO.blocking {
      ensureProtocolMarker() // 能力自述尽力而为（失败仅告警，绝不阻塞扫描）
      if !os.isDir(pluginsDir) then Snapshot(Nil, Nil)
      else
        val removed = PluginRemovePolicy.removedNames()
        val entries = os.list(pluginsDir).toList
        val (dirEntries, otherEntries) = entries.partition(p => os.isDir(p))
        // standref 指针候选：`<stem>.standref` 常规文件；同名真目录整体影没（迁移
        // 残骸不构成第二候选、不触发重名全拒——排除先于装载，与备份排除同款）。
        val sidecars = otherEntries
          .filter(p => os.isFile(p) && p.last.endsWith(StandrefSuffix))
          .sortBy(_.last)
        val sidecarStems = sidecars.map(p => p.last.stripSuffix(StandrefSuffix)).toSet
        val subDirs = dirEntries
          .sortBy(_.last)
          .filterNot(d => removed(d.last))
          .filterNot(d => scanExcluded(d.last)) // 备份/点目录整体隐身（先于装载与重名检测）
          .filterNot(d => sidecarStems.contains(d.last)) // 指针在场 = 真目录影没
        // 缓存签名：plugins 树 + 每个**可解析**指针目标的完整树（版本树在 plugins/
        // 之外 ⇒ 追加段；悬空目标贡献空段——目标出现/消失签名必变 ⇒ 重扫；指针
        // 文件自身在 plugins 树内 ⇒ 翻转即重扫）。
        val sidecarResolved = sidecars.map(sc => sc -> resolveSidecarTarget(sc))
        val full = treeSig(pluginsDir) ++
          sidecarResolved.flatMap { case (_, r) => r.fold(_ => Nil, t => treeSig(t)) }
        cache.get match
          case Some(c) if c.sig == full && c.removed == removed => c.snapshot
          case _ =>
            val dirLoaded = subDirs.map(d => loadPlugin(d))
            val sidecarLoaded = sidecarResolved.flatMap { case (sc, resolved) =>
              val stem = sc.last.stripSuffix(StandrefSuffix)
              if removed(stem) then Nil // 卸载出册（墓碑按指针名过滤 = 整体消失）
              else
                List(resolved match
                  case Left(err) => Left(stem -> err)
                  case Right(target) =>
                    loadPlugin(target) match
                      case Right(defn) if defn.name != stem =>
                        Left(
                          stem -> (s"standref pointer stem '$stem' does not match target manifest " +
                            s"name '${defn.name}' — pointer name must equal the target identity")
                        )
                      case Right(defn) => Right(defn)
                      case Left((_, reason)) => Left(stem -> s"standref target rejected: $reason"))
            }
            val loaded = dirLoaded ++ sidecarLoaded
            // 重复身份全拒（§9 A 行）：两个目录同 manifest 名 ⇒ 双双拒载点名全部冲突目录
            // （ambiguous identity——重名解析不可猜），他包不受牵连。目录名 ≠ manifest 名
            // 仅告警的旧口径（2026-11-16 安全债务：原样备份放进 plugins/ 会形成第二个
            // 同名候选）在身份面升级为全拒；排除先于装载 ⇒ 备份里的同名拷贝不触发本面。
            val loadedPlugins = loaded.collect { case Right(p) => p }
            val ambiguousNames = loadedPlugins.groupBy(_.name).collect { case (n, ps) if ps.size > 1 => n }.toSet
            val dupRejects =
              loadedPlugins.filter(p => ambiguousNames.contains(p.name)).groupBy(_.name).toList.sortBy(_._1).map {
                (name, ps) =>
                  name -> (s"duplicate identity: manifest name '$name' claimed by multiple directories " +
                    s"[${ps.map(p => os.Path(p.dir).last).sorted.mkString(", ")}] — all copies rejected (ambiguous identity, resolve to a single directory)")
              }
            val snap = Snapshot(
              plugins = loadedPlugins.filterNot(p => ambiguousNames.contains(p.name)),
              rejected = loaded.collect { case Left((n, r)) => n -> r } ++ dupRejects
            )
            snap.rejected.foreach { case (n, r) => logger.warnSync(s"Plugin '$n' rejected: $r") }
            cache.set(Some(Cache(full, removed, snap)))
            snap
        end match
    }.flatMap(snap => backfillOnce(snap).as(snap))

  /**
   * 扫描面排除（§9 A 行「备份目录排除」）：点目录（编辑器/.DS_Store 类噪声、历史形态的
   * `.` 前缀备份）与 `plugins-backups`（update 腿备份根误入 plugins/ 的形态）**整体
   * 隐身**——不进 plugins 也不进 rejected（备份不是候选，不刷拒载告警）。
   */
  private def scanExcluded(dirName: String): Boolean =
    dirName.startsWith(".") || dirName == "plugins-backups"

  // ── standref 指针面（生产切换读写封口批 2026-11-30，#3475 续席）────────────
  //
  // 背景：Windows 上 CLI 换装是两步 rename 独占窗（dest → stage，staged → dest），
  // dest 短暂缺席 ~10–20ms；缺席窗内新会话 spawn 走 resolve → PLUGIN_NOT_FOUND
  // 显式拒绝（#3463 隔离真实引擎实证，零静默但不零失败）。本面给写侧一条**从不
  // 触碰在位树**的受支持换装路径：
  //
  //   plugins/<stem>.standref            常规文件指针（JSON：v/target/version/at）
  //   plugins-versions/<stem>/<ver>/<stem>/  完整不可变版本树（plugins/ 之外）
  //
  // 换装 = 写新版本树 → 原子替换指针文件（同卷 os.replace/MoveFileEx 语义）。
  // 在位树从不 rename ⇒ 缺席窗结构性不存在；换装不再被目录占用拒绝；写者中途
  // 崩溃后指针要么指旧要么指新（两者都完整），回滚 = 再翻一次指针。扫描侧识别
  // 指针（本文件）；不识 .standref 的旧引擎整体无感（指针文件非目录、版本树在
  // plugins/ 之外）⇒ CLI 经协议标记（[[ensureProtocolMarker]]——引擎写、CLI 只读）
  // 协商：标记在场 = 指针模式，缺/坏 = legacy 两步 rename。新旧引擎各自完整，
  // 无半支持态。

  /** 指针文件后缀：`plugins/<stem>.standref`；stem 必须与目标 manifest name 逐字相等（错配 = 显式拒载）。 */
  val StandrefSuffix: String = ".standref"

  /** 版本树根（数据根下、plugins/ 之外——旧引擎与旧扫描整体无感）。 */
  val StandrefVersionsDir: String = "plugins-versions"

  /** 引擎能力自述标记（数据根下）：扫描时补写一次（尽力而为，失败仅告警）。CLI **只读**。 */
  private def protocolMarkerPath: os.Path = PathUtil.dataRoot / ".stand-plugins-protocol.json"

  private val ProtocolMarkerContent: String = """{"protocol":"stand-plugins/1","standref":true}"""

  private def ensureProtocolMarker(): Unit =
    try if !os.isFile(protocolMarkerPath) then os.write(protocolMarkerPath, ProtocolMarkerContent, createFolders = true)
    catch
      case e: Exception =>
        logger.warnSync(
          s"stand-plugins protocol marker write failed (${e.getClass.getSimpleName}: ${e.getMessage}) " +
            "- CLI installers stay on the legacy swap path; registry scanning is unaffected"
        )

  /**
   * standref 指针解析（单点，扫描装载与缓存签名共用）。Left = 显式拒因（指针坏 /
   * 越界 / 悬空——**绝不静默跳过**，拒载列名上浮面板与 CLI）。
   */
  private def resolveSidecarTarget(sidecar: os.Path): Either[String, os.Path] =
    def fail(msg: String): Either[String, os.Path] = Left(msg)
    def parse(raw: String): Either[String, os.Path] =
      io.circe.parser.parse(raw) match
        case Left(err) => fail(s"standref pointer unreadable (invalid JSON: ${err.message})")
        case Right(json) =>
          json.asObject.flatMap(_.apply("target")).flatMap(_.asString) match
            case None => fail("standref pointer missing string field 'target'")
            case Some(rel) =>
              try
                val target = PathUtil.dataRoot / os.SubPath(rel)
                if !target.startsWith(PathUtil.dataRoot) then fail(s"standref pointer target escapes data root: $rel")
                else if !os.isDir(target) then
                  fail(s"standref pointer dangling: target $rel missing (explicit rejection, never a silent skip)")
                else Right(target)
              catch
                case _: Exception =>
                  fail(s"standref pointer target is not a safe relative path: $rel")

    // 读侧有界重试：翻转 = 内核级原子替换，但并发 open 撞上替换的微秒级内核窗会
    // 得到瞬时 PermissionError/FileNotFound（NTFS 实测）。重试只覆盖 **IO 层瞬时
    // 失败**——读成功后的内容解析零重试（坏内容 = 确定性拒载，绝不静默；os.replace
    // 原子性 ⇒ 读者只见完整旧/新内容，撕裂读不可能）。有界（4×15ms）耗尽 = 显式
    // 拒因上浮（绝不静默跳过，也绝不把瞬态误判缓存成拒载真相）。
    def attempt(n: Int): Either[String, os.Path] =
      try parse(os.read(sidecar))
      catch
        case e: Exception if n < 3 =>
          Thread.sleep(15)
          attempt(n + 1)
        case e: Exception =>
          fail(
            s"standref pointer unreadable (${e.getClass.getSimpleName}: ${e.getMessage}) " +
              s"after ${n + 1} attempts under concurrent flip"
          )
    attempt(0)

  // ── provenance 存量回填（P1 源引用批；首查一次，幂等）──────────────────
  // 判据与写面全部在 [[PluginSourceLedger]]（单点）；此处只负责「何时跑」与「失败不阻塞」。

  /** 一次性闸：进程内首次扫描产出后跑一次；测试钩子可复位。 */
  private val backfillGate = new java.util.concurrent.atomic.AtomicBoolean(false)

  /** 回填覆盖（**仅测试**）：换槽位即可断言「首查触发一次」。生产恒 `None`。 */
  private val backfillOverride =
    new java.util.concurrent.atomic.AtomicReference[Option[List[PluginDef] => PluginSourceLedger.BackfillReport]](None)

  private def backfillOnce(snap: Snapshot): IO[Unit] =
    if snap.plugins.isEmpty && snap.rejected.isEmpty then IO.unit // 空盘不消耗闸（首次真实读到包清单才回填）
    else if !backfillGate.compareAndSet(false, true) then IO.unit
    else
      IO.blocking(runProvenanceBackfill(snap.plugins)).void.handleErrorWith { e =>
        IO.delay(
          logger.warnSync(
            s"plugin provenance backfill failed (${e.getClass.getSimpleName}: ${e.getMessage}) — " +
              "packages without a ledger entry stay unknown-source; installation and loading are unaffected"
          )
        )
      }

  /**
   * 存量回填入口（唯一实现 = [[PluginSourceLedger.backfill]]）：boot 或首查时对已装包
   * 幂等回填 provenance（seed 树内 ⇒ via=seed + 当前 digest 基线 pin；seed 外 ⇒ via=local），
   * **绝不改包目录任何字节**。public 以便 spec 直接驱动同一条实现（不经一次性闸）。
   */
  def runProvenanceBackfill(output: List[PluginDef]): PluginSourceLedger.BackfillReport =
    backfillOverride.get().getOrElse(PluginSourceLedger.backfill)(output)

  /** 回填覆盖设置（**仅测试**；传 None 恢复真实现）。 */
  def setProvenanceBackfillForTest(
    f: Option[List[PluginDef] => PluginSourceLedger.BackfillReport]
  ): Unit = backfillOverride.set(f)

  /** 复位一次性闸（**仅测试**：同一进程内验证「第二次扫描不再回填」）。 */
  def resetProvenanceBackfillGate(): Unit = backfillGate.set(false)

  /** 全量注册表（含**被封禁**项——面板/审计需要看到 deny-list 命中者及其 block 元数据）。 */
  def scan(): IO[List[PluginDef]] = snapshot().map(_.plugins)

  /** 审批清单渲染数据：全部插件 + 拒载原因（同缓存快照，与 scan 同源同时点）。 */
  def listWithRejected(): IO[(List[PluginDef], List[(String, String)])] =
    snapshot().map(snap => (snap.plugins, snap.rejected))

  /**
   * 解析单个插件（内容面校验入口）。Left = 拒绝原因（包不存在 / **被封禁**）。
   *
   * 无审批批（2026-09-13 作者令「装了就是信任」）：装载不再要求人工审批记录 ⇒ 本方法
   * 只剩两种 Left。「封禁」（deny-list，`plugins.revoked`）是唯一的点名阻止手段——
   * 错误文案指向**存在的动作**（unblock），不再出现 `never approved (default-deny)`
   * 与 approve 指引（无审批下那是死路）。
   */
  def resolve(name: String): IO[Either[String, PluginDef]] =
    scan().map { all =>
      all.find(_.name == name) match
        case None =>
          Left(
            s"Plugin '$name' not found in registry (scan ${all.size} plugin(s)). " +
              s"Check the directory name under ${PathUtil.dataRootRenderValue}/plugins/. (PLUGIN_NOT_FOUND)"
          )
        case Some(p) if !p.trust.trusted =>
          val reason = p.trust match
            case TrustStatus.Blocked(_, _, r) => r
            case _ => "blocked"
          Left(
            s"Plugin '$name' is BLOCKED (deny-list: $reason). " +
              s"A blocked package is refused everywhere (no load, no dispatch, in-flight MCP stopped). " +
              s"Unblock it if intended: Plugin panel, REST POST /api/plugins/$name/unblock, " +
              "or CLI 'stand plugin unblock $name'. (PLUGIN_BLOCKED)"
          )
        case Some(p) => Right(p)
    }

  /**
   * 内容面可用性查询（**令 1 拆面** 2026-09-12 引入，无审批批 2026-09-13 口径更新）：
   * 该包是否存在且内容面可用（= `resolve` 的正脸，不含任何派发许可判定）。
   * 在位即信任后 = 「装载成功 ∧ 未被封禁」；派发面单点
   * `PluginDispatchPolicy.effective(name, trusted)` 以此为唯一输入——两面唯一耦合点。
   */
  def contentTrusted(name: String): IO[Boolean] =
    scan().map(_.find(_.name == name).exists(_.trust.trusted))

  // ── 单插件装载（§B.2 装载校验规则 + Agent Plugins 1.0.0 §4-§8）───────

  private def loadPlugin(dir: os.Path): Either[(String, String), PluginDef] =
    val name0 = dir.last
    val warnings = mutable.ListBuffer[String]()

    // 未知顶层条目 → 宽容跳过 + 告警（§B.8-5；LICENSE/CHANGELOG 等杂项文件同样走此规则）。
    // canvas-media 批（2026-10-05，OD-3=K-1）：org.nebflow/ 允许子条目扩为
    // tools.json + viewers.json——漏扩会让贡献**静默失效**（告警假绿，蓝图 §6.4 硬前置）。
    // Plugin.md 补扩（卫生批 2026-10-28，六-1 欠账清偿）：作者令 2026-10-21
    // 「plugin.md = 插件必要文件机制」后，包根第五件已是协议正字（注入面
    // PluginInjection 读包根 Plugin.md、validator KNOWN_ROOT_ENTRIES 同批收录）
    // ——装载器 known-set 此前未扩，21 个在装包每包常驻一条
    // `ignored unknown entry 'Plugin.md'` forward-compat 告警。此处收进正字
    // `Plugin.md`（恰一文件、逐字命名，与 validator 镜像逐字一致）；小写
    // `plugin.md` 不收——注入面回退同认，但装载面维持「正字」纪律，与
    // validator C11b 的改名提示同向。
    val known = PluginPackagingSpec.KnownRootEntries
    os.list(dir).foreach { e =>
      val n = e.last
      if !known.contains(n) then warnings += s"ignored unknown entry '$n' (forward-compat: skipped)"
      else if n == "org.nebflow" && os.isDir(e) then
        os.list(e).foreach { f =>
          if f.last != "tools.json" && f.last != "viewers.json" then
            warnings += s"ignored unknown org.nebflow entry '${f.last}'"
        }
    }

    // manifest（plugin.json 必需，§5.1；路径围栏 §4.1）
    val nsDir = dir / "org.nebflow"
    val manifestPath = dir / "plugin.json"
    // 无 return 的早退守卫（DisableSyntax.noReturns，2026-09-25）：err 按名传递，
    // 守卫不通过才求值——与原 `if ... then return Left(...)` 的求值时序一致。
    def pass(ok: Boolean, err: => (String, String)): Either[(String, String), Unit] =
      if ok then Right(()) else Left(err)

    for
      _ <- pass(os.isFile(manifestPath), name0 -> "missing plugin.json manifest")
      _ <- pass(
        containedUnder(dir, manifestPath),
        name0 -> "plugin.json resolves outside the plugin root (symlink escape, §4.1 containment)"
      )
      json <- io.circe.parser
        .parse(os.read(manifestPath))
        .left
        .map(err => name0 -> s"plugin.json unparseable: ${err.message}")
      _ <- pass(json.isObject, name0 -> "plugin.json must contain a top-level object (§5.2)")
      c = json.hcursor
      // 未知 manifest 字段 → 宽容忽略 + 告警（§5.2/§B.8-5 前向兼容：报告且忽略、继续装载）
      _ = json.asObject.foreach { obj =>
        obj.keys
          .filterNot(KnownManifestKeys.contains)
          .foreach(k => warnings += s"ignored unknown manifest field '$k' (forward-compat: skipped)")
      }

      // $schema：必填 + canonical（§5.2/§5.3——客户端只识别 canonical 值，
      // 不支持声明的版本 → 拒绝并报告 unsupported version）
      schema = c.downField("$schema").as[String].toOption.getOrElse("")
      _ <- pass(schema.nonEmpty, name0 -> "manifest missing required field '$schema' (§5.3)")
      _ <- pass(
        schema == CanonicalSchema,
        name0 ->
          (s"unsupported Agent Plugins version: '$schema' is not the canonical 1.0.0 identifier " +
            s"($CanonicalSchema) — client MUST reject (§5.2) (PLUGIN_SCHEMA_UNSUPPORTED)")
      )

      // name：必填 + §5.5 命名约束（违反 = manifest invalid → 拒载）
      nameOpt = c.downField("name").as[String].toOption.map(_.trim).filter(_.nonEmpty)
      _ <- pass(nameOpt.nonEmpty, name0 -> "manifest missing required field 'name' (§5.3)")
      pname = nameOpt.get
      _ <- pass(
        validPluginName(pname),
        name0 ->
          (s"manifest name '$pname' violates §5.5 constraints (1-64 chars; a-z 0-9 - .; " +
            "alphanumeric start/end; no consecutive '--' or '..') (PLUGIN_NAME_ILLEGAL)")
      )
      // 目录名 ≠ manifest name → 以 manifest 为准并告警（防止引用歧义）
      _ = if pname != name0 then
        warnings += s"manifest name '$pname' differs from directory name '$name0' — using manifest name"

      // §5.4 元数据字段：类型校验（违反 = fatal）；version 语义（审计项 2）：
      // 协议明示 MUST NOT 因非 semver 拒载（semver 仅 RECOMMENDED）→ 不做
      // 格式约束，仅经 digest 纳入信任摘要（version bump 即重审）。
      version <- stringField(c, "version").left.map(err => name0 -> err)
      description <- stringField(c, "description").left.map(err => name0 -> err)
      // capability：描述单源批（2026-09-10）退役——不再读取不再承载（deprecated
      // 键经 KnownManifestKeys 登记而宽容装载，见集合注释）
      homepage <- stringField(c, "homepage").left.map(err => name0 -> err)
      repository <- stringField(c, "repository").left.map(err => name0 -> err)
      license <- stringField(c, "license").left.map(err => name0 -> err)
      keywordsOpt <- c
        .downField("keywords")
        .as[Option[List[String]]]
        .left
        .map(_ => name0 -> "manifest field 'keywords' must be an array of strings (§5.4)")
      keywords = keywordsOpt.getOrElse(Nil)
      // 双模式批（2026-10-28 · 设计 §7）：description 增量键 useWhen——**容忍读法**
      // （缺键 = None；值类型错 = 忽略不致命，增量键永不成为拒载面）。
      useWhen = c.downField("useWhen").as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty)
      pluginType =
        c.downField("type").as[Option[String]] match
          case Right(None) => PluginType.Project
          case Right(Some(raw)) if raw.trim.isEmpty => PluginType.Project
          case Right(Some(raw)) =>
            PluginType.parse(raw) match
              case Some(pt) => pt
              case None =>
                warnings += s"manifest field 'type' has unknown value '${raw.trim}' — defaulting to 'project'"
                PluginType.Project
          case Left(_) =>
            warnings += "manifest field 'type' must be a string ('project' or 'bot') — defaulting to 'project'"
            PluginType.Project
      manifestProjects =
        c.downField("projects").as[Option[List[String]]] match
          case Right(Some(ps)) => PluginProjectScopePolicy.normalize(ps)
          case Right(None) => Nil
          case Left(_) =>
            warnings += "manifest field 'projects' must be an array of strings — defaulting to general"
            Nil
      effectiveProjects =
        if pluginType == PluginType.Bot then Nil
        else PluginProjectScopePolicy.effectiveProjects(name0, manifestProjects)
      botExt = c.downField("extensions").downField("org.nebflow/bot")
      botPrompt =
        if botExt.succeeded then
          botExt.downField("prompt").as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty)
        else None
      botCapabilities =
        if botExt.succeeded then
          botExt
            .downField("capabilities")
            .as[Option[List[String]]]
            .toOption
            .flatten
            .map(_.map(_.trim).filter(_.nonEmpty).distinct)
            .getOrElse(Nil)
        else Nil
      // §5.4 author object：仅 name/email/url 三个 string 字段（其余字段或
      // 值类型 → manifest invalid → 拒载）；渲染为可读字符串供审批清单。
      author <- c.downField("author").as[Option[Json]] match
        case Left(_) =>
          Left(name0 -> "manifest field 'author' must be an object with optional name/email/url strings (§5.4)")
        case Right(None) => Right("")
        case Right(Some(a)) =>
          a.asObject match
            case None =>
              Left(name0 -> "manifest field 'author' must be an object with optional name/email/url strings (§5.4)")
            case Some(obj) =>
              val bad = obj.keys.filterNot(Set("name", "email", "url")).nonEmpty ||
                obj.toMap.exists { case (k, v) => Set("name", "email", "url")(k) && v.asString.isEmpty }
              if bad then Left(name0 -> "manifest field 'author' allows only name/email/url string fields (§5.4)")
              else Right(renderAuthor(obj))

      // skills/（§7.1：一级子目录含精确命名 SKILL.md 的常规文件 = 一个 skill；
      // 缺失 → 非错误；存在但非目录 → 组件 invalid + 继续（§6.2））
      skillsDir = dir / "skills"
      skills =
        if !os.exists(skillsDir) then Nil
        else if !os.isDir(skillsDir) then
          warnings += s"component location 'skills' is not a directory — component invalid, skipped (§6.2)"
          Nil
        else
          os.list(skillsDir).filter(os.isDir).toList.sortBy(_.last).flatMap { sd =>
            val f = sd / "SKILL.md"
            if !os.isFile(f) then
              warnings += s"skills/${sd.last} has no SKILL.md — skipped (§7.1)"
              None
            else if !containedUnder(dir, f) then
              warnings += s"skills/${sd.last}/SKILL.md resolves outside the plugin root — skill skipped (§4.1 containment)"
              None
            else
              readConformantSkill(sd, f) match
                case Some(s) => Some(s.copy(id = s"$pname/${sd.last}"))
                case None =>
                  warnings += s"skills/${sd.last} skipped — SKILL.md frontmatter missing required 'name'/'description' (agentskills.io via §7.1)"
                  None
          }

      // mcp.json（§7.2.1 闭合 schema；组件级违规 → MCP 组件 invalid，插件继续）
      mcpServers =
        val mcpPath = dir / "mcp.json"
        if !os.exists(mcpPath) then Map.empty
        else if !os.isFile(mcpPath) then
          warnings += s"component location 'mcp.json' is not a regular file — component invalid, skipped (§6.2)"
          Map.empty
        else if !containedUnder(dir, mcpPath) then
          warnings += s"mcp.json resolves outside the plugin root — component invalid, skipped (§4.1)"
          Map.empty
        else parseMcpJson(mcpPath, dir, warnings)

      // org.nebflow/tools.json（或 manifest extensions 声明的文件名。声明值语义
      // 按 §B.2/§8：相对 org.nebflow/ 命名空间目录解析为主（扩展目录内容归命名
      // 空间自有），兼容插件根相对形态；两处均围栏校验（§4.1））
      toolsPath =
        val declared = c.downField("extensions").downField("org.nebflow/tools").as[String].toOption
        declared match
          case Some(rel) =>
            val nsRel =
              try Some(nsDir / os.SubPath(rel))
              catch case _: Exception => None
            val rootRel =
              if rel.startsWith("./") then resolvePluginRelative(dir, rel)
              else resolvePluginRelative(dir, s"./$rel")
            List(nsRel, rootRel).flatten.find(p => os.isFile(p) && containedUnder(dir, p)) match
              case Some(p) => Some(p)
              case None =>
                warnings += s"extensions 'org.nebflow/tools' declared '$rel' but no readable file under org.nebflow/ or plugin root — tools extension ignored"
                None
          case None =>
            val d = nsDir / "tools.json"
            if !os.isFile(d) then None
            else if !containedUnder(dir, d) then
              warnings += s"org.nebflow/tools.json resolves outside the plugin root — tools extension ignored (§4.1)"
              None
            else Some(d)
        end match
      toolsExtension <- toolsPath match
        case None => (Right(Nil): Either[(String, String), List[String]])
        case Some(p) if !containedUnder(dir, p) =>
          warnings += s"tools.json resolves outside the plugin root — tools extension ignored (§4.1)"
          (Right(Nil): Either[(String, String), List[String]])
        case Some(p) =>
          io.circe.parser.parse(os.read(p)) match
            case Left(err) =>
              warnings += s"tools.json unparseable (${err.message}) — tools extension ignored"
              (Right(Nil): Either[(String, String), List[String]])
            case Right(tjson) =>
              tjson.hcursor.downField("tools").as[List[String]] match
                case Right(tools) =>
                  val illegal = tools.filterNot(BuiltinToolWhitelist.contains)
                  if illegal.nonEmpty then
                    Left(
                      pname ->
                        (s"org.nebflow/tools requests non-whitelisted tool(s): ${illegal.mkString(", ")}. " +
                          s"Allowed builtin tools: ${BuiltinToolWhitelist.toList.sorted.mkString(", ")} (§B.6). (PLUGIN_TOOLS_ILLEGAL)")
                    )
                  else (Right(tools): Either[(String, String), List[String]])
                case Left(err) =>
                  warnings += s"tools.json decode failed (${err.getMessage}) — tools extension ignored"
                  (Right(Nil): Either[(String, String), List[String]])

      // 引擎工具声明（browser-verbs-p0 插件分发裁定 2026-11-22）：
      // extensions["org.nebflow/engine-tools"] = ["browser_open", ...]（内联数组）。
      // 越界名字告警 + 丢弃（不拒载，组件级降级）；缺键 = Nil。
      engineTools =
        c.downField("extensions").downField("org.nebflow/engine-tools").as[List[String]] match
          case Right(ts) =>
            // 按本插件的分域表校验（越界 = 声明了别的插件的工具名 或 未登记名）
            val allowed = EngineToolsByPlugin.getOrElse(pname, Set.empty[String])
            val illegal = ts.filterNot(allowed.contains)
            if illegal.nonEmpty then
              warnings += s"org.nebflow/engine-tools requests non-whitelisted engine tool(s) for '$pname': ${illegal.mkString(", ")} — dropped (ENGINE_TOOL_ILLEGAL)"
            ts.filter(allowed.contains)
          case Left(_) => Nil

      // org.nebflow/viewers.json（canvas-media 批 2026-10-05，OD-3=K-1）：manifest
      // `extensions["org.nebflow/viewers"]` 声明文件名（字符串，与 org.nebflow/tools
      // 同形态——K-1 零 schema 变更）；未声明时回落 org.nebflow/viewers.json。
      // 解析语义照 toolsPath：org.nebflow/ 命名空间相对为主、插件根相对兼容，
      // 两处均围栏校验（§4.1）。组件级违规（解析失败 / 非 object / 超内联上限）
      // → 告警 + 无贡献，插件继续装载（§6.2 边界，与 mcp.json 组件 invalid 同法）。
      viewersPath =
        val declared = c.downField("extensions").downField("org.nebflow/viewers").as[String].toOption
        declared match
          case Some(rel) =>
            val nsRel =
              try Some(nsDir / os.SubPath(rel))
              catch case _: Exception => None
            val rootRel =
              if rel.startsWith("./") then resolvePluginRelative(dir, rel)
              else resolvePluginRelative(dir, s"./$rel")
            List(nsRel, rootRel).flatten.find(p => os.isFile(p) && containedUnder(dir, p)) match
              case Some(p) => Some(p)
              case None =>
                warnings += s"extensions 'org.nebflow/viewers' declared '$rel' but no readable file under org.nebflow/ or plugin root — viewer contribution ignored"
                None
          case None =>
            val d = nsDir / "viewers.json"
            if !os.isFile(d) then None
            else if !containedUnder(dir, d) then
              warnings += s"org.nebflow/viewers.json resolves outside the plugin root — viewer contribution ignored (§4.1)"
              None
            else Some(d)
        end match
      viewerContributions <- viewersPath match
        case None => (Right(None): Either[(String, String), Option[Json]])
        case Some(p) =>
          val size = os.size(p)
          if size > MaxViewerDeclarationBytes then
            warnings +=
              s"viewers.json is $size bytes, over the $MaxViewerDeclarationBytes-byte inline declaration cap — viewer contribution ignored (serve heavy executor assets via /api/plugin-assets, not the control plane)"
            (Right(None): Either[(String, String), Option[Json]])
          else
            io.circe.parser.parse(os.read(p)) match
              case Left(err) =>
                warnings += s"viewers.json unparseable (${err.message}) — viewer contribution ignored"
                (Right(None): Either[(String, String), Option[Json]])
              case Right(vjson) if !vjson.isObject =>
                warnings += s"viewers.json must contain a top-level object — viewer contribution ignored"
                (Right(None): Either[(String, String), Option[Json]])
              case Right(vjson) =>
                (Right(Some(vjson)): Either[(String, String), Option[Json]])

      // 装载校验（裁定 12）：skills 与 mcp 至少其一（Bot 型插件亦允许声明 bot prompt/capabilities 或工具扩展）
      hasBotContent =
        pluginType == PluginType.Bot && (botPrompt.nonEmpty || botCapabilities.nonEmpty || toolsExtension.nonEmpty || engineTools.nonEmpty)
      _ <- pass(
        skills.nonEmpty || mcpServers.nonEmpty || hasBotContent,
        pname -> "plugin has neither skills/ nor mcp.json — nothing to allocate (refused at load)"
      )

      digested <- computeDigest(dir).left.map(err => pname -> err)
      digest = digested._1
      fileCount = digested._2

      // 官方身份装载层闸（P0-3 官方包身份脚手架；基线 §2.4；验收 BU A3）：
      // `nebflow-` 前缀 = 官方保留 namespace —— 前缀匹配但 digest ∉ 分发内置官方允许列表
      // ⇒ 拒载（`OFFICIAL_IMPERSONATION`）。本闸**必须在装载层**：拒绝先于可用（拒载的包
      // 不进 registry ⇒ 不可分配、不可装载、resolve ⇒ PLUGIN_NOT_FOUND）。
      // 非保留前缀的包不经本闸 ⇒ 第三方包判定路径逐字不变（对照臂）。
      // 位置在 digest 之后：判定输入 = **目录内容 digest**（不是名字本身），故必须在
      // `computeDigest` 之后；拒载理由里带上两个短 digest 供人工核对。
      _ <- pass(
        OfficialPackages.admits(pname, digest),
        pname -> OfficialPackages.rejectionReason(pname, digest)
      )

      // 内容面判定（无审批批，2026-09-13 作者令「装了就是信任」）：
      //   ① **先查封禁（deny）**：`plugins.revoked.<name>` 命中 ⇒ Blocked（指名阻止）；
      //   ② **再默认受信（allow）**：扫到即 Trusted —— 审批记录**不再决定装载**
      //      （`plugins.trust` 只作审计 + seed 覆盖仲裁基准 `trustRecordDigest`）。
      // 顺序不可交换（设计硬约束 R4：封禁是 default-allow 下唯一的点名止损手段）。
      // 内容变更（digest 漂移）= **非拦截可见性**（`contentChanged`），不改变 trust。
      trustRec = trustRecord(pname)
      contentChanged = trustRec.exists(_.sha256 != digest)
      trust = PluginBlockPolicy.entryFor(pname) match
        case Some(b) => TrustStatus.Blocked(at = b.at, by = b.by, reason = b.reason)
        case None => TrustStatus.Trusted(approvedAt = trustRec.map(_.approvedAt).getOrElse(0L), digest = digest)
    yield PluginDef(
      name = pname,
      version = version,
      description = description,
      author = author,
      homepage = homepage,
      repository = repository,
      license = license,
      keywords = keywords,
      useWhen = useWhen,
      skills = skills,
      mcpServers = mcpServers,
      toolsExtension = toolsExtension,
      viewerContributions = viewerContributions,
      digest = digest,
      fileCount = fileCount,
      warnings = warnings.toList,
      trust = trust,
      dir = dir.toString,
      contentChanged = contentChanged,
      engineTools = engineTools,
      pluginType = pluginType,
      botPrompt = botPrompt,
      botCapabilities = botCapabilities,
      manifestProjects = manifestProjects,
      projects = effectiveProjects
    )
    end for
  end loadPlugin

  /**
   * §5.4 string 元数据字段：present 必须是 string（类型违规 = manifest invalid，
   * fatal）；absent → ""。
   */
  private def stringField(c: io.circe.HCursor, field: String): Either[String, String] =
    c.downField(field).as[Option[String]] match
      case Right(v) => Right(v.getOrElse(""))
      case Left(_) => Left(s"manifest field '$field' must be a string (§5.4)")

  /** §5.4 author object → 可读字符串："Name <email> (url)"（缺省段略）。 */
  private def renderAuthor(obj: JsonObject): String =
    def s(k: String): String = obj(k).flatMap(_.asString).getOrElse("")
    val name = s("name")
    val email = s("email")
    val url = s("url")
    List(
      if name.nonEmpty then name else "",
      if email.nonEmpty then s"<$email>" else "",
      if url.nonEmpty then s"($url)" else ""
    ).filter(_.nonEmpty).mkString(" ")

  /**
   * agentskills.io 一致性门（§7.1 skip+report）：frontmatter 须含非空 name 与
   * description。
   */
  private def readConformantSkill(dir: os.Path, f: os.Path): Option[PluginSkill] =
    try
      val fm = frontmatter(os.read(f))
      val name = extractField(fm, "name").map(_.trim).filter(_.nonEmpty)
      val desc = extractField(fm, "description").map(_.trim).filter(_.nonEmpty)
      (name, desc) match
        case (Some(n), Some(d)) => Some(PluginSkill(id = "", name = n, description = d, path = f.toString))
        case _ => None
    catch case _: Exception => None

  /**
   * §7.2.1 mcp.json 闭合 schema：{$schema(canonical), mcpServers(object)} 顶层；
   * 缺失/非 canonical $schema、mcpServers 缺失/非 object → MCP 组件整体 invalid
   * （告警 + 无 MCP，插件继续装载，§6.2 边界）；未知顶层字段 → 告警 + 忽略
   * （前向兼容）。server entry 逐条校验（§7.2.2 隔离边界：单条违规只跳该条）。
   */
  private def parseMcpJson(
    mcpPath: os.Path,
    dir: os.Path,
    warnings: mutable.ListBuffer[String]
  ): Map[String, McpServerConfig] =
    io.circe.parser.parse(os.read(mcpPath)) match
      case Left(err) =>
        warnings += s"mcp.json unparseable (${err.message}) — MCP component invalid, skipped (§7.2.1)"
        Map.empty
      case Right(j) if !j.isObject =>
        warnings += s"mcp.json must be a JSON object — MCP component invalid, skipped (§7.2.1)"
        Map.empty
      case Right(j) =>
        val c = j.hcursor
        j.asObject.foreach { obj =>
          obj.keys
            .filterNot(k => k == "$schema" || k == "mcpServers")
            .foreach(k => warnings += s"mcp.json unknown top-level field '$k' ignored (forward-compat)")
        }
        val schema = c.downField("$schema").as[String].toOption.getOrElse("")
        if schema != CanonicalMcpSchema then
          warnings += s"mcp.json ${'$'}schema '$schema' is not the canonical 1.0.0 identifier " +
            "— MCP component invalid, skipped (§7.2.1)"
          Map.empty
        else
          c.downField("mcpServers").as[Map[String, Json]] match
            case Left(_) =>
              warnings += s"mcp.json missing/invalid 'mcpServers' object — MCP component invalid, skipped (§7.2.1)"
              Map.empty
            case Right(entries) =>
              // §10.1：mcp.json 与 plugin.json 的 $schema 版本须一致（同为
              // canonical 1.0.0 时天然一致——版本不同在此已拦）
              entries.toList
                .sortBy(_._1)
                .flatMap { case (sname, sj) =>
                  validateServerEntry(sname, sj, dir, warnings).map(cfg => sname -> cfg)
                }
                .toMap

        end if

  /**
   * §7.2.2 单 server entry 校验（schema 闭合变体 + 规范语义）。
   * 违规 → 告警 + 跳过该 entry（其余 entry 与组件继续）。
   */
  private def validateServerEntry(
    name: String,
    sj: Json,
    dir: os.Path,
    warnings: mutable.ListBuffer[String]
  ): Option[McpServerConfig] =
    def invalid(why: String): Option[McpServerConfig] =
      warnings += s"mcp server '$name' invalid — skipped: $why (§7.2.2)"
      None
    // 无 return 的早退守卫（DisableSyntax.noReturns，2026-09-25）：why 按名传递，
    // 守卫不通过才触发 invalid（记告警 + None）。
    def pass(ok: Boolean, why: => String): Option[Unit] =
      if ok then Some(()) else invalid(why).map(_ => ())

    /** 值绑定形态的拒绝：与 invalid 同告警、恒 None，类型随调用处显式指定。 */
    def reject[A](why: => String): Option[A] =
      invalid(why)
      None

    if !sj.isObject then invalid("entry is not an object")
    else
      val c = sj.hcursor
      // entry 内未知字段 → 告警 + 忽略（前向兼容，§7.2.2 report-and-ignore 语义）
      // `timeoutMs` 是本引擎扩展（R3 wait-timeout-fix：per-server tool-call 上限，
      // 见 McpServerConfig.timeoutMs / McpManager.connectServer），上游 1.0.0
      // mcp.schema.json 未收录——插件面在此开一个受控口子：解析 + 透传，否则
      // 插件侧永远拿不到调用预算（缺陷②：`unknown field 'timeoutMs' ignored`）。
      sj.asObject.foreach(_.keys.foreach { k =>
        if !McpEntryKnownFields.contains(k) then
          warnings += s"mcp server '$name' unknown field '$k' ignored (forward-compat)"
      })
      val tpe = c.downField("type").as[String].toOption
      tpe match
        case None => invalid("missing required 'type'")
        case Some("stdio") =>
          val cmd = c.downField("command").as[String].toOption.getOrElse("")
          for
            _ <- pass(cmd.nonEmpty, "'command' required for stdio")
            _ <- pass(
              !cmd.exists(_.isWhitespace),
              "'command' must be a single executable token (no whitespace/shell strings)"
            )
            // ./ 相对命令 → 按插件根解析为绝对路径 + 围栏（§4.1/§7.2.2）；裸名 → PATH 搜索原样保留
            resolvedCommand <-
              if !cmd.startsWith("./") then Some(cmd)
              else
                resolvePluginRelative(dir, cmd) match
                  case None => reject[String](s"'command' '$cmd' escapes the plugin root (§4.1 containment)")
                  case Some(p) => Some(p.toString)
            args <- c.downField("args").as[Option[List[String]]] match
              case Right(v) => Some(v)
              case Left(_) => reject[Option[List[String]]]("'args' must be an array of strings")
            env <- c.downField("env").as[Option[Map[String, String]]] match
              case Right(v) => Some(v)
              case Left(_) => reject[Option[Map[String, String]]]("'env' must be an object of string values")
            _ = env.foreach(_.keySet.foreach { k =>
              if PluginPlaceholderEnvKeys.contains(k) then
                warnings += s"mcp server '$name' invalid — skipped: env must not declare '${k}' (§9.1) (§7.2.2)"
            })
            _ <- if env.exists(_.keySet.exists(PluginPlaceholderEnvKeys.contains)) then None else Some(())
            // 安全批（2026-10-29 ④a）：env 值支持 `${secret:<name>}` 指针形态——值只在
            // 运行期（acquire）从 secrets 库解析，mcp.json / 审批面 / 日志永不含值
            // （SecretsStore 纪律同族）。装载层只做**语法**校验（名字段合法、指针完整）：
            // 合法指针 → 放行（缺失的 secret 到运行期才失败——secret 可后补）；含
            // `${secret:` 但非完整指针形态 → entry 拒（fail-closed：指向虚无的半截
            // 指针必然是笔误，放行 = 把垃圾值静默交给子进程）。
            _ = env.foreach { vs =>
              vs.foreach { (k, v) =>
                if v.contains(SecretEnvPointer.Marker) && !SecretEnvPointer.matches(v) then
                  warnings += s"mcp server '$name' invalid — skipped: env '$k' carries a malformed " +
                    "${secret:…} pointer (expected exactly '${secret:<name>}' with a valid secret name, §7.2.2)"
              }
            }
            _ <-
              if env.exists(_.values.exists(v => v.contains("${secret:") && !SecretEnvPointer.matches(v)))
              then None
              else Some(())
            // cwd：须为 ./ 前缀（插件相对）或 ${PLUGIN_ROOT}/${PLUGIN_DATA} 占位
            // （官方 schema pattern）；归一为占位形式，运行期（acquire）展开为绝对路径。
            cwdRaw <- c.downField("cwd").as[Option[String]] match
              case Right(v) => Some(v)
              case Left(_) => reject[Option[String]]("'cwd' must be a string")
            _ <- cwdRaw match
              case None => Some(())
              case Some(w) =>
                val ok = w.startsWith("./") || w.startsWith("${PLUGIN_ROOT}") || w.startsWith("${PLUGIN_DATA}")
                if !ok then
                  invalid(s"'cwd' '$w' must start with './', '${"$"}{PLUGIN_ROOT}' or '${"$"}{PLUGIN_DATA}'"); None
                else if w.startsWith("./") then
                  resolvePluginRelative(dir, w) match
                    case None => invalid(s"'cwd' '$w' escapes the plugin root (§4.1 containment)"); None
                    case Some(_) => Some(())
                else Some(())
            cwd = cwdRaw.map {
              case w if w.startsWith("./") => s"${"$"}{PLUGIN_ROOT}/${w.stripPrefix("./")}"
              case w => w
            }
            // 缺陷②：per-server tools/call 上限（引擎扩展键）。0/负数会让每次
            // tools/call 立刻超时 ⇒ 语义无意义，按 invalid 拒（不是告警忽略）。
            timeoutRaw <- c.downField("timeoutMs").as[Option[Long]] match
              case Right(v) => Some(v)
              case Left(_) => reject[Option[Long]]("'timeoutMs' must be an integer (milliseconds)")
            timeoutMs <-
              timeoutRaw match
                case None => Some(None)
                case Some(ms) if ms <= 0 =>
                  invalid(s"'timeoutMs' must be positive (got $ms)"); None
                case Some(ms) => Some(Some(ms))
          yield McpServerConfig(
            command = Some(resolvedCommand),
            args = args,
            env = env,
            url = None,
            headers = None,
            enabled = None,
            timeoutMs = timeoutMs,
            cwd = cwd
          )
          end for
        case Some("streamable-http") | Some("sse") =>
          val url = c.downField("url").as[String].toOption.getOrElse("")
          for
            _ <- pass(url.nonEmpty, s"'url' required for transport '${tpe.get}'")
            _ <- pass(
              validMcpUrl(url),
              "'url' must be an absolute http/https URL without userinfo or fragment; non-loopback hosts require https"
            )
            _ <-
              if tpe.get == "sse" then
                // legacy HTTP+SSE wire protocol 本客户端未实现（OPTIONAL，§7.2.2-4）：
                // MUST skip + report——显式跳过并留告警，非静默。措辞（安全批 2026-10-29
                // ④d 对齐）= 「声明合法但当前不可用」：schema 层 sse 是合法 transport
                // 声明，不可用是**本客户端的能力边界**（引导换 streamable-http）。
                warnings += s"mcp server '$name' uses transport 'sse' — declared-valid but not available " +
                  "in this client (supports stdio, streamable-http); entry skipped (§7.2.2-4)"
                None
              else Some(())
            headers <- c.downField("headers").as[Option[Map[String, String]]] match
              case Right(v) => Some(v)
              case Left(_) => reject[Option[Map[String, String]]]("'headers' must be an object of string values")
            // 缺陷②：HTTP 传输同样透传（sse/streamable-http 的 tools/call 上限）。
            timeoutRaw <- c.downField("timeoutMs").as[Option[Long]] match
              case Right(v) => Some(v)
              case Left(_) => reject[Option[Long]]("'timeoutMs' must be an integer (milliseconds)")
            timeoutMs <-
              timeoutRaw match
                case None => Some(None)
                case Some(ms) if ms <= 0 =>
                  invalid(s"'timeoutMs' must be positive (got $ms)"); None
                case Some(ms) => Some(Some(ms))
          yield McpServerConfig(
            command = None,
            args = None,
            env = None,
            url = Some(url),
            headers = headers,
            enabled = None,
            timeoutMs = timeoutMs,
            cwd = None
          )
          end for
        case Some(other) => invalid(s"unknown transport type '$other' (expected stdio | streamable-http | sse)")
      end match
    end if
  end validateServerEntry

  /**
   * §7.2.2 URL 语义：绝对 http/https；无 userinfo；无 fragment；
   * 非 loopback host 必须 https。
   */
  private def validMcpUrl(u: String): Boolean =
    try
      val uri = java.net.URI.create(u)
      val scheme = Option(uri.getScheme).getOrElse("")
      val host = Option(uri.getHost).getOrElse("")
      if !Set("http", "https").contains(scheme) then false
      else if uri.getUserInfo != null || uri.getFragment != null then false
      else if host.isEmpty then false
      else
        val loopback = host == "localhost" || host == "::1" || host == "[::1]" || host.startsWith("127.")
        if scheme == "http" then loopback else true
    catch case _: Exception => false

  private def frontmatter(content: String): String =
    val t = content.trim
    if t.startsWith("---") then
      val end = t.indexOf("---", 3)
      if end > 0 then t.substring(3, end).trim else ""
    else ""

  private def extractField(fm: String, field: String): Option[String] =
    fm.split("\n")
      .map(_.trim)
      .find(l => l.startsWith(s"$field:") || l.startsWith(s"$field :"))
      .map { l =>
        val i = l.indexOf(':'); l.substring(i + 1).trim
      }

  /** 插件相对路径（./ 前缀）→ 插件根内绝对路径；越界/非法形态 → None（§4.1）。 */
  private def resolvePluginRelative(dir: os.Path, rel: String): Option[os.Path] =
    if !rel.startsWith("./") then None
    else
      try
        val sub = os.SubPath(rel.stripPrefix("./"))
        Some(dir / sub)
      catch case _: Exception => None

  // ── 信任表读写（nebflow.json plugins.trust）──────────────────

  private case class TrustRecord(sha256: String, approvedAt: Long, files: Option[Map[String, String]])

  private def trustRecord(name: String): Option[TrustRecord] =
    readTrustTable().get(name).flatMap { j =>
      for
        sha <- j.hcursor.downField("sha256").as[String].toOption
        at = j.hcursor.downField("approvedAt").as[Long].toOption.getOrElse(0L)
        files = j.hcursor.downField("files").as[Map[String, String]].toOption
      yield TrustRecord(sha, at, files)
    }

  /**
   * 信任记录落库 digest（approve 时刻的目录 fingerprint；之后目录漂移不影响记录本身）。
   * 与 TrustStatus（现算状态；无审批批 2026-09-13 后在位即受信、漂移只降级为
   * `contentChanged` 可见性）互补——需要「approve 时刻基准」做对比仲裁的场景
   * （seed reconcile 判「用户是否改过」）用本方法。
   */
  def trustRecordDigest(name: String): Option[String] =
    trustRecord(name).map(_.sha256)

  private def readTrustTable(): Map[String, Json] =
    val configPath = PathUtil.configJsonReadPath(PathUtil.dataRoot)
    if !os.exists(configPath) then Map.empty
    else
      io.circe.parser
        .parse(os.read(configPath))
        .toOption
        .flatMap(_.hcursor.downField("plugins").downField("trust").as[Map[String, Json]].toOption)
        .getOrElse(Map.empty)

  /**
   * 审批记录写入（**无审批批后不再决定装载**，2026-09-13）：计算当前 digest +
   * 逐文件快照写入 trust 表。两个用途：① 审计（面板 `changeSummary` 逐文件 diff 的
   * 基准）；② **seed 覆盖仲裁基准**（`trustRecordDigest` ⇒ `SeedService.reconcilePlugin`
   * 的「干净快照」判据）。调用点：seed 首装 / 种子镜像刷新 / 面板 / REST / CLI。
   *
   * ⚠️ **已知代价（本批不修，设计 §3.3 ① / C5 登记）**：审批记录 = 仲裁基准 ⇒ 任何
   * approve 都会把基准前移到当前 digest，从而改变 seed reconcile 的判定结果（面板/CLI
   * 手动 approve 一个用户改过的默认集包，会让下一次 boot 的种子镜像覆盖视为「干净」）。
   * 无审批批下 approve 不再是必经动作，此风险面因此收窄但未消失。
   */
  def approve(name: String): IO[Either[String, String]] =
    scan().flatMap { all =>
      all.find(_.name == name) match
        case None => IO.pure(Left(s"Plugin '$name' not found — nothing to record"))
        case Some(p) =>
          val now = System.currentTimeMillis() / 1000L
          val files = fileManifest(os.Path(p.dir))
          writeTrustEntry(
            name,
            Json.obj(
              "sha256" -> p.digest.asJson,
              "approvedAt" -> now.asJson,
              "scope" -> "all".asJson,
              "files" -> files.asJson
            )
          ).map {
            case Right(_) =>
              cache.set(None) // 强制下个访问重扫 → contentChanged / changeSummary 刷新
              logger.infoSync(
                s"Plugin '$name' audit record refreshed (digest ${p.digest.take(12)}…, ${p.fileCount} file(s), ${files.size} file snapshot(s))"
              )
              Right(
                s"Plugin '$name' audit record recorded — digest ${p.digest.take(16)}… (version ${p.version}); " +
                  "loading is not gated by records any more (presence = trust), this record feeds the panel change summary and the seed-reconcile baseline"
              )
            case l => l.map(_ => "")
          }
    }

  /** 手动清缓存（测试钩子）。 */
  def invalidateCache(): Unit = cache.set(None)

  /**
   * §B.3 外部导入入口（P2 源化后 = 三态分派单点）：参数按 §4.1 歧义消解分派——
   * git 源 / 官方 id（`name[@version]`）/ 本地路径，见 [[PluginSourceInstall.installFromArg]]。
   * 本地目录腿逐字保留（[[installFromSync]]）；行为变化仅一处：git 源浮动 HEAD 退役
   * （设计 §4.1 裁定 + §2.2B「禁浮动 HEAD」——无 pin ⇒ 拒绝并给写法指引，GIT_PIN_REQUIRED）。
   * 同名已存在即拒（1274-1281 口径保持）；落盘即生效（在位即信任零变化）。
   */
  def installFrom(source: String): IO[Either[String, String]] =
    PluginSourceInstall.installFromArg(source)

  /** 本地目录安装腿（P1 前既有实现；由 PluginSourceInstall 的 §4.1 分类器调用）。 */
  def installFromLocalPath(source: String): IO[Either[String, String]] =
    IO.blocking(installFromSync(source))

  /** `--from <spec.json>`：三态 source spec 直读（P2；解析/安装单点在 PluginSourceInstall）。 */
  def installFromSpecJson(specJson: String): IO[Either[String, String]] =
    PluginSourceInstall.installFromSpecJson(specJson)

  private def installFromSync(source: String): Either[String, String] =
    // Staging lives in a registered evidence-temp batch (same shape as
    // RichRenderer/NfOfficeRoutes): a crashed install leaves an inactive,
    // TTL-swept batch rather than an orphaned OS temp dir.
    val batch = EvidenceTemp.createBatch("plugin-install", "local-source")
    val tmp = os.Path(batch)
    try
      val staged = tmp / "repo"
      // 本地目录腿（git 腿已升级为 pin clone 流：PluginSourceInstall.installGitPinned；
      // 无 return 的早退（DisableSyntax.noReturns，2026-09-25）：取源守卫（非目录/点路径）
      // 折为 Either，后续步骤 flatMap；finally 清理语义不变。
      val sourced: Either[String, Unit] =
        val src = os.Path(source, os.pwd)
        if !os.isDir(src) then Left(s"source is not a directory: $source")
        else
          // ── 点路径 / 祖先路径守卫（2026-09-13 批，#344 点路径）────────────────
          // 规范化后源 == cwd 自身（`.`、`./`、cwd 的绝对形式）或为 cwd 的祖先 ⇒ os.copy
          // 会把**整个工作目录**递归拷进临时目录（磁盘/耗时放大；非破坏性且 finally 清理，
          // 但退化）。字符串空判（CLI 侧 isEmpty）盖不住点路径 ⇒ 判据 = canonical 路径比对。
          if isCwdOrAncestor(src) then
            Left(
              s"refusing to install from '$source': it resolves to the current working directory (${os.pwd}) or one of its " +
                s"parents — installing it would recursively copy the whole workspace into a temp dir. Pass the plugin package " +
                "itself: a subdirectory (e.g. 'stand plugin add ./my-plugin') or an absolute path (e.g. '/path/to/my-plugin')."
            )
          else
            os.copy(src, staged, createFolders = true, mergeFolders = true, replaceExisting = true)
            Right(())
          end if
        end if
      end sourced

      sourced.flatMap { _ =>
        // manifest name 为准（§5.5 校验复用装载规则）
        val manifest = staged / "plugin.json"
        if !os.isFile(manifest) then Left("source has no plugin.json manifest — not a plugin package")
        else
          io.circe.parser.parse(os.read(manifest)) match
            case Left(err) => Left(s"source plugin.json unparseable: ${err.message}")
            case Right(json) =>
              val name = json.hcursor.downField("name").as[String].toOption.map(_.trim).filter(_.nonEmpty)
              name.filter(validPluginName) match
                case None =>
                  Left("source manifest 'name' missing or violates §5.5 constraints — refusing to install")
                case Some(pname) =>
                  val target = pluginsDir / pname
                  if os.exists(target) then
                    Left(s"Plugin '$pname' already exists at $target — refusing to overwrite (remove it first)")
                  else
                    os.makeDir.all(pluginsDir)
                    os.copy(staged, target, createFolders = true, mergeFolders = true, replaceExisting = true)
                    // 卸载批（2026-10-29）：显式重装 = 显式复职——清 `plugins.removed`
                    // 标记，否则出册过滤会把刚装好的包继续藏住（重装却看不见 = 静默
                    // 无效）。从未卸载过的包此调用为 no-op。
                    PluginRemovePolicy.reinstate(pname)
                    // provenance 账本落账（P1 源引用批；设计稿 §2.1/§2.4）：引擎唯一写点=安装路径。
                    // 账本在包目录**外**（<dataRoot>/plugin-sources/<name>.json）⇒ 硬不变量「记账不改
                    // 包 digest」（先装→记账→重算前后相等，spec 钉死）。best-effort：落账失败不回滚
                    // 安装（在位即信任零变化），该包查询面降级 unknown-source 并 WARN 留痕。
                    val planId = recordProvenance(pname, target, json, source)
                    cache.set(None)
                    logger.infoSync(
                      s"Plugin '$pname' installed from '$source' — active on next scan (presence = trust)"
                    )
                    Right(
                      s"Plugin '$pname' installed to $target — active on the next scan (presence = trust: no approval step). " +
                        planId.fold("")(id => s"Lifecycle plan $id. ") +
                        s"Block it if intended: Plugin panel, REST POST /api/plugins/$pname/revoke, or CLI 'stand plugin revoke $pname'."
                    )
                  end if
              end match
        end if
      }
    finally
      // Retire the batch first, then remove it wholesale: complete teardown
      // leaves nothing on disk, and a partially failed teardown stays inactive
      // with a valid manifest and remains TTL-sweepable.
      try EvidenceTemp.finishBatch(batch)
      catch case _: Exception => ()
      try os.remove.all(tmp)
      catch case _: Exception => ()

    end try

  end installFromSync

  /**
   * provenance 账本落账——本地目录腿（P1 源引用批；唯一写点见
   * [[PluginSourceLedger.recordInstall]]）。git/official/https 三腿的落账在
   * [[PluginSourceInstall.commitStaged]]（P2 起安装走三态管线）。
   *
   * 本腿语义：`via=local` + url 记解析后的**绝对**源路径（开发态来源可回指）。
   * 失败面：digest 现算失败 / 账本写失败都只 WARN——安装已成功（在位即信任），
   * 账本缺席的代价是该包查询面 unknown-source（诚实降级），绝不因 provenance 拒绝安装。
   */
  private def recordProvenance(
    pname: String,
    target: os.Path,
    manifest: Json,
    source: String
  ): Option[String] =
    computeDigest(target) match
      case Left(err) =>
        logger.warnSync(
          s"plugin provenance not recorded for '$pname' (digest computation failed after install: $err) — " +
            "the package stays installed; its source query degrades to unknown-source"
        )
        None
      case Right((digest, _)) =>
        val version = manifest.hcursor.downField("version").as[String].toOption.map(_.trim).getOrElse("")
        val url =
          try Some(os.Path(source, os.pwd).toString)
          catch case _: Exception => Some(source)
        PluginSourceLedger
          .recordInstall(
            name = pname,
            kind = PluginSourceLedger.Kind.Local,
            url = url,
            pin = None,
            version = version,
            digest = digest,
            via = PluginSourceLedger.Via.Local,
            meta = PluginSourceLedger.InstallMeta(validationSummary = Some("local-layout@1"))
          ) match
          case Right(entry) =>
            // 统一生命周期计划（§6.3/§9 A 行）：planId 返回给成功文案
            Some(
              PluginLifecyclePlan.planId(
                PluginLifecyclePlan.forInstall(pname, version, digest, entry.updatePolicy)
              )
            )
          case Left(err) =>
            logger.warnSync(
              s"plugin provenance recording failed for '$pname' ($err) — the package stays installed " +
                "(presence = trust); its source query degrades to unknown-source"
            )
            None

        end match

  /**
   * canonical 化后 `src` == cwd 自身或为 cwd 的**祖先** ⇒ true（该源一旦拷贝就是整个 cwd 树）。
   *
   * 规范化口径（2026-09-13 批，#344）：主判据 = `toRealPath` —— **两侧都先 canonical 化**
   * （相对基准 = `os.pwd`，因为 `os.Path(source, os.pwd)` 以 cwd 为基准解析），因此
   * 符号链接（macOS `/tmp` → `/private/tmp`）与 `.`/`..`/重复分隔符都被消除后再比对；
   * `toRealPath` 失败（权限/竞态等 IO 异常）回落 `normalize`（纯词法，仍消除
   * `.`/`./`/`..`，不解符号链接）⇒ 退化形态（点路径）仍被拦。两侧都拿不到 canonical
   * 形态（极端 IO 异常）⇒ **不拦**（保持既有行为：非破坏性拷贝 + `finally` 清理）。
   * 字符串空判（`source.isEmpty`，CLI 侧既有守卫）与 canonical 比对是两层：点路径非空串。
   * `os.Path("", os.pwd)`（空串形态，CLI 侧不可达）在规范化后同样命中本判据——那是同一
   * 判据的自然覆盖面，不是另立的第二道守卫。
   */
  private[plugin] def isCwdOrAncestor(src: os.Path): Boolean =
    (for
      cwd <- canonicalPath(os.pwd)
      s <- canonicalPath(src)
    yield cwd == s || cwd.startsWith(s)).getOrElse(false)

  private def canonicalPath(p: os.Path): Option[java.nio.file.Path] =
    try Some(p.toNIO.toRealPath())
    catch
      case _: Exception =>
        try Some(p.toNIO.normalize())
        catch case _: Exception => None

  private def writeTrustEntry(name: String, entry: Json): IO[Either[String, Unit]] =
    IO.blocking {
      mutateNebflowJson { root =>
        val plugins = root.hcursor.downField("plugins").focus.getOrElse(Json.obj())
        val trust = plugins.hcursor.downField("trust").focus.getOrElse(Json.obj())
        val newTrust = Json.fromJsonObject(
          trust.asObject.getOrElse(JsonObject.empty).add(name, entry)
        )
        val newPlugins = Json.fromJsonObject(
          plugins.asObject.getOrElse(JsonObject.empty).add("trust", newTrust)
        )
        Json.fromJsonObject(root.asObject.getOrElse(JsonObject.empty).add("plugins", newPlugins))
      }
    }

  /** 配置文件（stand.json）手术式改写：读全量 → transform → 原子写回（保留全部其他键）。 */
  private def mutateNebflowJson(transform: Json => Json): Either[String, Unit] =
    val configPath = PathUtil.configJsonReadPath(PathUtil.dataRoot)
    val writePath = PathUtil.configJsonWritePath(PathUtil.dataRoot)
    if !os.exists(configPath) then
      // 首次写：只落 plugins.trust 骨架（不伪造其他配置键）
      AtomicJson.writeSyncRestricted(writePath, transform(Json.obj()).noSpaces)
      Right(())
    else
      io.circe.parser.parse(os.read(configPath)) match
        case Left(err) => Left(s"config file unparseable — refusing to rewrite for trust update: ${err.message}")
        case Right(root) =>
          AtomicJson.writeSyncRestricted(writePath, transform(root).noSpaces)
          Right(())

  // ── 装载可见性（P1 静默缩容，2026-09-10 可见性批；无审批批 2026-09-13 口径更新）───
  // 背景：整包拒载 / 封禁 → 目录静默缩容，作者侧无任何聚合信号。本节**只加可见性**：
  // 不改装载校验、不改内容面判定、不改目录过滤链。「内容已变更」在无审批批下不再是
  // 缺席（不拦装载）⇒ 从缺席分类移到独立的**非拦截可见性**段（目录段尾注记 +
  // 健康摘要各一行 + API 字段 `contentChanged`）。

  /**
   * 目录缺席分类（可见性口径，不参与任何装载/内容面判定）。无审批批后只剩两类：
   * 装载失败 + 封禁——「从未审批」「digest 漂移」两个分类随 default-deny 一起消亡。
   */
  enum AbsenceKind(val label: String):
    /** 装载失败：manifest/校验拒载（§B.2 装载校验）。 */
    case LoadFailed extends AbsenceKind("装载失败")

    /** 封禁：命中 `plugins.revoked` deny-list（不进目录 / 拒装载 / 停飞）。 */
    case Blocked extends AbsenceKind("已封禁")

  /** 一条缺席记录：包名 + 分类 + 原因（原因文本与注册表/拒载消息同源，不另造文案）。 */
  final case class Absence(name: String, kind: AbsenceKind, reason: String)

  /**
   * 缺席清单 = 在 plugins/ 下存在、但不进 Plugin Catalog 的包：装载失败 + 封禁。
   * 分类依据权威来源（拒载左值 / 封禁表命中），不做原因字符串匹配。
   */
  private def absencesOf(snap: Snapshot): List[Absence] =
    val rejected = snap.rejected.sortBy(_._1).map { case (n, r) =>
      Absence(n, AbsenceKind.LoadFailed, r)
    }
    val blocked = snap.plugins.filterNot(_.trust.trusted).sortBy(_.name).map { p =>
      Absence(p.name, AbsenceKind.Blocked, blockedReason(p))
    }
    rejected ++ blocked

  private def blockedReason(p: PluginDef): String = p.trust match
    case TrustStatus.Blocked(at, by, reason) =>
      val who = if by.nonEmpty then s" by $by" else ""
      val why = if reason.nonEmpty then s": $reason" else ""
      s"blocked (deny-list, recorded at $at$who)$why"
    case TrustStatus.Trusted(_, _) => "" // 调用点已按 trust.trusted 过滤

  /** 「内容已变更」包名单（非拦截可见性）：装载成功、有审批记录、digest 与记录不符。 */
  private def contentChangedNames(snap: Snapshot): List[String] =
    snap.plugins.filter(_.contentChanged).map(_.name).sorted

  /** 日志用分类 slug（英文，与既有 plugin 日志行文一致）。 */
  private def kindSlug(k: AbsenceKind): String = k match
    case AbsenceKind.LoadFailed => "load-failed"
    case AbsenceKind.Blocked => "blocked"

  /**
   * 目录缺席注记（段尾聚合，唯一实现）：只出**非零**分类计数——本注记进分发器
   * prompt（Token 经济优先），包名+原因清单由启动健康摘要落日志。零缺席 → ""。
   */
  private def absenceNote(absences: List[Absence]): String =
    if absences.isEmpty then ""
    else
      val counts = AbsenceKind.values.toList
        .filter(k => absences.count(_.kind == k) > 0)
        .map(k => s"${k.label} ${absences.count(_.kind == k)}")
      s"另有 ${absences.size} 个插件未载入（${counts.mkString(" / ")}）"

  /**
   * 「内容已变更」目录段尾注记（非拦截可见性，C2 ②）：**点名**列出（内容被替换后
   * 用户/审计需要能指名核对）。无变更 → ""。
   * （2026-09-14 面板收敛批：原文「与『已关闭·禁派发』注记同款口径」已失效——那条
   * 注记已删除，被关插件在目录里完全不可见；本注记是段尾**唯一**的点名行。）
   */
  private def contentChangedNote(changed: List[String]): String =
    if changed.isEmpty then ""
    else
      s"另有 ${changed.size} 个插件内容与上次记录的版本不同（**不拦截装载**，仅提示核对）：" +
        changed.mkString(", ")

  /**
   * 启动/重扫健康摘要（P1 可见性 + 无审批批非拦截可见性）：首行 = 总包数 / 载入数 /
   * 目录可见数 / 缺席分类计数，随后逐条缺席明细（一行一条 `[分类] 包名: 原因`）与逐条
   * 内容变更明细（`[content-changed] 包名: 记录 digest → 当前 digest`）。
   * 零缺席且零内容变更 → None（干净场景零噪音）；`plugins.enabled=false` → None。
   */
  def healthSummary(): IO[Option[String]] =
    PluginsConfig.enabled.flatMap {
      case false => IO.pure(None)
      case true => snapshot().flatMap(snap => IO.blocking(healthSummaryOf(snap)))
    }

  private def healthSummaryOf(snap: Snapshot): Option[String] =
    val absences = absencesOf(snap)
    val changed = snap.plugins.filter(_.contentChanged).sortBy(_.name)
    if absences.isEmpty && changed.isEmpty then None
    else
      val visible = snap.plugins.count(_.trust.trusted)
      val counts = AbsenceKind.values.toList
        .filter(k => absences.count(_.kind == k) > 0)
        .map(k => s"${kindSlug(k)} ${absences.count(_.kind == k)}")
        .mkString(" / ")
      val head =
        s"${snap.plugins.size + snap.rejected.size} package(s) on disk, ${snap.plugins.size} loaded, " +
          s"$visible catalog-visible, ${absences.size} absent" +
          (if counts.nonEmpty then s" ($counts)" else "") +
          (if changed.nonEmpty then s", ${changed.size} content-changed" else "")
      // 内容变更明细：审批记录 digest → 当前 digest（两个短前缀，够人工核对）；
      // 「不拦截」必须与「已停飞」在文案上可区分（本行不做任何拦截）。
      val changedDetails = changed.map { p =>
        val rec = trustRecord(p.name).map(_.sha256.take(12) + "…").getOrElse("(no record)")
        s"  [content-changed] ${p.name}: recorded $rec → current ${p.digest.take(12)}… " +
          "(loaded, not intercepted — re-record the baseline if the change is intended)"
      }
      val details = absences.map(a => s"  [${kindSlug(a.kind)}] ${a.name}: ${a.reason}") ++ changedDetails
      Some((head :: details).mkString("\n"))

    end if

  end healthSummaryOf

  /**
   * 健康摘要输出记账：同状态只出一次（重扫 tick 30s 一次，不重复刷屏），状态变化
   * 后重新输出，回到干净后复位（异常复现可再出）。
   */
  private val healthLogState =
    new java.util.concurrent.atomic.AtomicReference[(Int, Option[String])]((0, None))

  /**
   * 输出健康摘要（有异常才出，WARN 级；best-effort——调用方自担错误兜底）。
   * 挂接点：GatewayMain 启动（trigger "startup"）与插件信任重扫完成
   * （NodeEngine.revalidatePluginTrust，TtlTick 30s，trigger "rescan"）。
   */
  def logHealthSummary(trigger: String): IO[Unit] =
    healthSummary().flatMap {
      case None =>
        IO.delay {
          val (n, last) = healthLogState.get()
          if last.isDefined then healthLogState.set((n, None))
        }
      case Some(body) =>
        IO.delay {
          val (n, last) = healthLogState.get()
          if last != Some(body) then
            healthLogState.set((n + 1, Some(body)))
            logger.warnSync(s"plugin health[$trigger]:\n$body")
        }
    }

  /** 健康摘要输出记账（测试钩子）：(已输出次数, 最近一次正文)。 */
  def healthSummaryLogStateForTest: (Int, Option[String]) = healthLogState.get()

  // ── 分发器目录注入（§B.4 第 2 步；描述单源批 2026-09-10 双渲染器收敛）─────

  /**
   * Plugin Catalog 段头——双渲染器单点：分发器注入段（DispatcherContextCatalog
   * 委托本文件）与调试 REST GET /plugins/catalog 同字节输出（creator spec D10
   * 收敛）；分发器 system.md「Plugin Catalog 认知」按此头部识别目录段。
   */
  val CatalogHeader =
    "# Plugin Catalog（可分配能力包，NodeEdit 的 plugins 参数按 name 引用；能力句 = 该插件让节点具备什么能力）"

  /**
   * 单插件目录行（渲染规则单点）。描述单源批（作者 2026-09-10 09:30 裁定）：
   * 内容源 = manifest `description`（缺省回落 name）；`capability` 键已 deprecated，
   * 渲染层忽略。尾缀保留 [skills | mcp | tools] 结构清单——工具面本身是能力信号。
   * 双模式批（2026-10-28 · 设计 §7 三层规范）：description 增量键增量渲染——
   * keywords 非空 → ` — keywords: a, b`；useWhen 在 → ` — use when: <句>`。
   * **缺省逐字节**：两键缺席 = 行形与改前逐字相同（增量键永不改写既有行）。
   */
  def catalogLine(p: PluginDef): String =
    val desc = if p.description.isEmpty then p.name else p.description
    val kw = if p.keywords.isEmpty then "" else p.keywords.mkString(" — keywords: ", ", ", "")
    val uw = p.useWhen.map(w => s" — use when: $w").getOrElse("")
    val skills = if p.skills.isEmpty then "-" else p.skills.map(s => s.id.split('/')(1)).mkString(", ")
    val mcp = if p.mcpServers.isEmpty then "-" else p.mcpServers.keys.mkString(", ")
    val tools = if p.toolsExtension.isEmpty then "" else s" | tools: ${p.toolsExtension.mkString(", ")}"
    s"- ${p.name}: $desc$kw$uw [skills: $skills | mcp: $mcp$tools]"

  /**
   * Plugin Catalog 段（对齐 skillCatalog order 800 先例）。**被封禁**的包不出现
   * （内容面判定第一段过滤，无审批批 2026-09-13 后 = 「装载成功 ∧ 未被封禁」）。
   * 空段判定（可见性批改口径）：**无缺席注记时**才可能为空——无可用插件且无缺席包
   * （盘上无插件）/ flag 关 → ""；若一个插件都没进目录但盘上有缺席包，则只注入段头 +
   * 缺席注记（目录缩容到 0 也不许无声）。本方法是插件目录渲染的唯一实现（分发器注入与
   * 调试预览共用，双渲染器重复实现已收敛于此）。
   *
   * 段尾注记两类（都不是插件行）：缺席（装载失败/封禁）+ **内容已变更**（非拦截可见性，
   * 包**仍在本目录**里，只是加一行提示——不得与缺席注记混读）。
   * 2026-09-14 面板收敛批（作者三裁之批一）：原第三类「已关闭·禁派发」点名注记**删除**
   * ——关闭的包在目录里**完全不可见**（能力行与点名行皆无）；S5 过滤效果不变。
   */
  def renderCatalog(): IO[String] = renderCatalogFor(None)

  def renderCatalogFor(project: Option[String]): IO[String] =
    PluginsConfig.enabled.flatMap {
      case false => IO.pure("")
      case true =>
        snapshot().flatMap { snap =>
          IO.blocking {
            val trusted = snap.plugins.filter(_.trust.trusted).sortBy(_.name)
            // 令 1 拆面（2026-09-12）：**派发许可面**只在此过滤链生效——内容面可用
            // 但被作者关闭的包不再出现在分发给新节点的目录里（S5：关闭后新派发拿不到）；
            // 但它**仍可用**⇒ 闸 B/C/E/D 不受影响（在飞/已派发节点照跑）。
            // 零 dispatch 记录时本过滤恒全通过 ⇒ 本方法输出与改前逐字节相同（零迁移）。
            // 2026-09-14 面板收敛批（作者三裁之批一）：**段尾「已关闭·禁派发」点名注记
            // 删除**——被关插件在本目录里**完全不可见**（既无能力行、也无点名行）。
            // 行过滤逻辑本身不变（关闭仍使该包的能力行消失 = S5 既有效果）。
            // Bot 型插件保持专属隔离，不混入项目/通用分发目录；项目型插件按目标项目过滤。
            val dispatchable =
              trusted.filter(p =>
                p.pluginType != PluginType.Bot &&
                  PluginDispatchPolicy.effective(p.name, trusted = true) &&
                  (project match
                    case Some(proj) => PluginProjectScopePolicy.matchesProject(p.projects, Some(proj))
                    case None => true)
              )
            val note = absenceNote(absencesOf(snap))
            // 内容已变更（非拦截可见性）：行**不消失**，只在段尾点名提示。
            val changedNote = contentChangedNote(trusted.filter(_.contentChanged).map(_.name).sorted)
            val lines =
              dispatchable.map(catalogLine) ++
                Option.when(note.nonEmpty)(note) ++
                Option.when(changedNote.nonEmpty)(changedNote)
            if lines.isEmpty then "" else CatalogHeader + "\n" + lines.mkString("\n")
          }
        }
    }
end PluginRegistry
