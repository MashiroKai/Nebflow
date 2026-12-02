package nebflow.core.desktop

import cats.effect.IO
import io.circe.JsonObject
import io.circe.syntax.*
import nebflow.shared.PathUtil

/* ═══════════════════════════════════════════════════════════════════════════
 * cu-stage2（2026-12-02）· 桌面录制执行体（P2 长尾 · 审计「两侧同缺」项）
 *
 * v1 形态（设计裁定，任务书授权范围内最小实现；假设已在报告声明）：
 *  · 全屏帧序列 PNG：Windows = System.Drawing CopyFromScreen 循环；macOS =
 *    screencapture -x 循环（两腿同构、零新依赖）；macOS `screencapture -v` 整段
 *    视频腿（macOS 15+）登记待 Mac 实机验证，本批不启用。
 *  · 录制是**观测面动作**（零点击/键入参与，与截图同族）；但连续截屏敏感面大于
 *    单帧 ⇒ desktop_record（start）走写类同门（开关+急停+熔断+逐条确认卡），
 *    desktop_record_stop 安全动词自动放行＋审计。
 *  · 引擎级单路：同一时刻最多一路录制（第二个 start = RECORD-BUSY）。
 *  · 帧循环 = **detached 自持子进程**（引擎不伴跑）；自带上限自终止（安全网），
 *    正常停止 = 引擎杀进程树＋写 manifest.json。
 *  · 产物落 captures/desktop/record/<yyyyMMdd_HHmmss>/；manifest 由 stop 落盘。
 * 红线：本模块零输入注入（循环脚本只截屏不键入——DesktopRecordSpec 静态断言钉死）；
 * 本批零真实录制运行（真实录制留 opt-in 清单），测试全部走 Controller 注入缝。
 * ═══════════════════════════════════════════════════════════════════════════ */
