package nebflow.cli

import munit.FunSuite
import java.util.concurrent.atomic.AtomicInteger

class ProcessManagerSweepFastSpec extends FunSuite:

  test("sweepHomeJarsWith uses at most one batch query for java candidates and skips non-java executables"):
    val batchCalls = new AtomicInteger(0)
    val root = """D:\tmp\stand-home-a"""
    val otherRoot = """D:\tmp\stand-home-b"""

    val entries: List[(Long, Option[String], Option[String])] = List(
      // Self PID -> always excluded
      (100L, Some(s"""java -jar stand-assembly-1.0.jar --home $root"""), Some("java.exe")),
      // Non-java process with no commandLine -> skipped, does NOT trigger batch query
      (200L, None, Some("""C:\Program Files\Google\Chrome\Application\chrome.exe""")),
      // Foreign java process (commandLine empty on Windows) -> triggers single batch query
      (300L, None, Some("""C:\Program Files\Java\bin\java.exe""")),
      (301L, None, Some("""C:\Program Files\Java\bin\javaw.exe""")),
      // Process with inline commandLine (POSIX / child) matching home
      (400L, Some(s"""java -jar stand-assembly-1.0.jar --home $root"""), Some("java"))
    )

    val found = ProcessManager.sweepHomeJarsWith(
      selfPid = 100L,
      root = root,
      recordedPid = None,
      processEntries = () => entries,
      batchWindowsCmds = () =>
        batchCalls.incrementAndGet()
        Map(
          300L -> s"""java.exe -jar stand-assembly-1.0.jar --home $root""",
          301L -> s"""javaw.exe -jar stand-assembly-1.0.jar --home $otherRoot"""
        )
    )

    assertEquals(batchCalls.get(), 1, "must issue exactly one batch query for all candidate processes")
    assertEquals(found.sorted, List(300L, 400L))

  test("sweepHomeJarsWith makes zero batch calls when no candidate processes lack commandLine"):
    val batchCalls = new AtomicInteger(0)
    val root = """D:\tmp\stand-home-a"""
    val entries: List[(Long, Option[String], Option[String])] = List(
      (200L, None, Some("""C:\Windows\System32\svchost.exe""")),
      (400L, Some(s"""java -jar stand-assembly-1.0.jar --home $root"""), Some("java"))
    )

    val found = ProcessManager.sweepHomeJarsWith(
      selfPid = 100L,
      root = root,
      recordedPid = None,
      processEntries = () => entries,
      batchWindowsCmds = () =>
        batchCalls.incrementAndGet()
        Map.empty
    )

    assertEquals(batchCalls.get(), 0)
    assertEquals(found, List(400L))

  test("DaemonSpawn.ReadyPollMs is fine-grained (<= 100ms)"):
    assert(DaemonSpawn.ReadyPollMs <= 100L, s"expected ReadyPollMs <= 100ms, got ${DaemonSpawn.ReadyPollMs}")
    assert(DaemonSpawn.ReadyPollMs >= 20L, s"expected ReadyPollMs >= 20ms, got ${DaemonSpawn.ReadyPollMs}")
