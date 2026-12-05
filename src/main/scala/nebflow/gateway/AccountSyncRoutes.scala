package nebflow.gateway

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import nebflow.shared.{NebflowServiceConfig, PathUtil}
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.io.*
import org.typelevel.ci.CIString

/**
 * `/api/account/sync` — 账号级同步的读/写面（去主机化 · 期 3-A，设计稿
 * `去主机化与设备级控制台设计__20261205_123212.md` §6.5 / §6.6，作者 2026-12-05 14:51
 * 裁定「分钟级」）。
 *
 * == 路由与契约（完整字段表见交付报告；此处只钉语义要点）==
 * | 路由 | 方法 | 作用 |
 * |---|---|---|
 * | `/api/account/sync` | GET | 增量下发（`?since=`, `?family=`, `?includeHistory=1`）；`If-None-Match` 命中 ⇒ `304` 空体 |
 * | `/api/account/sync` | PUT | 上行变更集（`expectedVersion` 乐观闸；逐条幂等键） |
 * | `/api/account/sync/history` | GET | 单键双版本历史（冲突后前端展示与人工选择恢复） |
 *
 * == 头 ==
 *  - `X-Nf-Sync-Cap: 1`：**同步能力标识**。缺省（老客户端）不报错、不阻塞，按
 *    「只本地」降级回 200 + `sync:false` + 空变更集；绝不给 401 裸错。
 *  - `X-Nf-Device-Id`：设备标识（退避计数器按「账号|设备」分桶）。
 *  - `If-None-Match`：变更检测（无变更 ⇒ `304` 且**响应体为空**，禁整表重传）。
 *  - 下行响应头 `X-Nf-Next-Poll-Sec`：服务端算出的下一次轮询间隔（秒）——退避规则由
 *    服务端给值，前端不自己发明。
 *
 * == 状态码 ==
 *  - 200 正常 / 降级（降级时 `sync:false`, `degrade:"local-only"`）
 *  - 304 无变更（空体）
 *  - 400 `bad_request`（体不是 JSON / `entries` 不是数组 / 缺 `key`）
 *  - 403 网关鉴权失败（既有 withAuth 语义，与「版本不足」无关）
 *  - 409 `version_conflict`（`expectedVersion` 与服务端版本不符 ⇒ 重新拉取后重试）
 *  - 404 `unknown_key`（历史面查不到该键）
 *  - 422 `unsupported_family`（族不在 favorites/secrets/panel 内）
 *
 * 逐条结论（200 体的 `results[].outcome`）：`applied` / `duplicate` /
 * `conflict-lost` / `resurrect-rejected` / `rejected-invalid` / `rejected-quota` /
 * `rejected-too-large`。单条脏数据不连坐整批（同 [[CanvasFavoritesRoutes]] 的既有口径）。
 */
