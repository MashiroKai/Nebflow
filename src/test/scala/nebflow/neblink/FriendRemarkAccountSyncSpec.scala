package nebflow.neblink

import cats.effect.unsafe.implicits.global
import cats.effect.{IO, Ref}
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import io.circe.Json
import io.circe.parser.decode
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.neblink.core.*
import nebflow.neblink.social.*
import nebflow.shared.PathUtil

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong, AtomicReference}

class FriendRemarkAccountSyncSpec extends CatsEffectSuite:

  private var tmpDir: java.nio.file.Path = null
  private var savedRoot: os.Path = scala.compiletime.uninitialized

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    savedRoot = PathUtil.dataRoot
    tmpDir = Files.createTempDirectory("friend-remark-sync-spec")
    PathUtil.setDataRoot(os.Path(tmpDir, os.pwd))

  override def afterEach(context: AfterEach): Unit =
    PathUtil.setDataRoot(savedRoot)
    os.remove.all(os.Path(tmpDir, os.pwd))
    super.afterEach(context)

  private final class MockRemarkUpstream:
    val server: HttpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    val port: Int = server.getAddress.getPort
    val baseUrl: String = s"http://127.0.0.1:$port"

    val putCount = new AtomicInteger(0)
    val putCalls = new java.util.concurrent.CopyOnWriteArrayList[(String, String)]()
    val remarkMode = new AtomicReference[String]("normal") // normal | 404 | 501 | 422
    val friendsState = new ConcurrentHashMap[String, (Option[String], Option[Long])]()
    val clock = new AtomicLong(1000L)

    private def readBody(ex: HttpExchange): String =
      val raw = new String(ex.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
      ex.getRequestBody.close()
      raw

    private def writeJson(ex: HttpExchange, status: Int, body: String): Unit =
      val bytes = body.getBytes(StandardCharsets.UTF_8)
      ex.getResponseHeaders.add("Content-Type", "application/json")
      ex.sendResponseHeaders(status, bytes.length.toLong)
      val os = ex.getResponseBody
      os.write(bytes)
      os.close()

    server.createContext(
      "/",
      (ex: HttpExchange) =>
        val method = ex.getRequestMethod
        val path = ex.getRequestURI.getPath
        val body = readBody(ex)

        (method, path) match
          case ("POST", "/api/device/login") =>
            writeJson(ex, 200, """{"token":"tok-1","networkId":"net-1","deviceId":"d1","peers":[]}""")
          case ("GET", "/api/friends") =>
            def entry(uid: String, uname: String, dname: String): Json =
              val (rOpt, tsOpt) = Option(friendsState.get(uid)).getOrElse((None, None))
              val base = Json.obj(
                "userId" -> uid.asJson,
                "username" -> uname.asJson,
                "display_name" -> dname.asJson
              )
              val withR = rOpt.fold(base)(r => base.deepMerge(Json.obj("remark" -> r.asJson)))
              tsOpt.fold(withR)(ts => withR.deepMerge(Json.obj("remarkUpdatedAt" -> ts.asJson)))

            val resp = Json.obj(
              "friends" -> Json.arr(
                entry("u1", "alice", "Alice"),
                entry("u2", "bob", "Bob")
              ),
              "incoming" -> Json.arr(),
              "outgoing" -> Json.arr()
            )
            writeJson(ex, 200, resp.noSpaces)
          case ("PUT", p) if p.startsWith("/api/friends/") && p.endsWith("/remark") =>
            val uid = p.stripPrefix("/api/friends/").stripSuffix("/remark")
            val reqRemark = decode[Json](body).toOption
              .flatMap(_.hcursor.get[Option[String]]("remark").toOption.flatten)
              .map(_.trim)
              .filter(_.nonEmpty)
            putCount.incrementAndGet()
            putCalls.add((uid, reqRemark.getOrElse("")))
            remarkMode.get() match
              case "404" =>
                writeJson(ex, 404, """{"error":"not_found"}""")
              case "501" =>
                writeJson(ex, 501, """{"error":"not_implemented"}""")
              case "422" =>
                writeJson(ex, 422, """{"error":"invalid_length"}""")
              case _ =>
                val ts = clock.addAndGet(100L)
                friendsState.put(uid, (reqRemark, Some(ts)))
                val resp = Json.obj(
                  "friendUserId" -> uid.asJson,
                  "remark" -> reqRemark.asJson,
                  "updatedAt" -> ts.asJson
                )
                writeJson(ex, 200, resp.noSpaces)
          case _ =>
            writeJson(ex, 404, """{"error":"not_found"}""")
    )

    def start(): Unit = server.start()
    def stop(): Unit = server.stop(0)

    def makeClient: NeblinkClient =
      new NeblinkClient(NeblinkServerConfig(url = baseUrl, networkId = "net-1", secret = "s"), 8080)

  private def withUpstream(
    initialRemarks: Map[String, String] = Map.empty,
    initialSync: FriendRemarkSyncState = FriendRemarkSyncState.empty
  )(fn: (MockRemarkUpstream, NeblinkClient, FriendService, Ref[IO, List[Json]]) => IO[Unit]): IO[Unit] =
    val mock = new MockRemarkUpstream()
    mock.start()
    val client = mock.makeClient
    val clientRef = Ref.unsafe[IO, Option[NeblinkClient]](Some(client))
    val emitted = Ref.unsafe[IO, List[Json]](Nil)
    val fs = new FriendService(
      currentClient = clientRef.get,
      config = AgentMessagingConfig(),
      onFriendEvent = Some(ev => emitted.update(_ :+ FriendEvent.frontendFrame(ev))),
      remarkRef = Ref.unsafe[IO, Map[String, String]](initialRemarks),
      remarkSyncRef = Ref.unsafe[IO, FriendRemarkSyncState](initialSync)
    )
    (client.login("d1", "dev-1", "windows", Nil) *> fn(mock, client, fs, emitted))
      .guarantee(IO.blocking(mock.stop()))

  test("读写对齐：listFriends 以上游账号备注为真源；setRemarkWithOutcome 同步写入与清空") {
    withUpstream() { (mock, _, fs, emitted) =>
      mock.friendsState.put("u1", (Some("上游备注A"), Some(1500L)))
      for
        r1 <- fs.listFriends
        snap1 <- fs.remarks
        putRes <- fs.setRemarkWithOutcome("u2", "  新备注B  ")
        stateAfterPut <- IO(mock.friendsState.get("u2"))
        snap2 <- fs.remarks
        frames1 <- emitted.get
        clearRes <- fs.setRemarkWithOutcome("u2", "   ")
        stateAfterClear <- IO(mock.friendsState.get("u2"))
        snap3 <- fs.remarks
        r2 <- fs.listFriends
      yield
        val f1 = r1.getOrElse(fail("listFriends failed")).friends
        assertEquals(f1.find(_.userId == "u1").flatMap(_.remark), Some("上游备注A"))
        assertEquals(snap1, Map("u1" -> "上游备注A"))
        assertEquals(putRes, Right(()))
        assertEquals(snap2.get("u2"), Some("新备注B"))
        assertEquals(stateAfterPut._1, Some("新备注B"))
        assert(
          frames1.exists(j =>
            j.hcursor.get[String]("event").toOption.contains("friend_remark_updated") &&
              j.hcursor.get[String]("friendUserId").toOption.contains("u2") &&
              j.hcursor.get[String]("remark").toOption.contains("新备注B")
          )
        )
        assertEquals(clearRes, Right(()))
        assertEquals(snap3.get("u2"), None)
        assertEquals(stateAfterClear._1, None)
        val f2 = r2.getOrElse(fail("listFriends 2 failed")).friends
        assertEquals(f2.find(_.userId == "u2").flatMap(_.remark), None)
    }
  }

  test("WS 事件 friend_remark_updated：实时更新 remarkRef、防旧时间戳回退、广播扁平帧到前端") {
    withUpstream() { (_, _, fs, emitted) =>
      val evSet = Json.obj(
        "type" -> "friend_event".asJson,
        "eventId" -> "friend-remark-u1-2000".asJson,
        "event" -> Json.obj(
          "type" -> "friend_remark_updated".asJson,
          "payload" -> Json.obj(
            "friendUserId" -> "u1".asJson,
            "remark" -> "跨端实时备注".asJson,
            "updatedAt" -> 2000L.asJson
          )
        )
      )
      val evStale = Json.obj(
        "type" -> "friend_event".asJson,
        "eventId" -> "friend-remark-u1-1500".asJson,
        "event" -> Json.obj(
          "type" -> "friend_remark_updated".asJson,
          "payload" -> Json.obj(
            "friendUserId" -> "u1".asJson,
            "remark" -> "陈旧备注".asJson,
            "updatedAt" -> 1500L.asJson
          )
        )
      )
      val evClear = Json.obj(
        "type" -> "friend_event".asJson,
        "eventId" -> "friend-remark-u1-3000".asJson,
        "event" -> Json.obj(
          "type" -> "friend_remark_updated".asJson,
          "payload" -> Json.obj(
            "friendUserId" -> "u1".asJson,
            "remark" -> Json.Null,
            "updatedAt" -> 3000L.asJson
          )
        )
      )
      for
        _ <- fs.onFriendEvent(evSet)
        snapAfterSet <- fs.remarks
        diskAfterSet <- FriendRemarkStore.load
        _ <- fs.onFriendEvent(evStale)
        snapAfterStale <- fs.remarks
        _ <- fs.onFriendEvent(evClear)
        snapAfterClear <- fs.remarks
        frames <- emitted.get
      yield
        assertEquals(snapAfterSet, Map("u1" -> "跨端实时备注"))
        assertEquals(diskAfterSet, Map("u1" -> "跨端实时备注"))
        assertEquals(snapAfterStale, Map("u1" -> "跨端实时备注"), "陈旧 updatedAt 不得覆盖新值")
        assertEquals(snapAfterClear, Map.empty[String, String], "remark=null 必须清除本地备注")
        assert(
          frames.exists(j =>
            j.hcursor.get[String]("type").toOption.contains("friend_event") &&
              j.hcursor.get[String]("event").toOption.contains("friend_remark_updated") &&
              j.hcursor.get[String]("friendUserId").toOption.contains("u1") &&
              j.hcursor.get[String]("remark").toOption.contains("跨端实时备注")
          )
        )
    }
  }

  test("旧本地备注一次性无损迁移：不覆盖上游已有新值，且幂等只回填一次") {
    val legacyRemarks = Map("u1" -> "本地旧备注1", "u2" -> "本地旧备注2")
    withUpstream(initialRemarks = legacyRemarks) { (mock, _, fs, _) =>
      mock.friendsState.put("u1", (Some("上游已有新备注"), Some(5000L)))
      for
        r1 <- fs.listFriends
        snap1 <- fs.remarks
        putsAfterFirst = mock.putCount.get()
        _ <- fs.listFriends
        putsAfterSecond = mock.putCount.get()
        syncSt <- FriendRemarkSyncStore.load
      yield
        val f1 = r1.getOrElse(fail("listFriends failed")).friends
        assertEquals(f1.find(_.userId == "u1").flatMap(_.remark), Some("上游已有新备注"))
        assertEquals(f1.find(_.userId == "u2").flatMap(_.remark), Some("本地旧备注2"))
        assertEquals(snap1, Map("u1" -> "上游已有新备注", "u2" -> "本地旧备注2"))
        assertEquals(mock.friendsState.get("u1")._1, Some("上游已有新备注"), "不得覆盖上游已有新值")
        assertEquals(mock.friendsState.get("u2")._1, Some("本地旧备注2"), "上游缺失的旧备注必须一次性回填")
        assertEquals(putsAfterFirst, 1, "只应回填 u2 一条")
        assertEquals(putsAfterSecond, 1, "二次同步幂等，不得重复上传")
        assert(syncSt.migrated.contains("u2"))
    }
  }

  test("向后兼容：旧版 server 返回 404/501 时优雅降级写本地，不崩溃且保留旧备注") {
    val legacyRemarks = Map("u1" -> "本地保留备注")
    withUpstream(initialRemarks = legacyRemarks) { (mock, _, fs, _) =>
      mock.remarkMode.set("404")
      for
        r1 <- fs.listFriends
        snapAfterSync <- fs.remarks
        res404 <- fs.setRemarkWithOutcome("u2", "降级备注404")
        _ = mock.remarkMode.set("501")
        res501 <- fs.setRemarkWithOutcome("u2", "降级备注501")
        snapAfterWrite <- fs.remarks
        _ = mock.remarkMode.set("422")
        res422 <- fs.setRemarkWithOutcome("u2", "x" * 100)
        snapAfter422 <- fs.remarks
      yield
        assert(r1.isRight)
        assertEquals(snapAfterSync.get("u1"), Some("本地保留备注"), "404 迁移降级不得丢失本地旧备注")
        assertEquals(res404, Right(()))
        assertEquals(res501, Right(()))
        assertEquals(snapAfterWrite.get("u2"), Some("降级备注501"))
        assert(res422.isLeft, "422 校验错误应原样返回 Left(Rejected)")
        assertEquals(snapAfter422.get("u2"), Some("降级备注501"), "422 拒绝不得污染本地缓存")
    }
  }

  test("离线回退：无连接写本地记 pending，恢复连接后自动补推到上游") {
    val mock = new MockRemarkUpstream()
    mock.start()
    val client = mock.makeClient
    val clientRef = Ref.unsafe[IO, Option[NeblinkClient]](None)
    val fs = new FriendService(
      currentClient = clientRef.get,
      config = AgentMessagingConfig()
    )
    (for
      offRes <- fs.setRemarkWithOutcome("u2", "离线期间备注")
      offSnap <- fs.remarks
      syncBefore <- FriendRemarkSyncStore.load
      _ <- client.login("d1", "dev-1", "windows", Nil)
      _ <- clientRef.set(Some(client))
      rOnline <- fs.listFriends
      syncAfter <- FriendRemarkSyncStore.load
    yield
      assertEquals(offRes, Right(()))
      assertEquals(offSnap.get("u2"), Some("离线期间备注"))
      assert(syncBefore.pending.contains("u2"))
      assertEquals(
        rOnline.getOrElse(fail("listFriends failed")).friends.find(_.userId == "u2").flatMap(_.remark),
        Some("离线期间备注")
      )
      assertEquals(mock.friendsState.get("u2")._1, Some("离线期间备注"), "重连后 pending 备注必须补推到上游")
      assert(!syncAfter.pending.contains("u2"))
    ).guarantee(IO.blocking(mock.stop()))
  }

end FriendRemarkAccountSyncSpec
