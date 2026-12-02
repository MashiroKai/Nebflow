package nebflow.core.tools

import cats.effect.IO
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.desktop.{DesktopPolicy, DesktopRecord, DesktopWrite, DesktopWriteGate}

/* ═══════════════════════════════════════════════════════════════════════════
 * cu-stage2（2026-12-02）· 桌面录制动词面（P2 长尾）
 *
 * desktop_record（start）：写类同门——身份 → 全局开关（默认关）→ 宿主永拒/管理面
 * （无目标窗，目标自由动词）→ 急停 → 熔断 → 逐条确认卡（isWriteVerb 已收录，
 * AgentSessionExecution 卡前判定对 TargetFreeVerbs 跳过窗口探针）→ 执行（detached
 * 帧循环）→ 审计落账。录制占熔断 1 格（连续截屏敏感面大于单帧截图，保守同门）。
 *
 * desktop_record_stop：安全动词（停止=消除敏感面）自动放行＋审计；无在录 =
 * RECORD-INACTIVE 如实回错（不计熔断——停止不产生风险）。
 *
 * 授权面：computer-use 插件 org.nebflow/engine-tools 声明（分域查表），挂载即授权。
 * ═══════════════════════════════════════════════════════════════════════════ */
object DesktopRecordStartTool extends DesktopWriteVerbTool:

  val Name: String = "desktop_record"
  override def name: String = Name
  override def verb: String = Name

  override def description: String =
    """Start a FULL-SCREEN screen recording on this machine (WRITE-CLASS VERB — per-action confirmation card; switch/kill/breaker all apply; engine-level single recording at a time). Frames are written as a PNG sequence into captures/desktop/record/<timestamp>/ (zero-dep frame loop; macOS `screencapture -v` movie leg is pending real-machine validation). `frameMs` per-frame interval 200-5000 (default 1000); `maxDurationSec` hard cap 10-300 (default 120) — the loop self-terminates at the cap, and desktop_record_stop ends it early with a manifest.json. Recording is OBSERVATION-ONLY (no clicks/keys are ever sent), but continuous capture is gated like write verbs because its sensitive surface is larger than a single screenshot. One audit line per start; session breaker counts it as one slot."""

  override def inputSchema: JsonObject =
    obj(
      "frameMs" -> prop("integer", "Per-frame interval in ms (200-5000, default 1000)."),
      "maxDurationSec" -> prop("integer", "Hard cap in seconds (10-300, default 120).")
    )()

  override def summarize(input: JsonObject): String =
    s"desktop_record(frameMs=${num(input, "frameMs").getOrElse(1000)}, cap=${num(input, "maxDurationSec").getOrElse(120)}s)"

  override def call(input: JsonObject, ctx: ToolContext): IO[Either[ToolError, String]] =
    guarded(ctx)(input) {
      val req = DesktopRecord.RecordRequest(
        frameMs = DesktopRecord.clampFrameMs(num(input, "frameMs")),
        maxDurationSec = DesktopRecord.clampDurationSec(num(input, "maxDurationSec"))
      )
      execAndAudit(input, ctx) {
        DesktopRecord.start(req).map {
          case Left(e) => Left(e)
          case Right(session) =>
            Right(
              DesktopWrite.ExecOutcome(
                "record-start",
                s"dir=${session.dir} pid=${session.pid} frameMs=${req.frameMs} cap=${req.maxDurationSec}s"
              )
            )
        }
      }
    }

end DesktopRecordStartTool

object DesktopRecordStopTool extends Tool:

  val Name: String = "desktop_record_stop"
  override def name: String = Name

  override def requiresTrustedExecutionIdentity: Boolean = true

  override def description: String =
    """Stop the running screen recording (SAFE verb — auto-allowed, audited; kills the frame-loop process tree and writes manifest.json into the recording directory). Returns the recording summary (dir/frames/duration). RECORD-INACTIVE if nothing is recording (never breaker-counted)."""

  override def inputSchema: JsonObject = JsonObject(
    "type" -> "object".asJson,
    "properties" -> Json.fromFields(Seq.empty),
    "required" -> Json.arr()
  )

  override def summarize(input: JsonObject): String = s"desktop_record_stop()"

  override def summarizeResult(input: JsonObject, result: String): String =
    if result.length > 160 then result.take(157) + "..." else result

  override def call(input: JsonObject, ctx: ToolContext): IO[Either[ToolError, String]] =
    // 身份基本校验（与观测面 callerAllowed 同款）；安全动词不进写类门、不计熔断。
    if !DesktopPolicy.callerAllowed(ctx.isNebulaRoot, ctx.sessionId) then
      IO.pure(Left(ToolError(s"$Name: permission denied — desktop verbs require a session identity.")))
    else
      DesktopRecord.stop().flatMap {
        case Left(e) =>
          auditStop(ctx, result = "failed", code = e.takeWhile(_ != ':')).as(Left(ToolError(s"$Name: $e")))
        case Right(manifest) =>
          auditStop(ctx, result = "ok", code = "OK").as(
            Right(
              s"desktop_record stopped: frames=${manifest("frames").map(_.asNumber.flatMap(_.toInt).getOrElse(0)).getOrElse(0)}, " +
                s"dir=${manifest("dir").flatMap(_.asString).getOrElse("?")} — manifest.json 已落盘"
            )
          )
      }

  /** 停止审计行（与写类同文件同形状；verb=desktop_record_stop）。 */
  private def auditStop(ctx: ToolContext, result: String, code: String): IO[Unit] =
    val sid = ctx.sessionId.getOrElse("")
    val row = DesktopWriteGate.auditJson(
      ts = DesktopWriteGate.nowStamp,
      verb = Name,
      session = sid,
      agent = ctx.agentDef.map(_.name).getOrElse("unknown"),
      app = "",
      pid = None,
      window = "",
      target = Json.obj("action" -> "stop".asJson),
      execLevel = "none",
      result = result,
      code = code,
      ms = 0L,
      sessionCount = DesktopWriteGate.DesktopWriteBreaker.snapshot(sid).approved,
      consecFail = DesktopWriteGate.DesktopWriteBreaker.snapshot(sid).consecFail
    )
    DesktopWrite.Audit.write(row) *>
      nebflow.shared.NebflowLogger
        .forName("nebflow.audit")
        .info(s"event=desktopWrite verb=$Name session=$sid result=$result code=$code ms=0")
        .handleErrorWith(_ => IO.unit)

end DesktopRecordStopTool

/** 录制动词登记（computer-use 插件挂载后可用；不进 builtins 默认面）。 */
object DesktopRecordPluginTools:

  val All: Map[String, Tool] =
    List[Tool](DesktopRecordStartTool, DesktopRecordStopTool).map(t => t.name -> t).toMap

/** 录制动词名单（单点）：插件白名单与 registry 共用。 */
object DesktopRecordVerbNames:

  val All: List[String] = List(DesktopRecordStartTool.Name, DesktopRecordStopTool.Name)

end DesktopRecordVerbNames
