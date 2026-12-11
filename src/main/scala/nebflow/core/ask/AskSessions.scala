package nebflow.core.ask

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import nebflow.core.wiki.MdHtmlGate
import nebflow.core.{AtomicJson, CanvasTabs}
import nebflow.shared.{NebflowLogger, PathUtil}

import java.security.MessageDigest

import scala.util.control.NonFatal

/* ═══════════════════════════════════════════════════════════════════════════
 * Canvas 文件 ask mode · 会话身份与文件绑定（机制稿 §2/§4，实施批 2026-10-28）
 *
 * 设计稿 docs/design/20261028_canvas-ask-mode-design.zh-CN.md：
 *   - 每文件独立 session，会话键 = `ask:<hash(文件路径)>`（作者令⑦：切卡即切、
 *     收起不销毁）；本单点把键收敛为引擎侧 sessionId `ask-<8hex>`（sha256 前 8
 *     位，避免 4 位碰撞面），展示键 `ask:<4hex>` 与样张 v2 徽标同形。
 *   - 会话历史持久化口径沿用主会话面（`<dataRoot>/sessions/<askId>.json` +
 *     `.ui.json`，AgentFinishTurn 逐轮落盘）——ask 会话不进 `_index.json` 索引
 *     （同 delegate 口径：listSessionsIncludeUnindexed 已排除非 UUID 形态 id），
 *     文件绑定表单独落 `<dataRoot>/ask/index.json`（跨重启复现绑定的最小状态）。
 *   - 重组冷却（§3.3）：触发源置待重组标记（合并语义 = 单布尔），10 分钟冷却
 *     期满后的下一次交互（askOpen / askQuestion）前重组，不主动打断。纯函数
 *     `AskCooldown.plan` 是唯一判定面（spec 可穷举）。
 * ═══════════════════════════════════════════════════════════════════════════ */

