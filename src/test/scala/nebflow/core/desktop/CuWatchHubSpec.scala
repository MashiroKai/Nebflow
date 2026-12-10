package nebflow.core.desktop

import munit.FunSuite

import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}

class CuWatchHubSpec extends FunSuite:

  test("single-pump multi-subscriber fan-out shares one capture session and cleans up on last close") {
    val sessionsCreated = new AtomicInteger(0)
    val sessionsClosed = new AtomicInteger(0)
    val hub = new CuWatchHub(
      openCaptureSession = () =>
        sessionsCreated.incrementAndGet()
        new DesktopObserveWindows.WindowCaptureSession:
          private val seq = new AtomicInteger(0)
          override def capture(hwnd: Long, pid: Long, processStartTimeMs: Long) =
            val n = seq.incrementAndGet()
            Right(DesktopObserveWindows.CapturedWindowFrame(640, 480, s"FRAME_$n", 1000L + n))
          override def close(): Unit =
            sessionsClosed.incrementAndGet()
      ,
      pollIntervalMs = 20L
    )

    val s1 = hub.subscribe("sess-1", "local", "hwnd:a:pid:1:start:2", 1L, 10L, 1L, 2L)
    val s2 = hub.subscribe("sess-1", "local", "hwnd:a:pid:1:start:2", 1L, 10L, 1L, 2L)
    assertEquals(hub.activePumpCount, 1)
    assertEquals(sessionsCreated.get(), 1)

    val deadline = System.currentTimeMillis() + 2000L
    var f1: Option[String] = None
    var f2: Option[String] = None
    while (f1.isEmpty || f2.isEmpty) && System.currentTimeMillis() < deadline do
      if f1.isEmpty then f1 = s1.takeFrame()
      if f2.isEmpty then f2 = s2.takeFrame()
      Thread.sleep(15L)

    assert(f1.exists(_.contains("FRAME_")))
    assert(f2.exists(_.contains("FRAME_")))

    s1.close()
    assertEquals(hub.activePumpCount, 1)
    s2.close()
    Thread.sleep(80L)
    assertEquals(hub.activePumpCount, 0)
    assertEquals(sessionsClosed.get(), 1)
  }

  test("TARGET_GONE triggers invalidate callback, marks subscribers terminal, and stops pump") {
    val invalidated = new AtomicReference[Option[(String, String, String, String)]](None)
    val failNow = new AtomicBoolean(false)
    val hub = new CuWatchHub(
      openCaptureSession = () =>
        new DesktopObserveWindows.WindowCaptureSession:
          override def capture(hwnd: Long, pid: Long, processStartTimeMs: Long) =
            if failNow.get() then Left("TARGET_GONE")
            else Right(DesktopObserveWindows.CapturedWindowFrame(320, 240, "OK", 100L))
          override def close(): Unit = ()
      ,
      pollIntervalMs = 20L,
      onInvalidate = (sid, dev, key, reason) => invalidated.set(Some((sid, dev, key, reason)))
    )

    val sub = hub.subscribe("sess-2", "local", "hwnd:b:pid:2:start:3", 5L, 11L, 2L, 3L)
    Thread.sleep(50L)
    failNow.set(true)

    val deadline = System.currentTimeMillis() + 2000L
    while sub.terminalState.isEmpty && System.currentTimeMillis() < deadline do Thread.sleep(15L)

    assertEquals(sub.terminalState, Some("TARGET_GONE"))
    assertEquals(invalidated.get(), Some(("sess-2", "local", "hwnd:b:pid:2:start:3", "TARGET_GONE")))
    assertEquals(hub.activePumpCount, 0)
    sub.close()
  }

  test("ISOLATED_CAPTURE_UNAVAILABLE surfaces error without closing target or falling back") {
    val invalidated = new AtomicBoolean(false)
    val unavailable = new AtomicBoolean(true)
    val hub = new CuWatchHub(
      openCaptureSession = () =>
        new DesktopObserveWindows.WindowCaptureSession:
          override def capture(hwnd: Long, pid: Long, processStartTimeMs: Long) =
            if unavailable.get() then Left("ISOLATED_CAPTURE_UNAVAILABLE")
            else Right(DesktopObserveWindows.CapturedWindowFrame(320, 240, "RESUMED", 200L))
          override def close(): Unit = ()
      ,
      pollIntervalMs = 20L,
      onInvalidate = (_, _, _, _) => invalidated.set(true)
    )

    val sub = hub.subscribe("sess-3", "local", "hwnd:c:pid:3:start:4", 1L, 12L, 3L, 4L)
    val deadline = System.currentTimeMillis() + 2000L
    var err: Option[String] = None
    while err.isEmpty && System.currentTimeMillis() < deadline do
      err = sub.takeError()
      Thread.sleep(15L)

    assertEquals(err, Some("ISOLATED_CAPTURE_UNAVAILABLE"))
    assertEquals(sub.terminalState, None)
    assert(!invalidated.get())

    unavailable.set(false)
    var frame: Option[String] = None
    val deadline2 = System.currentTimeMillis() + 2000L
    while frame.isEmpty && System.currentTimeMillis() < deadline2 do
      frame = sub.takeFrame()
      Thread.sleep(15L)
    assert(frame.exists(_.contains("RESUMED")))
    sub.close()
  }

end CuWatchHubSpec
