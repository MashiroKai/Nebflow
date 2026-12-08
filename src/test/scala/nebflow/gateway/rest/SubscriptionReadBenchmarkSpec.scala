package nebflow.gateway.rest

import cats.effect.{IO, Ref}
import cats.effect.std.Dispatcher
import cats.effect.unsafe.implicits.global
import io.circe.syntax.*
import munit.FunSuite
import nebflow.agent.{SharedResources, SubAgentTaskStore}
import nebflow.core.tools.RemoteBgOutputLog
import nebflow.gateway.*
import nebflow.llm.ModelCandidate
import nebflow.shared.{NebflowServiceConfig, ServiceLlmConfig, SubAgentTask, SubscriptionReadFlags}
import org.http4s.*
import org.http4s.headers.`Accept-Encoding`
import org.http4s.server.websocket.WebSocketBuilder2
import org.typelevel.ci.CIString

import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class SubscriptionReadBenchmarkSpec extends FunSuite:

  private val token = "bench-token"

  private def p95(samplesNs: Vector[Long]): Double =
    if samplesNs.isEmpty then 0.0
    else
      val sorted = samplesNs.sorted
      val idx = math.min(sorted.length - 1, math.ceil(sorted.length * 0.95).toInt - 1)
      sorted(math.max(0, idx)).toDouble / 1_000_000.0

  private def mkTask(taskId: String, parentId: String, rootId: String, desc: String, status: String, now: Long): SubAgentTask =
    SubAgentTask(
      taskId = taskId,
      parentSessionId = parentId,
      agentName = "coder",
      prompt = "Do work",
      description = desc,
      status = status,
      retryCount = 0,
      spawnedAt = now - 1000L,
      completedAt = if status == "completed" then Some(now) else None,
      lastError = None,
      source = "delegate",
      statusAt = Some(now),
      rootSessionId = Some(rootId)
    )

  private def runBash(cmd: String): String =
    val gitBash = "C:\\Program Files\\Git\\bin\\bash.exe"
    val exe = if java.nio.file.Files.exists(java.nio.file.Paths.get(gitBash)) then gitBash else "bash"
    val pb = new ProcessBuilder(exe, "-s")
    pb.redirectErrorStream(true)
    val proc = pb.start()
    proc.getOutputStream.write((cmd + "\n").getBytes(StandardCharsets.UTF_8))
    proc.getOutputStream.close()
    val bytes = proc.getInputStream.readAllBytes()
    val exit = proc.waitFor()
    assertEquals(exit, 0, s"bash exited $exit: ${new String(bytes, StandardCharsets.UTF_8)}")
    new String(bytes, StandardCharsets.UTF_8)

  test("Step 4 snapshot acceptance: 60x 304 zero-body under gzip, 61st 200 on change, auth-first, toggle fallback") {
    SubscriptionReadFlags.resetDefaults()
    val tmpRoot = os.Path(Files.createTempDirectory("sub-read-snap-acc").toRealPath().toString)
    val (dispatcher, releaseDispatcher) = Dispatcher.parallel[IO].allocated.unsafeRunSync()
    try
      val taskStore = new SubAgentTaskStore(tmpRoot / "subagent-tasks")
      val rootId = "node-root-bench"
      val now = System.currentTimeMillis()
      val rootTasks = (1 to 20).map { i =>
        mkTask(
          taskId = s"delegate-child-$i",
          parentId = rootId,
          rootId = rootId,
          desc = s"Task description $i " + ("x" * 120),
          status = if i % 2 == 0 then "completed" else "running",
          now = now
        )
      }.toList
      taskStore.saveTasks(rootId, rootTasks).unsafeRunSync()
      (1 to 20).foreach { p =>
        val otherRoot = s"node-other-$p"
        val otherList = List(
          mkTask(
            taskId = s"delegate-other-child-$p",
            parentId = otherRoot,
            rootId = otherRoot,
            desc = "Other task " + ("y" * 200),
            status = "completed",
            now = now
          )
        )
        taskStore.saveTasks(otherRoot, otherList).unsafeRunSync()
      }

      val cfg = NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))
      val inner = new RestApiRoutes(
        tokenRef = Ref.unsafe[IO, String](token),
        configRef = Ref.unsafe[IO, NebflowServiceConfig](cfg),
        sharedResources = SharedResources(
          llm = null,
          dispatcher = dispatcher,
          sessionStore = null,
          projectRoot = tmpRoot,
          thinkingConfigRef = null,
          rateLimiter = null,
          fileChangeTracker = null,
          contextWindow = 100_000,
          agentLibrary = null,
          taskStore = null,
          historyArchiver = null,
          fileLockManager = null,
          sessionModelOverrides = Ref.unsafe[IO, Map[String, ModelCandidate]](Map.empty),
          providerRegistry = null,
          healthMonitor = null,
          actorSystem = null,
          voiceMutedRef = Ref.unsafe[IO, Boolean](false),
          subAgentTaskStore = taskStore
        ),
        sessionStore = null,
        wsRoutes = null
      )
      val wsb = null.asInstanceOf[WebSocketBuilder2[IO]]
      val routes = ApiGzipMiddleware(inner.presenceWsRoutes(wsb))

      var lastEtag: Option[String] = None
      var status200 = 0
      var status304 = 0
      var wireBodyBytes = 0L
      val unchangedLatencies = Vector.newBuilder[Long]

      def doGet(auth: Option[String] = Some(token)): (Status, Long, Option[String], Option[String], Option[String]) =
        val base = Request[IO](
          Method.GET,
          Uri.unsafeFromString(s"/subagent-tasks/$rootId"),
          headers = Headers(
            `Accept-Encoding`(ContentCoding.gzip)
          )
        )
        val withAuth = auth.fold(base)(t => base.putHeaders(Header.Raw(CIString("Authorization"), s"Bearer $t")))
        val req = lastEtag.fold(withAuth)(e => withAuth.putHeaders(Header.Raw(CIString("If-None-Match"), e)))
        val t0 = System.nanoTime()
        val resp = routes(req).value.unsafeRunSync().getOrElse(fail("route fell through"))
        val bytes = resp.body.compile.toVector.unsafeRunSync()
        val dt = System.nanoTime() - t0
        val etag = resp.headers.get(CIString("ETag")).map(_.head.value)
        val vary = resp.headers.get(CIString("Vary")).map(_.head.value)
        val ce = resp.headers.get(CIString("Content-Encoding")).map(_.head.value)
        if auth.contains(token) then
          if resp.status == Status.Ok then status200 += 1
          else if resp.status == Status.NotModified then status304 += 1
          wireBodyBytes = wireBodyBytes + bytes.length.toLong
          etag.foreach(e => lastEtag = Some(e))
          unchangedLatencies += dt
        (resp.status, bytes.length.toLong, etag, vary, ce)

      // 1. Initial 200 + gzip + weak ETag + Vary
      val (initStatus, initBytes, initEtag, initVary, initCe) = doGet()
      assertEquals(initStatus, Status.Ok)
      assert(initBytes > 0)
      assertEquals(initCe, Some("gzip"))
      assert(initEtag.exists(_.startsWith("W/")), s"expected weak ETag, got $initEtag")
      assert(initVary.exists(_.contains("Accept-Encoding")), s"expected Vary: Accept-Encoding, got $initVary")

      // 2. 60 unchanged conditional reads -> all 304 with 0 body bytes and 0 extra disk scans
      val scansAfterInit = taskStore.totalDiskScans
      (1 to 60).foreach { i =>
        val (st, len, _, vary, _) = doGet()
        assertEquals(st, Status.NotModified, s"poll #$i expected 304")
        assertEquals(len, 0L, s"poll #$i expected 0 body bytes")
        assert(vary.exists(_.contains("Accept-Encoding")))
      }
      assertEquals(taskStore.totalDiskScans, scansAfterInit, "304 polls must do 0 disk scans")

      // 3. Auth before revalidation: revoked/invalid token with valid If-None-Match -> 403, never 304
      val (revokedStatus, _, _, _, _) = doGet(auth = Some("revoked-token"))
      assertEquals(revokedStatus, Status.Forbidden)

      // 4. Modify 61st -> 200 + new ETag + body
      val updatedTasks = rootTasks.updated(0, rootTasks.head.copy(status = "completed", completedAt = Some(now + 5000L)))
      taskStore.saveTasks(rootId, updatedTasks).unsafeRunSync()
      val (modStatus, modBytes, modEtag, _, modCe) = doGet()
      assertEquals(modStatus, Status.Ok)
      assert(modBytes > 0)
      assertEquals(modCe, Some("gzip"))
      assertNotEquals(modEtag, initEtag)

      val snapP95 = p95(unchangedLatencies.result().drop(1).dropRight(1))
      println(
        s"[AFTER_SNAPSHOT] requests=62 status200=$status200 status304=$status304 " +
          s"initBytes=$initBytes modBytes=$modBytes totalWireBodyBytes=$wireBodyBytes " +
          s"diskScans=${taskStore.totalDiskScans} diskBytesRead=${taskStore.totalDiskBytesRead} " +
          s"p95Ms=${f"$snapP95%.2f"}"
      )

      // 5. Independent toggle rollback verification
      SubscriptionReadFlags.setSnapshotWeakEtagEnabled(false)
      lastEtag = None
      val (rbStatus, _, strongStrippedEtag, _, rbCe) = doGet()
      assertEquals(rbStatus, Status.Ok)
      assertEquals(rbCe, Some("gzip"))
      assertEquals(strongStrippedEtag, None, "rollback weakEtag=false must fall back to strong ETag stripped by gzip")

      SubscriptionReadFlags.setSnapshotFastPathEnabled(false)
      val scansBeforeNoFast = taskStore.totalDiskScans
      doGet()
      assert(taskStore.totalDiskScans > scansBeforeNoFast, "rollback fastPath=false must scan disk")
    finally
      SubscriptionReadFlags.resetDefaults()
      releaseDispatcher.unsafeRunSync()
      try os.remove.all(tmpRoot)
      catch case _: Throwable => ()
    end try
  }

  test("Step 4 remote log stream acceptance: 1MiB init + 100x1KiB = 100KiB, UTF-8 lossless, rotation reset") {
    SubscriptionReadFlags.resetDefaults()
    val tmpRoot = os.Path(Files.createTempDirectory("sub-read-log-acc").toRealPath().toString)
    try
      val logFile = tmpRoot / "remote-acc.log"
      val posixPath = logFile.toString.replace('\\', '/')
      val initChunk = ("A" * 1023 + "\n").getBytes(StandardCharsets.UTF_8)
      val raf = new RandomAccessFile(logFile.toIO, "rw")
      try
        var written = 0
        while written < 1024 * 1024 do
          raf.write(initChunk)
          written += initChunk.length
      finally raf.close()

      // 1. Initial bounded reset (1 MiB file -> 64 KiB tail window, truncated=true)
      val initCmd = RemoteBgOutputLog.streamCommand(posixPath, None, 0L, RemoteBgOutputLog.TailMaxBytes)
      val initRaw = runBash(initCmd)
      val initChunkParsed = RemoteBgOutputLog.parseStreamOutput(initRaw).getOrElse(fail(s"missing init stream chunk; cmd=[$initCmd] raw=[$initRaw]"))
      assertEquals(initChunkParsed.kind, "reset")
      assertEquals(initChunkParsed.truncated, true)
      assertEquals(initChunkParsed.next, 1024L * 1024L)
      var gen = initChunkParsed.generation
      var offset = initChunkParsed.next

      // Unchanged poll -> 0 data bytes
      val unchRaw = runBash(RemoteBgOutputLog.streamCommand(posixPath, Some(gen), offset, RemoteBgOutputLog.TailMaxBytes))
      val unchParsed = RemoteBgOutputLog.parseStreamOutput(unchRaw).getOrElse(fail("missing unchanged chunk"))
      assertEquals(unchParsed.kind, "unchanged")
      assertEquals(unchParsed.data, "")

      // 2. 100 appends of 1 KiB each -> exact 100 KiB incremental transfer & byte reconstruction
      var incrementalDeviceBytes = 0L
      val reconstructed = new StringBuilder
      val expectedAppended = new StringBuilder
      val latencies = Vector.newBuilder[Long]

      (1 to 100).foreach { idx =>
        val line = (f"L$idx%03d:" + ("B" * 1018) + "\n")
        val bytes = line.getBytes(StandardCharsets.UTF_8)
        assertEquals(bytes.length, 1024)
        expectedAppended.append(line)
        val r = new RandomAccessFile(logFile.toIO, "rw")
        try
          r.seek(r.length())
          r.write(bytes)
        finally r.close()

        val t0 = System.nanoTime()
        val raw = runBash(RemoteBgOutputLog.streamCommand(posixPath, Some(gen), offset, RemoteBgOutputLog.TailMaxBytes))
        val parsed = RemoteBgOutputLog.parseStreamOutput(raw).getOrElse(fail(s"missing chunk at $idx"))
        latencies += (System.nanoTime() - t0)
        assertEquals(parsed.kind, "append")
        assertEquals(parsed.from, offset)
        assertEquals(parsed.generation, gen)
        reconstructed.append(parsed.data)
        incrementalDeviceBytes += (parsed.next - parsed.from)
        offset = parsed.next
      }
      assertEquals(incrementalDeviceBytes, 102400L, "100x1KiB appends must transfer exactly 100KiB")
      assertEquals(reconstructed.toString, expectedAppended.toString, "reconstructed bytes must match 100%")

      val logP95 = p95(latencies.result())
      println(
        s"[AFTER_REMOTE_LOG] requests=101 initWindowBytes=${initChunkParsed.next - initChunkParsed.from} " +
          s"incrementalAppendBytes=$incrementalDeviceBytes p95Ms=${f"$logP95%.2f"}"
      )

      // 3. UTF-8 3-byte Chinese + 4-byte emoji split across maxBytes boundary
      val utf8File = tmpRoot / "utf8-split.log"
      val utf8Posix = utf8File.toString.replace('\\', '/')
      val utf8Head = "ab"
      val utf8Tail = "你好世界🚀🎉cd"
      val utf8Payload = utf8Head + utf8Tail
      os.write.over(utf8File, utf8Head.getBytes(StandardCharsets.UTF_8))
      val firstU = RemoteBgOutputLog.parseStreamOutput(
        runBash(RemoteBgOutputLog.streamCommand(utf8Posix, None, 0L, 7L))
      ).getOrElse(fail("missing first utf8 chunk"))
      var uOff = firstU.next
      val uGen = Some(firstU.generation)
      val uOut = new StringBuilder(firstU.data)
      os.write.append(utf8File, utf8Tail.getBytes(StandardCharsets.UTF_8))
      var loops = 0
      while uOff < utf8Payload.getBytes(StandardCharsets.UTF_8).length && loops < 20 do
        loops += 1
        val raw = runBash(RemoteBgOutputLog.streamCommand(utf8Posix, uGen, uOff, 7L))
        val c = RemoteBgOutputLog.parseStreamOutput(raw).getOrElse(fail("missing utf8 chunk"))
        assertEquals(c.kind, "append")
        assertEquals(c.from, uOff)
        uOut.append(c.data)
        uOff = c.next
      assertEquals(uOut.toString, utf8Payload, "multi-byte UTF-8 across 7B boundaries must be lossless")

      // 4. Truncation / rotation -> explicit reset
      os.write.over(logFile, "rotated-new-log\n".getBytes(StandardCharsets.UTF_8))
      val rotRaw = runBash(RemoteBgOutputLog.streamCommand(posixPath, Some(gen), offset, RemoteBgOutputLog.TailMaxBytes))
      val rotParsed = RemoteBgOutputLog.parseStreamOutput(rotRaw).getOrElse(fail("missing reset chunk"))
      assertEquals(rotParsed.kind, "reset")
      assertEquals(rotParsed.data, "rotated-new-log\n")
      assertEquals(rotParsed.truncated, false)
    finally
      SubscriptionReadFlags.resetDefaults()
      try os.remove.all(tmpRoot)
      catch case _: Throwable => ()
    end try
  }

end SubscriptionReadBenchmarkSpec
