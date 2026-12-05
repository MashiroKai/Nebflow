package nebflow.gateway.rest

import cats.effect.{IO, Ref}
import io.circe.{Json, parser}
import io.circe.syntax.*
import munit.{BeforeEach, CatsEffectSuite}
import nebflow.gateway.{AccountSyncPoll, AccountSyncRoutes, AccountSyncStore, RestApiRoutes}
import nebflow.shared.{NebflowServiceConfig, ServiceLlmConfig}
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.Authorization
import org.typelevel.ci.CIString

/**
 * 去主机化 · 期 3-A：账号级同步读/写面与分钟级轮询契约（设计稿
 * `去主机化与设备级控制台设计__20261205_123212.md` §6.5 / §6.6，作者 2026-12-05 14:51 裁定）。
 *
 * 本套件逐条钉的是本批六条验收（编号与交付报告一致）：
 *  ① 同键并发写幂等（重复提交只生效一次）
 *  ② `If-None-Match` 命中 ⇒ 304 且响应体为空
 *  ③ 墓碑阻止复活（「本地有、中心已删」）
 *  ④ 第 4 次无变更请求退避到 300s（退避计数器可注入）
 *  ⑤ 密文条目 `kekVersion` 上下行、服务端存储里 `kek` 字段不存在
 *  ⑥ 旧客户端（不带同步能力标识）得到可被忽略的降级响应，不是 401 裸错
 * 另加：冲突末写胜 + 双版本历史可查（设计 §6.5）、墓碑 90 天保留期外的清理读数与
 * 超期重连「墓碑优先」（设计 §6.5 判据⑤）。
 *
 * 数据根隔离：写面落到账号层根。本套件**不改进程级数据根**（`PathUtil.setDataRoot` 是
 * 全局状态，并行套件会互相看见——既有 `CanvasWriterLegacyPutSpec` 那族就有这个面），
 * 而是把临时根经 `AccountSyncRoutes.routes(ctx, root)` 注入；另有一条挂载面用例走整条
 * `RestApiRoutes` 且只读（老客户端降级），不落盘。
 */
