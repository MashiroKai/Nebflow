package nebflow.core.browser

import io.circe.Json
import io.circe.syntax.*

import java.nio.file.{Files, Path, Paths}
import java.util.Base64

import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.control.NonFatal

/*
 * BU P2 · 录制 WebM（权威依据：vault 审计文档主线三（P2）「录制（可选）：CDP screencast 转
 * WebM，任务回放存证用；优先级最低，缺了不挡主线一、二」；ZCode 侧对照「`tab.recording` 起
 * 停页签录像，产 WebM」；现状审计 §五#6 验证方法「任务回放产物」。）
 *
 * 纯策略层（无 IO 或仅文件存在性探测，可单测）：
 * - 帧解析：Page.screencastFrame 事件参数 → (sessionId, base64 jpeg, 时间戳可选)。
 * - 编码器面：ffmpeg 可执行文件解析——env NEBFLOW_RECORDER_FFMPEG 显式路径 → Playwright
 *   缓存目录（PLAYWRIGHT_BROWSERS_PATH / %LOCALAPPDATA%/ms-playwright）glob ffmpeg-* →
 *   PATH 上的 ffmpeg。缺编码器在起录时显式报错（不空跑、不静默降级）。
 * - 编码参数：image2pipe 喂 JPEG，libvpx 产 WebM（VP8），固定标称帧率；deadline realtime。
 * - 帧帽：达到帧帽即内部停流（收满为止的环形语义——与接管「慢客户端只留最新帧」同族的
 *   有界纪律），回执如实注记 capped。
 * 产物落位走 P1 的 EvidenceTemp 批次（BrowserEvidence.evidenceCopy，失败路径也 finish 防滞留）。
 */
