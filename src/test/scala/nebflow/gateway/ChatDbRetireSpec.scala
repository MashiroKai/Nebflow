package nebflow.gateway

import cats.effect.IO
import munit.CatsEffectSuite
import nebflow.core.SessionStore
import nebflow.core.search.SearchIndexService
import nebflow.core.search.chat.ChatSearchAdapter
import nebflow.shared.{Message, MessageRole, PathUtil, UiMessage}

/**
 * chat.db 退役回归与负控（bug/retire-chat-db）。
 *
 * 验证：
 *   1. 新数据根经 GatewayMain.wireChatSearchHooks 挂载、发消息、模拟重启二次挂载后，
 *      search-index/chat.db（含 -wal/-shm）均不新建；
 *   2. 存量旧库 search-index/chat.db 在挂钩与消息写入前后字节逐字不变（零写入）；
 *   3. 负控：把 SearchIndexService.register 加回去 ⇒ 立即建出 chat.db（同口径必红）。
 */
class ChatDbRetireSpec extends CatsEffectSuite:

  private def withIsolatedRoot[A](name: String)(f: os.Path => IO[A]): IO[A] =
    val prevRoot = PathUtil.dataRoot
    val tempRoot = os.temp.dir(prefix = s"chat-db-retire-$name-")
    os.makeDir.all(tempRoot / "sessions")
    SearchIndexService.unsafeResetForTests()
    PathUtil.setDataRoot(tempRoot)
    f(tempRoot).guarantee(IO {
      SearchIndexService.unsafeResetForTests()
      PathUtil.setDataRoot(prevRoot)
      scala.util.Try(os.remove.all(tempRoot))
    })

  private def dbFilesExist(root: os.Path): Boolean =
    val dir = root / "search-index"
    Seq("chat.db", "chat.db-wal", "chat.db-shm").exists(n => os.exists(dir / n))

  private def userMsg(text: String) = Message(MessageRole.User, Left(text))
  private def assistantMsg(text: String) = Message(MessageRole.Assistant, Left(text))

  test("隔离数据根挂钩 + 发消息 + 模拟重启后，search-index/chat.db 及伴生文件均不新建") {
    withIsolatedRoot("fresh") { root =>
      for
        store1 <- IO(new SessionStore(root / "sessions", root / "tasks"))
        _ <- IO(GatewayMain.wireChatSearchHooks(store1))
        _ <- store1.load
        s1 <- store1.createSession("退役验证会话")
        _ <- store1.saveMessagesForSession(s1.id, List(userMsg("第一条消息"), assistantMsg("第二条回复")))
        _ <- store1.appendUiMessages(s1.id, List(UiMessage.User(text = "第一条消息", timestamp = 1000L)))
        // 模拟引擎重启：重建 SessionStore 实例并重新挂载钩子
        store2 <- IO(new SessionStore(root / "sessions", root / "tasks"))
        _ <- IO(GatewayMain.wireChatSearchHooks(store2))
        _ <- store2.load
        _ <- store2.saveMessagesForSession(
          s1.id,
          List(userMsg("第一条消息"), assistantMsg("第二条回复"), userMsg("重启后第三条消息"))
        )
      yield assert(!dbFilesExist(root), s"预期不新建 chat.db，但发现文件存在于 ${root / "search-index"}")
    }
  }

  test("存量旧库 search-index/chat.db 在挂钩、发消息与模拟重启前后字节逐字不变") {
    withIsolatedRoot("legacy") { root =>
      val legacyDir = root / "search-index"
      os.makeDir.all(legacyDir)
      val legacyDb = legacyDir / "chat.db"
      val sentinel = "LEGACY_CHAT_DB_SENTINEL_BYTES".getBytes("UTF-8")
      os.write.over(legacyDb, sentinel)
      for
        store1 <- IO(new SessionStore(root / "sessions", root / "tasks"))
        _ <- IO(GatewayMain.wireChatSearchHooks(store1))
        _ <- store1.load
        s1 <- store1.createSession("存量零写入验证")
        _ <- store1.saveMessagesForSession(s1.id, List(userMsg("新消息不应写旧库")))
        store2 <- IO(new SessionStore(root / "sessions", root / "tasks"))
        _ <- IO(GatewayMain.wireChatSearchHooks(store2))
        _ <- store2.load
        _ <- store2.saveMessagesForSession(
          s1.id,
          List(userMsg("新消息不应写旧库"), assistantMsg("重启后新回复也不写旧库"))
        )
      yield
        assertEquals(os.read.bytes(legacyDb).toSeq, sentinel.toSeq)
        assert(!os.exists(legacyDir / "chat.db-wal"))
        assert(!os.exists(legacyDir / "chat.db-shm"))
    }
  }

  test("负控：若把 SearchIndexService.register 加回启动路径，必立即建出 search-index/chat.db") {
    withIsolatedRoot("negctrl") { root =>
      for
        _ <- SearchIndexService.register(new ChatSearchAdapter(root / "sessions"), root)
      yield assert(os.exists(root / "search-index" / "chat.db"))
    }
  }
