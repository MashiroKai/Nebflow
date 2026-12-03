package nebflow.core.desktop

import cats.effect.IO
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.shared.PathUtil

import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap

import scala.util.matching.Regex

/* ═══════════════════════════════════════════════════════════════════════════
 * cu-write-gate（2026-12-02）· CU 写类动词门（纯策略 + 可注入熔断态）
 *
 * 设计真源：设计稿 cu-write-executor-and-windows-support__20261202_005837 §四
 * （作者 12-02 00:25「cu 要做点击 键入 也要做 Windows 支持」；01:58 答卡「全按推荐点头」
 * ——熔断参数 3 次/会话、连败 2 次停 10 分钟、卡 120s 超时、全局开关默认关）。
 *
 * 判定顺序（设计稿 §四 图 3）：身份闸 → 全局开关（默认关）→ 宿主名单（先于卡，
 * HOST-PROTECTED）→ 禁区清单（系统管理面 / 凭据形状 静态面；密码框 IsPassword 由
 * 只读探针在卡之前核，见 DesktopWrite.probeForbidden）→ 最高审确认卡（120s 未决
 * 引擎侧自动拒绝并落账）→ 执行（UIA 语义优先，SendInput 兜底）→ JSONL 审计落账。
 *
 * 与 McpToolGate 的关系：同构不同门——写类动词是内置工具（不走 mcp 面），判定
 * 独立为纯函数（模式同 McpToolGate），插点在 AgentSessionExecution.permissionDecision
 * 的内置分支（isReversible 之前）。写类一律最高审：无会话放行、无「总是允许」、
 * 无升级选项（前端只渲染允许/拒绝两键，卡面复用既有权限卡）。
 *
 * 红线不退：宿主永拒（DesktopPolicy.isHostName 同名单）、凭据红线（键入内容永不
 * 落账/上卡，凭据形状整类拒绝）、插件分域授权（computer-use 挂载才授能）。
 * ═══════════════════════════════════════════════════════════════════════════ */
