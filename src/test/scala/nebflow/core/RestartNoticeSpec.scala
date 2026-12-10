package nebflow.core

import cats.effect.IO
import munit.CatsEffectSuite
import nebflow.core.project.BootDispatcherWake
import nebflow.shared.{ContentBlock, Message, MessageRole}
import io.circe.JsonObject

class RestartNoticeSpec extends CatsEffectSuite:

  test("determineCause covers all branches in strict priority order") {
    val tActive = 1_700_000_000_000L
    val tBootAfter = tActive + 60_000L
    val tBootBefore = tActive - 60_000L

    val mkMarker =
      (cause: String) => BootDispatcherWake.ShutdownMarker(1, "graceful", tActive + 1000L, "old-boot", cause)
    val watchdog = WatchdogRestartNotice.Record(
      schemaVersion = 1,
      triggeredAt = "2026-12-04T18:00:00+08:00",
      stage = "Stage1",
      failCount = 3,
      oldPid = Some(1234L),
      newPid = None,
      exitClue = Some("FATAL"),
      crashLogPath = None,
      engineHome = None,
      port = Some(6138)
    )

    // 1. hotRestartActive -> Upgrade
    val cHot =
      RestartNotice.determineCause(None, Some(watchdog), Some(tBootAfter), Some(tActive), 999L, hotRestartActive = true)
    assert(cHot.isInstanceOf[RestartNotice.RestartCause.Upgrade])

    // 2. graceful shutdown markers
    assert(
      RestartNotice
        .determineCause(Some(mkMarker("upgrade:api")), Some(watchdog), Some(tBootAfter), Some(tActive), 999L)
        .isInstanceOf[RestartNotice.RestartCause.Upgrade]
    )
    assert(
      RestartNotice
        .determineCause(Some(mkMarker("manual-restart")), Some(watchdog), Some(tBootAfter), Some(tActive), 999L)
        .isInstanceOf[RestartNotice.RestartCause.ManualRestart]
    )
    assert(
      RestartNotice
        .determineCause(Some(mkMarker("manual-stop")), Some(watchdog), Some(tBootAfter), Some(tActive), 999L)
        .isInstanceOf[RestartNotice.RestartCause.ManualStop]
    )
    assert(
      RestartNotice
        .determineCause(Some(mkMarker("SIGINT/SIGTERM")), None, None, None, 999L)
        .isInstanceOf[RestartNotice.RestartCause.ManualStop]
    )
    assert(
      RestartNotice
        .determineCause(Some(mkMarker("other-clean")), None, None, None, 999L)
        .isInstanceOf[RestartNotice.RestartCause.Graceful]
    )

    // 3. no marker + watchdog -> Watchdog
    val cWd = RestartNotice.determineCause(None, Some(watchdog), Some(tBootAfter), Some(tActive), 999L)
    assert(cWd.isInstanceOf[RestartNotice.RestartCause.Watchdog])

    // 4. no marker + no watchdog + osBoot > lastActive -> PostBoot
    val cPost = RestartNotice.determineCause(None, None, Some(tBootAfter), Some(tActive), 999L)
    assert(cPost.isInstanceOf[RestartNotice.RestartCause.PostBoot])

    // 5. osBoot <= lastActive or missing -> Unknown
    val cUnk1 = RestartNotice.determineCause(None, None, Some(tBootBefore), Some(tActive), 999L)
    assert(cUnk1.isInstanceOf[RestartNotice.RestartCause.Unknown])
    val cUnk2 = RestartNotice.determineCause(None, None, None, Some(tActive), 999L)
    assert(cUnk2.isInstanceOf[RestartNotice.RestartCause.Unknown])
  }

  test("writeShutdownMarker & consumeShutdownMarker archive marker once and preserve recent specific cause") {
    val home = os.temp.dir(prefix = "restart-notice-marker")
    try
      RestartNotice.writeShutdownMarker(home, "old-boot", "manual-stop", at = 1_700_000_000_000L)
      // 10s 内不允许 SIGINT/SIGTERM 覆盖更具体的 manual-stop
      RestartNotice.writeShutdownMarker(
        home,
        "old-boot",
        "SIGINT/SIGTERM",
        at = 1_700_000_002_000L,
        overwriteIfRecent = false
      )
      val program = for
        first <- RestartNotice.consumeShutdownMarker(home, currentBootId = "new-boot")
        second <- RestartNotice.consumeShutdownMarker(home, currentBootId = "new-boot")
      yield (first, second)
      val (first, second) = program.unsafeRunSync()
      assertEquals(first.map(_.cause), Some("manual-stop"))
      assertEquals(second, None)
      assert(!os.exists(home / BootDispatcherWake.ShutdownMarkerFileName))
      assert(os.exists(RestartNotice.shutdownArchivePath(home)))
    finally os.remove.all(home)
  }

  test("consumeKilledBgTasks filters out tasks from current boot and clears snapshot") {
    val home = os.temp.dir(prefix = "restart-notice-bg")
    try
      val entries = List(
        RestartNotice
          .BgTaskSnapshotEntry("job-old", "root-1", "root-1", "old build", "local", 1000L, persistent = false),
        RestartNotice.BgTaskSnapshotEntry(
          "job-new",
          "root-1",
          "root-1",
          "new build",
          "local",
          5000L,
          persistent = false
        )
      )
      RestartNotice.writeBgTasksInFlight(home, entries)
      val res = RestartNotice.consumeKilledBgTasks(home, currentStartedAtMs = 3000L).unsafeRunSync()
      assertEquals(res.map(_.jobId), List("job-old"))
      assert(!os.exists(RestartNotice.bgTasksInFlightPath(home)))
    finally os.remove.all(home)
  }

  test(
    "ResumeHandoff.rollbackToCheckpoint handles clean history, single crash, consecutive crashes, and unrecoverable prefix"
  ) {
    val u1 = Message(MessageRole.User, Left("step 1"))
    val a1 = Message(MessageRole.Assistant, Right(List(ContentBlock.ToolUse("c1", "Read", JsonObject.empty))))
    val r1 = Message(MessageRole.User, Right(List(ContentBlock.ToolResult("c1", "ok"))))
    val a1Done = Message(MessageRole.Assistant, Left("step 1 done"))

    // clean
    val cleanRb = ResumeHandoff.rollbackToCheckpoint(List(u1, a1, r1, a1Done))
    assertEquals(cleanRb.rolledBack, false)
    assertEquals(cleanRb.verifiedMessages.size, 4)

    // crash 1: dangling Bash call
    val a2Dangling = Message(MessageRole.Assistant, Right(List(ContentBlock.ToolUse("c2", "Bash", JsonObject.empty))))
    val rb1 = ResumeHandoff.rollbackToCheckpoint(List(u1, a1, r1, a1Done, a2Dangling))
    assertEquals(rb1.rolledBack, true)
    assertEquals(rb1.verifiedMessages, List(u1, a1, r1, a1Done))
    assertEquals(rb1.droppedCount, 1)
    assertEquals(rb1.unresolvedTools, List(("Bash", "c2")))
    val notice1 = ResumeHandoff.formatCheckpointRollbackNotice(rb1)
    assert(notice1.contains("Bash"))
    assert(notice1.contains("c2"))

    // consecutive crash 2: resumed from rb1.verifiedMessages, completed c2, then crashed on Edit c3
    val u2 = Message(MessageRole.User, Left(notice1))
    val a2Ok = Message(MessageRole.Assistant, Right(List(ContentBlock.ToolUse("c2b", "Bash", JsonObject.empty))))
    val r2Ok = Message(MessageRole.User, Right(List(ContentBlock.ToolResult("c2b", "ok"))))
    val a3Dangling = Message(MessageRole.Assistant, Right(List(ContentBlock.ToolUse("c3", "Edit", JsonObject.empty))))
    val rb2 = ResumeHandoff.rollbackToCheckpoint(rb1.verifiedMessages ++ List(u2, a2Ok, r2Ok, a3Dangling))
    assertEquals(rb2.rolledBack, true)
    assertEquals(rb2.verifiedMessages, rb1.verifiedMessages ++ List(u2, a2Ok, r2Ok))
    assertEquals(rb2.unresolvedTools, List(("Edit", "c3")))

    // unrecoverable: first message itself is dangling
    val rbUnrec = ResumeHandoff.rollbackToCheckpoint(List(a2Dangling))
    assertEquals(rbUnrec.rolledBack, true)
    assertEquals(rbUnrec.verifiedMessages, Nil)
  }

end RestartNoticeSpec
