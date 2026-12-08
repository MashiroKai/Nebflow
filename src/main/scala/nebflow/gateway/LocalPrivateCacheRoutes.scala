package nebflow.gateway

import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import nebflow.neblink.core.DeviceIdentity
import nebflow.shared.{CrossDeviceCacheConfig, NebflowLogger}
import org.http4s.dsl.io.*
import org.http4s.{Header, HttpRoutes, MediaType, Request, Response, Status}
import org.http4s.circe.*
import org.http4s.headers.`Content-Type`
import org.typelevel.ci.CIString

import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

import scala.util.Try

/**
 * B 引擎回环私有缓存 HTTP 路由（P1 私有文件 + P2 消息页）。
 *
 * 安全红线（规格 §三.2 & §四 F3）：
 *   1. 三层回环守卫：`LoopbackLeg.isLoopback` + 严格 `Host` + 单一 `Origin` 精确白名单（禁 `*`）；
 *   2. 永不暴露 B 的管理员 `fileToken`；使用每进程启动随机密钥签发的 HMAC-SHA256 短效限权令牌，
 *      绑定 `(bDeviceId, origin, accountSub, epoch, exp)`；
 *   3. 绝不接收任意路径或 URL 代取；只按 `(authorityId, accountSub, resourceId, representation, sha256)` 存取；
 *   4. 退出/清除立即提升账号 `epoch`，旧令牌与旧缓存即刻不可读。
 */
