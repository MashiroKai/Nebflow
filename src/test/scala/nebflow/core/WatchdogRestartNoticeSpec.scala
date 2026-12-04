package nebflow.core

import cats.effect.{IO, Ref}
import munit.CatsEffectSuite

class WatchdogRestartNoticeSpec extends CatsEffectSuite:

  test("parse: decodes Windows watchdog Stage1 JSON (including UTF-8 BOM and null newPid)") {
    val raw =
      "\uFEFF" + """{"schemaVersion":1,"triggeredAt":"2026-12-04T14:31:56+08:00","stage":"Stage1","failCount":3,"oldPid":36400,"newPid":null,"exitClue":"EXCEPTION_ACCESS_VIOLATION (0xc0000005)","crashLogPath":"C:\\Users\\admin\\.stand\\logs\\jvm\\hs_err_pid36400.log","engineHome":"C:\\Users\\admin\\.stand","port":6138}"""
    val res = WatchdogRestartNotice.parse(raw)
    assert(res.isRight, s"expected Right, got $res")
    val rec = res.toOption.get
    assertEquals(rec.triggeredAt, "2026-12-04T14:31:56+08:00")
    assertEquals(rec.stage, "Stage1")
    assertEquals(rec.failCount, 3)
    assertEquals(rec.oldPid, Some(36400L))
    assertEquals(rec.newPid, None)
    assertEquals(rec.exitClue, Some("EXCEPTION_ACCESS_VIOLATION (0xc0000005)"))
    assertEquals(rec.crashLogPath, Some("C:\\Users\\admin\\.stand\\logs\\jvm\\hs_err_pid36400.log"))

    val line = WatchdogRestartNotice.formatSummaryLine(rec, actualNewPid = 41200L)
    assert(line.contains("2026-12-04T14:31:56+08:00"))
    assert(line.contains("Stage1"))
    assert(line.contains("3次"))
    assert(line.contains("36400"))
    assert(line.contains("41200"))
    assert(line.contains("EXCEPTION_ACCESS_VIOLATION"))
    assert(line.contains("hs_err_pid36400.log"))
  }

  test("consumeAndNotify: archives pending notice and delivers once to root session") {
    val home = os.temp.dir()
    val guardDir = home / "logs" / "guard"
    os.makeDir.all(guardDir)
    val noticePath = WatchdogRestartNotice.noticeFile(home)
    os.write(
      noticePath,
      """{"schemaVersion":1,"triggeredAt":"2026-12-04T14:31:56+08:00","stage":"Stage1","failCount":3,"oldPid":36400,"newPid":null,"exitClue":"fatal error","crashLogPath":"D:\\stand-tmp\\hs_err_pid36400.log"}"""
    )

    for
      delivered <- Ref.of[IO, List[(String, String)]](Nil)
      first <- WatchdogRestartNotice.consumeAndNotify(home, "root-sid-1", actualNewPid = 55001L) { (sid, msg) =>
        delivered.update(_ :+ (sid, msg))
      }
      second <- WatchdogRestartNotice.consumeAndNotify(home, "root-sid-1", actualNewPid = 55001L) { (sid, msg) =>
        delivered.update(_ :+ (sid, msg))
      }
      msgs <- delivered.get
    yield
      assert(first.isDefined)
      assertEquals(second, None)
      assert(!os.exists(noticePath), "pending notice file should be consumed")
      assert(os.exists(WatchdogRestartNotice.archiveFile(home)), "archive file should exist")
      assertEquals(msgs.size, 1)
      assertEquals(msgs.head._1, "root-sid-1")
      assert(msgs.head._2.contains("36400"))
      assert(msgs.head._2.contains("55001"))
      assert(msgs.head._2.contains("3次"))
      assert(msgs.head._2.contains("hs_err_pid36400.log"))
      os.remove.all(home)
  }

  test("consumeAndNotify: no-op when notice absent; cleans up malformed JSON without crashing") {
    val home = os.temp.dir()
    for
      called <- Ref.of[IO, Int](0)
      emptyRes <- WatchdogRestartNotice.consumeAndNotify(home, "root-sid-1")((_, _) => called.update(_ + 1))
      _ = os.makeDir.all(home / "logs" / "guard")
      _ = os.write(WatchdogRestartNotice.noticeFile(home), "{not-valid-json")
      badRes <- WatchdogRestartNotice.consumeAndNotify(home, "root-sid-1")((_, _) => called.update(_ + 1))
      count <- called.get
    yield
      assertEquals(emptyRes, None)
      assertEquals(badRes, None)
      assertEquals(count, 0)
      assert(!os.exists(WatchdogRestartNotice.noticeFile(home)))
      os.remove.all(home)
  }

end WatchdogRestartNoticeSpec
