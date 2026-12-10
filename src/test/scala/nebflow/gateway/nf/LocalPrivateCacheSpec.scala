package nebflow.gateway.nf

import cats.effect.{IO, Ref}
import cats.effect.unsafe.implicits.global
import com.comcast.ip4s.{Host, IpAddress, Port, SocketAddress}
import io.circe.Json
import io.circe.syntax.*
import munit.FunSuite
import nebflow.gateway.*
import nebflow.shared.CrossDeviceCacheConfig
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.typelevel.ci.CIString

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

class LocalPrivateCacheSpec extends FunSuite:

  private val LoopbackAddr: SocketAddress[IpAddress] =
    SocketAddress(IpAddress.fromString("127.0.0.1").get, Port.fromInt(54321).get)

  private val OriginA = "https://mystand.space"
  private val PortB = 6199

  private def sha256Hex(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map(b => "%02x".format(b & 0xff)).mkString

  private def loopbackReq(method: Method, uriStr: String, origin: Option[String] = Some(OriginA)): Request[IO] =
    val base = Request[IO](method, Uri.unsafeFromString(uriStr))
      .withAttribute(Request.Keys.ConnectionInfo, Request.Connection(LoopbackAddr, LoopbackAddr, secure = false))
      .putHeaders(Header.Raw(CIString("Host"), s"127.0.0.1:$PortB"))
    origin.fold(base)(o => base.putHeaders(Header.Raw(CIString("Origin"), o)))

  test("LocalPrivateCacheStore: streaming put, SHA-256 verify, reload persistence, partition isolation, LRU & purge") {
    val tmp = os.temp.dir(prefix = "nf-lpc-store-")
    try
      val payload1 = ("hello-image-bytes-" * 100).getBytes(StandardCharsets.UTF_8)
      val sha1 = sha256Hex(payload1)
      val payload2 = ("pdf-document-bytes-" * 120).getBytes(StandardCharsets.UTF_8)
      val sha2 = sha256Hex(payload2)

      val budget = (payload2.length * 2 + 100).toLong
      val store1 = new LocalPrivateCacheStore(rootDir = tmp, budgetBytes = budget, maxEntryBytes = 1024 * 1024)

      val k1 = LocalPrivateCacheStore.CacheKey("auth-A", "acct-1", "/docs/a.png", "full", sha1)
      val k1Thumb = LocalPrivateCacheStore.CacheKey("auth-A", "acct-1", "/docs/a.png", "thumb:w=480", sha1)
      val k1OtherAcct = LocalPrivateCacheStore.CacheKey("auth-A", "acct-2", "/docs/a.png", "full", sha1)

      // 1. Corrupt sha256 must be rejected and not published
      val badPut = store1
        .putStream(k1.copy(sha256 = "0" * 64), payload1.length.toLong, "image/png", fs2.Stream.emits(payload1))
        .unsafeRunSync()
      assert(badPut.isLeft, "corrupted sha256 must fail")
      assertEquals(store1.statsSnapshot.entryCount, 0)
      assert(os.list(tmp / "tmp").isEmpty, "temp dir must be clean after failed write")

      // 2. Valid streaming put
      val okPut = store1.putStream(k1, payload1.length.toLong, "image/png", fs2.Stream.emits(payload1)).unsafeRunSync()
      assert(okPut.isRight)
      assertEquals(store1.statsSnapshot.puts, 1L)

      // 3. Partition isolation: different representation or accountSub misses
      assert(store1.get(k1Thumb).unsafeRunSync().isEmpty)
      assert(store1.get(k1OtherAcct).unsafeRunSync().isEmpty)

      // 4. Reload from disk (simulating B engine restart)
      val store2 = new LocalPrivateCacheStore(rootDir = tmp, budgetBytes = budget, maxEntryBytes = 1024 * 1024)
      val hitOpt = store2.get(k1).unsafeRunSync()
      assert(hitOpt.isDefined, "must hit after engine restart")
      val (meta, stream) = hitOpt.get
      val readBytes = stream.compile.to(Array).unsafeRunSync()
      assertEquals(sha256Hex(readBytes), sha1)
      assertEquals(meta.size, payload1.length.toLong)
      assertEquals(store2.statsSnapshot.diskHits, 1L)

      // 5. LRU eviction when budget exceeded
      val k2 = LocalPrivateCacheStore.CacheKey("auth-A", "acct-1", "/docs/b.pdf", "full", sha2)
      val k3 = LocalPrivateCacheStore.CacheKey("auth-A", "acct-2", "/docs/c.pdf", "full", sha2)
      assert(
        store2
          .putStream(k2, payload2.length.toLong, "application/pdf", fs2.Stream.emits(payload2))
          .unsafeRunSync()
          .isRight
      )
      assert(
        store2
          .putStream(k3, payload2.length.toLong, "application/pdf", fs2.Stream.emits(payload2))
          .unsafeRunSync()
          .isRight
      )
      assert(store2.statsSnapshot.evictions >= 1L, "LRU eviction should trigger")

      // 6. Account purge removes only target account
      val purged = store2.purgeAccount("acct-2").unsafeRunSync()
      assertEquals(purged, 1)
      assert(store2.get(k3).unsafeRunSync().isEmpty)
      assert(store2.get(k2).unsafeRunSync().isDefined)
    finally os.remove.all(tmp)
  }

  test("LocalPrivateCacheRoutes: loopback/Origin guard, scoped grant, cross-account isolation, logout revocation") {
    val tmp = os.temp.dir(prefix = "nf-lpc-routes-")
    try
      val store = new LocalPrivateCacheStore(rootDir = tmp / "obj")
      val msgStore = new LocalMessageCacheStore(rootDir = tmp / "msg")
      val capStore = new NfCacheCapabilityStore()
      val verifier: (String, String, String, String) => IO[Either[String, Unit]] =
        (_, cap, bDev, acct) => IO.pure(capStore.consumeAndVerify(cap, acct, bDev).map(_ => ()))
      val cfg = CrossDeviceCacheConfig(privateFileCacheEnabled = true, messageCacheEnabled = true)
      val routes = new LocalPrivateCacheRoutes(
        store = store,
        msgStore = msgStore,
        gatewayPort = PortB,
        configProvider = () => cfg,
        deviceIdProvider = () => Some("device-B-uuid"),
        capabilityVerifier = Some(verifier)
      ).routes.orNotFound

      // 1. Non-loopback or bad Origin rejected with 403 and no ACAO
      val badOriginResp = routes
        .run(
          loopbackReq(Method.POST, "/api/local-cache/grant", Some("https://evil.example"))
            .withEntity(Json.obj("accountSub" -> "u1".asJson))
        )
        .unsafeRunSync()
      assertEquals(badOriginResp.status, Status.Forbidden)
      assert(badOriginResp.headers.get(CIString("Access-Control-Allow-Origin")).isEmpty)

      // 1b. Allowed Origin but missing capability (simulating local OS process spoofing Origin) -> 403
      val noCapResp = routes
        .run(loopbackReq(Method.POST, "/api/local-cache/grant").withEntity(Json.obj("accountSub" -> "u1".asJson)))
        .unsafeRunSync()
      assertEquals(noCapResp.status, Status.Forbidden)

      // 2. Mint capability on A & exchange for scoped grant on B for u1
      val cap1 = capStore.mint("u1", "device-B-uuid", "auth-A").capability
      val grantResp = routes
        .run(
          loopbackReq(Method.POST, "/api/local-cache/grant")
            .withEntity(Json.obj("accountSub" -> "u1".asJson, "capability" -> cap1.asJson))
        )
        .unsafeRunSync()
      assertEquals(grantResp.status, Status.Ok)
      assertEquals(grantResp.headers.get(CIString("Access-Control-Allow-Origin")).map(_.head.value), Some(OriginA))
      val grantJson = grantResp.as[Json].unsafeRunSync()
      val grantToken = grantJson.hcursor.downField("grant").as[String].toOption.get

      // 2b. Replaying the same capability must be rejected (403)
      val replayResp = routes
        .run(
          loopbackReq(Method.POST, "/api/local-cache/grant")
            .withEntity(Json.obj("accountSub" -> "u1".asJson, "capability" -> cap1.asJson))
        )
        .unsafeRunSync()
      assertEquals(replayResp.status, Status.Forbidden)

      // 3. Put and Get object for u1
      val bytes = "secret-png-payload".getBytes(StandardCharsets.UTF_8)
      val sha = sha256Hex(bytes)
      val putUri =
        s"/api/local-cache/object?authorityId=auth-A&accountSub=u1&resourceId=%2Fimg.png&representation=full&sha256=$sha&size=${bytes.length}&mime=image%2Fpng"
      val putResp = routes
        .run(
          loopbackReq(Method.POST, putUri)
            .putHeaders(Header.Raw(CIString("X-Stand-Cache-Grant"), grantToken))
            .withBodyStream(fs2.Stream.emits(bytes))
        )
        .unsafeRunSync()
      assertEquals(putResp.status, Status.Ok)

      val getUri =
        s"/api/local-cache/object?authorityId=auth-A&accountSub=u1&resourceId=%2Fimg.png&representation=full&sha256=$sha"
      val getResp = routes
        .run(loopbackReq(Method.GET, getUri).putHeaders(Header.Raw(CIString("X-Stand-Cache-Grant"), grantToken)))
        .unsafeRunSync()
      assertEquals(getResp.status, Status.Ok)
      assertEquals(getResp.headers.get(CIString("X-Nf-Cache")).map(_.head.value), Some("hit"))
      assertEquals(getResp.body.compile.to(Array).unsafeRunSync().toSeq, bytes.toSeq)

      // 4. Cross-account read attempt using u1's grant for u2 -> 400/403
      val crossUri =
        s"/api/local-cache/object?authorityId=auth-A&accountSub=u2&resourceId=%2Fimg.png&representation=full&sha256=$sha"
      val crossResp = routes
        .run(loopbackReq(Method.GET, crossUri).putHeaders(Header.Raw(CIString("X-Stand-Cache-Grant"), grantToken)))
        .unsafeRunSync()
      assert(crossResp.status == Status.BadRequest || crossResp.status == Status.Forbidden)

      // 5. P2 Message put & get
      val msgPut = routes
        .run(
          loopbackReq(Method.POST, "/api/local-cache/messages/put")
            .putHeaders(Header.Raw(CIString("X-Stand-Cache-Grant"), grantToken))
            .withEntity(
              Json.obj(
                "authorityId" -> "auth-A".asJson,
                "accountSub" -> "u1".asJson,
                "domain" -> "bot".asJson,
                "scopeId" -> "sess-1".asJson,
                "pageKey" -> "tail".asJson,
                "versionTag" -> "v1".asJson,
                "watermark" -> 10L.asJson,
                "payload" -> Json.obj("messages" -> Json.arr("hi".asJson))
              )
            )
        )
        .unsafeRunSync()
      assertEquals(msgPut.status, Status.Ok)

      val msgGet = routes
        .run(
          loopbackReq(Method.POST, "/api/local-cache/messages/get")
            .putHeaders(Header.Raw(CIString("X-Stand-Cache-Grant"), grantToken))
            .withEntity(
              Json.obj(
                "authorityId" -> "auth-A".asJson,
                "accountSub" -> "u1".asJson,
                "domain" -> "bot".asJson,
                "scopeId" -> "sess-1".asJson,
                "pageKey" -> "tail".asJson
              )
            )
        )
        .unsafeRunSync()
      assertEquals(msgGet.status, Status.Ok)
      assertEquals(msgGet.as[Json].unsafeRunSync().hcursor.downField("hit").as[Boolean], Right(true))

      // 6. Logout immediately revokes grant
      val logoutResp = routes
        .run(
          loopbackReq(Method.POST, "/api/local-cache/grant")
            .withEntity(Json.obj("accountSub" -> "u1".asJson, "action" -> "logout".asJson))
        )
        .unsafeRunSync()
      assertEquals(logoutResp.status, Status.Ok)

      val afterLogout = routes
        .run(loopbackReq(Method.GET, getUri).putHeaders(Header.Raw(CIString("X-Stand-Cache-Grant"), grantToken)))
        .unsafeRunSync()
      assertEquals(afterLogout.status, Status.Forbidden)
    finally os.remove.all(tmp)
  }

  test(
    "NfFileRoutes.nfCacheDescribeRoutes: returns strong sha256 + authorityId + accountSub and rejects denied paths"
  ) {
    val tmp = os.temp.dir(prefix = "nf-describe-")
    try
      val file = tmp / "sample.png"
      val bytes = "png-content-123".getBytes(StandardCharsets.UTF_8)
      os.write.over(file, bytes)
      val expectedSha = sha256Hex(bytes)

      val tokenRef = Ref.unsafe[IO, String]("file-tok-123")
      val sessions = GatewaySessionStore.unsafeCreate()
      val policy = NfFilePolicy.NfPathPolicy.memoized()
      val objects = NfObjStore.unsafeCreate()
      val app = NfFileRoutes
        .nfCacheDescribeRoutes(tokenRef, policy, sessions, tmp.toNIO, objects)
        .orNotFound

      val req = Request[IO](Method.POST, Uri.unsafeFromString("/api/nf-cache/describe"))
        .putHeaders(Header.Raw(CIString("Authorization"), "Bearer file-tok-123"))
        .withEntity(Json.obj("items" -> Json.arr(Json.obj("path" -> file.toString.asJson))))

      val resp = app.run(req).unsafeRunSync()
      assertEquals(resp.status, Status.Ok)
      val body = resp.as[Json].unsafeRunSync()
      val item = body.hcursor.downField("items").downArray
      assertEquals(item.downField("allowed").as[Boolean], Right(true))
      assertEquals(item.downField("sha256").as[String], Right(expectedSha))
      assertEquals(item.downField("size").as[Long], Right(bytes.length.toLong))
      assertEquals(item.downField("representation").as[String], Right("full"))
    finally os.remove.all(tmp)
  }

  test(
    "LocalMessageCacheStore: multi-domain put/get, reload persistence, scope purge, account purge, and messageCacheEnabled gate"
  ) {
    val tmp = os.temp.dir(prefix = "nf-msg-store-")
    try
      val msgStore1 = new LocalMessageCacheStore(rootDir = tmp / "msg")
      val kBot = LocalMessageCacheStore.MsgKey("auth-A", "u1", "bot", "sess-1", "tail")
      val kFriend = LocalMessageCacheStore.MsgKey("auth-A", "u1", "friend", "conv-9", "before:50")
      val kDropbox = LocalMessageCacheStore.MsgKey("auth-A", "u1", "dropbox", "dev-2", "tail")
      val kOtherAcct = LocalMessageCacheStore.MsgKey("auth-A", "u2", "bot", "sess-1", "tail")

      msgStore1.putPage(kBot, "fp-1", 10L, Json.obj("messages" -> Json.arr("m1".asJson))).unsafeRunSync()
      msgStore1.putPage(kFriend, "50", 50L, Json.obj("messages" -> Json.arr("f1".asJson))).unsafeRunSync()
      msgStore1.putPage(kDropbox, "sha-dbx", 0L, Json.obj("messages" -> Json.arr("d1".asJson))).unsafeRunSync()
      msgStore1.putPage(kOtherAcct, "fp-2", 20L, Json.obj("messages" -> Json.arr("m2".asJson))).unsafeRunSync()

      // Reload from disk (B engine restart)
      val msgStore2 = new LocalMessageCacheStore(rootDir = tmp / "msg")
      assertEquals(
        msgStore2.getPage(kBot).unsafeRunSync().flatMap(_.hcursor.downField("versionTag").as[String].toOption),
        Some("fp-1")
      )
      assertEquals(
        msgStore2.getPage(kFriend).unsafeRunSync().flatMap(_.hcursor.downField("watermark").as[Long].toOption),
        Some(50L)
      )
      assertEquals(
        msgStore2.getPage(kDropbox).unsafeRunSync().flatMap(_.hcursor.downField("versionTag").as[String].toOption),
        Some("sha-dbx")
      )
      assertEquals(msgStore2.statsSnapshot.hits, 3L)

      // Scope purge removes only target scope
      val purgedScope = msgStore2.purgeScope("auth-A", "u1", "friend", "conv-9").unsafeRunSync()
      assertEquals(purgedScope, 1)
      assert(msgStore2.getPage(kFriend).unsafeRunSync().isEmpty)
      assert(msgStore2.getPage(kBot).unsafeRunSync().isDefined)

      // Account purge removes only target account
      val purgedAcct = msgStore2.purgeAccount("u1").unsafeRunSync()
      assertEquals(purgedAcct, 2)
      assert(msgStore2.getPage(kBot).unsafeRunSync().isEmpty)
      assert(msgStore2.getPage(kDropbox).unsafeRunSync().isEmpty)
      assert(msgStore2.getPage(kOtherAcct).unsafeRunSync().isDefined)

      // Gate: messageCacheEnabled = false rejects /api/local-cache/messages/*
      val objStore = new LocalPrivateCacheStore(rootDir = tmp / "obj")
      val capStore2 = new NfCacheCapabilityStore()
      val disabledRoutes = new LocalPrivateCacheRoutes(
        store = objStore,
        msgStore = msgStore2,
        gatewayPort = PortB,
        configProvider = () => CrossDeviceCacheConfig(privateFileCacheEnabled = true, messageCacheEnabled = false),
        deviceIdProvider = () => Some("device-B-uuid"),
        capabilityVerifier =
          Some((_, cap, bDev, acct) => IO.pure(capStore2.consumeAndVerify(cap, acct, bDev).map(_ => ())))
      ).routes.orNotFound

      val cap2 = capStore2.mint("u2", "device-B-uuid", "auth-A").capability
      val grantResp = disabledRoutes
        .run(
          loopbackReq(Method.POST, "/api/local-cache/grant")
            .withEntity(Json.obj("accountSub" -> "u2".asJson, "capability" -> cap2.asJson))
        )
        .unsafeRunSync()
      assertEquals(grantResp.status, Status.Ok)
      val grantToken = grantResp.as[Json].unsafeRunSync().hcursor.downField("grant").as[String].toOption.get

      val disabledGet = disabledRoutes
        .run(
          loopbackReq(Method.POST, "/api/local-cache/messages/get")
            .putHeaders(Header.Raw(CIString("X-Stand-Cache-Grant"), grantToken))
            .withEntity(
              Json.obj(
                "authorityId" -> "auth-A".asJson,
                "accountSub" -> "u2".asJson,
                "domain" -> "bot".asJson,
                "scopeId" -> "sess-1".asJson,
                "pageKey" -> "tail".asJson
              )
            )
        )
        .unsafeRunSync()
      assertEquals(disabledGet.status, Status.Forbidden)
    finally os.remove.all(tmp)
  }

  test("CrossDeviceCacheConfig: defaults both switches to true and degrades cleanly when explicitly disabled") {
    val defaultCfg = CrossDeviceCacheConfig()
    assertEquals(defaultCfg.privateFileCacheEnabled, true)
    assertEquals(defaultCfg.messageCacheEnabled, true)

    val loadedNone = CrossDeviceCacheConfig.load(None)
    assertEquals(loadedNone.privateFileCacheEnabled, true)
    assertEquals(loadedNone.messageCacheEnabled, true)

    val loadedFalse = CrossDeviceCacheConfig.load(
      Some(Json.obj("privateFileCacheEnabled" -> false.asJson, "messageCacheEnabled" -> false.asJson))
    )
    assertEquals(loadedFalse.privateFileCacheEnabled, false)
    assertEquals(loadedFalse.messageCacheEnabled, false)

    val tmp = os.temp.dir(prefix = "nf-cfg-gate-")
    try
      val routes = new LocalPrivateCacheRoutes(
        store = new LocalPrivateCacheStore(rootDir = tmp / "obj"),
        msgStore = new LocalMessageCacheStore(rootDir = tmp / "msg"),
        gatewayPort = PortB,
        configProvider = () => loadedFalse,
        deviceIdProvider = () => Some("device-B-uuid")
      ).routes.orNotFound

      val grantResp = routes
        .run(loopbackReq(Method.POST, "/api/local-cache/grant").withEntity(Json.obj("accountSub" -> "u1".asJson)))
        .unsafeRunSync()
      assertEquals(grantResp.status, Status.Forbidden)
    finally os.remove.all(tmp)
  }

  test(
    "A-side grant-capability / verify-capability endorsement, replay guard, binding check, and authority-unreachable degradation"
  ) {
    val tmp = os.temp.dir(prefix = "nf-cap-endorse-")
    try
      val tokenRef = Ref.unsafe[IO, String]("file-tok-123")
      val sessions = GatewaySessionStore.unsafeCreate()
      val policy = NfFilePolicy.NfPathPolicy.memoized()
      val objects = NfObjStore.unsafeCreate()
      val capStore = new NfCacheCapabilityStore()
      val appA = NfFileRoutes
        .nfCacheDescribeRoutes(tokenRef, policy, sessions, tmp.toNIO, objects, capabilities = capStore)
        .orNotFound

      // 1. Unauthenticated caller cannot mint capability on A
      val unauthCap = appA
        .run(
          Request[IO](Method.POST, Uri.unsafeFromString("/api/nf-cache/grant-capability"))
            .withEntity(Json.obj("bDeviceId" -> "device-B-uuid".asJson))
        )
        .unsafeRunSync()
      assert(unauthCap.status == Status.Unauthorized || unauthCap.status == Status.Forbidden)

      // 2. Authenticated caller mints capability bound to (accountSub, bDeviceId, exp <= 5 min)
      val mintResp = appA
        .run(
          Request[IO](Method.POST, Uri.unsafeFromString("/api/nf-cache/grant-capability"))
            .putHeaders(Header.Raw(CIString("Authorization"), "Bearer file-tok-123"))
            .withEntity(Json.obj("bDeviceId" -> "device-B-uuid".asJson))
        )
        .unsafeRunSync()
      assertEquals(mintResp.status, Status.Ok)
      assertEquals(mintResp.headers.get(CIString("Cache-Control")).map(_.head.value), Some("no-store"))
      val mintJs = mintResp.as[Json].unsafeRunSync()
      val cap = mintJs.hcursor.downField("capability").as[String].toOption.get
      val exp = mintJs.hcursor.downField("expiresAt").as[Long].toOption.get
      assert(cap.nonEmpty)
      assert(exp - System.currentTimeMillis() <= 5L * 60 * 1000 + 1000L)

      // 3. Binding mismatch (wrong bDeviceId) must be rejected and consume capability
      val wrongDevResp = appA
        .run(
          Request[IO](Method.POST, Uri.unsafeFromString("/api/nf-cache/verify-capability"))
            .withEntity(
              Json.obj(
                "capability" -> cap.asJson,
                "bDeviceId" -> "other-device".asJson,
                "accountSub" -> "local-owner".asJson
              )
            )
        )
        .unsafeRunSync()
      assertEquals(wrongDevResp.status, Status.Forbidden)

      // 4. Mint fresh capability and wire B routes to A
      val mintResp2 = appA
        .run(
          Request[IO](Method.POST, Uri.unsafeFromString("/api/nf-cache/grant-capability"))
            .putHeaders(Header.Raw(CIString("Authorization"), "Bearer file-tok-123"))
            .withEntity(Json.obj("bDeviceId" -> "device-B-uuid".asJson))
        )
        .unsafeRunSync()
      val cap2 = mintResp2.as[Json].unsafeRunSync().hcursor.downField("capability").as[String].toOption.get

      @volatile var aReachable = true
      val routesB = new LocalPrivateCacheRoutes(
        store = new LocalPrivateCacheStore(rootDir = tmp / "obj"),
        msgStore = new LocalMessageCacheStore(rootDir = tmp / "msg"),
        gatewayPort = PortB,
        configProvider = () => CrossDeviceCacheConfig(privateFileCacheEnabled = true, messageCacheEnabled = true),
        deviceIdProvider = () => Some("device-B-uuid"),
        capabilityVerifier = Some { (_, c, bDev, acct) =>
          if !aReachable then IO.pure(Left("authority-unreachable"))
          else
            appA
              .run(
                Request[IO](Method.POST, Uri.unsafeFromString("/api/nf-cache/verify-capability"))
                  .withEntity(
                    Json.obj("capability" -> c.asJson, "bDeviceId" -> bDev.asJson, "accountSub" -> acct.asJson)
                  )
              )
              .flatMap { r =>
                if r.status == Status.Ok then IO.pure(Right(()))
                else r.as[Json].map(j => Left(j.hcursor.downField("reason").as[String].getOrElse("rejected")))
              }
        }
      ).routes.orNotFound

      // 5. /api/local-cache/info returns bDeviceId with no-store
      val infoResp = routesB.run(loopbackReq(Method.GET, "/api/local-cache/info")).unsafeRunSync()
      assertEquals(infoResp.status, Status.Ok)
      assertEquals(infoResp.as[Json].unsafeRunSync().hcursor.downField("bDeviceId").as[String], Right("device-B-uuid"))

      // 6. Exchange cap2 for grant on B -> 200 OK
      val okGrant = routesB
        .run(
          loopbackReq(Method.POST, "/api/local-cache/grant")
            .withEntity(Json.obj("accountSub" -> "local-owner".asJson, "capability" -> cap2.asJson))
        )
        .unsafeRunSync()
      assertEquals(okGrant.status, Status.Ok)
      val grantTok = okGrant.as[Json].unsafeRunSync().hcursor.downField("grant").as[String].toOption.get

      // 7. When A becomes unreachable: new grant fails (503), existing grant still works
      aReachable = false
      val mintResp3 = appA
        .run(
          Request[IO](Method.POST, Uri.unsafeFromString("/api/nf-cache/grant-capability"))
            .putHeaders(Header.Raw(CIString("Authorization"), "Bearer file-tok-123"))
            .withEntity(Json.obj("bDeviceId" -> "device-B-uuid".asJson))
        )
        .unsafeRunSync()
      val cap3 = mintResp3.as[Json].unsafeRunSync().hcursor.downField("capability").as[String].toOption.get
      val downGrant = routesB
        .run(
          loopbackReq(Method.POST, "/api/local-cache/grant")
            .withEntity(Json.obj("accountSub" -> "local-owner".asJson, "capability" -> cap3.asJson))
        )
        .unsafeRunSync()
      assertEquals(downGrant.status, Status.ServiceUnavailable)

      val existingWorks = routesB
        .run(
          loopbackReq(Method.POST, "/api/local-cache/check")
            .putHeaders(Header.Raw(CIString("X-Stand-Cache-Grant"), grantTok))
            .withEntity(Json.obj("items" -> Json.arr()))
        )
        .unsafeRunSync()
      assertEquals(existingWorks.status, Status.Ok)
    finally os.remove.all(tmp)
  }

  test("LocalPrivateCacheRoutes: admits exact console origins (link/mystand/staging) and rejects wildcard/unknown") {
    val tmp = os.temp.dir(prefix = "nf-origin-guard-")
    try
      val routes = new LocalPrivateCacheRoutes(
        store = new LocalPrivateCacheStore(rootDir = tmp / "obj"),
        msgStore = new LocalMessageCacheStore(rootDir = tmp / "msg"),
        gatewayPort = PortB,
        configProvider = () => CrossDeviceCacheConfig(privateFileCacheEnabled = true, messageCacheEnabled = true),
        deviceIdProvider = () => Some("device-B-uuid")
      ).routes.orNotFound

      val allowed = List("https://link.mystand.space", "https://mystand.space", "https://staging.mystand.space")
      allowed.foreach { origin =>
        val resp = routes.run(loopbackReq(Method.GET, "/api/local-cache/info", Some(origin))).unsafeRunSync()
        assertEquals(resp.status, Status.Ok, s"expected 200 for $origin")
        assertEquals(resp.headers.get(CIString("Access-Control-Allow-Origin")).map(_.head.value), Some(origin))
      }

      val rejected = List("*", "https://evil.example", "https://link.mystand.space.evil.com")
      rejected.foreach { origin =>
        val resp = routes.run(loopbackReq(Method.GET, "/api/local-cache/info", Some(origin))).unsafeRunSync()
        assertEquals(resp.status, Status.Forbidden, s"expected 403 for $origin")
        assert(resp.headers.get(CIString("Access-Control-Allow-Origin")).isEmpty)
      }
    finally os.remove.all(tmp)
  }

end LocalPrivateCacheSpec