object AskSessions:

  /** 会话 id 前缀单点——工具面/提示词/spawn 判据全部经本判据，禁写第二份。 */
  val Prefix = "ask-"

  /**
   * Only these tools are stripped from non-Ask roles; shared lookup tools and Bash are not exclusive.
   * canvas-inline-diff-review（2026-11-16）：ask_edit/ask_write = 直接落盘的受限编辑
   * （仅绑定文件；落盘即入账，canvas 原文档内联 diff 逐块审阅）。
   */
  val AskExclusiveTools: Set[String] =
    // PDF note/ask 批（2026-11-18）：PdfPage = 绑定 PDF 的按需取页件（只读缓存
    // 条目，不整篇载入；答案引用页码的取数面）。ask 专属同 ask_edit。
    // gitviz 分支管理问答批（2026-11-19 第二轮）：gitviz_graph / gitviz_handoff。
    // 2026-12-09 裁定：Card 恢复至全会话主会话（Ask / Bot / 临时），移入 UserFacingOnlyTools；
    // delegate / subagent 等次级 agent 仍不装载 Card。
    Set(
      "message_record_search",
      "send_message_to_main_chat",
      "ask_edit",
      "ask_write",
      "PdfPage",
      "gitviz_graph",
      "gitviz_handoff"
    )

  /** Kernel base tools shared across Temp and Canvas Ask sessions (no orchestration tools). */
  val KernelBaseTools: Set[String] =
    Set("Read", "Glob", "Grep", "Write", "Edit", "Bash")

  /** Tools exposed only to user-facing main sessions (Bot/Temp/Ask), stripped from delegate/subagent/background/node/general roles. */
  val UserFacingOnlyTools: Set[String] =
    Set("ChatHistorySearch", "SocialRead", "SendMessage", "Card")

  /** Temp session toolset: Kernel base tools + AskUserQuestion + Pop + WebSearch/WebFetch + ChatHistorySearch + SendMessage + Card. */
  val TempSessionAllowedTools: Set[String] =
    KernelBaseTools ++ Set("WebSearch", "WebFetch", "AskUserQuestion", "Pop") ++ UserFacingOnlyTools

  /** Temp session toolset gated by the runtime imagegen setting (adds GenerateImage when enabled). */
  def tempSessionAllowedTools(imagegenEnabled: Boolean): Set[String] =
    if imagegenEnabled then TempSessionAllowedTools + "GenerateImage"
    else TempSessionAllowedTools

  /** Canvas Ask toolset: Ask exclusives + Kernel base tools + WebSearch/WebFetch + ChatHistorySearch + SendMessage + Card (no Pop). */
  val AllowedTools: Set[String] =
    AskExclusiveTools ++ (TempSessionAllowedTools - "AskUserQuestion" - "Pop")

  /** GitViz Ask extends the closed Canvas Ask face only with its two scoped handoff tools. */
  val GitVizAllowedTools: Set[String] = AllowedTools ++ Set("gitviz_graph", "gitviz_handoff")

  /**
   * Resolve only registered bindings; other roles retain their existing cwd selection.
   *
   * 读面裁定（2026-11-23，作者原话「ask 的读取面不做系统层约束 让它能正常读取各文件 分支 做调研等」）：
   * file 域 ask 的会话 cwd（Bash 初始目录 / 只读执行器 cwd）= **工作区根**（调用方给出的
   * `workspaceRoot`，与主会话读面同源），不再收窄到「绑定文件父目录」。`workspaceRoot`
   * 缺省（无工作区信息的调用方）时回落到文件父目录（旧行为，fail-narrow）。
   * 写面不受影响：AskPathBoundary 的相对拼写仍按绑定文件目录解析（独立判决面）。
   */
  def sessionCwd(
    sessionId: String,
    registry: Option[AskSessionRegistry],
    workspaceRoot: Option[String] = None
  ): IO[Option[String]] =
    if !isAskSession(sessionId) then IO.pure(None)
    else
      registry match
        case None => IO.raiseError(new IllegalStateException(s"ask session $sessionId: ask services unavailable"))
        case Some(r) =>
          r.byId(sessionId).flatMap {
            case None => IO.raiseError(new IllegalArgumentException(s"ask session $sessionId has no file binding"))
            case Some(binding) if binding.isGitViz =>
              // gitviz（2026-11-19 第二轮）：作用域 = 项目仓库根本身（git 的 cwd 在仓库里），
              // 不是「文件所在目录」；文件类型白名单不适用，但仓库必须真实存在（fail-closed）。
              IO.blocking {
                val root = os.Path(binding.file)
                require(os.isDir(root), s"ask session $sessionId: gitviz scope is not a directory")
                Some(binding.file)
              }
            case Some(binding) =>
              IO.blocking {
                val file = os.Path(binding.file)
                require(isAskable(binding.file) && os.isFile(file), s"ask session $sessionId: invalid bound file")
                workspaceRoot.map(_.trim).filter(_.nonEmpty) match
                  case Some(ws) =>
                    val root = os.Path(ws)
                    require(os.isDir(root), s"ask session $sessionId: workspace root is not a directory")
                    Some(root.toString)
                  case None => Some(file / os.up).map(_.toString)
              }
          }

  /** 重组冷却档（§3.3：10 分钟）。 */
  val ReassemblyCooldownMs: Long = 10L * 60L * 1000L

  /** 判据单点：`ask-` 前缀 = ask 会话（delegate- 前缀同款先例 DelegateJudge）。 */
  def isAskSession(sessionId: String): Boolean =
    sessionId != null && sessionId.startsWith(Prefix)

  /** Option 面（AgentSessionExecution 调用点与 DelegateSessions.isDelegateSession 同形）。 */
  def isAskSession(sessionId: Option[String]): Boolean =
    sessionId.exists(isAskSession)

  /**
   * md/html 类型硬约束闸（设计稿 §2「类型硬约束闸」行，调研稿 §5.6/§9-7）。
   * **判据单点 = `MdHtmlGate`（core/wiki）**——ask 作用面与词条作用面共用同
   * 一份四扩展名枚举（「作用面收缩」是同一个裁定，不是两个白名单）。
   * `AskableExtensions` / `isAskable` 保留为 ask 侧门面（既有调用点与 spec
   * 引用面），实现一行委托，禁写第二份。
   */
  val AskableExtensions: Set[String] = MdHtmlGate.Extensions

  /**
   * ask 可问面电子书扩列（Canvas 改造批⑩，2026-10-31 作者令「对话按钮扩到
   * 电子书格式（原仅 md/html）」）：epub/mobi/azw3 并入 ask 可问面；词条
   * /wikilink 面不跟（仍 `MdHtmlGate` 四扩展名——扩列是 ask 侧单裁定）。
   * 前端镜像 = `web/js/mdHtmlGate.js` 的 `ASKABLE_EBOOK_EXTENSIONS`（逐字对齐）。
   */
  val AskableEbookExtensions: Set[String] = Set(".epub", ".mobi", ".azw3")

  /**
   * ask 可问面 PDF 扩列（PDF note/ask 批，2026-11-18 作者令「让 pdf 支持 note
   * 和 ask」）：.pdf 并入 ask 可问面。与电子书扩列同形：ask 侧单裁定，词条
   * /wikilink 面不跟。差异在上下文组装——PDF **不整篇载入**（懒解析：首条
   * askQuestion 才触发解析；提示词走 PDF 专属补章，取页走 PdfPage 工具），
   * 见 [[AskContextAssembler.promptFor]] 的 PDF 模式段。
   * 前端镜像 = `web/js/mdHtmlGate.js` 的 `ASKABLE_PDF_EXTENSIONS`（逐字对齐）。
   */
  val AskablePdfExtensions: Set[String] = Set(".pdf")

  /** PDF 判据门面（与 [[isAskable]] 同一 extOf 纪律；供取页工具/组装腿复用）。 */
  def isPdf(path: String): Boolean =
    AskablePdfExtensions.contains(MdHtmlGate.extOf(path))

  /**
   * ask 侧判据门面：仅白名单扩展名可问（大小写不敏感，`?query`/`#frag` 由
   * [[MdHtmlGate.extOf]] 先剥离）。askOpen 拒答（WsAskHandlers）与 spawn 面
   * 深防（AskServices.agentDefFor/assembleNow 复问）全部经本判据——§9-8
   * 「仅闸新问题、不清理」：本判据只拒新问，不触碰既有绑定表。
   */
  def isAskable(path: String): Boolean =
    MdHtmlGate.isMdHtml(path) ||
      AskableEbookExtensions.contains(MdHtmlGate.extOf(path)) ||
      isPdf(path)

  /** sha256 前 8 位 hex（会话 id 用；展示再截前 4 位）。 */
  def fileHash(canonicalPath: String): String =
    val digest = MessageDigest.getInstance("SHA-256")
    val bytes = digest.digest(canonicalPath.getBytes(java.nio.charset.StandardCharsets.UTF_8))
    bytes.take(4).map(b => f"${b & 0xff}%02x").mkString

  /**
   * 规范文件拼写（ask-file-identity 批 2026-11-30）：单一身份单点。正/反斜杠、
   * 盘符大小写、`\\?\` / `//?/` 扩展前缀在此折叠（实现 = [[CanvasTabs.canonicalPathNorm]]
   * 复用 08188cfbd 引入的同一份归一实现，禁第二套）；点段拼写不做词法折叠。
   *
   * 根因（作者 2026-11-30 22:13 报障「askQuestion: no file binding」+ IMG_2113/2116）：
   * 会话 id 与绑定键此前都取**路径拼写原串**的 sha256 —— 同一文件的 `D:/…`、`D:\…`、
   * `\\?\D:\…`、`C:\Users\admin\.stand\…`（Junction 别名）各自产出不同会话号，客户端
   * 按 A 拼写派生 id、服务端按 B 拼写落绑定 ⇒ `byId` 必然 miss。本函数把「键」收敛到
   * 一个拼写；Junction 别名（词法不可折叠）由 [[AskSessionRegistry]] 的实盘同文件判定
   * 与旧 id 别名表兜底（兼容存量绑定，不迁移历史）。
   * None = 无法规范（相对路径等）→ 调用方保留原串（行为同改前，不猜）。
   */
  def canonicalSpelling(path: String): Option[String] = CanvasTabs.canonicalPathNorm(path)

  /** 规范优先：可规范取规范拼写，否则原样（trim 后）。bind/查询链路的统一入口。 */
  def canonicalOrSelf(path: String): String =
    canonicalSpelling(path).getOrElse(path.trim)

  /** 会话 id 单点：`ask-<8hex>`。同一文件恒同 id（幂等绑定）。 */
  def sessionIdFor(canonicalPath: String): String =
    Prefix + fileHash(canonicalPath)

  /** 展示键（样张 v2 徽标形态 `ask:7f3a`）。 */
  def displayKey(canonicalPath: String): String =
    "ask:" + fileHash(canonicalPath).take(4)

  // ── 分支管理问答（gitviz，2026-11-19 第二轮作者令）───────────────────────
  /**
   * gitviz 分支管理问答的会话前缀。**故意仍以 [[Prefix]]（`ask-`）起头**：既有
   * ask 判据（[[isAskSession]]）、WS ask 拦截面（web/js/ws.js 的 `startsWith('ask-')`）、
   * `askHandoffAck` 回执帧、会话持久化面全部照旧命中——这就是作者要的「复用同一条
   * 路」，不新造第二套会话族。`-gv-` 段是**项目域**判据（纯前缀，不查表）。
   */
  val GitVizPrefix = "ask-gv-"

  /** 判据单点：gitviz 分支管理问答会话（纯前缀，与前端 GV_SID_PREFIX 逐字对齐）。 */
  def isGitVizSession(sessionId: String): Boolean =
    sessionId != null && sessionId.startsWith(GitVizPrefix)

  /** Option 面（同 [[isAskSession]] 的双形态）。 */
  def isGitVizSession(sessionId: Option[String]): Boolean =
    sessionId.exists(isGitVizSession)

  /**
   * 会话 id 形状闸（gitviz）：`ask-gv-` + 8..16 hex。前端是 id 生成方（确定性键 =
   *  同项目同会话），后端只校验形状、拒绝夹带任意字符的 id（会话键会进
   *  `<dataRoot>/ask/index.json` 与日志，不做形状闸等于放行任意键）。
   */
  def isGitVizSessionIdShape(sessionId: String): Boolean =
    isGitVizSession(sessionId) &&
      sessionId.drop(GitVizPrefix.length).matches("[0-9a-f]{8,16}")

  /** 后端派生兜底（前端未给合法 id 时）：项目名 → 稳定键。 */
  def gitVizSessionIdFor(project: String): String =
    GitVizPrefix + fileHash("gitviz:" + project)

  // 历史硬约束「这个 agent 没有任何 git 写能力」被 2026-11-25 22:47
  // 作者裁定「放开」取代；工具授权改由普通会话授权链决定。

  final case class ProjectBotResolution(
    projectName: Option[String],
    boundBots: List[nebflow.core.BotRecord]
  )

  private def normalizePathForMatch(raw: String): String =
    val s = raw.trim.replace('\\', '/').replaceAll("/+$", "")
    if scala.util.Properties.isWin then s.toLowerCase else s

  private def isPathUnder(fileNorm: String, rootNorm: String): Boolean =
    rootNorm.nonEmpty && (fileNorm == rootNorm || fileNorm.startsWith(rootNorm + "/"))

  /**
   * Phase 3: Resolve the mounted project owning `filePath` (via workspace or project dir)
   * and return its M:N bound Bots from BotStore.
   */
  def resolveProjectBotsForFile(
    filePath: String,
    projectsDir: os.Path = PathUtil.dataRoot / "projects",
    botStore: nebflow.core.BotStore = nebflow.core.BotStore.default
  ): IO[ProjectBotResolution] =
    val fileNorm = normalizePathForMatch(canonicalOrSelf(filePath))
    if fileNorm.isEmpty then IO.pure(ProjectBotResolution(None, Nil))
    else
      for
        projects <- nebflow.core.project.ProjectStore.list().handleError(_ => Nil)
        matchedProjectDef = projects
          .flatMap { p =>
            val wsNorm = normalizePathForMatch(canonicalOrSelf(p.workspace))
            val regNorm = normalizePathForMatch((projectsDir / p.name).toString)
            val wsMatch = if isPathUnder(fileNorm, wsNorm) then Some((p, wsNorm.length)) else None
            val regMatch = if isPathUnder(fileNorm, regNorm) then Some((p, regNorm.length)) else None
            wsMatch.orElse(regMatch)
          }
          .sortBy(-_._2)
          .headOption
          .map(_._1)
        matchedProject = matchedProjectDef.map(_.name)
        bound <- matchedProjectDef match
          case Some(pd) =>
            botStore
              .botsForProject(pd.name, Some(nebflow.core.project.ProjectStore.effectiveId(pd)))
              .handleError(_ => Nil)
          case None => IO.pure(Nil)
      yield ProjectBotResolution(matchedProject, bound)

