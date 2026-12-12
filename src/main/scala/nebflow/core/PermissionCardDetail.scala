package nebflow.core

import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.tools.{BashTool, RealDiffPreview}
import nebflow.shared.ToolCall

/**
 * 审批卡的三要素载荷：**命令正文 + 为什么危险 + 作用域**（报障批 2026-11-19）。
 *
 * WHY 单点在这里：作者 2026-11-19 17:30 实拍的控制台卡只有「ⓘ 危险操作：」+
 * 「允许 Bash？」两行 —— 要执行什么命令、为什么算危险、在哪个设备哪个目录，
 * 卡上一个字都没有，用户只能盲批。三要素都是**引擎已经知道的事实**，只是从来没
 * 下发过：正文 = ToolCall 的参数；理由 = 判定闸（[[ToolReversibility.askReason]] /
 * `BashTool.dangerVerdict`）自己的命中规则；作用域 = 执行上下文（项目根 / 目标路径 /
 * 本机设备名）。
 *
 * 纪律：本对象**只投影既有判定**，不做任何新的风险判断（前端更不许自猜）；
 * 每个字符串字段都有界（超长显式标注截断量，绝不静默裁掉）。
 */
object PermissionCardDetail:

  /** 单个字符串参数在卡片正文里的上限（超过显式标注，不静默截断）。 */
  val MaxInlineChars: Int = 4000

  /** 档位 + 命中规则（0 = 未命中任何风险档）。 */
  final case class Level(value: Int, ruleId: String, label: String)

  object Level:
    val Safe: Level = Level(0, "", "")

  /**
   * 工具调用的危险档位（与 `AgentSessionExecution` 改前的 dangerLevel 逐字同源：
   * Bash 走 `BashTool.dangerLevel`，Curl 非只读方法 = 2，其余 = 1）。
   * cu-write-gate 批（2026-12-02）：写类五动词一律 dangerLevel 2（最高审确认卡，
   * 卡首横幅「危险操作：桌面键入（desktop_type）」，设计稿 §四②/§五样张）。
   */
  def levelOf(call: ToolCall): Level =
    if nebflow.core.desktop.DesktopWriteGate.isWriteVerb(call.name) then
      Level(2, "desktop.write-gate", nebflow.core.desktop.DesktopWriteGate.levelLabel(call.name))
    else
      call.name match
        case "Bash" =>
          call.input("command").flatMap(_.asString) match
            case Some(cmd) =>
              val v = BashTool.dangerVerdict(cmd)
              Level(v.level, v.ruleId, v.label)
            case None => Level.Safe
        case "Curl" =>
          call.input("method").flatMap(_.asString).map(_.toUpperCase) match
            case Some(m) if !Set("GET", "HEAD", "OPTIONS").contains(m) =>
              Level(2, "curl.non-safe-method", s"网络写操作（$m 非只读方法）")
            case _ => Level.Safe
        case _ => Level(1, "", "")

  /**
   * `askPermission` 帧的**唯一组装点**（2026-12-12 插件挂载审批统一批）。
   *
   * WHY：权限卡有两个产出方——标准工具审批（`AgentSessionExecution.askUserPermission`）
   * 与宿主合成的会话级动作（`PresenceRoutes` 的 `stand plugin mount`）。改前两处各写
   * 一份字段清单，插件卡那份把 `dangerLevel` 写死成 1、也不走同一份档位投影 ⇒ 同一张
   * 卡两种形状。这里只做「已算好的事实 ⇒ 帧」的形状投影（`dangerLevel` 仍出自
   * [[levelOf]]，理由/作用域仍出自 [[build]]），**不做任何新判定**。
   */
  def frame(call: ToolCall, mode: SafetyMode, summary: String, permDetail: JsonObject): Json =
    Json.obj(
      "type" -> "askPermission".asJson,
      "toolName" -> call.name.asJson,
      "summary" -> summary.asJson,
      "input" -> call.input.asJson,
      "dangerLevel" -> levelOf(call).value.asJson,
      "safetyMode" -> SafetyMode.toString(mode).asJson,
      "permDetail" -> permDetail.asJson
    )

  /**
   * 命令正文：要执行的**实际文本**（Bash = 命令行原文，逐字保留换行；
   * Curl = `METHOD url`；文件类 = 目标路径；写类 = 经凭据遮蔽的动作摘要；
   * 其余 = 参数 JSON 的显式摘要）。
   */
  def commandText(call: ToolCall): String =
    if nebflow.core.desktop.DesktopWriteGate.isWriteVerb(call.name) then
      nebflow.core.desktop.DesktopWriteGate.actionSummary(call.name, call.input)
    else
      call.name match
        case "Bash" =>
          call.input("command").flatMap(_.asString).map(clip).getOrElse {
            val jobId = call.input("background_job_id").flatMap(_.asString).getOrElse("")
            val cancel = call.input("cancel_background_job").flatMap(_.asBoolean).getOrElse(false)
            if jobId.isEmpty then "(无命令文本：本调用只带后台任务参数)"
            else if cancel then s"(取消后台任务 $jobId)"
            else s"(等待后台任务 $jobId 的完成通知)"
          }
        case "Curl" =>
          val m = call.input("method").flatMap(_.asString).map(_.toUpperCase).getOrElse("GET")
          val url = call.input("url").flatMap(_.asString).getOrElse("(无 url 参数)")
          clip(s"$m $url")
        case _ =>
          val target = targetPathOf(call)
          val rest = Json.fromJsonObject(call.input).spaces2
          if target.isEmpty then clip(rest) else clip(target + "\n" + rest)

  /** 文件类操作的目标路径（无 ⇒ 空串）。 */
  def targetPathOf(call: ToolCall): String =
    val keys = List("file_path", "path", "target", "notebook_path")
    keys.flatMap(k => call.input(k).flatMap(_.asString)).find(_.trim.nonEmpty).map(_.trim).getOrElse("")

  /**
   * 卡片载荷（`askPermission` 帧的 `permDetail` 键）。
   *
   * 旧客户端不认识本键 ⇒ 忽略即可（纯加法，缺省不下发时既有帧逐字节不变）。
   * `reason` 取判定闸自己的命中规则；闸没有规则可报（例如写类工具的固定确认档）
   * 时回落该闸的固定标签 —— **任何情况下理由都非空**，因为「出卡」本身就是判定。
   */
  def build(
    call: ToolCall,
    cwd: String,
    mode: SafetyMode,
    reason: Option[ToolReversibility.AskReason],
    isRemoteExec: Boolean,
    deviceName: String,
    diffPreview: Option[RealDiffPreview.PreviewResult] = None,
    writeExtra: Option[JsonObject] = None
  ): JsonObject =
    val level = levelOf(call)
    val reasonJson = Json.obj(
      "gate" -> Json.fromString(
        reason
          .map(_.gate)
          .getOrElse(
            // 写类动词：门名如实标注（卡面理由行的闸来源）。
            if nebflow.core.desktop.DesktopWriteGate.isWriteVerb(call.name) then "DesktopWriteGate"
            else "ToolReversibility"
          )
      ),
      "ruleId" -> Json.fromString(
        reason
          .map(_.ruleId)
          .getOrElse(
            if nebflow.core.desktop.DesktopWriteGate.isWriteVerb(call.name) then "desktop.write-needs-confirm" else ""
          )
      ),
      "label" -> Json.fromString(
        reason
          .map(_.label)
          .getOrElse(
            if nebflow.core.desktop.DesktopWriteGate.isWriteVerb(call.name) then "写类门控 · 逐条确认" else ""
          )
      ),
      "level" -> level.value.asJson,
      "levelRuleId" -> level.ruleId.asJson,
      "levelLabel" -> level.label.asJson,
      "safetyMode" -> SafetyMode.toString(mode).asJson
    )
    val target = targetPathOf(call)
    val scopeJson = Json.obj(
      "device" -> deviceName.asJson,
      "cwd" -> cwd.asJson,
      "target" -> target.asJson,
      "remoteExec" -> isRemoteExec.asJson
    )
    val base = JsonObject(
      "tool" -> call.name.asJson,
      "command" -> commandText(call).asJson,
      "reason" -> reasonJson,
      "scope" -> scopeJson
    )
    val withWrite = writeExtra match
      case None => base
      case Some(extra) => base.add("write", Json.fromJsonObject(extra))
    diffPreview match
      case None => withWrite
      case Some(preview) => withWrite.add("diff", diffToJson(preview))

  end build

  private val MaxDiffChars: Int = 32000

  private def clipDiff(s: String): String =
    if s.length <= MaxDiffChars then s
    else s.take(MaxDiffChars) + s"\n…（diff 超长，此处展示前 $MaxDiffChars 字/共 ${s.length} 字）"

  def diffToJson(preview: RealDiffPreview.PreviewResult): Json =
    preview match
      case RealDiffPreview.PreviewResult.UnifiedDiff(text, added, removed) =>
        Json.obj(
          "status" -> "diff".asJson,
          "text" -> clipDiff(text).asJson,
          "reason" -> "".asJson,
          "isNewFile" -> false.asJson,
          "addedLines" -> added.asJson,
          "removedLines" -> removed.asJson
        )
      case RealDiffPreview.PreviewResult.NewFile(text, added) =>
        Json.obj(
          "status" -> "new_file".asJson,
          "text" -> clipDiff(text).asJson,
          "reason" -> "".asJson,
          "isNewFile" -> true.asJson,
          "addedLines" -> added.asJson,
          "removedLines" -> 0.asJson
        )
      case RealDiffPreview.PreviewResult.Unavailable(reason) =>
        Json.obj(
          "status" -> "unavailable".asJson,
          "text" -> "".asJson,
          "reason" -> reason.asJson,
          "isNewFile" -> false.asJson,
          "addedLines" -> 0.asJson,
          "removedLines" -> 0.asJson
        )

  private def clip(s: String): String =
    if s.length <= MaxInlineChars then s
    else s.take(MaxInlineChars) + s"\n…（正文超长，此处展示前 $MaxInlineChars 字/共 ${s.length} 字；完整参数见工具卡）"
end PermissionCardDetail
