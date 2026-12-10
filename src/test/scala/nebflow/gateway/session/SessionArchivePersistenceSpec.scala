package nebflow.gateway.session

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.parser.decode
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.core.SessionStore
import nebflow.shared.{MessageRole, SessionMeta}

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

class SessionArchivePersistenceSpec extends CatsEffectSuite:

  private def withTempDirs(test: (Path, os.Path, os.Path) => IO[Unit]): Unit =
    val tmp = Files.createTempDirectory("stand-session-archive-test")
    val sessionsDir = os.Path(tmp.resolve("sessions"))
    val tasksDir = os.Path(tmp.resolve("tasks"))
    try test(tmp, sessionsDir, tasksDir).unsafeRunSync()
    finally
      if Files.exists(tmp) then
        Files.walk(tmp).sorted(java.util.Comparator.reverseOrder()).iterator().asScala.foreach(Files.deleteIfExists)

  test("SessionMeta codec omits archived fields when unarchived and round-trips when archived") {
    val unarchived = SessionMeta(
      id = "s-1",
      name = "Normal",
      createdAt = 1000L,
      updatedAt = 2000L,
      hasUnread = false,
      sessionKind = Some("temp")
    )
    val unarchivedJson = unarchived.asJson
    assertEquals(unarchivedJson.hcursor.downField("archived").focus, None)
    assertEquals(unarchivedJson.hcursor.downField("archivedAt").focus, None)

    val archived = unarchived.copy(archived = Some(true), archivedAt = Some(1700000000000L))
    val archivedJson = archived.asJson
    assertEquals(archivedJson.hcursor.downField("archived").as[Boolean], Right(true))
    assertEquals(archivedJson.hcursor.downField("archivedAt").as[Long], Right(1700000000000L))

    val decoded = decode[SessionMeta](archivedJson.noSpaces)
    assertEquals(decoded.map(_.archived), Right(Some(true)))
    assertEquals(decoded.map(_.archivedAt), Right(Some(1700000000000L)))
  }

  test("archive persists atomically to _index.json and survives SessionStore restart reload") {
    withTempDirs { (_, sessionsDir, tasksDir) =>
      val ts = 1765350000000L
      for
        store1 <- IO(SessionStore(sessionsDir, tasksDir))
        _ <- store1.load
        meta <- store1.createSession("Temp Chat", sessionKind = Some("temp"))
        archivedOpt <- store1.setSessionArchived(meta.id, archived = true, nowMs = ts)
        missingOpt <- store1.setSessionArchived("does-not-exist", archived = true, nowMs = ts)
        // Simulate process restart with a fresh SessionStore instance
        store2 <- IO(SessionStore(sessionsDir, tasksDir))
        _ <- store2.load
        reloadedOpt <- store2.getSessionMeta(meta.id)
      yield
        assertEquals(missingOpt, None)
        assertEquals(archivedOpt.flatMap(_.archived), Some(true))
        assertEquals(archivedOpt.flatMap(_.archivedAt), Some(ts))
        assertEquals(reloadedOpt.flatMap(_.archived), Some(true))
        assertEquals(reloadedOpt.flatMap(_.archivedAt), Some(ts))
    }
  }

  test("non-archive metadata updates preserve archived and archivedAt across restart") {
    withTempDirs { (_, sessionsDir, tasksDir) =>
      val ts = 1765350001234L
      for
        store1 <- IO(SessionStore(sessionsDir, tasksDir))
        _ <- store1.load
        meta <- store1.createSession("Bot Chat", sessionKind = Some("temp"))
        _ <- store1.setSessionArchived(meta.id, archived = true, nowMs = ts)
        // Perform various metadata updates
        _ <- store1.renameSession(meta.id, "Renamed Bot Chat")
        _ <- store1.updateSessionModel(meta.id, Some("openai/gpt-5"))
        _ <- store1.updateGitBranch(meta.id, Some("feat/test"))
        _ <- store1.markUnread(meta.id)
        // Re-archiving preserves original archivedAt
        reArchived <- store1.setSessionArchived(meta.id, archived = true, nowMs = ts + 99999L)
        // Save messages for session and flush
        _ <- store1.saveMessagesForSession(
          meta.id,
          List(nebflow.shared.Message(MessageRole.User, Left("hello"), ts + 100L))
        )
        _ <- store1.flushIndex
        // Restart
        store2 <- IO(SessionStore(sessionsDir, tasksDir))
        _ <- store2.load
        reloaded <- store2.getSessionMeta(meta.id)
        // Unarchive clears archived & archivedAt and persists
        unarchived <- store2.setSessionArchived(meta.id, archived = false)
        store3 <- IO(SessionStore(sessionsDir, tasksDir))
        _ <- store3.load
        afterUnarchive <- store3.getSessionMeta(meta.id)
      yield
        assertEquals(reArchived.flatMap(_.archivedAt), Some(ts))
        assertEquals(reloaded.map(_.name), Some("Renamed Bot Chat"))
        assertEquals(reloaded.flatMap(_.archived), Some(true))
        assertEquals(reloaded.flatMap(_.archivedAt), Some(ts))
        assertEquals(unarchived.flatMap(_.archived), None)
        assertEquals(unarchived.flatMap(_.archivedAt), None)
        assertEquals(afterUnarchive.flatMap(_.archived), None)
        assertEquals(afterUnarchive.flatMap(_.archivedAt), None)
    }
  }