end AskSessions

/** Ask 会话终态枚举（存活与终态单源 = AskSessions）。 */
enum AskTerminalStatus(val wire: String):
  case Completed extends AskTerminalStatus("completed")
  case Failed extends AskTerminalStatus("failed")
  case Cancelled extends AskTerminalStatus("cancelled")
end AskTerminalStatus

object AskTerminalStatus:

  def fromWire(s: String): Option[AskTerminalStatus] = s match
    case "completed" => Some(Completed)
    case "failed" => Some(Failed)
    case "cancelled" => Some(Cancelled)
    case _ => None
end AskTerminalStatus

/** Ask 会话最近一轮的终态落盘快照（含失败原因、结束时间与结果摘要）。 */
final case class AskTerminalRecord(
  status: AskTerminalStatus,
  reason: String = "",
  endedAt: Long = 0L,
  resultPreview: String = ""
)

/** 一个 ask 绑定：文件 ↔ 会话 ↔ 最近已知的控制台主会话（转交目标，§7）。 */
final case class AskBinding(
  id: String,
  file: String,
  fileName: String,
  createdAt: Long,
  /** 转交目标主会话（askOpen 时由前端随帧上报刷新；缺省空 = 转交不可用）。 */
  mainSessionId: String = "",
  /**
   * 绑定域（gitviz 分支管理问答批，2026-11-19 第二轮）：
   *   · `"file"` = 既有文件 ask（`file` 是文件绝对路径，`fileName` 是显示名）；
   *   · `"gitviz"` = 分支管理问答（`file` 是**项目仓库根**，`fileName` 是项目名）。
   * 同一张绑定表承载两域，是为了让「一域一会话 / 跨重启复现 / 转交目标刷新」这三件
   * 既有能力零复制地复用（作者令「复用同一条路，不新造第二套」）。缺省 `"file"`
   * ⇒ 存量 index.json 逐字兼容（无该字段即旧语义）。
   */
  kind: String = AskBinding.KindFile,
  device: Option[String] = None,
  terminal: Option[AskTerminalRecord] = None,
  modelRef: Option[String] = None,
  thinking: Option[nebflow.shared.ThinkingConfig] = None,
  safetyMode: Option[String] = None
):

  def displayKey: String = AskSessions.displayKey(file)

  /** Pointer identity for remote bindings; `file` stays the canonical source path. */
  def pointer: Option[(String, String)] = device.map(_ -> file)

  /** 本绑定是不是分支管理问答域（判据单点；禁在别处比较字符串）。 */
  def isGitViz: Boolean = kind == AskBinding.KindGitViz
