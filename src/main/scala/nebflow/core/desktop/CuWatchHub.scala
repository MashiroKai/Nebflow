package nebflow.core.desktop

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import nebflow.core.livesession.{LiveKind, LiveSessions}

import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import java.util.concurrent.{ConcurrentHashMap, CopyOnWriteArrayList}

import scala.jdk.CollectionConverters.*

private[nebflow] trait CuWindowSource:
  def isWindowsPlatform: Boolean
  def platformName: String
  def listWindows: IO[Either[String, List[DesktopPolicy.WindowIdentityRow]]]
  def probeWindowAlive(hwnd: Long, pid: Long, processStartTimeMs: Long): IO[Either[String, Boolean]]
  def openCaptureSession(): DesktopObserveWindows.WindowCaptureSession

private[nebflow] object LiveCuWindowSource extends CuWindowSource:
  override def isWindowsPlatform: Boolean = DesktopObserve.isWindows

  override def platformName: String =
    val os = Option(System.getProperty("os.name")).getOrElse("unknown").toLowerCase
    if os.contains("win") then "windows"
    else if os.contains("mac") then "macos"
    else os

  override def listWindows: IO[Either[String, List[DesktopPolicy.WindowIdentityRow]]] =
    DesktopObserveWindows.listWindowsWithId

  override def probeWindowAlive(hwnd: Long, pid: Long, processStartTimeMs: Long): IO[Either[String, Boolean]] =
    DesktopObserveWindows.probeWindowAlive(hwnd, pid, processStartTimeMs)

  override def openCaptureSession(): DesktopObserveWindows.WindowCaptureSession =
    DesktopObserveWindows.openWindowCaptureSession()

/**
 * CU M2 单泵多订只读窗口广播中心（与 BrowserWatchHub 同构）。
 *
 * 同一 `(taskSessionId, deviceId, targetKey, generation)` 共享一个隔离窗口采集会话，
 * 扇出到所有只读订阅端；窗口销毁或代次失配时立即调用 `LiveSessions.registry.invalidateTarget`
 * 并向所有订阅端推送 `target_closed` 终端状态（绝不自动跟随新窗口）。
 */
private[nebflow] final class CuWatchHub(
  openCaptureSession: () => DesktopObserveWindows.WindowCaptureSession = () =>
    DesktopObserveWindows.openWindowCaptureSession(),
  pollIntervalMs: Long = 200L,
  onInvalidate: (String, String, String, String) => Unit = (sid, dev, key, reason) =>
    LiveSessions.registry.invalidateTarget(LiveKind.Cu, sid, dev, key, reason)
):

  final case class PumpKey(taskSessionId: String, deviceId: String, targetKey: String, generation: Long)

  private final class Pump(
    val key: PumpKey,
    hwnd: Long,
    pid: Long,
    processStartTimeMs: Long
  ):
    private val subs = new CopyOnWriteArrayList[Sub]()
    private val closed = new AtomicBoolean(false)
    private val terminalReason = new AtomicReference[Option[String]](None)
    private val lastUnavailableCode = new AtomicReference[Option[String]](None)
    private val sessionRef = new AtomicReference[Option[DesktopObserveWindows.WindowCaptureSession]](None)
    @volatile private var worker: Option[Thread] = None

    def isClosed: Boolean = closed.get()

    def start(): Unit =
      val s = openCaptureSession()
      sessionRef.set(Some(s))
      val t = new Thread(
        () => runLoop(s),
        s"cu-watch-${key.taskSessionId}-${key.generation}"
      )
      t.setDaemon(true)
      worker = Some(t)
      t.start()

    private def runLoop(session: DesktopObserveWindows.WindowCaptureSession): Unit =
      try
        while !closed.get() && !subs.isEmpty do
          session.capture(hwnd, pid, processStartTimeMs) match
            case Right(frame) =>
              lastUnavailableCode.set(None)
              val payload = Json
                .obj(
                  "data" -> frame.base64Jpeg.asJson,
                  "metadata" -> Json.obj(
                    "width" -> frame.width.asJson,
                    "height" -> frame.height.asJson,
                    "timestampMs" -> frame.timestampMs.asJson,
                    "generation" -> key.generation.asJson,
                    "format" -> "jpeg".asJson
                  )
                )
                .noSpaces
              val it = subs.iterator()
              while it.hasNext do it.next().pushFrame(payload)
            case Left(code @ ("TARGET_GONE" | "GENERATION_MISMATCH")) =>
              onInvalidate(key.taskSessionId, key.deviceId, key.targetKey, code)
              failTerminal(code)
            case Left(code) =>
              if lastUnavailableCode.getAndSet(Some(code)) != Some(code) then
                val it = subs.iterator()
                while it.hasNext do it.next().pushStatusError(code)
          if !closed.get() then Thread.sleep(pollIntervalMs)
      catch
        case _: InterruptedException => ()
        case _: Throwable =>
          if !closed.get() then failTerminal("ISOLATED_CAPTURE_UNAVAILABLE")
      finally shutdown()

    def attach(): Sub =
      val sub = new Sub(this)
      subs.add(sub)
      terminalReason.get().foreach(sub.markTerminal)
      sub

    def detach(sub: Sub): Unit =
      subs.remove(sub)
      if subs.isEmpty then shutdown()

    private def failTerminal(reasonCode: String): Unit =
      if terminalReason.compareAndSet(None, Some(reasonCode)) then
        closed.set(true)
        val it = subs.iterator()
        while it.hasNext do it.next().markTerminal(reasonCode)
        pumps.remove(key, this)

    def shutdown(): Unit =
      closed.set(true)
      pumps.remove(key, this)
      worker.foreach(_.interrupt())
      sessionRef.getAndSet(None).foreach(s => scala.util.Try(s.close()))

  final class Sub private[CuWatchHub] (pump: Pump) extends AutoCloseable:
    private val latestFrame = new AtomicReference[Option[String]](None)
    private val terminalReason = new AtomicReference[Option[String]](None)
    private val pendingError = new AtomicReference[Option[String]](None)
    private val closedOnce = new AtomicBoolean(false)

    private[CuWatchHub] def pushFrame(json: String): Unit =
      latestFrame.set(Some(json))

    private[CuWatchHub] def pushStatusError(code: String): Unit =
      pendingError.set(Some(code))

    private[CuWatchHub] def markTerminal(reasonCode: String): Unit =
      terminalReason.compareAndSet(None, Some(reasonCode))

    def takeFrame(): Option[String] = latestFrame.getAndSet(None)
    def takeError(): Option[String] = pendingError.getAndSet(None)
    def terminalState: Option[String] = terminalReason.get()

    override def close(): Unit =
      if closedOnce.compareAndSet(false, true) then pump.detach(this)

  private val pumps = new ConcurrentHashMap[PumpKey, Pump]()

  def subscribe(
    taskSessionId: String,
    deviceId: String,
    targetKey: String,
    generation: Long,
    hwnd: Long,
    pid: Long,
    processStartTimeMs: Long
  ): Sub = synchronized {
    val key = PumpKey(taskSessionId, deviceId, targetKey, generation)
    val existing = pumps.get(key)
    val (pump, isNew) =
      if existing != null && !existing.isClosed then (existing, false)
      else
        val created = new Pump(key, hwnd, pid, processStartTimeMs)
        pumps.put(key, created)
        (created, true)
    val sub = pump.attach()
    if isNew then pump.start()
    sub
  }

  def activePumpCount: Int = pumps.size()

  def closeAll(): Unit = synchronized {
    pumps.values().asScala.toList.foreach(_.shutdown())
    pumps.clear()
  }

end CuWatchHub