object BrowserRecording:

  /** 帧帽：达到即内部停流（约 5 分钟 @ 标称 4fps；screencast 只在页面变化时出帧，通常远少）。 */
  val MaxFrames: Int = 1200

  /** 编码标称帧率（screencast 损伤驱动出帧，间隔不均，回放按此标称速率）。 */
  val NominalFps: Int = 4

  /** 事件参数 → 帧。缺 data（心跳/空帧）→ None。 */
  final case class Frame(sessionId: Int, dataBase64: String, timestampMs: Option[Long])

  def parseScreencastFrame(params: Json): Option[Frame] =
    val c = params.hcursor
    for
      id <- c.get[Int]("sessionId").toOption
      data <- c.get[String]("data").toOption
    yield Frame(id, data, c.downField("metadata").get[Long]("timestamp").toOption)

  /** startScreencast 参数（与接管/围观画面台同帽：jpeg、质量 60、最长边 1280）。 */
  def startScreencastParams: Json =
    Json.obj(
      "format" -> "jpeg".asJson,
      "quality" -> 60.asJson,
      "maxWidth" -> 1280.asJson,
      "maxHeight" -> 1280.asJson,
      "everyNthFrame" -> 1.asJson
    )

  /** ffmpeg 编码参数：stdin image2pipe（JPEG）→ libvpx WebM。输出路径在尾。 */
  def ffmpegArgs(out: Path): List[String] =
    List(
      "-nostdin",
      "-y",
      "-loglevel",
      "error",
      "-f",
      "image2pipe",
      "-framerate",
      NominalFps.toString,
      "-c:v",
      "mjpeg",
      "-i",
      "pipe:0",
      "-c:v",
      "libvpx",
      "-b:v",
      "1M",
      "-deadline",
      "realtime",
      "-cpu-used",
      "8",
      "-f",
      "webm",
      out.toString
    )

  /** 补帧数：0 帧由调用方显式报错（不产空视频）；恰 1 帧补 1（成 2 帧保证合法流）；其余不补。 */
  def padFrames(count: Int): Int =
    if count == 1 then 1 else 0

  /**
   * ffmpeg 可执行文件解析（IO 仅存在性探测）：env 显式路径 → Playwright 缓存 glob →
   * PATH 名 `ffmpeg`（存在性不可检时原样返回，交由进程启动如实失败）。
   */
  def ffmpegExecutable(env: String => Option[String], osName: String): Option[Path] =
    env("NEBFLOW_RECORDER_FFMPEG").map(_.trim).filter(_.nonEmpty).map(Paths.get(_)) match
      case Some(p) => Some(p)
      case None =>
        cacheDirs(env, osName).flatMap(dir => globFfmpeg(dir)).headOption match
          case Some(p) => Some(p)
          case None => Some(Paths.get("ffmpeg"))

  /** Playwright 浏览器缓存目录候选（PLAYWRIGHT_BROWSERS_PATH 优先，Windows 默认 %LOCALAPPDATA%）。 */
  private def cacheDirs(env: String => Option[String], osName: String): List[Path] =
    val fromEnv = env("PLAYWRIGHT_BROWSERS_PATH").map(_.trim).filter(_.nonEmpty).map(Paths.get(_)).toList
    val default =
      if osName.toLowerCase.contains("win") then
        env("LOCALAPPDATA").map(base => Paths.get(base, "ms-playwright")).toList
      else Nil
    fromEnv ++ default

  /** 目录下 ffmpeg- 开头子目录里的可执行（深一层 glob；无可执行 → 空）。 */
  private def globFfmpeg(dir: Path): List[Path] =
    if !Files.isDirectory(dir) then Nil
    else
      Try(
        Files
          .list(dir)
          .iterator
          .asScala
          .toList
          .filter(d => Files.isDirectory(d) && d.getFileName.toString.startsWith("ffmpeg-"))
          .flatMap(d => Files.list(d).iterator.asScala.toList.filter(p => Files.isRegularFile(p)))
          .filter(p => p.getFileName.toString.toLowerCase.startsWith("ffmpeg"))
      ).getOrElse(Nil)

  /** 帧文件名：按到达序零填充（screencast 帧按序到达）。 */
  def frameFileName(seq: Int): String = f"frame$seq%06d.jpg"

  /** 停录回执 JSON（path 为证据副本绝对路径；缺副本时路径为留存原件并注记）。 */
  def receipt(
    session: String,
    path: String,
    frames: Int,
    durationMs: Long,
    bytes: Long,
    capped: Boolean,
    evidenceNote: String
  ): Json =
    Json.obj(
      "session" -> session.asJson,
      "recording" -> path.asJson,
      "frames" -> frames.asJson,
      "duration_ms" -> durationMs.asJson,
      "bytes" -> bytes.asJson,
      "capped" -> capped.asJson,
      "note" -> evidenceNote.asJson
    )

  /** 录制中会话的运行期句柄（引擎侧持有；本对象只定义形状供测试）。 */
  final case class RecordingMeta(session: String, startedAtMs: Long, targetWsUrl: String)

  /** 起录重复显式报错文案（单会话同时最多一条录制）。 */
  def alreadyRecordingMsg(session: String): String =
    s"会话 '$session' 已在录制中。先调用 browser_record_stop 结束当前录制再起录。"

  /** 无编码器显式报错文案（fail-fast，不空跑）。 */
  val NoEncoderMsg: String =
    "录制不可用：本机未找到 ffmpeg 编码器。可设置 NEBFLOW_RECORDER_FFMPEG 指向 ffmpeg 可执行文件，或安装 Playwright 浏览器缓存（含 ffmpeg）。"

  /** 安全删除目录树（录制的中间产物：帧文件与临时 webm；失败尽力而为）。 */
  def deleteTree(dir: Path): Unit =
    if Files.exists(dir) then
      Try {
        Files.walk(dir).sorted(java.util.Comparator.reverseOrder[Path]()).forEach(p => Files.deleteIfExists(p))
        ()
      }

  /** 惰性清扫：recordings 根下超过 ttlMs 的遗留帧目录（崩溃残留）在下次起录时清掉。 */
  def sweepStale(recordingsRoot: Path, nowMs: Long, ttlMs: Long): Unit =
    if Files.isDirectory(recordingsRoot) then
      Try {
        Files.list(recordingsRoot).iterator.asScala.toList.foreach { d =>
          Try(Files.getLastModifiedTime(d).toMillis).toOption match
            case Some(m) if nowMs - m > ttlMs => deleteTree(d)
            case _ => ()
        }
        ()
      }

  /** JPEG 落盘（帧文件）。 */
  def writeFrame(dir: Path, seq: Int, base64: String): Either[Throwable, Path] =
    try
      val file = dir.resolve(frameFileName(seq))
      Files.write(file, Base64.getDecoder.decode(base64))
      Right(file)
    catch case NonFatal(e) => Left(e)

end BrowserRecording