end AskBinding

object AskBinding:
  val KindFile: String = "file"
  val KindGitViz: String = "gitviz"

/** 上下文指纹（§3.3 触发源读数）：任一变化 ⇒ 置待重组。 */
final case class AskFingerprint(
  fileMtime: Long = 0L,
  fileSize: Long = 0L,
  recallDbMtime: Long = 0L,
  graphVersion: String = ""
):

  def sameAs(other: AskFingerprint): Boolean = this == other
end AskFingerprint

/**
 * 重组调度状态（每文件一份，内存态；重启后按「未组装」重新起步——首次
 *  askOpen 必组装，冷却语义不受影响）。
 */
final case class AskAssemblyState(
  lastAssembledAt: Long = 0L,
  fingerprint: AskFingerprint = AskFingerprint(),
  /** 触发源已置待重组（连续触发合并 = 布尔单标记，§3.3 防抖语义）。 */
  pending: Boolean = false
)

object AskCooldown:

  sealed trait Plan

  object Plan:
    /** 冷却期内 / 无触发：保持现状（重组不发生）。 */
    case object Hold extends Plan

    /** 首次组装（尚无上下文）。 */
    case object Assemble extends Plan

    /** 冷却期满 + 待重组：重组（对话历史不动，§3.3）。 */
    case object Reassemble extends Plan
  end Plan

  /**
   * 唯一判定面（纯函数）：
   *   - 从未组装 ⇒ Assemble（开窗前三路齐备，§8-4）；
   *   - 指纹变化 ⇒ pending 置位（触发合并语义由调用方持有单标记实现）；
   *   - pending ∧ 冷却期满 ⇒ Reassemble；
   *   - 其余 ⇒ Hold。
   */
  def plan(now: Long, state: AskAssemblyState, current: AskFingerprint): Plan =
    val seen = state.lastAssembledAt > 0L
    if !seen then Plan.Assemble
    else
      val dirty = state.pending || !state.fingerprint.sameAs(current)
      if !dirty then Plan.Hold
      else if now - state.lastAssembledAt >= AskSessions.ReassemblyCooldownMs then Plan.Reassemble
      else Plan.Hold
  end plan

  /** plan = Assemble/Reassemble 后的新状态（组装完成时刻落账）。 */
  def afterAssemble(now: Long, current: AskFingerprint): AskAssemblyState =
    AskAssemblyState(lastAssembledAt = now, fingerprint = current, pending = false)