object DesktopWriteGate:

  /**
   * 写类动词名单：4 写动词 + 1 前置动词（focus）+ desktop_record（cu-stage2 P2，
   * 桌面录制 start——写类同门：开关+急停+熔断+逐条确认卡）。单点，测试与注册表共用。
   */
  val Verbs: Vector[String] =
    Vector("desktop_click", "desktop_type", "desktop_key", "desktop_scroll", "desktop_focus", "desktop_record")

  def isWriteVerb(name: String): Boolean = Verbs.contains(name)

  /**
   * 目标自由动词（cu-stage2 P2）：不指名 app/window 的写类动词——key 走当前焦点，
   * desktop_record 全屏录制无目标窗。staticCheck 免目标形状校验；卡前判定跳过
   * 目标窗口探针（DesktopWrite.probeForbidden 只解析目标窗）。
   */
  val TargetFreeVerbs: Vector[String] = Vector("desktop_key", "desktop_record")

  // ── 参数（作者 12-02 01:58 答卡逐项）────────────────────────────────────
  /** 每会话写类执行上限（超限会话写类全停）。 */
  val SessionLimit: Int = 3

  /** 同会话连续失败次数（目标丢失/超时/拒绝回环）达到即暂停写类。 */
  val ConsecutiveFailureLimit: Int = 2

  /** 连败暂停时长（10 分钟）。 */
  val PauseMillis: Long = 10L * 60L * 1000L

  /** 确认卡未决超时缺省值（300 秒）；可通过 NEBFLOW_DESKTOP_WRITE_CONFIRM_TIMEOUT_SEC 覆盖。 */
  val DefaultConfirmTimeoutMs: Long = 300L * 1000L

  def ConfirmTimeoutMs: Long =
    sys.env
      .get("NEBFLOW_DESKTOP_WRITE_CONFIRM_TIMEOUT_SEC")
      .flatMap(_.trim.toLongOption)
      .filter(_ > 0)
      .map(_ * 1000L)
      .getOrElse(DefaultConfirmTimeoutMs)

  // ── 判定码（审计与回执单点）─────────────────────────────────────────────
  val CodeSwitchOff: String = "WRITE-SWITCH-OFF"
  val CodeCallerDenied: String = "PERMISSION"
  val CodeHost: String = DesktopPolicy.HostProtectedCode
  val CodeForbidden: String = "FORBIDDEN-TARGET"
  val CodeInvalidParam: String = "INVALID-PARAM"
  val CodeTargetMissing: String = "TARGET-NOT-FOUND"
  val CodeBreakerLimit: String = "BREAKER-SESSION-LIMIT"
  val CodeBreakerPaused: String = "BREAKER-PAUSED"
  val CodeTimeout: String = "TIMEOUT"
  val CodeDenied: String = "DENIED"
  val CodeOk: String = "OK"
  val CodeFailed: String = "EXEC-FAILED"
  val CodePassword: String = "PASSWORD-FIELD"
  val CodeAllowAll: String = "ALLOW-ALL"

  // ── 全局开关（缺省关；设计稿 §四④）──────────────────────────────────────
  /** 纯读法（可单测）：config JSON 文本 → desktop.write.enabled；缺文件/缺键/类型不符 ⇒ false。 */
  def writeEnabledFromConfigText(textOpt: Option[String]): Boolean =
    textOpt
      .flatMap(io.circe.parser.parse(_).toOption)
      .flatMap { json =>
        json.hcursor.downField("desktop").downField("write").downField("enabled").as[Boolean].toOption
      }
      .getOrElse(false)

  /** 引擎读法：数据根配置 desktop.write.enabled，缺省 false（fail-closed）。 */
  @volatile var switchOverride: Option[Boolean] = None

  /**
   * 引擎读法：数据根配置 desktop.write.enabled，缺省 false（fail-closed）。
   * `switchOverride` = 测试装配点（产线恒 None；None = 读数据根配置）。
   */
  def writeEnabled: IO[Boolean] =
    switchOverride match
      case Some(v) => IO.pure(v)
      case None =>
        IO.blocking {
          val p = PathUtil.configJsonReadPath(PathUtil.dataRoot)
          if !os.exists(p) then None else Some(os.read(p))
        }.handleErrorWith(_ => IO.pure(None))
          .map(writeEnabledFromConfigText)

  // ── 禁区清单（初版，设计稿 §四；作者可扩）────────────────────────────────
  /** 系统管理面：进程/应用名**精确等值**（大小写不敏感）——不用子串，防误伤 ControlCenter 类普通应用。 */
  val AdminFaceNames: Vector[String] = Vector("systemsettings", "control", "taskmgr", "regedit", "mmc")

  def isAdminFace(app: String): Boolean =
    val t = app.trim
    t.nonEmpty && AdminFaceNames.exists(_.equalsIgnoreCase(t))

  /** `secret:` 引擎侧解析引用（值不进模型/卡/账）。 */
  def isSecretRef(text: String): Boolean =
    text.trim.toLowerCase.startsWith("secret:")

  /** 凭据形状（fail-closed）：显式标记类 + PEM 私钥头 + Bearer 独立词元。值本体永不出现在任何面。 */
  private val CredentialShapes: List[Regex] = List(
    """(?i)(password|passwd|pwd)\s*[:=]""".r,
    """(?i)(api[-_]?key|apikey|access[-_]?token|refresh[-_]?token|client[-_]?secret|secret)\s*[:=]""".r,
    """(?i)\bbearer\b""".r,
    """-----BEGIN [A-Z ]*PRIVATE KEY-----""".r
  )

  def credentialShape(text: String): Boolean =
    CredentialShapes.exists(_.findFirstIn(text).isDefined)

  private def str(input: JsonObject, key: String): Option[String] =
    input(key).flatMap(_.asString).map(_.trim).filter(_.nonEmpty)

  // ── 静态预检（卡之前；无 IO、无探针，可全量单测）────────────────────────
  sealed trait StaticDecision

  object StaticDecision:
    /** 直接拒绝（不弹卡）。code ∈ 判定码；message 面向模型的回执。 */
    final case class Deny(code: String, message: String) extends StaticDecision

    /** 静态面全过 → 运行时禁区探针（密码框 IsPassword，只读）→ 探针干净才出卡。 */
    case object NeedRuntimeProbe extends StaticDecision

  end StaticDecision

  /**
   * 静态预检。顺序 = 身份 → 开关 → 宿主（app 与 window 都查，子串、大小写不敏感，
   * 宁拒不放——与观测面同款 fail-closed）→ 系统管理面（精确名）→ 参数形状 → 凭据形状。
   */
  def staticCheck(callerOk: Boolean, switchOn: Boolean, verb: String, input: JsonObject): StaticDecision =
    if !callerOk then
      StaticDecision.Deny(
        CodeCallerDenied,
        s"$verb: permission denied — desktop write verbs are exclusive to the Nebula root and delegate sessions."
      )
    else if !switchOn then
      StaticDecision.Deny(
        CodeSwitchOff,
        s"$verb: desktop write verbs are disabled (config `desktop.write.enabled` defaults to false). Enable explicitly before use."
      )
    else
      val app = str(input, "app")
      val window = str(input, "window")
      val hostHit = app.find(DesktopPolicy.isHostName).orElse(window.find(DesktopPolicy.isHostName))
      hostHit match
        case Some(name) =>
          StaticDecision.Deny(
            CodeHost,
            s"${DesktopPolicy.HostProtectedCode}: write target `$name` is a host target (Stand/engine/sbt/java) — refused before any confirmation card or system call. Not retried."
          )
        case None =>
          app.filter(isAdminFace) match
            case Some(a) =>
              StaticDecision.Deny(
                CodeForbidden,
                s"FORBIDDEN-TARGET: `$a` is a system administration surface (admin face) — write verbs are refused before any card."
              )
            case None =>
              // 目标形状：目标自由动词（key / desktop_record）免目标；其余必须指名 app 或 window。
              val needsTarget = !TargetFreeVerbs.contains(verb)
              val appValid = app.forall(DesktopPolicy.validAppName(_).isDefined)
              if needsTarget && app.isEmpty && window.isEmpty then
                StaticDecision.Deny(
                  CodeInvalidParam,
                  s"$verb: needs a target — give `app` (process name) and/or `window` (title)."
                )
              else if !appValid then
                StaticDecision.Deny(
                  CodeInvalidParam,
                  s"$verb: `app` must be a plain name (letters, digits, space . + _ -, 1-80 chars)"
                )
              else
                // 凭据形状（type 的 text / key 的 keys）：secret: 引用放行（引擎侧解析），
                // 其余命中形状整类拒绝（值本体不上卡不落账）。
                val payload = verb match
                  case "desktop_type" => str(input, "text")
                  case "desktop_key" => str(input, "keys")
                  case _ => None
                payload.filterNot(isSecretRef).find(credentialShape) match
                  case Some(_) =>
                    StaticDecision.Deny(
                      CodeForbidden,
                      s"FORBIDDEN-TARGET: $verb payload matches a credential shape (password/token/key) — refused, never entered. Pass a `secret:` reference instead (resolved engine-side, value never enters the model)."
                    )
                  case None => StaticDecision.NeedRuntimeProbe

  end staticCheck

  /** 运行时禁区探针命中（密码框 IsPassword 等；只读探针产出）。 */
  final case class ForbiddenHit(code: String, detail: String)

  /** 运行时禁区判定（纯）：探针命中 ⇒ 拒绝（code+message）；干净 ⇒ None（出卡）。 */
  def runtimeCheck(hit: Option[ForbiddenHit]): Option[(String, String)] =
    hit.map { h =>
      (CodeForbidden, s"FORBIDDEN-TARGET: ${h.detail} — refused before any card (probe was read-only).")
    }

  // ══════════ 熔断（可注入时钟；内存态，会话终态清空）══════════

  /** 熔断三道闸之一/之二：每会话执行计数 + 连败暂停（参数见 [[DesktopWriteGate]]）。 */
  object DesktopWriteBreaker:

    final case class Snapshot(approved: Int, consecFail: Int, pausedUntilMs: Long)

    private val states = new ConcurrentHashMap[String, Snapshot]()

    /** 时钟注入点（测试钉死时刻；产线 = 墙钟）。 */
    @volatile var clockMillis: () => Long = () => System.currentTimeMillis()

    private def now: Long = clockMillis()

    def snapshot(sessionId: String): Snapshot =
      Option(states.get(sessionId)).getOrElse(Snapshot(0, 0, 0L))

    /** 封闸检查：Some(判定码) = 当前拒绝（暂停中优先于超限——两个都中先报暂停）。 */
    def blockedCode(sessionId: String): Option[String] =
      val s = snapshot(sessionId)
      if s.pausedUntilMs > now then Some(CodeBreakerPaused)
      else if s.approved >= SessionLimit then Some(CodeBreakerLimit)
      else None

    /** 暂停剩余秒（回执/审计可读）。 */
    def pauseRemainingSec(sessionId: String): Long =
      val s = snapshot(sessionId)
      math.max(0L, (s.pausedUntilMs - now + 999) / 1000)

    /** 执行入口记数（卡批准后、真正执行前；3 次上限按**已执行尝试**计）。 */
    def recordApproved(sessionId: String): Unit =
      if sessionId.nonEmpty then
        states.compute(
          sessionId,
          (_, s) =>
            val prev = Option(s).getOrElse(Snapshot(0, 0, 0L))
            prev.copy(approved = prev.approved + 1)
        )
        ()

    /** 执行结局：成功清零连败；失败累计，达 2 次 → 停 10 分钟。 */
    def recordExecuted(sessionId: String, ok: Boolean): Unit =
      if sessionId.nonEmpty then
        states.compute(
          sessionId,
          (_, s) =>
            val prev = Option(s).getOrElse(Snapshot(0, 0, 0L))
            if ok then prev.copy(consecFail = 0)
            else
              val n = prev.consecFail + 1
              if n >= ConsecutiveFailureLimit then prev.copy(consecFail = n, pausedUntilMs = now + PauseMillis)
              else prev.copy(consecFail = n)
        )
        ()

    /** 未执行尝试的失败（卡超时自动拒绝 / 用户拒绝）：同入连败（拒绝回环熔断）。 */
    def recordFailure(sessionId: String): Unit = recordExecuted(sessionId, ok = false)

    /** 会话终态清空（零跨会话残留；幂等）。挂点 = AgentActor 会话收尾（与 SessionApprovals.clear 同点）。 */
    def clear(sessionId: String): Unit =
      if sessionId.nonEmpty then states.remove(sessionId); ()

    /** 测试观测面（全清）。 */
    def reset(): Unit = states.clear()

    /** 测试观测面：会话条目数。 */
    def sessionCount: Int = states.size()

    /** 面板聚合读数（cu-stage2 P2：会话计数面板/状态端点）：快照列表（无序进、排序出）。 */
    def snapshotAll: List[(String, Snapshot)] =
      import scala.jdk.CollectionConverters.*
      states.asScala.toList.map { (id, s) => (id, s) }.sortBy(_._1)

  end DesktopWriteBreaker

  // ══════════ 急停面（cu-stage2 P2 · 选型方案 §四④：作者侧一键）══════════

  /**
   * 写类急停（作者侧一键）：两档——全局冻结（killAll，一键冻结全部写类）与会话停手
   * （面板会话行急停钮，冻结单个会话）。判定点在**卡之前**（与熔断同位、熔断之前
   * ——作者动作最急）；命中不出卡零执行并落账（result=denied）。解锁 = 解除对应档
   * （会话档顺带清熔断计数，符合「超限会话写类全停，需作者在面板解锁」的语义）。
   * 内存态、不持久（重启即失——急停是会话内的现场动作，与熔断同口径）。
   */
  object KillSwitch:

    /** 判定码（审计与回执单点）。 */
    val CodeKillAll: String = "WRITE-KILL-ALL"
    val CodeKillSession: String = "WRITE-KILL-SESSION"

    @volatile private var all: Boolean = false
    private val stopped: java.util.Set[String] = java.util.concurrent.ConcurrentHashMap.newKeySet[String]()

    def stopAll(): Unit = all = true

    def stopSession(sessionId: String): Unit =
      if sessionId.nonEmpty then stopped.add(sessionId); ()

    def resumeAll(): Unit = all = false

    /** 解除会话档；返回解除前是否在停手集（幂等调用无害）。 */
    def resumeSession(sessionId: String): Boolean =
      if sessionId.nonEmpty then stopped.remove(sessionId) else false

    def isAll: Boolean = all

    def isStopped(sessionId: String): Boolean =
      sessionId.nonEmpty && stopped.contains(sessionId)

    /** 停手会话清单（面板/状态端点聚合读数）。 */
    def stoppedSessions: List[String] =
      import scala.jdk.CollectionConverters.*
      stopped.asScala.toList.sorted

    /** 封闸判定：Some(判定码) = 当前拒绝（全局档优先于会话档——作者动作最急）。 */
    def blockedCode(sessionId: String): Option[String] =
      if all then Some(CodeKillAll)
      else if isStopped(sessionId) then Some(CodeKillSession)
      else None

    /** 面向模型的拒绝文案（不出卡零执行的口径说明）。 */
    def blockedMessage(code: String): String = code match
      case CodeKillAll =>
        s"$CodeKillAll: 写类急停——作者已一键冻结全部写类动作（面板急停钮）。本动作未出卡、未执行；解锁需作者侧操作。"
      case _ =>
        s"$CodeKillSession: 写类急停——作者已冻结本会话写类动作（面板会话行急停钮）。本动作未出卡、未执行；解锁需作者侧操作。"

    /** 测试装配点（全清）。 */
    def reset(): Unit =
      all = false
      stopped.clear()
      ()

  end KillSwitch

  // ══════════ 全部放行模式（cu-allow-all · 作者显式开关，默认关；急停/宿主/开关优先）══════════

  /**
   * 全部放行模式（作者显式开启，默认关）：两档作用域对齐 [[KillSwitch]]——
   * 全局档（`all`）与会话档（`allowedSessions`）。开启后 CU 写类动作跳过逐条确认卡
   * 直接执行；但 `desktop.write.enabled` 总开关、急停（KillSwitch）、宿主名单
   * （HOST-PROTECTED）、禁区/密码框探针与熔断仍全部照常生效并优先于放行。
   */
  object AllowAll:

    @volatile private var all: Boolean = false

    private val allowedSessions: java.util.Set[String] =
      java.util.concurrent.ConcurrentHashMap.newKeySet[String]()

    def enableAll(): Unit = all = true

    def disableAll(): Unit = all = false

    def enableSession(sessionId: String): Unit =
      if sessionId.nonEmpty then allowedSessions.add(sessionId); ()

    def disableSession(sessionId: String): Boolean =
      if sessionId.nonEmpty then allowedSessions.remove(sessionId) else false

    def isAll: Boolean = all

    def isSessionAllowed(sessionId: String): Boolean =
      sessionId.nonEmpty && allowedSessions.contains(sessionId)

    def allowedSessionIds: List[String] =
      import scala.jdk.CollectionConverters.*
      allowedSessions.asScala.toList.sorted

    def isAllowed(sessionId: String): Boolean =
      all || isSessionAllowed(sessionId)

    /** 测试装配点（全清）。 */
    def reset(): Unit =
      all = false
      allowedSessions.clear()
      ()

  end AllowAll

  // ══════════ 卡前总判定（AgentSessionExecution 与单测共用单点）══════════

  enum PreCardOutcome:
    case Allow(code: String)
    case Ask
    case Deny(code: String, message: String)

  /**
   * CU 写类卡前总判定：
   * 身份/开关/静态宿主/禁区/凭据形状 → 急停（全局/会话，最优先）→ 熔断 →
   * 只读禁区探针（目标存在性/解析后标题复跑宿主名单/密码框）→ 全部放行检查（默认关 ⇒ Ask；
   * 盾牌全局「全部放行」`safetyAutoAll` 或 CU 内存开关 `AllowAll` 任一开启 ⇒ Allow）。
   */
  def preCardDecision(
    callerOk: Boolean,
    verb: String,
    input: JsonObject,
    sessionId: String,
    safetyAutoAll: Boolean = false
  ): IO[PreCardOutcome] =
    writeEnabled.flatMap { switchOn =>
      staticCheck(callerOk, switchOn, verb, input) match
        case StaticDecision.Deny(code, message) =>
          IO.pure(PreCardOutcome.Deny(code, message))
        case StaticDecision.NeedRuntimeProbe =>
          KillSwitch.blockedCode(sessionId) match
            case Some(killCode) =>
              IO.pure(PreCardOutcome.Deny(killCode, KillSwitch.blockedMessage(killCode)))
            case None =>
              DesktopWriteBreaker.blockedCode(sessionId) match
                case Some(code) =>
                  val msg = code match
                    case CodeBreakerPaused =>
                      s"写类熔断：本会话连续失败 $ConsecutiveFailureLimit 次，暂停 ${DesktopWriteBreaker.pauseRemainingSec(sessionId)}s（连败停 10 分钟）。"
                    case _ =>
                      s"写类熔断：本会话已达执行上限 $SessionLimit 次，写类全停（解锁需作者侧操作）。"
                  IO.pure(PreCardOutcome.Deny(code, msg))
                case None =>
                  def passOrAsk: PreCardOutcome =
                    if safetyAutoAll || AllowAll.isAllowed(sessionId) then PreCardOutcome.Allow(CodeAllowAll)
                    else PreCardOutcome.Ask

                  if TargetFreeVerbs.contains(verb) then IO.pure(passOrAsk)
                  else
                    val spec = DesktopWrite.TargetSpec.fromInput(verb, input)
                    DesktopWrite.executor.probeForbidden(spec).map {
                      case None =>
                        DesktopWriteBreaker.recordFailure(sessionId)
                        PreCardOutcome.Deny(
                          CodeTargetMissing,
                          "目标窗口不存在（app/window 无法解析到可见窗口）——已落账并计一次连败（2 次连败将暂停写类 10 分钟）。"
                        )
                      case Some((info, _)) if DesktopPolicy.isHostName(info.title) =>
                        PreCardOutcome.Deny(
                          DesktopPolicy.HostProtectedCode,
                          s"${DesktopPolicy.HostProtectedCode} — 解析后的窗口标题命中宿主名单（fail-closed），卡之前直接拒绝。"
                        )
                      case Some((_, hit)) =>
                        runtimeCheck(hit) match
                          case Some((code, message)) => PreCardOutcome.Deny(code, message)
                          case None => passOrAsk
                    }
    }

  end preCardDecision

  // ══════════ 卡面派生（permissionCardDetail 的写类投影；全部纯函数）══════════

  /** 动词人话名（卡横幅/问句用）。 */
  def humanVerb(verb: String): String = verb match
    case "desktop_click" => "桌面点击"
    case "desktop_type" => "桌面键入"
    case "desktop_key" => "桌面按键"
    case "desktop_scroll" => "桌面滚动"
    case "desktop_focus" => "窗口聚焦"
    case "desktop_record" => "桌面录制"
    case other => other

  /** 卡首横幅标签（dangerLevel 2 ⇒ 「危险操作：桌面键入（desktop_type）」）。 */
  def levelLabel(verb: String): String = s"${humanVerb(verb)}（$verb）"

  private def show(s: String): String = s"\"$s\""

  /**
   * 动作摘要（卡面正文块）：参数经凭据遮蔽——键入/按键内容只给字符数与形状标记，
   * 值本体永不上卡（红线：内容不上卡、不落账）。secret: 引用如实标注为引用。
   */
  def actionSummary(verb: String, input: JsonObject): String =
    val app = str(input, "app")
    val window = str(input, "window")
    val lines = List.newBuilder[String]
    lines += verb
    app.foreach(a => lines += s"  app     = ${show(a)}")
    window.foreach(w => lines += s"  window  = ${show(w)}")
    verb match
      case "desktop_click" =>
        val coord =
          for
            x <- input("x").flatMap(_.asNumber).map(_.toInt)
            y <- input("y").flatMap(_.asNumber).map(_.toInt)
          yield s"  target  = 坐标 ($x, $y)"
        val ctl = str(input, "control").map(c => s"  target  = 控件 ${show(c)}")
        (coord orElse ctl).foreach(lines += _)
        val btn = str(input, "button").getOrElse("left")
        lines += s"  button  = $btn"
      case "desktop_type" =>
        str(input, "text") match
          case Some(t) if isSecretRef(t) => lines += "  text    = secret 引用（引擎侧解析，值不上卡）"
          case Some(t) => lines += s"  chars   = （${t.length} 字符 · 摘要脱敏）"
          case None => lines += "  chars   = （参数缺失）"
      case "desktop_key" =>
        str(input, "keys") match
          case Some(k) => lines += s"  keys    = （${k.length} 字符 · 序列脱敏）"
          case None => lines += "  keys    = （参数缺失）"
      case "desktop_scroll" =>
        val dir = str(input, "direction").getOrElse("down")
        val amount = input("amount").flatMap(_.asNumber).map(_.toInt).getOrElse(3)
        lines += s"  scroll  = $dir × $amount 格"
      case _ => ()
    if verb != "desktop_focus" then lines += "  focus   = 窗口内当前焦点控件"
    lines += "  audit   = events/desktop-write.jsonl"
    lines.result().mkString("\n")

  end actionSummary

  /** permDetail.write 扩展字段（卡面派生：第 N 次 / 熔断上限 / 120s / scope）。 */
  def cardExtra(sessionId: String): JsonObject = JsonObject(
    "sessionCount" -> (DesktopWriteBreaker.snapshot(sessionId).approved + 1).asJson,
    "breakerLimit" -> SessionLimit.asJson,
    "timeoutSec" -> (ConfirmTimeoutMs / 1000L).asJson,
    "scopeMode" -> "single-action".asJson
  )

  // ══════════ 审计行（JSONL 单行；内容永不落账）══════════

  /** 审计时间戳（ISO-8601 带时区）。 */
  def nowStamp: String =
    OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

  /**
   * 单行审计（events/desktop-write.jsonl）。字段 = 设计稿 §四③：时间戳/会话与代理身份/
   * 动词/目标 app+进程号+窗口标题/坐标或键入字符数（内容永不落账，凭据形状标记）/
   * 执行级（uia|sendinput|none）/结果/耗时 ms/熔断计数。
   */
  def auditJson(
    ts: String,
    verb: String,
    session: String,
    agent: String,
    app: String,
    pid: Option[Long],
    window: String,
    target: Json,
    execLevel: String,
    result: String,
    code: String,
    ms: Long,
    sessionCount: Int,
    consecFail: Int
  ): JsonObject =
    JsonObject(
      "ts" -> ts.asJson,
      "verb" -> verb.asJson,
      "session" -> session.asJson,
      "agent" -> agent.asJson,
      "app" -> app.asJson,
      "pid" -> pid.asJson,
      "window" -> window.asJson,
      "target" -> target,
      "execLevel" -> execLevel.asJson,
      "result" -> result.asJson,
      "code" -> code.asJson,
      "ms" -> ms.asJson,
      "sessionCount" -> sessionCount.asJson,
      "consecFail" -> consecFail.asJson
    )

  /** 面向 nebflow.audit 的人读行（与 mcpGate auditLine 同族；JSONL 之外的日志面）。 */
  def auditLine(verb: String, session: String, result: String, code: String, ms: Long): String =
    s"event=desktopWrite verb=$verb session=$session result=$result code=$code ms=$ms " +
      s"sessionCount=${DesktopWriteBreaker.snapshot(session).approved} consecFail=${DesktopWriteBreaker.snapshot(session).consecFail}"

  /**
   * 审计 target 形状（红线：内容永不落账——type/key 只落字符数与形状标记）。
   * deniedBeforeExec 无关形状本身，仅由调用方决定 result/code 字段。
   */
  def auditTarget(verb: String, input: JsonObject): Json =
    def num(key: String): Option[Int] = input(key).flatMap(_.asNumber).flatMap(_.toInt)
    verb match
      case "desktop_type" =>
        val t = str(input, "text").getOrElse("")
        Json.obj(
          "chars" -> t.length.asJson,
          "secretRef" -> isSecretRef(t).asJson,
          "credentialShape" -> (!isSecretRef(t) && credentialShape(t)).asJson
        )
      case "desktop_key" =>
        val k = str(input, "keys").getOrElse("")
        Json.obj("keys" -> k.length.asJson, "credentialShape" -> credentialShape(k).asJson)
      case "desktop_click" =>
        val xy =
          for x <- num("x"); y <- num("y")
          yield Json.obj("x" -> x.asJson, "y" -> y.asJson)
        val ctl = str(input, "control").map(c => Json.obj("control" -> c.asJson))
        val btn = Json.obj("button" -> str(input, "button").getOrElse("left").asJson)
        xy.orElse(ctl).getOrElse(Json.obj()).deepMerge(btn)
      case "desktop_scroll" =>
        Json.obj(
          "direction" -> str(input, "direction").getOrElse("down").asJson,
          "amount" -> num("amount").getOrElse(3).asJson
        )
      case _ => Json.obj()

  end auditTarget

end DesktopWriteGate