class AccountSyncRoutesSpec extends CatsEffectSuite:

  private val token = "account-sync-spec-token"
  private val isolatedRoot: os.Path = os.temp.dir(prefix = "account-sync-spec-")

  override def afterAll(): Unit =
    try os.remove.all(isolatedRoot)
    catch case _: Throwable => ()

  override def beforeEach(context: BeforeEach): Unit =
    val f = AccountSyncStore.storeFile(isolatedRoot)
    if os.exists(f) then os.remove(f)

  // ── 装配 ────────────────────────────────────────────────────────────────

  private def restApi(pollSec: Option[Int] = None): RestApiRoutes =
    new RestApiRoutes(
      tokenRef = Ref.unsafe[IO, String](token),
      configRef = Ref.unsafe[IO, NebflowServiceConfig](
        NebflowServiceConfig(
          llm = ServiceLlmConfig(providers = Map.empty),
          sync = pollSec.map(s => Json.obj("pollSec" -> s.asJson))
        )
      ),
      sharedResources = null,
      sessionStore = null,
      wsRoutes = null
    )

  private def api(pollSec: Option[Int] = None): HttpRoutes[IO] =
    AccountSyncRoutes.routes(restApi(pollSec).restApiCtx, isolatedRoot)

  private lazy val defaultApi: HttpRoutes[IO] = api()
  private lazy val poll5Api: HttpRoutes[IO] = api(Some(5))

  private def call(routes: HttpRoutes[IO], req: Request[IO]): IO[Response[IO]] =
    routes(req).value.map(_.getOrElse(fail(s"no route matched ${req.method} ${req.uri}")))

  private def raw(k: String, v: String): Header.Raw = Header.Raw(CIString(k), v)

  private def addHeaders(req: Request[IO], headers: List[Header.Raw]): Request[IO] =
    headers.foldLeft(req)((r, h) => r.putHeaders(h))

  private def authed(req: Request[IO], syncCapable: Boolean = true, device: String = "dev-a"): Request[IO] =
    val base = req.putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, token)))
    if syncCapable then addHeaders(base, List(raw("X-Nf-Sync-Cap", "1"), raw("X-Nf-Device-Id", device)))
    else base

  private def entry(
    family: String,
    name: String,
    updatedAt: Long,
    device: String = "dev-a",
    op: String = "upsert",
    payload: Json = Json.obj("v" -> 1.asJson),
    idem: String = ""
  ): Json =
    Json.obj(
      "family" -> family.asJson,
      "name" -> name.asJson,
      "op" -> op.asJson,
      "updatedAt" -> updatedAt.asJson,
      "deviceId" -> device.asJson,
      "idem" -> idem.asJson,
      "payload" -> payload
    )

  private def put(
    routes: HttpRoutes[IO],
    entries: List[Json],
    expected: Option[Long] = None,
    device: String = "dev-a"
  ): IO[Response[IO]] =
    val fields = List("entries" -> Json.arr(entries*)) ++ expected.map(v => "expectedVersion" -> v.asJson).toList
    val req = Request[IO](Method.PUT, Uri.unsafeFromString("/account/sync"))
      .withEntity(Json.fromFields(fields))
    call(routes, authed(req, device = device))

  private def get(
    routes: HttpRoutes[IO],
    path: String,
    headers: List[Header.Raw] = Nil,
    syncCapable: Boolean = true,
    device: String = "dev-a"
  ): IO[Response[IO]] =
    val req = Request[IO](Method.GET, Uri.unsafeFromString(path))
    call(routes, addHeaders(authed(req, syncCapable = syncCapable, device = device), headers))

  private def body(resp: Response[IO]): IO[Json] =
    resp.bodyText.compile.string.map(s => parser.parse(s).getOrElse(fail(s"not JSON: $s")))

  private def bodyBytes(resp: Response[IO]): IO[List[Byte]] =
    resp.body.compile.toList

  private def etagOf(resp: Response[IO]): String =
    resp.headers.get(CIString("ETag")).map(_.head.value).getOrElse(fail("missing ETag"))

  private def nextPoll(resp: Response[IO]): Int =
    resp.headers
      .get(CIString("X-Nf-Next-Poll-Sec"))
      .map(_.head.value.trim.toInt)
      .getOrElse(fail("missing X-Nf-Next-Poll-Sec"))

  private def field(j: Json, name: String): Json =
    j.hcursor.downField(name).focus.getOrElse(fail(s"missing field $name in $j"))

  private def intField(j: Json, name: String): Int =
    j.hcursor.downField(name).as[Int].toOption.getOrElse(fail(s"field $name is not an int in $j"))

  private def changes(j: Json): Vector[Json] =
    j.hcursor.downField("changes").as[Vector[Json]].toOption.getOrElse(fail(s"changes is not an array: $j"))

  // ── ① 同键并发写幂等 ────────────────────────────────────────────────────

  test("① 同键重复提交只生效一次：第二次 PUT 全部判重复、版本与条目数不变") {
    val e = entry("favorites", "D:/docs/a.md", updatedAt = 1000L, idem = "dev-a:1")
    for
      first <- put(defaultApi, List(e))
      firstBody <- body(first)
      firstVersion = firstBody.hcursor.downField("version").as[Long].toOption.getOrElse(-1L)
      second <- put(defaultApi, List(e))
      secondBody <- body(second)
      _ = assertEquals(second.status, Status.Ok)
      _ = assertEquals(intField(secondBody, "applied"), 0)
      _ = assertEquals(intField(secondBody, "duplicates"), 1)
      _ = assertEquals(
        secondBody.hcursor.downField("version").as[Long].toOption,
        Some(firstVersion),
        "a pure duplicate must not bump the store version (no etag churn for pollers)"
      )
      listed <- get(defaultApi, "/account/sync")
      listedBody <- body(listed)
      _ = assertEquals(changes(listedBody).size, 1)
      stored <- IO.blocking(AccountSyncStore.readDoc(isolatedRoot, AccountSyncStore.accountScope()))
      _ = assertEquals(stored.entries.size, 1)
    yield assertEquals(intField(firstBody, "applied"), 1)
  }

  test("挂载面：/api/account/sync 经 RestApiRoutes 装配可达（老客户端只读降级，不落盘）") {
    for
      resp <- get(restApi().routes, "/account/sync", syncCapable = false, device = "dev-mount")
      j <- body(resp)
    yield
      assertEquals(resp.status, Status.Ok)
      assertEquals(j.hcursor.downField("degrade").as[String].toOption, Some("local-only"))
  }

  // ── ② If-None-Match 命中 ⇒ 304 且响应体为空 ─────────────────────────────

  test("② If-None-Match 命中返回 304 且响应体为 0 字节（禁止整表重传）") {
    val e = entry("panel", "tab-1", updatedAt = 2000L)
    for
      wrote <- put(defaultApi, List(e))
      currentEtag = etagOf(wrote)
      notModified <- get(defaultApi, "/account/sync", headers = List(raw("If-None-Match", currentEtag)))
      bytes <- bodyBytes(notModified)
      _ = assertEquals(notModified.status, Status.NotModified)
      _ = assertEquals(bytes, List.empty[Byte])
      _ = assertEquals(notModified.headers.get(CIString("ETag")).map(_.head.value), Some(currentEtag))
    yield ()
  }

  // ── ③ 墓碑阻止复活 ──────────────────────────────────────────────────────

  test("③ 墓碑阻止复活：中心已删、本地仍留旧副本，再上行也判删除优先") {
    val path = "D:/docs/deleted.md"
    val created = entry("favorites", path, updatedAt = 1000L)
    val deleted = entry("favorites", path, updatedAt = 2000L, op = "delete", payload = Json.Null)
    val staleLocal = entry("favorites", path, updatedAt = 1500L) // 旧副本，早于删除时间
    for
      _ <- put(defaultApi, List(created))
      _ <- put(defaultApi, List(deleted))
      resurrect <- put(defaultApi, List(staleLocal))
      resurrectBody <- body(resurrect)
      _ = assertEquals(resurrect.status, Status.Ok)
      outcomes = field(resurrectBody, "results").asArray.getOrElse(Vector.empty)
      _ = assertEquals(
        outcomes.flatMap(_.hcursor.downField("outcome").as[String].toOption),
        Vector("resurrect-rejected")
      )
      listed <- get(defaultApi, "/account/sync")
      listedBody <- body(listed)
      rows = changes(listedBody)
      _ = assertEquals(rows.size, 1)
      _ = assertEquals(field(rows.head, "op").asString, Some("delete"))
    yield ()
  }

  // ── ④ 第 4 次无变更请求退避到 300s ──────────────────────────────────────

  test("④ 连续空变后第 4 次轮询退避 300s，有变更立刻回 60s 并重置计数") {
    val e = entry("favorites", "D:/docs/b.md", updatedAt = 3000L)
    for
      wrote <- put(defaultApi, List(e))
      currentEtag = etagOf(wrote)
      first <- get(defaultApi, "/account/sync", headers = List(raw("If-None-Match", currentEtag)), device = "dev-poll")
      second <- get(defaultApi, "/account/sync", headers = List(raw("If-None-Match", currentEtag)), device = "dev-poll")
      third <- get(defaultApi, "/account/sync", headers = List(raw("If-None-Match", currentEtag)), device = "dev-poll")
      fourth <- get(
        defaultApi,
        "/account/sync",
        headers = List(raw("If-None-Match", currentEtag)),
        device = "dev-poll"
      )
      _ = assertEquals(
        List(nextPoll(first), nextPoll(second), nextPoll(third), nextPoll(fourth)),
        List(60, 60, 300, 300),
        "three consecutive no-change polls must push the 4th request to the 300s backoff"
      )
      // 有变更 ⇒ 立刻回 60s 且退避计数归零
      _ <- put(defaultApi, List(entry("favorites", "D:/docs/c.md", updatedAt = 4000L, device = "dev-other")))
      afterChange <- get(
        defaultApi,
        "/account/sync",
        headers = List(raw("If-None-Match", currentEtag)),
        device = "dev-poll"
      )
      changedBody <- body(afterChange)
      _ = assertEquals(afterChange.status, Status.Ok)
      _ = assertEquals(nextPoll(afterChange), 60)
      _ = assertEquals(intField(changedBody, "emptyStreak"), 0)
    yield ()
  }

  test("④ sync.pollSec=5 被钳位到 30（防退化成秒级轮询）") {
    assertEquals(AccountSyncPoll.clamp(5), 30)
    assertEquals(AccountSyncPoll.clamp(0), 30)
    assertEquals(AccountSyncPoll.clamp(60), 60)
    for
      resp <- get(poll5Api, "/account/sync", device = "dev-clamp")
      j <- body(resp)
    yield assertEquals(intField(j, "pollSec"), 30)
  }

  // ── ⑤ kekVersion 上下行、服务端无 KEK ───────────────────────────────────

  test("⑤ 密文条目只搬 ciphertext/kekVersion/KDF 参数：KEK 在服务端存储里不存在") {
    val envelope = Json.obj(
      "ciphertext" -> "base64-ct".asJson,
      "nonce" -> "base64-nonce".asJson,
      "tag" -> "base64-tag".asJson,
      "alg" -> "aes-256-gcm".asJson,
      "kdf" -> Json.obj("name" -> "pbkdf2-sha256".asJson, "iters" -> 600000.asJson, "salt" -> "base64-salt".asJson),
      "kekVersion" -> 3.asJson,
      // 恶意 / 旧客户端可能把 KEK 一并送上来——服务端必须丢弃
      "kek" -> "SECRET-KEK-BYTES".asJson
    )
    for
      wrote <- put(defaultApi, List(entry("secrets", "aliyun-oss", updatedAt = 5000L, payload = envelope)))
      wroteBody <- body(wrote)
      _ = assertEquals(wroteBody.hcursor.downField("stripped").as[Vector[String]].toOption, Some(Vector("kek")))
      listed <- get(defaultApi, "/account/sync?family=secrets")
      listedBody <- body(listed)
      rows = changes(listedBody)
      _ = assertEquals(rows.size, 1)
      payload = field(rows.head, "payload")
      _ = assertEquals(intField(payload, "kekVersion"), 3)
      _ = assertEquals(payload.hcursor.downField("ciphertext").as[String].toOption, Some("base64-ct"))
      _ = assert(payload.hcursor.downField("kek").focus.isEmpty, "kek must never come back down")
      raw <- IO.blocking(os.read(AccountSyncStore.storeFile(isolatedRoot)))
      _ = assert(!raw.contains("\"kek\""), s"KEK field leaked into the server store: $raw")
      _ = assert(raw.contains("kekVersion"), "kekVersion must be persisted (it is metadata, not the key)")
    yield ()
  }

  // ── ⑥ 旧客户端降级 ──────────────────────────────────────────────────────

  test("⑥ 不带同步能力标识的旧客户端得到可忽略的降级响应，不是 401 裸错") {
    val e = entry("favorites", "D:/docs/old.md", updatedAt = 6000L)
    for
      _ <- put(defaultApi, List(e))
      resp <- get(defaultApi, "/account/sync", syncCapable = false, device = "dev-legacy")
      j <- body(resp)
      _ = assertEquals(resp.status, Status.Ok)
      _ = assert(resp.status != Status.Unauthorized && resp.status != Status.Forbidden)
      _ = assertEquals(j.hcursor.downField("sync").as[Boolean].toOption, Some(false))
      _ = assertEquals(j.hcursor.downField("degrade").as[String].toOption, Some("local-only"))
      _ = assertEquals(changes(j), Vector.empty[Json], "a legacy client must receive nothing it cannot ignore")
      newClient <- get(defaultApi, "/account/sync", device = "dev-new")
      newBody <- body(newClient)
    yield
      assertEquals(newBody.hcursor.downField("sync").as[Boolean].toOption, Some(true))
      assertEquals(changes(newBody).size, 1)
  }

  // ── 冲突与双版本历史（设计 §6.5） ───────────────────────────────────────

  test("冲突按 updatedAt 末写胜且两侧版本都留在 history 里可查") {
    val name = "D:/docs/conflict.md"
    for
      _ <- put(defaultApi, List(entry("favorites", name, updatedAt = 7000L, payload = Json.obj("v" -> 1.asJson))))
      _ <- put(
        defaultApi,
        List(
          entry("favorites", name, updatedAt = 8000L, device = "dev-b", payload = Json.obj("v" -> 2.asJson))
        )
      )
      lost <- put(
        defaultApi,
        List(
          entry("favorites", name, updatedAt = 7500L, device = "dev-c", payload = Json.obj("v" -> 3.asJson))
        )
      )
      lostBody <- body(lost)
      _ = assertEquals(lost.status, Status.Ok)
      key = AccountSyncStore.keyOf("favorites", AccountSyncStore.canonicalize("favorites", name).get._1)
      hist <- get(defaultApi, s"/account/sync/history?" + "key=" + java.net.URLEncoder.encode(key, "UTF-8"))
      histBody <- body(hist)
      _ = assertEquals(hist.status, Status.Ok)
      main = field(histBody, "main")
      _ = assertEquals(intField(main, "updatedAt"), 8000)
      history = field(histBody, "history").asArray.getOrElse(Vector.empty)
      _ = assertEquals(
        history.flatMap(_.hcursor.downField("updatedAt").as[Long].toOption).sorted,
        Vector(7000L, 7500L),
        "both sides of a double modify stay retrievable"
      )
      _ = assertEquals(field(lostBody, "conflicts").asArray.map(_.size), Some(1))
    yield ()
  }

  test("双设备并发写同一键（updatedAt 相同）有确定结果：deviceId 大者胜，与到达顺序无关") {
    val name = "D:/docs/tie.md"
    def run(order: List[String]): IO[String] =
      val e1 = entry("favorites", name, updatedAt = 9000L, device = "dev-a", payload = Json.obj("w" -> "a".asJson))
      val e2 = entry("favorites", name, updatedAt = 9000L, device = "dev-z", payload = Json.obj("w" -> "z".asJson))
      val ordered = if order.head == "dev-a" then List(e1, e2) else List(e2, e1)
      for
        _ <- put(defaultApi, ordered)
        listed <- get(defaultApi, "/account/sync")
        j <- body(listed)
      yield field(changes(j).head, "deviceId").asString.getOrElse("")
    for
      forward <- run(List("dev-a", "dev-z"))
      // 反序：清空后重放
      _ <- IO.blocking(
        if os.exists(AccountSyncStore.storeFile(isolatedRoot)) then os.remove(AccountSyncStore.storeFile(isolatedRoot))
      )
      backward <- run(List("dev-z", "dev-a"))
    yield
      assertEquals(forward, "dev-z")
      assertEquals(backward, "dev-z")
  }

  // ── 墓碑 90 天保留期：清理读数 + 超期重连以墓碑优先（设计 §6.5 判据⑤） ──

  test("墓碑 90 天保留期外只退役载荷与历史并给出清理读数，超期重连的本地副本仍被墓碑压住") {
    val now = 1_700_000_000_000L
    val day = 24L * 60L * 60L * 1000L
    val key =
      AccountSyncStore.keyOf("favorites", AccountSyncStore.canonicalize("favorites", "D:/docs/legacy.md").get._1)
    val doc0 = AccountSyncStore.emptyDoc("acc-test")
    val deletedAt = now - 91L * day
    val (doc1, results, _) = AccountSyncStore.mergeWrite(
      doc0,
      List(
        AccountSyncStore.Incoming(
          key,
          "favorites",
          "d:/docs/legacy.md",
          "upsert",
          deletedAt - 5000L,
          "dev-a",
          "a:1",
          Json.obj(),
          None
        ),
        AccountSyncStore.Incoming(
          key,
          "favorites",
          "d:/docs/legacy.md",
          "delete",
          deletedAt,
          "dev-a",
          "a:2",
          Json.Null,
          Some(deletedAt)
        )
      ),
      now
    )
    assert(results.forall(r => r.outcome == "applied" || r.outcome == "resurrect-rejected"), s"unexpected $results")
    // 保留期内：墓碑参与增量下发
    val before = AccountSyncStore.delta(doc1, since = 0L, families = Set("favorites"), includeHistory = true)
    assertEquals(before.size, 1)
    assertEquals(before.head.hcursor.downField("op").as[String].toOption, Some("delete"))
    // 保留期外：退役（丢载荷与历史）+ 清理读数
    val (doc2, purged) = AccountSyncStore.purgeExpired(doc1, now)
    assertEquals(purged, 1)
    val stats = AccountSyncStore.statsOf(doc2, now)
    assertEquals(intField(stats, "retiredTombstones"), 1)
    assertEquals(intField(stats, "retainedTombstones"), 0)
    assert(intField(stats, "historyRows") == 0, s"history must be dropped on retirement: $stats")
    // 离线 91 天的设备重连：pending 列表里那条旧副本不得复活它
    val stale = AccountSyncStore.Incoming(
      key,
      "favorites",
      "d:/docs/legacy.md",
      "upsert",
      now - 100L * day,
      "dev-b",
      "b:9",
      Json.obj(),
      None
    )
    val (doc3, results3, _) = AccountSyncStore.mergeWrite(doc2, List(stale), now)
    assertEquals(results3.map(_.outcome), List("resurrect-rejected"))
    assertEquals(doc3.entries(key).deletedAt.isDefined, true)
    // 而且退役墓碑仍以「删除」形态留在增量里（seq 越过游标才不再下发），本地副本随之删除
    val after = AccountSyncStore.delta(doc3, since = 0L, families = Set("favorites"), includeHistory = false)
    assertEquals(after.size, 1)
    assertEquals(after.head.hcursor.downField("op").as[String].toOption, Some("delete"))
  }

  test("条目键形态：同键归一（Windows 路径大小写/分隔符）后幂等，键可反解出族与名") {
    val a = AccountSyncStore.canonicalize("favorites", "D:\\Docs\\a.md").get
    val b = AccountSyncStore.canonicalize("favorites", "d:/docs/a.md").get
    assertEquals(AccountSyncStore.keyOf("favorites", a._1), AccountSyncStore.keyOf("favorites", b._1))
    val key = AccountSyncStore.keyOf("secrets", "aliyun-oss")
    assertEquals(AccountSyncStore.parseKey(key), Some(("secrets", "aliyun-oss")))
    assertEquals(AccountSyncStore.canonicalize("nope", "x"), None)
  }

end AccountSyncRoutesSpec