end AskCooldown

/**
 * 文件绑定表（跨重启复现的最小持久态）。线程安全：单 Ref + 读写全在 IO。
 * 持久化 = `<dataRoot>/ask/index.json`（AtomicJson 原子写，先例 saveIndex）。
 *
 * 身份兼容（ask-file-identity 批 2026-11-30）：
 *   · 新绑定一律按 [[AskSessions.canonicalSpelling]] 规范拼写派生会话 id —— 同一
 *     文件的 `D:/…` / `D:\…` / `\\?\D:\…` 拼写收敛到**同一会话**；
 *   · 词法不可折叠的别名（数据根 Junction：`C:\Users\admin\.stand\…` ≡
 *     `D:\stand-data\…`）与存量旧 id 绑定，由「实盘同文件复用判定」（bind 时）+
 *     「旧 id 别名表」（byId 时）兜底：旧绑定记录按规范键仍能命中，历史转录
 *     （`sessions/<id>.json`）不迁移、继续按原 id 落盘。
 */
final class AskSessionRegistry(dataRoot: os.Path):
  private val logger = NebflowLogger.forName("nebflow.ask")

  private val file: os.Path = dataRoot / "ask" / "index.json"

  /**
   * 旧 id 别名表（派生态，不落盘）：规范拼写派生 id → 存量绑定 id。存量绑定
   * （改前按拼写原串哈希落库）的 id ≠ 规范 id 时，客户端按规范 id 派生的
   * askQuestion/askOpen 经 [[byId]] 别名腿命中旧绑定 —— 历史会话 id 不变，
   * 转录零迁移。只在 `device` 为空且 kind=file 的绑定上建（device 域 id 由
   * "device:…" 串派生，客户端从不派生它）。
   */
  private val aliasRef =
    new java.util.concurrent.atomic.AtomicReference[Map[String, String]](Map.empty)

  private def buildAliasMap(bindings: Map[String, AskBinding]): Map[String, String] =
    bindings.values.foldLeft(Map.empty[String, String]) { (acc, b) =>
      if b.device.nonEmpty || b.isGitViz then acc
      else
        AskSessions.canonicalSpelling(b.file) match
          case Some(norm) =>
            val cid = AskSessions.sessionIdFor(norm)
            if cid != b.id && !bindings.contains(cid) then acc + (cid -> b.id) else acc
          case None => acc
    }

  /** 内存权威；启动时懒加载（首个 bind/find 前读盘一次）。 */
  private val bindingsRef =
    val initial = loadFromDisk()
    aliasRef.set(buildAliasMap(initial))
    new java.util.concurrent.atomic.AtomicReference[Map[String, AskBinding]](initial)

  private def loadFromDisk(): Map[String, AskBinding] =
    try
      if !os.exists(file) then Map.empty
      else
        val text = os.read(file)
        io.circe.parser.parse(text) match
          case Right(json) =>
            json.hcursor.downField("bindings").as[List[Json]].toOption match
              case Some(items) =>
                items
                  .flatMap { item =>
                    for
                      id <- item.hcursor.downField("id").as[String].toOption
                      f <- item.hcursor.downField("file").as[String].toOption
                      n <- item.hcursor.downField("fileName").as[String].toOption
                      c <- item.hcursor.downField("createdAt").as[Long].toOption
                      m = item.hcursor.downField("mainSessionId").as[String].toOption.getOrElse("")
                      k = item.hcursor
                        .downField("kind")
                        .as[String]
                        .toOption
                        .filter(AskBinding.KindGitViz == _)
                        .getOrElse(AskBinding.KindFile)
                      pointer = item.hcursor.downField("pointer").focus.flatMap { value =>
                        for
                          pointerDevice <- value.hcursor.downField("device").as[String].toOption
                          pointerPath <- value.hcursor.downField("path").as[String].toOption
                        yield pointerDevice -> pointerPath
                      }
                      legacyDevice = item.hcursor.downField("device").as[Option[String]].toOption.flatten
                      device = pointer.map(_._1).orElse(legacyDevice)
                      path = pointer.map(_._2).getOrElse(f)
                      terminal = item.hcursor.downField("terminal").focus.flatMap { tj =>
                        val tc = tj.hcursor
                        for
                          stWire <- tc.downField("status").as[String].toOption
                          st <- AskTerminalStatus.fromWire(stWire)
                        yield AskTerminalRecord(
                          status = st,
                          reason = tc.downField("reason").as[String].getOrElse(""),
                          endedAt = tc.downField("endedAt").as[Long].getOrElse(0L),
                          resultPreview = tc.downField("resultPreview").as[String].getOrElse("")
                        )
                      }
                      modelRef = item.hcursor
                        .downField("modelRef")
                        .as[Option[String]]
                        .toOption
                        .flatten
                        .map(_.trim)
                        .filter(_.nonEmpty)
                      thinking = item.hcursor
                        .downField("thinking")
                        .as[Option[nebflow.shared.ThinkingConfig]]
                        .toOption
                        .flatten
                      safetyMode = item.hcursor
                        .downField("safetyMode")
                        .as[Option[String]]
                        .toOption
                        .flatten
                        .map(_.trim)
                        .filter(_.nonEmpty)
                        .flatMap(nebflow.core.SafetyMode.fromWire)
                        .map(nebflow.core.SafetyMode.toString)
                    yield AskBinding(id, path, n, c, m, k, device, terminal, modelRef, thinking, safetyMode)
                  }
                  .map(b => b.id -> b)
                  .toMap
              case None => Map.empty
          case Left(_) => Map.empty
        end match
    catch
      case NonFatal(e) =>
        logger.warn(s"ask index load failed (non-fatal, starting empty): ${e.getMessage}")
        Map.empty

  private def persist(bindings: Map[String, AskBinding]): Unit =
    try
      val json = Json.obj(
        "bindings" -> bindings.values.toList
          .sortBy(b => (b.file, b.createdAt))
          .map { b =>
            val base = Json.obj(
              "id" -> b.id.asJson,
              "file" -> b.file.asJson,
              "fileName" -> b.fileName.asJson,
              "createdAt" -> b.createdAt.asJson,
              "mainSessionId" -> b.mainSessionId.asJson,
              "kind" -> b.kind.asJson,
              "device" -> b.device.asJson,
              "pointer" -> b.pointer.map { case (pointerDevice, pointerPath) =>
                Json.obj("device" -> pointerDevice.asJson, "path" -> pointerPath.asJson)
              }.asJson
            )
            val withModel = b.modelRef match
              case Some(m) => base.deepMerge(Json.obj("modelRef" -> m.asJson))
              case None => base
            val withThinking = b.thinking match
              case Some(tc) => withModel.deepMerge(Json.obj("thinking" -> tc.asJson))
              case None => withModel
            val withSafety = b.safetyMode match
              case Some(sm) => withThinking.deepMerge(Json.obj("safetyMode" -> sm.asJson))
              case None => withThinking
            b.terminal match
              case Some(t) =>
                withSafety.deepMerge(
                  Json.obj(
                    "terminal" -> Json.obj(
                      "status" -> t.status.wire.asJson,
                      "reason" -> t.reason.asJson,
                      "endedAt" -> t.endedAt.asJson,
                      "resultPreview" -> t.resultPreview.asJson
                    )
                  )
                )
              case None => withSafety
          }
          .asJson
      )
      AtomicJson.writeSync(file, json.spaces2)
    catch case NonFatal(e) => logger.warn(s"ask index persist failed (non-fatal): ${e.getMessage}")

  def byId(id: String): IO[Option[AskBinding]] = IO {
    bindingsRef.get.get(id).orElse {
      // 旧 id 别名腿：客户端按规范拼写派生的 id 命中存量旧 id 绑定（改前数据兼容）。
      aliasRef.get.get(id).flatMap(cid => bindingsRef.get.get(cid))
    }
  }

  /**
   * 实盘同文件判定（Junction 别名兜底）：两拼写经 OS 真实路径解析（Junction /
   * symlink 穿越前先解约定俗成 —— `java.nio.file` 的 `toRealPath` 跨目录联接解析
   * + 大小写 + 8.3 短名；`File.getCanonicalFile` **不穿越 Junction**，实测别名词
   * 靠不住）后指向同一文件。文件不存在 = 无法证实同文件 ⇒ false（不猜）。
   */
  private def sameRealFile(a: String, b: String): Boolean =
    try
      val fa = java.nio.file.Paths.get(a.trim).toRealPath()
      val fb = java.nio.file.Paths.get(b.trim).toRealPath()
      fa == fb
    catch case scala.util.control.NonFatal(_) => false

  /**
   * 绑定复用判定（ask-file-identity 批）：同规范拼写（或实盘同文件）+ 同 device
   * 域 + 同 kind ⇒ 视为同一文件身份，复用既有绑定（会话号/转录随之收敛，不另立
   * 第二会话）。
   */
  private def findReusable(
    bindings: Map[String, AskBinding],
    spelling: String,
    device: Option[String],
    kind: String
  ): Option[AskBinding] =
    bindings.values.find { b =>
      b.kind == kind && b.device == device && b.file != spelling && {
        AskSessions.canonicalSpelling(b.file).contains(spelling) ||
        (AskSessions.canonicalSpelling(b.file) != AskSessions.canonicalSpelling(spelling) &&
          sameRealFile(b.file, spelling))
      }
    }

  /**
   * 幂等绑定：同文件恒同会话 id（askOpen/askQuestion 前置调用）。
   *
   *  gitviz 分支管理问答批（2026-11-19 第二轮）：`explicitId` 存在时用它当会话键
   *  （前端是 gitviz 域的 id 生成方 —— 确定性键让「同项目重开 = 同一会话」两侧一致），
   *  `kind` 标出绑定域；两者缺省 = 既有文件 ask 语义逐字不变。
   *
   *  ask-file-identity 批（2026-11-30）：`canonicalFile` 先过
   *  [[AskSessions.canonicalSpelling]] 规范拼写再派生 id —— 同一文件的任何拼写别名
   *  （正/反斜杠、`\\?\` 前缀）收敛到同一会话；词法折叠不了的 Junction 别名走
   *  [[findReusable]] 实盘同文件复用；命中复用时把绑定的 `file` 拼写升级为规范拼写
   *  （后续读取/上下文组装统一按同一拼写取数），`fileName` 漂移照旧刷新。
   */
  def bind(
    canonicalFile: String,
    fileName: String,
    explicitId: String = "",
    kind: String = AskBinding.KindFile,
    device: Option[String] = None
  ): IO[AskBinding] =
    val spelling = if device.isDefined then canonicalFile.trim else AskSessions.canonicalOrSelf(canonicalFile)
    val id =
      if explicitId.trim.nonEmpty then explicitId
      else
        device match
          case Some(remote) => AskSessions.sessionIdFor(s"device:${remote.length}:$remote:$spelling")
          case None => AskSessions.sessionIdFor(spelling)
    IO {
      val cur = bindingsRef.get
      def putUpdated(updated: AskBinding): AskBinding =
        bindingsRef.set(bindingsRef.get + (updated.id -> updated))
        aliasRef.set(buildAliasMap(bindingsRef.get))
        persist(bindingsRef.get)
        updated
      cur.get(id) match
        case Some(existing) =>
          val identitySame = existing.file == spelling ||
            AskSessions.canonicalSpelling(existing.file) == AskSessions.canonicalSpelling(spelling) ||
            sameRealFile(existing.file, spelling)
          if !identitySame || existing.device != device then
            throw new IllegalArgumentException(s"ask binding identity conflict for $id: device or path differs")
          // 文件名漂移时刷新显示名，不改绑定身份；拼写升级（旧绑定存的是别名拼写）。
          if existing.fileName != fileName || existing.file != spelling then
            putUpdated(existing.copy(fileName = fileName, file = spelling))
          else existing
        case None =>
          // 词法可折叠的别名已在上面 id 命中；这里兜词法折叠不了的（Junction 别名）
          // 与存量旧 id 绑定：实盘同文件 ⇒ 复用旧会话（转录不分裂）。
          findReusable(cur, spelling, device, kind) match
            case Some(reused) =>
              putUpdated(reused.copy(fileName = fileName, file = spelling))
            case None =>
              val fresh = AskBinding(id, spelling, fileName, System.currentTimeMillis(), "", kind, device)
              bindingsRef.set(cur + (id -> fresh))
              aliasRef.set(buildAliasMap(cur + (id -> fresh)))
              persist(bindingsRef.get)
              fresh
    }
  end bind

  def all: IO[List[AskBinding]] =
    IO(bindingsRef.get.values.toList.sorted(using Ordering.by[AskBinding, String](_.file)))

  /** 转交目标主会话刷新（askOpen 随帧上报；§7 转交与回问的投递根）。 */
  def refreshMainSession(id: String, mainSessionId: String): IO[Unit] =
    IO {
      bindingsRef.get.get(id).foreach { b =>
        if b.mainSessionId != mainSessionId then
          bindingsRef.set(bindingsRef.get + (id -> b.copy(mainSessionId = mainSessionId)))
          persist(bindingsRef.get)
      }
    }

  /** 重组调度状态（内存态，每会话一份）。 */
  private val assemblyRef =
    new java.util.concurrent.atomic.AtomicReference[Map[String, AskAssemblyState]](Map.empty)

  def assemblyState(id: String): IO[AskAssemblyState] =
    IO(assemblyRef.get.getOrElse(id, AskAssemblyState()))

  def setAssemblyState(id: String, st: AskAssemblyState): IO[Unit] =
    IO(assemblyRef.set(assemblyRef.get + (id -> st)))

  /** 触发源置待重组（§3.3：记忆/文件/图谱任一变化；连续触发合并）。 */
  def markDirty(id: String): IO[Unit] =
    IO {
      assemblyRef.get.get(id) match
        case Some(st) if !st.pending => assemblyRef.set(assemblyRef.get + (id -> st.copy(pending = true)))
        case None => assemblyRef.set(assemblyRef.get + (id -> AskAssemblyState(pending = true)))
        case _ => () // 已 pending：合并
    }

  /** 记录 ask 会话本轮终态（completed / failed / cancelled），落盘持久化。 */
  def recordTerminal(
    id: String,
    status: AskTerminalStatus,
    reason: String = "",
    endedAt: Long = System.currentTimeMillis(),
    resultPreview: String = ""
  ): IO[Unit] =
    IO {
      val cur = bindingsRef.get
      val key = if cur.contains(id) then Some(id) else aliasRef.get.get(id)
      key.flatMap(cur.get).foreach { b =>
        val rec = AskTerminalRecord(status, reason, endedAt, resultPreview)
        if !b.terminal.contains(rec) then
          val updated = cur + (b.id -> b.copy(terminal = Some(rec)))
          bindingsRef.set(updated)
          persist(updated)
      }
    }

  /** 新问题开始时清除上一轮终态，避免重开时误读旧终态。 */
  def clearTerminal(id: String): IO[Unit] =
    IO {
      val cur = bindingsRef.get
      val key = if cur.contains(id) then Some(id) else aliasRef.get.get(id)
      key.flatMap(cur.get).foreach { b =>
        if b.terminal.isDefined then
          val updated = cur + (b.id -> b.copy(terminal = None))
          bindingsRef.set(updated)
          persist(updated)
      }
    }

  /** 读取 ask 会话最近一轮的终态快照。 */
  def terminalOf(id: String): IO[Option[AskTerminalRecord]] =
    byId(id).map(_.flatMap(_.terminal))

  def listBindings: IO[List[AskBinding]] = IO {
    bindingsRef.get.values.toList
  }

  def updateSessionModel(id: String, modelRef: Option[String]): IO[Unit] =
    IO {
      val clean = modelRef.map(_.trim).filter(_.nonEmpty)
      val cur = bindingsRef.get
      val key = if cur.contains(id) then Some(id) else aliasRef.get.get(id)
      key.flatMap(cur.get).foreach { b =>
        if b.modelRef != clean then
          val updated = cur + (b.id -> b.copy(modelRef = clean))
          bindingsRef.set(updated)
          persist(updated)
      }
    }

  def updateSessionThinking(id: String, thinking: Option[nebflow.shared.ThinkingConfig]): IO[Unit] =
    IO {
      val cur = bindingsRef.get
      val key = if cur.contains(id) then Some(id) else aliasRef.get.get(id)
      key.flatMap(cur.get).foreach { b =>
        if b.thinking != thinking then
          val updated = cur + (b.id -> b.copy(thinking = thinking))
          bindingsRef.set(updated)
          persist(updated)
      }
    }

  def updateSessionSafetyMode(id: String, mode: Option[nebflow.core.SafetyMode]): IO[Unit] =
    val clean = mode.map(nebflow.core.SafetyMode.toString)
    IO {
      val cur = bindingsRef.get
      val key = if cur.contains(id) then Some(id) else aliasRef.get.get(id)
      key.flatMap(cur.get).foreach { b =>
        if b.safetyMode != clean then
          val updated = cur + (b.id -> b.copy(safetyMode = clean))
          bindingsRef.set(updated)
          persist(updated)
      }
    }

  def getSessionSafetyMode(id: String): IO[Option[nebflow.core.SafetyMode]] =
    IO {
      val cur = bindingsRef.get
      val key = if cur.contains(id) then Some(id) else aliasRef.get.get(id)
      key.flatMap(cur.get).flatMap(_.safetyMode).flatMap(nebflow.core.SafetyMode.fromWire)
    }
end AskSessionRegistry