final class LocalPrivateCacheRoutes(
  store: LocalPrivateCacheStore = LocalPrivateCacheStore.memoized,
  msgStore: LocalMessageCacheStore = LocalMessageCacheStore.memoized,
  gatewayPort: => Int = GatewayConfig.effectiveLocalPort,
  configProvider: () => CrossDeviceCacheConfig = () => CrossDeviceCacheConfig.current,
  deviceIdProvider: () => Option[String] = () => DeviceIdentity.readDeviceIdOnly
):
  private val logger = NebflowLogger.forName("nebflow.gateway.local-private-cache-routes")

  /** 每进程启动生成的 256-bit HMAC 密钥，绝不落盘、绝不暴露给网页。 */
  private val hmacKeyBytes: Array[Byte] =
    val arr = new Array[Byte](32)
    new SecureRandom().nextBytes(arr)
    arr

  /** 账号撤销/登出代数：登出或 purge 时递增，使已签发的 grant 立即失效。 */
  private val accountEpochs = new ConcurrentHashMap[String, AtomicLong]()
  private val loggedOutAccounts = new ConcurrentHashMap[String, java.lang.Boolean]()

  private def currentEpoch(accountSub: String): Long =
    accountEpochs.computeIfAbsent(accountSub, _ => new AtomicLong(1L)).get()

  def revokeAccountGrants(accountSub: String): Unit =
    loggedOutAccounts.put(accountSub, java.lang.Boolean.TRUE)
    accountEpochs.computeIfAbsent(accountSub, _ => new AtomicLong(1L)).incrementAndGet()

  def clearLoggedOut(accountSub: String): Unit =
    loggedOutAccounts.remove(accountSub)

  private def singleHeader(req: Request[?], name: String): Option[String] =
    val vals = req.headers.headers.filter(_.name == CIString(name)).map(_.value.trim)
    if vals.size == 1 then vals.headOption.filter(_.nonEmpty) else None

  private def allowedOrigins(cfg: CrossDeviceCacheConfig): Set[String] =
    val base = LocalLoopback.WebsiteOrigins ++ HealthRoutes.allowedProbeOrigins ++ cfg.allowedOrigins
    base.flatMap(o => HealthRoutes.canonicalOrigin(o).orElse(Some(o)))

  private def admitLoopback(req: Request[?], cfg: CrossDeviceCacheConfig): Either[String, String] =
    if !LoopbackLeg.isLoopback(req) then Left("not-loopback")
    else
      singleHeader(req, "Host") match
        case Some(h) if LocalLoopback.strictHosts(gatewayPort).contains(h) =>
          singleHeader(req, "Origin") match
            case Some(o) =>
              val canon = HealthRoutes.canonicalOrigin(o).getOrElse(o)
              if allowedOrigins(cfg).contains(canon) then Right(o)
              else Left("bad-origin")
            case None => Left("bad-origin")
        case _ => Left("bad-host")

  private def corsHeaders(origin: String): List[Header.ToRaw] = List(
    Header.Raw(CIString("Access-Control-Allow-Origin"), origin),
    Header.Raw(CIString("Vary"), "Origin"),
    Header.Raw(CIString("Access-Control-Allow-Methods"), "GET, POST, OPTIONS"),
    Header.Raw(CIString("Access-Control-Allow-Headers"), "content-type, x-stand-cache-grant"),
    Header.Raw(CIString("Access-Control-Allow-Private-Network"), "true"),
    Header.Raw(CIString("Access-Control-Expose-Headers"), "x-nf-cache, content-length, content-type"),
    Header.Raw(CIString("Cache-Control"), "no-store")
  )

  private def bDeviceId: String = deviceIdProvider().getOrElse("local-b-device")

  private def signPayload(payloadB64: String): String =
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(new SecretKeySpec(hmacKeyBytes, "HmacSHA256"))
    val sig = mac.doFinal(payloadB64.getBytes(StandardCharsets.UTF_8))
    Base64.getUrlEncoder.withoutPadding().encodeToString(sig)

  private def issueGrant(origin: String, accountSub: String, ttlMs: Long = 5L * 60 * 1000): (String, Long) =
    val exp = System.currentTimeMillis() + ttlMs
    val epoch = currentEpoch(accountSub)
    val json = Json.obj(
      "b" -> bDeviceId.asJson,
      "o" -> (HealthRoutes.canonicalOrigin(origin).getOrElse(origin)).asJson,
      "a" -> accountSub.asJson,
      "e" -> epoch.asJson,
      "x" -> exp.asJson
    ).noSpaces
    val pB64 = Base64.getUrlEncoder.withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8))
    val sig = signPayload(pB64)
    (s"$pB64.$sig", exp)

  private final case class VerifiedGrant(accountSub: String, origin: String, expiresAt: Long)

  private def verifyGrant(req: Request[?], admittedOrigin: String): Either[String, VerifiedGrant] =
    singleHeader(req, "X-Stand-Cache-Grant") match
      case None => Left("missing-grant")
      case Some(tok) =>
        val parts = tok.split("\\.", 2)
        if parts.length != 2 then Left("malformed-grant")
        else
          val pB64 = parts(0)
          val sig = parts(1)
          val expectedSig = signPayload(pB64)
          if !java.security.MessageDigest.isEqual(
              sig.getBytes(StandardCharsets.UTF_8),
              expectedSig.getBytes(StandardCharsets.UTF_8)
            )
          then Left("invalid-signature")
          else
            Try {
              val raw = new String(Base64.getUrlDecoder.decode(pB64), StandardCharsets.UTF_8)
              io.circe.parser.decode[Json](raw).toOption
            }.toOption.flatten match
              case None => Left("invalid-payload")
              case Some(js) =>
                val c = js.hcursor
                val bOk = c.downField("b").as[String].toOption.contains(bDeviceId)
                val canonAdmitted = HealthRoutes.canonicalOrigin(admittedOrigin).getOrElse(admittedOrigin)
                val oOk = c.downField("o").as[String].toOption.contains(canonAdmitted)
                val acctOpt = c.downField("a").as[String].toOption.filter(_.nonEmpty)
                val epochOpt = c.downField("e").as[Long].toOption
                val expOpt = c.downField("x").as[Long].toOption
                (bOk, oOk, acctOpt, epochOpt, expOpt) match
                  case (true, true, Some(acct), Some(ep), Some(exp)) =>
                    if System.currentTimeMillis() > exp then Left("grant-expired")
                    else if loggedOutAccounts.containsKey(acct) then Left("account-logged-out")
                    else if currentEpoch(acct) != ep then Left("grant-revoked")
                    else Right(VerifiedGrant(acct, admittedOrigin, exp))
                  case _ => Left("grant-binding-mismatch")

  private def withCors(origin: String, resp: Response[IO]): Response[IO] =
    resp.putHeaders(corsHeaders(origin)*)

  private def forbidden(reason: String, originOpt: Option[String] = None): IO[Response[IO]] =
    val base = Response[IO](Status.Forbidden).withEntity(Json.obj("error" -> reason.asJson))
    IO.pure(originOpt.fold(base)(o => withCors(o, base)))

  def routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    // ── OPTIONS 预检（仅白名单 Origin + 严格回环放行）────────────────────────
    case req @ OPTIONS -> Root / "api" / "local-cache" / _ =>
      val cfg = configProvider()
      admitLoopback(req, cfg) match
        case Left(reason) => forbidden(reason)
        case Right(origin) => NoContent().map(withCors(origin, _))

    case req @ OPTIONS -> Root / "api" / "local-cache" / "messages" / _ =>
      val cfg = configProvider()
      admitLoopback(req, cfg) match
        case Left(reason) => forbidden(reason)
        case Right(origin) => NoContent().map(withCors(origin, _))

    // ── 签发 B 本机短效限权能力令牌 ──────────────────────────────────────────
    case req @ POST -> Root / "api" / "local-cache" / "grant" =>
      val cfg = configProvider()
      admitLoopback(req, cfg) match
        case Left(reason) => forbidden(reason)
        case Right(origin) =>
          if !cfg.privateFileCacheEnabled && !cfg.messageCacheEnabled then
            forbidden("cache-disabled", Some(origin))
          else
            req.as[Json].attempt.flatMap {
              case Left(_) => BadRequest("malformed json").map(withCors(origin, _))
              case Right(body) =>
                val acct = body.hcursor.downField("accountSub").as[String].getOrElse("").trim
                val action = body.hcursor.downField("action").as[String].getOrElse("login")
                if acct.isEmpty then forbidden("account-required", Some(origin))
                else if action == "logout" then
                  revokeAccountGrants(acct)
                  Ok(Json.obj("loggedOut" -> true.asJson)).map(withCors(origin, _))
                else
                  clearLoggedOut(acct)
                  val (grant, exp) = issueGrant(origin, acct)
                  Ok(
                    Json.obj(
                      "grant" -> grant.asJson,
                      "expiresAt" -> exp.asJson,
                      "bDeviceId" -> bDeviceId.asJson,
                      "privateFileCacheEnabled" -> cfg.privateFileCacheEnabled.asJson,
                      "messageCacheEnabled" -> cfg.messageCacheEnabled.asJson
                    )
                  ).map(withCors(origin, _))
            }

    // ── P1：批量核对 B 磁盘命中 ───────────────────────────────────────────────
    case req @ POST -> Root / "api" / "local-cache" / "check" =>
      val cfg = configProvider()
      admitLoopback(req, cfg) match
        case Left(reason) => forbidden(reason)
        case Right(origin) =>
          if !cfg.privateFileCacheEnabled then forbidden("private-file-cache-disabled", Some(origin))
          else
            verifyGrant(req, origin) match
              case Left(reason) => forbidden(reason, Some(origin))
              case Right(g) =>
                req.as[Json].attempt.flatMap {
                  case Left(_) => BadRequest("malformed json").map(withCors(origin, _))
                  case Right(body) =>
                    val items = body.hcursor.downField("items").as[List[Json]].getOrElse(Nil)
                    val parsed = items.flatMap { item =>
                      val c = item.hcursor
                      for
                        auth <- c.downField("authorityId").as[String].toOption.filter(_.nonEmpty)
                        acct <- c.downField("accountSub").as[String].toOption.filter(_ == g.accountSub)
                        res <- c.downField("resourceId").as[String].toOption.filter(_.nonEmpty)
                        rep <- c.downField("representation").as[String].toOption.filter(_.nonEmpty)
                        sha <- c.downField("sha256").as[String].toOption.filter(_.matches("^[0-9a-f]{64}$"))
                      yield LocalPrivateCacheStore.CacheKey(auth, acct, res, rep, sha)
                    }
                    store.checkBatch(parsed).flatMap { hitSet =>
                      val hitsJson = parsed.map { k =>
                        Json.obj(
                          "resourceId" -> k.resourceId.asJson,
                          "representation" -> k.representation.asJson,
                          "sha256" -> k.sha256.asJson,
                          "hit" -> hitSet.contains(k.canonical).asJson
                        )
                      }
                      Ok(Json.obj("hits" -> hitsJson.asJson)).map(withCors(origin, _))
                    }
                }

    // ── P1：从 B 磁盘读取已授权且版本匹配的私有对象 ───────────────────────────
    case req @ GET -> Root / "api" / "local-cache" / "object" =>
      val cfg = configProvider()
      admitLoopback(req, cfg) match
        case Left(reason) => forbidden(reason)
        case Right(origin) =>
          if !cfg.privateFileCacheEnabled then forbidden("private-file-cache-disabled", Some(origin))
          else
            verifyGrant(req, origin) match
              case Left(reason) => forbidden(reason, Some(origin))
              case Right(g) =>
                val p = req.params
                val keyOpt = for
                  auth <- p.get("authorityId").filter(_.nonEmpty)
                  acct <- p.get("accountSub").filter(_ == g.accountSub)
                  res <- p.get("resourceId").filter(_.nonEmpty)
                  rep <- p.get("representation").filter(_.nonEmpty)
                  sha <- p.get("sha256").filter(_.matches("^[0-9a-f]{64}$"))
                yield LocalPrivateCacheStore.CacheKey(auth, acct, res, rep, sha)
                keyOpt match
                  case None => BadRequest("invalid cache key params").map(withCors(origin, _))
                  case Some(key) =>
                    store.get(key).flatMap {
                      case None =>
                        IO.pure(
                          withCors(
                            origin,
                            Response[IO](Status.NotFound).putHeaders(Header.Raw(CIString("X-Nf-Cache"), "miss"))
                          )
                        )
                      case Some((meta, stream)) =>
                        val ct = MediaType
                          .parse(meta.mimeType)
                          .toOption
                          .map(`Content-Type`(_))
                          .getOrElse(`Content-Type`(MediaType.application.`octet-stream`))
                        IO.pure(
                          withCors(
                            origin,
                            Response[IO](Status.Ok)
                              .putHeaders(
                                ct,
                                Header.Raw(CIString("Content-Length"), meta.size.toString),
                                Header.Raw(CIString("X-Nf-Cache"), "hit")
                              )
                              .withBodyStream(stream)
                          )
                        )
                    }

    // ── P1：流式写入 B 磁盘（sha256 + size 校验成功后原子发布）─────────────────
    case req @ POST -> Root / "api" / "local-cache" / "object" =>
      val cfg = configProvider()
      admitLoopback(req, cfg) match
        case Left(reason) => forbidden(reason)
        case Right(origin) =>
          if !cfg.privateFileCacheEnabled then forbidden("private-file-cache-disabled", Some(origin))
          else
            verifyGrant(req, origin) match
              case Left(reason) => forbidden(reason, Some(origin))
              case Right(g) =>
                val p = req.params
                val parsed = for
                  auth <- p.get("authorityId").filter(_.nonEmpty)
                  acct <- p.get("accountSub").filter(_ == g.accountSub)
                  res <- p.get("resourceId").filter(_.nonEmpty)
                  rep <- p.get("representation").filter(_.nonEmpty)
                  sha <- p.get("sha256").filter(_.matches("^[0-9a-f]{64}$"))
                  sz <- p.get("size").flatMap(_.toLongOption).filter(_ > 0L)
                yield (LocalPrivateCacheStore.CacheKey(auth, acct, res, rep, sha), sz)
                parsed match
                  case None => BadRequest("invalid cache put params").map(withCors(origin, _))
                  case Some((key, expectedSize)) =>
                    val mime = p.get("mime").filter(_.nonEmpty).getOrElse("application/octet-stream")
                    store.putStream(key, expectedSize, mime, req.body).flatMap {
                      case Right(meta) =>
                        Ok(
                          Json.obj(
                            "stored" -> true.asJson,
                            "size" -> meta.size.asJson,
                            "sha256" -> meta.key.sha256.asJson
                          )
                        ).map(withCors(origin, _))
                      case Left(err) =>
                        Conflict(Json.obj("stored" -> false.asJson, "reason" -> err.asJson)).map(withCors(origin, _))
                    }

    // ── 按账号清除缓存并撤销当前令牌 ──────────────────────────────────────────
    case req @ POST -> Root / "api" / "local-cache" / "purge" =>
      val cfg = configProvider()
      admitLoopback(req, cfg) match
        case Left(reason) => forbidden(reason)
        case Right(origin) =>
          verifyGrant(req, origin) match
            case Left(reason) => forbidden(reason, Some(origin))
            case Right(g) =>
              revokeAccountGrants(g.accountSub)
              for
                nObj <- store.purgeAccount(g.accountSub)
                nMsg <- msgStore.purgeAccount(g.accountSub)
                resp <- Ok(Json.obj("purgedObjects" -> nObj.asJson, "purgedMessages" -> nMsg.asJson))
              yield withCors(origin, resp)

    // ── 脱敏指标读数（仅环回，不含路径/凭据/正文）──────────────────────────────
    case req @ GET -> Root / "api" / "local-cache" / "metrics" =>
      if !LoopbackLeg.isLoopback(req) then Response[IO](Status.Forbidden).pure[IO]
      else
        val st = store.statsSnapshot
        val ms = msgStore.statsSnapshot
        Ok(
          Json.obj(
            "privateFileCache" -> Json.obj(
              "diskHits" -> st.diskHits.asJson,
              "diskHitBytes" -> st.diskHitBytes.asJson,
              "diskMisses" -> st.diskMisses.asJson,
              "puts" -> st.puts.asJson,
              "putBytes" -> st.putBytes.asJson,
              "rejectedCorrupt" -> st.rejectedCorrupt.asJson,
              "evictions" -> st.evictions.asJson,
              "coalescedPuts" -> st.coalescedPuts.asJson,
              "entryCount" -> st.entryCount.asJson,
              "totalBytes" -> st.totalBytes.asJson
            ),
            "messageCache" -> Json.obj(
              "hits" -> ms.hits.asJson,
              "hitBytes" -> ms.hitBytes.asJson,
              "misses" -> ms.misses.asJson,
              "puts" -> ms.puts.asJson,
              "entryCount" -> ms.entryCount.asJson,
              "totalBytes" -> ms.totalBytes.asJson
            )
          )
        )

    // ── P2：消息域页读取 ──────────────────────────────────────────────────────
    case req @ POST -> Root / "api" / "local-cache" / "messages" / "get" =>
      val cfg = configProvider()
      admitLoopback(req, cfg) match
        case Left(reason) => forbidden(reason)
        case Right(origin) =>
          if !cfg.messageCacheEnabled then forbidden("message-cache-disabled", Some(origin))
          else
            verifyGrant(req, origin) match
              case Left(reason) => forbidden(reason, Some(origin))
              case Right(g) =>
                req.as[Json].attempt.flatMap {
                  case Left(_) => BadRequest("malformed json").map(withCors(origin, _))
                  case Right(body) =>
                    val c = body.hcursor
                    val keyOpt = for
                      auth <- c.downField("authorityId").as[String].toOption.filter(_.nonEmpty)
                      acct <- c.downField("accountSub").as[String].toOption.filter(_ == g.accountSub)
                      dom <- c.downField("domain").as[String].toOption.filter(Set("bot", "friend", "dropbox").contains)
                      scp <- c.downField("scopeId").as[String].toOption.filter(_.nonEmpty)
                      pk <- c.downField("pageKey").as[String].toOption.filter(_.nonEmpty)
                    yield LocalMessageCacheStore.MsgKey(auth, acct, dom, scp, pk)
                    keyOpt match
                      case None => BadRequest("invalid message key").map(withCors(origin, _))
                      case Some(k) =>
                        msgStore.getPage(k).flatMap {
                          case None =>
                            Ok(Json.obj("hit" -> false.asJson)).map(withCors(origin, _))
                          case Some(js) =>
                            Ok(Json.obj("hit" -> true.asJson, "entry" -> js)).map(withCors(origin, _))
                        }
                }

    // ── P2：消息域页写入 ──────────────────────────────────────────────────────
    case req @ POST -> Root / "api" / "local-cache" / "messages" / "put" =>
      val cfg = configProvider()
      admitLoopback(req, cfg) match
        case Left(reason) => forbidden(reason)
        case Right(origin) =>
          if !cfg.messageCacheEnabled then forbidden("message-cache-disabled", Some(origin))
          else
            verifyGrant(req, origin) match
              case Left(reason) => forbidden(reason, Some(origin))
              case Right(g) =>
                req.as[Json].attempt.flatMap {
                  case Left(_) => BadRequest("malformed json").map(withCors(origin, _))
                  case Right(body) =>
                    val c = body.hcursor
                    val parsed = for
                      auth <- c.downField("authorityId").as[String].toOption.filter(_.nonEmpty)
                      acct <- c.downField("accountSub").as[String].toOption.filter(_ == g.accountSub)
                      dom <- c.downField("domain").as[String].toOption.filter(Set("bot", "friend", "dropbox").contains)
                      scp <- c.downField("scopeId").as[String].toOption.filter(_.nonEmpty)
                      pk <- c.downField("pageKey").as[String].toOption.filter(_.nonEmpty)
                      vt <- Right(c.downField("versionTag").as[String].toOption.getOrElse("")).toOption
                      wm <- Right(c.downField("watermark").as[Long].toOption.getOrElse(0L)).toOption
                      pl <- c.downField("payload").as[Json].toOption
                    yield (LocalMessageCacheStore.MsgKey(auth, acct, dom, scp, pk), vt, wm, pl)
                    parsed match
                      case None => BadRequest("invalid message put payload").map(withCors(origin, _))
                      case Some((k, vt, wm, pl)) =>
                        msgStore.putPage(k, vt, wm, pl) *>
                          Ok(Json.obj("stored" -> true.asJson)).map(withCors(origin, _))
                }

    // ── P2：消息域作用域清除 ──────────────────────────────────────────────────
    case req @ POST -> Root / "api" / "local-cache" / "messages" / "purge" =>
      val cfg = configProvider()
      admitLoopback(req, cfg) match
        case Left(reason) => forbidden(reason)
        case Right(origin) =>
          if !cfg.messageCacheEnabled then forbidden("message-cache-disabled", Some(origin))
          else
            verifyGrant(req, origin) match
              case Left(reason) => forbidden(reason, Some(origin))
              case Right(g) =>
                req.as[Json].attempt.flatMap {
                  case Left(_) => BadRequest("malformed json").map(withCors(origin, _))
                  case Right(body) =>
                    val c = body.hcursor
                    val parsed = for
                      auth <- c.downField("authorityId").as[String].toOption.filter(_.nonEmpty)
                      acct <- c.downField("accountSub").as[String].toOption.filter(_ == g.accountSub)
                      dom <- c.downField("domain").as[String].toOption.filter(Set("bot", "friend", "dropbox").contains)
                      scp <- c.downField("scopeId").as[String].toOption.filter(_.nonEmpty)
                    yield (auth, acct, dom, scp)
                    parsed match
                      case None => BadRequest("invalid message purge payload").map(withCors(origin, _))
                      case Some((auth, acct, dom, scp)) =>
                        msgStore.purgeScope(auth, acct, dom, scp).flatMap { n =>
                          Ok(Json.obj("purged" -> n.asJson)).map(withCors(origin, _))
                        }
                }
  }

end LocalPrivateCacheRoutes