object DesktopRecord:

  // ── 参数与钳制（纯函数）───────────────────────────────────────────────
  final case class RecordRequest(frameMs: Int, maxDurationSec: Int)

  val FrameMsDefault: Int = 1000
  val FrameMsMin: Int = 200
  val FrameMsMax: Int = 5000
  val DurationDefault: Int = 120
  val DurationMin: Int = 10
  val DurationMax: Int = 300

  def clampFrameMs(v: Option[Int]): Int =
    v.map(x => math.max(FrameMsMin, math.min(FrameMsMax, x))).getOrElse(FrameMsDefault)

  def clampDurationSec(v: Option[Int]): Int =
    v.map(x => math.max(DurationMin, math.min(DurationMax, x))).getOrElse(DurationDefault)

  /** 帧数上限 = 时长 × 频率（循环自终止安全网）。 */
  def maxFrames(req: RecordRequest): Int = math.max(1, req.maxDurationSec * 1000 / req.frameMs)

  // ── 产物目录（rootOverride = 测试装配点：测试注入临时目录，绝不触真实数据根）──
  @volatile var rootOverride: Option[os.Path] = None
  def recordRoot: os.Path = rootOverride.getOrElse(DesktopObserve.captureDir / "record")

  /** 会话目录（同秒先 stop 后立刻 start 会撞同名——加序号后缀，产物互不覆盖）。 */
  def newSessionDir(stamp: String): os.Path =
    val base = recordRoot / stamp
    if !os.exists(base) then base
    else
      LazyList
        .from(2)
        .map(i => recordRoot / s"$stamp-$i")
        .find(p => !os.exists(p))
        .getOrElse(recordRoot / s"$stamp-${System.currentTimeMillis()}")

  def stampNow: String =
    java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))

  // ── 帧循环脚本（平台腿；静态断言钉死只读红线）─────────────────────────
  /** Windows 腿前奏（自含：编码纪律 + 图程序集；错误静默＝循环体自持）。 */
  val WindowsLoopPreamble: String =
    "[Console]::OutputEncoding=[System.Text.Encoding]::UTF8; $ErrorActionPreference='SilentlyContinue'; Add-Type -AssemblyName System.Drawing,System.Windows.Forms;"

  /** Windows 腿：PowerShell CopyFromScreen 帧循环（上限自终止）。 */
  def windowsLoopScript(dirArg: String, frameMs: Int, maxN: Int): String =
    s"""$WindowsLoopPreamble
       |$$dir=${DesktopWrite.psQuote(dirArg)}
       |$$bounds=[System.Windows.Forms.SystemInformation]::VirtualScreen;
       |$$bmp=New-Object System.Drawing.Bitmap $$bounds.Width,$$bounds.Height;
       |$$g=[System.Drawing.Graphics]::FromImage($$bmp);
       |$$i=0;
       |while($$i -lt $maxN) {
       |  $$g.CopyFromScreen($$bounds.X,$$bounds.Y,0,0,$$bmp.Size);
       |  $$bmp.Save((Join-Path $$dir ('frame_{0:d5}.png' -f $$i)),[System.Drawing.Imaging.ImageFormat]::Png);
       |  $$i++; Start-Sleep -Milliseconds $frameMs
       |}""".stripMargin

  /** macOS 腿：screencapture -x 帧循环（上限自终止；-v 整段腿待实机，见头注）。 */
  def macLoopScript(dirArg: String, frameMs: Int, maxN: Int): String =
    val sleepSec = f"${frameMs / 1000.0}%.2f"
    s"""i=0
       |while [ $$i -lt $maxN ]; do
       |  screencapture -x "${dirArg}/frame_$$(printf '%05d' $$i).png"
       |  i=$$((i+1))
       |  sleep $sleepSec
       |done""".stripMargin

  /** 循环命令（平台分派单点）。 */
  def loopCommand(dirArg: String, req: RecordRequest): List[String] =
    val maxN = maxFrames(req)
    if DesktopObserve.isWindows then
      List(
        "powershell",
        "-NoProfile",
        "-NonInteractive",
        "-EncodedCommand",
        java.util.Base64.getEncoder.encodeToString(
          windowsLoopScript(dirArg, req.frameMs, maxN).getBytes(java.nio.charset.StandardCharsets.UTF_16LE)
        )
      )
    else List("bash", "-c", macLoopScript(dirArg, req.frameMs, maxN))

  // ── 启动/停止缝（测试注入假控制器；零真实进程）─────────────────────────
  trait Controller:
    /** detached 启动帧循环；Right(pid)。失败 Left（不重试）。 */
    def launch(cmd: List[String], dir: os.Path): IO[Either[String, Long]]

    /** 终止进程树（Windows taskkill /F /T /PID；POSIX kill -TERM）。 */
    def killTree(pid: Long): IO[Unit]

  /** 产线控制器（真实进程面——本批不在任何测试里触达）。 */
  object LiveController extends Controller:

    override def launch(cmd: List[String], dir: os.Path): IO[Either[String, Long]] =
      IO.blocking {
        val pb = new ProcessBuilder(cmd*)
        pb.redirectErrorStream(true)
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo((dir / "loop.log").toIO))
        val proc = pb.start()
        val pid = proc.pid()
        Right(pid)
      }.handleErrorWith(e =>
        IO.pure(Left(s"record launch failed: ${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)}"))
      )

    override def killTree(pid: Long): IO[Unit] =
      IO.blocking {
        val cmd =
          if DesktopObserve.isWindows then List("taskkill", "/F", "/T", "/PID", pid.toString)
          else List("kill", "-TERM", pid.toString)
        val pb = new ProcessBuilder(cmd*)
        pb.redirectErrorStream(true)
        val proc = pb.start()
        proc.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
        proc.destroyForcibly()
        ()
      }.handleErrorWith(_ => IO.unit)

  @volatile var controller: Controller = LiveController

  // ── 引擎级单路会话态 ───────────────────────────────────────────────────
  final case class RecordSession(dir: os.Path, startedMs: Long, req: RecordRequest, pid: Long)

  val CodeBusy: String = "RECORD-BUSY"
  val CodeInactive: String = "RECORD-INACTIVE"

  @volatile private var current: Option[RecordSession] = None

  def activeSession: Option[RecordSession] = current

  /**
   * 开新录制（引擎级互斥：已有在录 = Left(RECORD-BUSY)）。目录创建失败 = Left。
   * 会话态判定 **必须延迟到运行期**（IO.defer）——预构建的 IO 重跑时以当下状态判定。
   */
  def start(req: RecordRequest): IO[Either[String, RecordSession]] =
    IO.defer {
      current match
        case Some(_) => IO.pure(Left(s"$CodeBusy: 一路录制已在进行（同一时刻只允许一路）"))
        case None =>
          IO.blocking {
            val dir = newSessionDir(stampNow)
            os.makeDir.all(dir)
            dir
          }.flatMap { dir =>
            controller.launch(loopCommand(dir.toString, req), dir).flatMap {
              case Left(e) => IO.pure(Left(e))
              case Right(pid) =>
                val session = RecordSession(dir, System.currentTimeMillis(), req, pid)
                current = Some(session)
                IO.pure(Right(session))
            }
          }
    }

  /** 已落帧数（目录 frame_*.png 计数；只读）。 */
  def frameCount(dir: os.Path): IO[Int] =
    IO.blocking {
      if !os.exists(dir) then 0
      else os.list(dir).count(p => p.last.startsWith("frame_") && p.last.endsWith(".png"))
    }.handleErrorWith(_ => IO.pure(0))

  /** manifest 行（纯函数；只含元数据，无任何内容面）。 */
  def manifestJson(session: RecordSession, stoppedAt: Long, frames: Int): JsonObject = JsonObject(
    "startedAt" -> session.startedMs.asJson,
    "stoppedAt" -> stoppedAt.asJson,
    "dir" -> session.dir.toString.asJson,
    "frameMs" -> session.req.frameMs.asJson,
    "maxDurationSec" -> session.req.maxDurationSec.asJson,
    "frames" -> frames.asJson,
    "platform" -> (if DesktopObserve.isWindows then "windows" else if DesktopObserve.isMac then "macos" else "other")
    .asJson
  )

  /**
   * 停止：杀进程树 → 数帧 → 落 manifest.json → 清会话态。无在录 = Left(RECORD-INACTIVE)。
   * 会话态判定 **必须延迟到运行期**（IO.defer）——构造期固化 match 会把预构建的
   * stop IO 钉死在「无在录」分支（DesktopRecordSpec 抓到过）。
   */
  def stop(): IO[Either[String, JsonObject]] =
    IO.defer {
      current match
        case None => IO.pure(Left(s"$CodeInactive: 没有进行中的录制"))
        case Some(session) =>
          controller.killTree(session.pid).flatMap { _ =>
            frameCount(session.dir).flatMap { frames =>
              val stoppedAt = System.currentTimeMillis()
              val manifest = manifestJson(session, stoppedAt, frames)
              IO.blocking(
                os.write.over(session.dir / "manifest.json", io.circe.Json.fromJsonObject(manifest).noSpaces + "\n")
              ).handleErrorWith(_ => IO.unit)
                .map { _ =>
                  current = None
                  Right(manifest)
                }
            }
          }
    }

  /** 状态读数（面板/工具回执共用；纯读；同 start/stop：判定延迟到运行期）。 */
  def statusJson: IO[JsonObject] =
    IO.defer {
      current match
        case None => IO.pure(JsonObject("active" -> false.asJson))
        case Some(session) =>
          frameCount(session.dir).map { frames =>
            JsonObject(
              "active" -> true.asJson,
              "dir" -> session.dir.toString.asJson,
              "elapsedSec" -> ((System.currentTimeMillis() - session.startedMs) / 1000).asJson,
              "frameMs" -> session.req.frameMs.asJson,
              "maxDurationSec" -> session.req.maxDurationSec.asJson,
              "frames" -> frames.asJson,
              "pid" -> session.pid.asJson
            )
          }
    }

  /** 测试装配点（全清）。 */
  def reset(): Unit = current = None

end DesktopRecord