private[gateway] object AccountSyncRoutes:

  val SyncCapHeader: String = "X-Nf-Sync-Cap"
  val DeviceHeader: String = "X-Nf-Device-Id"
  val NextPollHeader: String = "X-Nf-Next-Poll-Sec"
  val SyncVersionHeader: String = "X-Nf-Sync-Version"
  val SyncCursorHeader: String = "X-Nf-Sync-Cursor"
  val MinClientCaps: String = s"$SyncCapHeader: 1"

  /** 退避计数器（进程内单例：同一实例的轮询节奏必须连续才有意义）。 */
  private val ledger = new AccountSyncPoll.Ledger

  private def header(req: Request[IO], name: String): Option[String] =
    req.headers.get(CIString(name)).map(_.head.value.trim).filter(_.nonEmpty)

  /** 同步能力标识：只有显式声明 `1` 的客户端算新客户端；其余一律按老客户端降级。 */
  private[gateway] def isSyncCapable(req: Request[IO]): Boolean =
    header(req, SyncCapHeader).exists(v => v == "1" || v.equalsIgnoreCase("true"))

  private def deviceOf(req: Request[IO]): String = header(req, DeviceHeader).getOrElse("unknown")

  /** `If-None-Match` 判定（容忍 `W/` 前缀、列表与 `*`）。 */
  private[gateway] def matchesEtag(req: Request[IO], etag: String): Boolean =
    header(req, "If-None-Match").exists { raw =>
      raw.split(',').map(_.trim.stripPrefix("W/").stripPrefix("\"").stripSuffix("\"")).exists { c =>
        c == "*" || ("\"" + c + "\"") == etag
      }
    }

  private def errorBody(code: String, message: String, doc: AccountSyncStore.Doc): Json =
    Json.obj(
      "ok" -> false.asJson,
      "error" -> message.asJson,
      "code" -> code.asJson,
      "version" -> doc.version.asJson,
      "etag" -> AccountSyncStore.etagOf(doc).asJson,
      "cursor" -> AccountSyncStore.cursorOf(doc).asJson
    )

  /** 老客户端的降级体：可以被整包忽略（零变更、零错误码）。 */
  private def degradedBody(
    doc: AccountSyncStore.Doc,
    purged: Int,
    cfg: NebflowServiceConfig,
    nowMs: Long,
    account: String
  ): Json =
    Json.obj(
      "ok" -> true.asJson,
      "sync" -> false.asJson,
      "degrade" -> "local-only".asJson,
      "code" -> "sync_unsupported_client".asJson,
      "minCaps" -> MinClientCaps.asJson,
      "account" -> account.asJson,
      "version" -> doc.version.asJson,
      "etag" -> AccountSyncStore.etagOf(doc).asJson,
      "cursor" -> AccountSyncStore.cursorOf(doc).asJson,
      "pollSec" -> AccountSyncPoll.configuredPollSec(cfg.sync).asJson,
      "nextPollSec" -> AccountSyncPoll.BackoffPollSec.asJson,
      "changes" -> Json.arr(),
      "stats" -> AccountSyncStore.statsOf(doc, nowMs, purged)
    )

  private def pollHeaders(decision: AccountSyncPoll.Decision, doc: AccountSyncStore.Doc): List[(String, String)] =
    List(
      NextPollHeader -> decision.nextPollSec.toString,
      SyncVersionHeader -> doc.version.toString,
      SyncCursorHeader -> AccountSyncStore.cursorOf(doc)
    )

  private def withPollHeaders[A](resp: Response[IO], headers: List[(String, String)]): Response[IO] =
    headers.foldLeft(resp)((r, kv) => r.putHeaders(Header.Raw(CIString(kv._1), kv._2)))

  /** 上行条目解析：合法 ⇒ `Right`，脏条目 ⇒ `Left(逐条拒绝结论)`。 */
  private[gateway] def parseIncoming(item: Json): Either[String, AccountSyncStore.Incoming] =
    val c = item.hcursor
    val family = c.downField("family").as[String].toOption.getOrElse("")
    val rawName = c
      .downField("name")
      .as[String]
      .toOption
      .orElse(c.downField("key").as[String].toOption.map { k =>
        AccountSyncStore.parseKey(k).map(_._2).getOrElse(k)
      })
      .getOrElse("")
    AccountSyncStore.canonicalize(family, rawName) match
      case None => Left(if AccountSyncStore.isFamily(family) then "invalid-name" else "unsupported-family")
      case Some((name, key)) =>
        Right(
          AccountSyncStore.Incoming(
            key = key,
            family = family,
            name = name,
            op = c.downField("op").as[String].toOption.getOrElse("upsert"),
            updatedAt = c.downField("updatedAt").as[Long].toOption.getOrElse(0L),
            deviceId = c.downField("deviceId").as[String].toOption.getOrElse("unknown"),
            idem = c.downField("idem").as[String].toOption.getOrElse(""),
            payload = c.downField("payload").focus.getOrElse(Json.Null),
            deletedAt = c.downField("deletedAt").as[Long].toOption
          )
        )

  private def resultJson(r: AccountSyncStore.WriteResult): Json =
    Json.obj(
      "key" -> r.key.asJson,
      "outcome" -> r.outcome.asJson,
      "rev" -> r.rev.asJson,
      "seq" -> r.seq.asJson
    )

  /**
   * `root` 是账号层数据根：生产恒为 `PathUtil.dataRoot`（默认值，装配层零改动），
   * 测试注入自己的临时根 ⇒ 套件不必改进程级数据根（`PathUtil.setDataRoot` 是全局状态，
   * 并行套件会互相看见；[[CanvasFavoritesRoutes]] 那族改成传根即可零干涉）。
   */
  def routes(ctx: RestApiCtx, root: os.Path = PathUtil.dataRoot): HttpRoutes[IO] =
    import ctx.*
    HttpRoutes.of[IO] {
      case req @ GET -> Root / "account" / "sync" =>
        withAuth(req) {
          val families = req.multiParams
            .getOrElse("family", Nil)
            .flatMap(_.split(',').toList)
            .map(_.trim)
            .filter(_.nonEmpty)
            .toSet
          val invalid = families.filterNot(AccountSyncStore.isFamily)
          val since = req.params.get("since").map(AccountSyncStore.parseCursor).getOrElse(0L)
          val includeHistory = req.params.get("includeHistory").exists(v => v == "1" || v.equalsIgnoreCase("true"))
          val capable = isSyncCapable(req)
          val device = deviceOf(req)
          def service(svc: NebflowServiceConfig) = IO
            .blocking {
              val account = AccountSyncStore.accountScope()
              val now = System.currentTimeMillis()
              val (doc, purged) = AccountSyncStore.open(root, account, now)
              (account, now, doc, purged)
            }
            .flatMap { (account, now, doc, purged) =>
              val configured = AccountSyncPoll.configuredPollSec(svc.sync)
              if !capable then
                // 老客户端：不报错、不阻塞，空变更集 + 明示降级（设计 §6.1 同步接口条）。
                Ok(degradedBody(doc, purged, svc, now, account))
              else if matchesEtag(req, AccountSyncStore.etagOf(doc)) then
                val decision = ledger.record(s"$account|$device", changed = false, configured)
                NotModified().map { r =>
                  withPollHeaders(
                    r.putHeaders(Header.Raw(CIString("ETag"), AccountSyncStore.etagOf(doc)))
                      .putHeaders(Header.Raw(CIString("Cache-Control"), "no-store")),
                    pollHeaders(decision, doc)
                  )
                }
              else
                val changes = AccountSyncStore.delta(doc, since, families, includeHistory)
                val decision = ledger.record(s"$account|$device", changed = changes.nonEmpty, configured)
                Ok(
                  Json.obj(
                    "ok" -> true.asJson,
                    "sync" -> true.asJson,
                    "account" -> account.asJson,
                    "version" -> doc.version.asJson,
                    "etag" -> AccountSyncStore.etagOf(doc).asJson,
                    "cursor" -> AccountSyncStore.cursorOf(doc).asJson,
                    "pollSec" -> configured.asJson,
                    "nextPollSec" -> decision.nextPollSec.asJson,
                    "emptyStreak" -> decision.emptyStreak.asJson,
                    "serverMs" -> now.asJson,
                    "changes" -> Json.arr(changes*),
                    "stats" -> AccountSyncStore.statsOf(doc, now, purged)
                  )
                ).map(r =>
                  withPollHeaders(
                    r.putHeaders(Header.Raw(CIString("ETag"), AccountSyncStore.etagOf(doc))),
                    pollHeaders(decision, doc)
                  )
                )
            }
          if invalid.nonEmpty then
            UnprocessableEntity(
              Json.obj(
                "ok" -> false.asJson,
                "error" -> s"unsupported family: ${invalid.mkString(",")}".asJson,
                "code" -> "unsupported_family".asJson
              )
            )
          else configRef.get.flatMap(service)
        }
      case req @ PUT -> Root / "account" / "sync" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            val c = body.hcursor
            c.downField("entries").as[List[Json]].toOption match
              case None =>
                BadRequest(
                  Json.obj(
                    "ok" -> false.asJson,
                    "error" -> "entries must be an array".asJson,
                    "code" -> "bad_request".asJson
                  )
                )
              case Some(items) =>
                val parsed = items.map(parseIncoming)
                val rejected = parsed.collect { case Left(why) => why }
                val badFamilies = rejected.contains("unsupported-family")
                val incoming = parsed.collect { case Right(i) => i }
                if badFamilies then
                  UnprocessableEntity(
                    Json.obj(
                      "ok" -> false.asJson,
                      "error" -> "unsupported family in entries".asJson,
                      "code" -> "unsupported_family".asJson
                    )
                  )
                else
                  val expected = c.downField("expectedVersion").as[Long].toOption
                  IO.blocking {
                    val account = AccountSyncStore.accountScope()
                    val now = System.currentTimeMillis()
                    val applied = AccountSyncStore.append(root, account, incoming, expected, now)
                    (account, now, applied)
                  }.flatMap {
                    case (_, _, Left(current)) =>
                      Conflict(errorBody("version_conflict", "account sync version conflict", current))
                    case (account, now, Right((doc, stored, stripped))) =>
                      val results = stored ++ rejected
                        .map(why => AccountSyncStore.WriteResult(s"entry:$why", "rejected-invalid", 0L, doc.seq))
                      val conflicts =
                        results.filter(r => r.outcome == "conflict-lost" || r.outcome == "resurrect-rejected")
                      Ok(
                        Json.obj(
                          "ok" -> true.asJson,
                          "sync" -> true.asJson,
                          "account" -> account.asJson,
                          "version" -> doc.version.asJson,
                          "etag" -> AccountSyncStore.etagOf(doc).asJson,
                          "cursor" -> AccountSyncStore.cursorOf(doc).asJson,
                          "serverMs" -> now.asJson,
                          "applied" -> results.count(_.outcome == "applied").asJson,
                          "duplicates" -> results.count(_.outcome == "duplicate").asJson,
                          "results" -> Json.arr(results.map(resultJson)*),
                          "conflicts" -> Json.arr(conflicts.map(resultJson)*),
                          "stripped" -> Json.arr(stripped.map(_.asJson)*),
                          "stats" -> AccountSyncStore.statsOf(doc, now)
                        )
                      ).map(_.putHeaders(Header.Raw(CIString("ETag"), AccountSyncStore.etagOf(doc))))
                  }
          }
        }
      case req @ GET -> Root / "account" / "sync" / "history" =>
        withAuth(req) {
          req.params.get("key").filter(_.nonEmpty) match
            case None =>
              BadRequest(
                Json.obj("ok" -> false.asJson, "error" -> "missing key".asJson, "code" -> "bad_request".asJson)
              )
            case Some(key) =>
              IO.blocking(
                AccountSyncStore.open(root, AccountSyncStore.accountScope(), System.currentTimeMillis())
              ).flatMap { (doc, _) =>
                doc.entries.get(key) match
                  case None =>
                    NotFound(
                      Json.obj(
                        "ok" -> false.asJson,
                        "error" -> s"unknown key: $key".asJson,
                        "code" -> "unknown_key".asJson
                      )
                    )
                  case Some(e) =>
                    Ok(
                      Json.obj(
                        "ok" -> true.asJson,
                        "key" -> e.key.asJson,
                        "family" -> e.family.asJson,
                        "name" -> e.name.asJson,
                        "main" -> AccountSyncStore.entryJson(e, includeHistory = false),
                        "history" -> Json.arr(e.history*),
                        "tombstone" -> Json.obj(
                          "deletedAt" -> e.deletedAt.fold(Json.Null)(_.asJson),
                          "retired" -> e.retired.asJson
                        )
                      )
                    )
              }
        }
    }

end AccountSyncRoutes
