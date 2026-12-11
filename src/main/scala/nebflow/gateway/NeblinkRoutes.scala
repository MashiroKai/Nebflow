/* 从 RestApiRoutes 迁出(行为保持重构,2026-09-24)。 */
package nebflow.gateway

import cats.effect.IO
import cats.syntax.all.*
import fs2.Stream
import io.circe.syntax.*
import io.circe.{Json, parser}
import nebflow.neblink.core.*
import nebflow.neblink.identity.*
import nebflow.neblink.logto.*
import nebflow.neblink.misc.{AvatarByteCache, *}
import nebflow.neblink.relay.*
import nebflow.neblink.social.*
import nebflow.shared.{Branding, PathUtil, PeerInfo}
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.io.*
import org.typelevel.ci.CIString

import scala.concurrent.duration.*

/**
 * 设备互联域(neblink,E 步 2026-09-24):原 RestApiRoutes.routes 巨型 match 尾段
 * 的 /neblink 全族(discover/announce/scan/status/avatar/config/logout/end-session/
 * enroll/device-flow/auth/device-info/peer-description/remote-exec/update/transfer/
 * dropbox/remote-update)连同 /avatars/{userId}、/devices/{deviceId}/messages 三块
 * case 逐字迁入,块内相对顺序原样;经 RestApiRoutes.routes 尾部
 * `<+> NeblinkRoutes.routes(ctx) <+> SocialRoutes.routes(ctx)` 挂载 —— 本域先于
 * SocialRoutes 解析,与迁出前一致(本域首段 {neblink,avatars,devices} 与社交域
 * {friends,conversations,attachments,users,groups} 及类内剩余首段字面量互不
 * 重叠,无遮蔽)。域专属助手 doRemoteUpdate / relayUpdateFallback / withNeblink /
 * parseDropboxChunkHeaders / chunkErrorResponse / verifyPeerAccess /
 * enrollWithServer / completeDeviceEnrollment / proxyPost 随迁,依赖实例态
 * (logger / neblinkService / 鉴权判据)的成员按 AuthRoutes 先例追加
 * (using ctx: RestApiCtx) 上下文参数,方法体逐字保留;跨域共用助手 checkAuth /
 * withAuth / isKnownNetworkDevice / neblinkServerUrl /
 * completeDeviceEnrollmentDetailed / friendErr / groupProxyResult / rawBody /
 * encSeg(类内 /models 等面、PresenceRoutes、AuthRoutes、SocialRoutes 仍调用)
 * 留守 RestApiRoutes 类内、经 RestApiCtx 委托引用 —— 全仓单一实现,禁两处各写
 * 一套。
 */
private[gateway] object NeblinkRoutes:

  /**
   * 设备面 HMAC 防重放缓存（v2.1 §A.4；进程内 per-device LRU，重启归零——与
   * ts±90s 窗口分工的诚实边界见 [[nebflow.core.device.NonceCache]]）。
   */
  private val peerNonces = new nebflow.core.device.NonceCache(1024)

  /**
   * D6 bind-confirm pending state (phase 3c plan §8 component ①): the
   * host-side mirror of the last reported confirm code. Process-scoped
   * singleton (same shape as `peerNonces` — one gateway process = one
   * store); IN-MEMORY ONLY by design (plan §8: no persistence mandated — a
   * restart simply ends the pending window, and the server's pending copy is
   * the compare authority anyway).
   */
  private val bindConfirmStore = BindConfirmStore.unsafeCreate()

  def routes(ctx: RestApiCtx): HttpRoutes[IO] =
    import ctx.*

    // 类内先例(RestApiRoutes 的 `private given RestApiCtx = ctx` 解析锚点):
    // AuthRoutes 的 (using ctx: RestApiCtx) 成员(performLocalLogout /
    // beginPkceLogin 等)从这里解析,迁出的 case 体调用文本保持原状。
    given RestApiCtx = ctx

    HttpRoutes.of[IO] {
      // ===== NebLink P2P Discovery (no gateway auth — used by other Stand instances) =====
      // 注（2026-09-20 加固批）：本段的**对端判据**见下方 /neblink/discover 与 /neblink/announce
      // 两条（前者本批补入 verifyPeerAccess，后者原已内联 isTrustedPeer/isKnownNetworkDevice）。

      // Return local device info for NebLink discovery probes
      // 2026-09-20 加固批（chain-apiguard）：本路由原为裸奔（无门亦无内联判据）。它面向
      // **对端设备**而非 UI 客户端（对端无 Bearer 令牌）⇒ 落点是本族既有的对端判据
      // helper（同 /neblink/remote-exec、/neblink/transfer 等），**不**套 withAuth。
      // NebLink 未启用时 verifyPeerAccess 回 404，体与改前的 None 分支逐字相同。
      case req @ GET -> Root / "neblink" / "discover" =>
        verifyPeerAccess(req).flatMap {
          case Left(resp) => IO.pure(resp)
          case Right((ms, req)) =>
            ms.identity.flatMap { id =>
              Ok(
                Json.obj(
                  "deviceId" -> id.deviceId.asJson,
                  "deviceName" -> id.deviceName.asJson,
                  "platform" -> id.platform.asJson,
                  "capabilities" -> id.capabilities.asJson
                )
              )
            }
        }

      // Receive a peer's announcement ("I'm online, here's my info")
      case req @ POST -> Root / "neblink" / "announce" =>
        neblinkService match
          case None => NotFound(Json.obj("error" -> "NebLink not enabled".asJson))
          case Some(ms) =>
            val remoteIp = req.remoteAddr.fold("")(a => a.toString)
            // Parse first so we can read the claimed deviceId for the device-ID
            // trust fallback. Malformed bodies from untrusted callers are still
            // rejected as "not a trusted peer" rather than leaking a 400.
            req.as[Json].flatMap { body =>
              io.circe.parser.decode[nebflow.neblink.core.DeviceDiscoveryInfo](body.noSpaces) match
                case Right(info) =>
                  val port = body.hcursor.downField("port").as[Int].getOrElse(nebflow.shared.Defaults.brandDefaultPort)
                  isKnownNetworkDevice(ms, info.deviceId, remoteIp).flatMap { known =>
                    if ms.isTrustedPeer(remoteIp) || known then
                      ms.handleAnnounce(info, remoteIp, port) *>
                        Ok(ApiJson.ok)
                    else Forbidden(Json.obj("error" -> "Not a trusted peer".asJson))
                  }
                case Left(_) =>
                  if ms.isTrustedPeer(remoteIp) then BadRequest(Json.obj("error" -> "Invalid device info".asJson))
                  else Forbidden(Json.obj("error" -> "Not a trusted peer".asJson))
            }

      // ===== NebLink API (gateway auth required — for frontend) =====

      // NebLink scan — trigger NebLink discovery immediately, return updated peers
      case req @ POST -> Root / "neblink" / "scan" =>
        withNeblink(req) { ms =>
          ms.scanNow.flatMap { peersList =>
            Ok(
              Json.obj(
                "peers" -> peersList
                  .map(p =>
                    Json.obj(
                      "deviceId" -> p.deviceId.asJson,
                      "deviceName" -> p.deviceName.asJson,
                      "platform" -> p.platform.asJson,
                      "capabilities" -> p.capabilities.asJson,
                      "userDescription" -> p.userDescription.asJson
                    )
                  )
                  .asJson,
                "peerCount" -> peersList.length.asJson
              )
            )
          }
        }

      // ===== 设备识别快速通道 · 主动探测识别面（console-fastpath 批 2026-10-23，
      // 作者令腿①：「跟我们检查发送信息的设备应该是同一个原理……是就走快速通道，
      // 不是就走 relay」）=====
      //
      // 浏览端（ws.js/nearpath.js）在会话打开/重连时主动上报 device stamp 的
      // boundDeviceId（deviceIdentity.js 花名册自动判定面——标注全自动批
      // 2026-10-26 起设置页手动绑定退役；与消息设备标记
      // 「消息标记设备」逐字同源）；本端点对照花名册（self + peers，与
      // WebSocketRoutes.deviceProvenanceOf 的登记判定同一词表）给 enrolled 标记。
      //   enrolled = true  ⇒ 回 lanAddresses（本机私网 IPv4 枚举，[[LanAddresses]]）
      //                      + port，浏览端逐个 nf-reach 探测后走 LAN 近路；
      //   enrolled = false ⇒ lanAddresses 恒空（LAN 拓扑面只给登记设备——作者令
      //                      「不是就走 relay」的服务端强制执行，前端漂移也兜住）。
      // 环回候选不走本端点：ws.js 既有近路短路链自带 /api/health 的 deviceId
      // 锚（本地加速批），同机识别天然成立、不受 enrolled 影响。
      // 经 gate（会话/Bearer 判据）：LAN 地址枚举虽是低敏拓扑面，仍只服务已入座
      // 会话；匿名探测一律 401（环回引导腿不开——近路不是引导链的一部分）。
      case req @ GET -> Root / "neblink" / "nearpath" =>
        withNeblink(req) { ms =>
          val bound = req.params.get("bound").map(_.trim).getOrElse("")
          (for
            id <- ms.identity
            peersList <- ms.peers
            matched =
              if bound.nonEmpty && bound == id.deviceId then Some(id.deviceId -> id.deviceName)
              else peersList.find(_.deviceId == bound).map(p => p.deviceId -> p.deviceName)
            enrolled = matched.nonEmpty
            // 近路 miss 诊断面（门户身份透传批·方案 B 小刀②，2026-10-28）：LAN 腿
            // 探测未命中 ⇒ 一行引擎侧日志答「为什么没走 localhost/近路」——bound
            // 空 = 客户端没有花名册读数（隧道腿 roster 读被闸/无凭据，断点 B2 的
            // 特征形态）；bound 非空不匹配 = 花名册真不在册。命中（enrolled）不打
            // 日志（低频重连拍，INFO 面只留 miss）。低频：30s 防摆闸 + 每 onopen 一拍。
            _ <-
              if enrolled then IO.unit
              else if bound.isEmpty then
                logger.info(
                  "nearpath probe miss: enrolled=false bound=<none> (client has no roster readout — roster read unavailable on this leg)"
                )
              else
                logger.info(
                  s"nearpath probe miss: enrolled=false bound=${bound.take(8)}… (no roster match; self=${id.deviceId.take(8)}… peers=${peersList.size})"
                )
          yield Ok(
            Json.obj(
              "enrolled" -> enrolled.asJson,
              "matchedDeviceId" -> matched.map(_._1).getOrElse("").asJson,
              "matchedDeviceName" -> matched.map(_._2).getOrElse("").asJson,
              "selfId" -> id.deviceId.asJson,
              "port" -> ctx.gatewayPort.asJson,
              "lanAddresses" -> (if enrolled then LanAddresses.list() else Nil).asJson
            )
          )).flatten
        }

      // NebLink status — identity, peers, login state
      // 引导腿·状态读取面（2026-10-22 新设备引导修复批·作者令）：登录发起与回调
      // 都匿名可达后，零凭据设备上本读点若仍 403，控制台头部恒挂「状态读取失败
      // （HTTP 403）」（作者实截）、登录成功后 loggedIn 也永远刷不成 true（头像/
      // 账号面收不了口）——状态读取是引导链的第三条腿。环回腿判据同
      // RestApiCtx.bootstrapGate；载荷=设备自身状态（本地进程本就可读 auth.json
      // 文件令牌 ⇒ 全量 API，环回匿名读 status 无新增披露面）。凭据调用逐字不变。
      case req @ GET -> Root / "neblink" / "status" =>
        withNeblinkBootstrap(req) { ms =>
          for
            id <- ms.identity
            peersList <- ms.peers
            // 🔴 缺陷 A（上游 §8.2 第 4 项 / 判据 G4②）：本读点**永不抛** —— 坏凭据
            // （读不开/解码坏）由 `DeviceCredentialStore.loadDiagnosed` 自愈（改名留档 +
            // 当作无凭据），本端点因此稳定回答 200 + `loggedIn=false`，而不是 500
            // （修前 500 被前端 `neblink.js:159` 静默吞掉 ⇒ 假「已登录」中间态，上游 S4）。
            // 失败**不静默**：分类经下方**加法字段** `credentialIssue` 透出（老消费方忽略未知键）。
            credentialRead <- DeviceCredential.loadDiagnosed
            cred = credentialRead.getOrElse(None)
            credentialIssue = credentialRead.left.toOption
            cfg <- ms.neblinkConfig
            // Logged in = device credential exists AND NebLink is enabled.
            loggedIn = cred.isDefined && cfg.enabled
            // P1-2: accurate per-peer connectivity. serverOnline (heartbeat) alone
            // doesn't mean the peer is reachable — cross-network peers need relay.
            directOnline = (deviceId: String) => ms.presenceServiceOpt.exists(_.isConnected(deviceId))
            // C3 (2026-09-11 P2P 直连修复批): WHY the P2P leg is where it is.
            // `directOnline=false` alone was unattributable — a failed presence
            // dial only wrote a logger.debug line that root level=INFO filtered
            // out (方案 §1.1 环③ / U-1), so "unreachable address" and "never
            // dialed" looked identical. These are ADDITIVE fields; no existing
            // field's meaning changes.
            dialStatusOf = (deviceId: String) => ms.presenceServiceOpt.flatMap(_.dialStatus(deviceId))
            relayAvailable = ms.relayTunnelOpt.exists(_.isAlive)
            // F7 (2026-09-10 隧道鉴权自愈批): relayAvailable alone hides WHY the
            // tunnel is down. authRejected distinguishes "our session was
            // rejected (401/403) — self-heal territory" from a server-side 5xx,
            // which is the report §6 cross-project discriminator.
            // 2026-09-14（踢旧批案 B）：再补本地已判定的「已在别处登录」态
            // （`disconnect` 帧 → 停摆）——**加法字段，本地网关↔浏览器侧**，服务端
            // wire 零变化（见 NeblinkRelayTunnel.statusJson 注释）。
            relayStatus = nebflow.neblink.relay.NeblinkRelayTunnel.statusJson(
              relayAvailable,
              ms.relayTunnelOpt.flatMap(_.authStatus),
              ms.relayTunnelOpt.map(_.signedOutElsewhereAt).getOrElse(0L)
            )
            // C3 (ghost-peer fix): `online` is a real freshness judgement — the
            // peer must have appeared in a server heartbeat/discovery response
            // within the online window (NeblinkService.onlineFreshnessMs), not
            // merely exist in the local list.
            nowMs = System.currentTimeMillis()
            peerOnline = (p: nebflow.shared.PeerInfo) => NeblinkService.isPeerOnline(p, nowMs, cfg.syncIntervalSec)
            // Account identity hints (switch-account, 2026-09-10): decoded
            // READ-ONLY from the ALREADY-persisted id_token (no extra I/O —
            // `cred` is loaded right below anyway). Same trust rationale as
            // the C2 picture claim: TLS-sourced token, claim read only, the
            // token never leaves the store. The web client's account memory
            // persists ONLY these two display strings — never any credential.
            acctClaims = cred.flatMap(_.logto.flatMap(_.idToken)) match
              case Some(tok) => LogtoAuthCode.decodeIdTokenClaims(tok, Seq("email", "name", "sub", "picture"))
              case None => Map.empty[String, String]
            resolvedAvatarUrl = id.avatarUrl.filter(_.nonEmpty).orElse(acctClaims.get("picture").filter(_.nonEmpty))
            _ <-
              if loggedIn && id.avatarUrl.forall(_.isEmpty) then
                resolvedAvatarUrl.fold(IO.unit)(pic => ms.updateDeviceInfo(avatarUrl = Some(pic)).handleError(_ => ()))
              else IO.unit
            // Google 绑定真值（2026-11-21 作者令「要显示谷歌真值」）：服务端持 M2M 凭据
            // 读 Logto identities（见 LogtoIdentityReader）。`sub` 只在进程内用，不外露；
            // 任何失败 ⇒ None ⇒ 线上 null ⇒ 前端回退「未知」。
            googleBinding <- acctClaims.get("sub") match
              case Some(sub) => LogtoIdentityReader.boundedReading(IO.defer(LogtoIdentityReader.googleReading(sub)))
              case None => IO.pure(None)
            // 批 C（§3.7）：好友消息面的**对账计数暴露**。批 A 只产不曝（`FriendService`
            // 的 `recordPull`/`recordPullLine` 是唯一计数点，注释已声明暴露归批 C），
            // 本行即那条指令的落点——**读的就是批 A 那份累加值**，不另建计数器
            // （两份计数 = 两个读数会各说各话 = 判据④不可机械判）。
            // 未装配 friendService（未配置 NebLink Server）⇒ 显式 `null`，不是空对象：
            // 「没有这个面」与「有这个面且计数全 0」必须可区分（同既有 `relay` 字段口径）。
            friendPull <- sharedResources.friendService match
              case Some(fs) => fs.pullCountersJson
              case None => IO.pure(Json.Null)
            // 件一（2026-11-02）：我给自己写的介绍（`selfBio`，本地真源，落
            // `profile-descriptions.json`）。**加性键**，与 `device.userDescription`
            // 刻意分家（后者 = 设备描述，Agent 选设备用；勘察报告 §6.2 定案 (b)）。
            // 未装配 friendService ⇒ 空串（不是 null：该字段的「没有」就是空介绍）。
            selfBio <- sharedResources.friendService match
              case Some(fs) => fs.descriptions.map(_.selfBio)
              case None => IO.pure("")
            // 登录架构批（C3 隔离闸读数，2026-12-02；缺陷 1 校正 2026-12-11）：本
            // 实例是**否处于「不得跳产线官网」的隔离态**。判据 = **数据根隔离**
            // （[[nebflow.neblink.identity.EnrollGuard.isolatedDataRoot]]），不是入网闸：
            // 「可否往生产网注册设备」（`enrollRefusal` / `prodFallbackRefusal`，含
            // `NEBFLOW_ALLOW_PROD_ENROLL=1` 放行）与「要不要把浏览器弹到产线官网」是
            // 两件事——错接之后，凡置了放行开关的机器（操作员/取证机常驻），`--home`
            // 实例都报 false ⇒ 前端按契约弹官网、取证被带走。控制台前端只在该读数为
            // **显式 false** 时才执行「未登录 → 跳官网个人主页」（旧网关/测试桩无此键
            // ⇒ 不跳：版本偏斜安全，隔离开发实例不误跳）；显式点「官网个人主页」不受
            // 本读数限制（`officialSite.js` 的 explicit 腿）。
            enrollIsolated = EnrollGuard.isolatedDataRoot
            r <- Ok(
              Json.obj(
                "loggedIn" -> loggedIn.asJson,
                "enrollIsolated" -> enrollIsolated.asJson,
                "relay" -> relayStatus,
                "restNetwork" -> {
                  val fact = nebflow.net.HttpFaces.neblinkRestLegFact
                  val successes = nebflow.net.HttpFaces.neblinkRestSuccessCounts
                  val failures = nebflow.net.HttpFaces.neblinkRestFailureCounts
                  Json.obj(
                    "leg" -> fact.currentLeg.asJson,
                    "viaProxy" -> fact.viaProxy.asJson,
                    "directSuccess" -> successes._1.asJson,
                    "proxySuccess" -> successes._2.asJson,
                    "directFailure" -> failures._1.asJson,
                    "proxyFailure" -> failures._2.asJson,
                    "lastSwitch" -> fact.lastSwitch.asJson
                  )
                },
                "friendPull" -> friendPull,
                // 缺陷 A（加法字段，老消费方忽略未知键）：本机凭据面的可判读读数。
                // `null` = 读干净（有/无凭据都是正常态）；非 null = 出过事，带
                // `code`/`reason`/`action` 三段（**零路径、零异常类名**，判据 G2/G3）。
                "credentialIssue" -> credentialIssue.fold(Json.Null)(_.toJson),
                // 件一（2026-11-02）：自我介绍（本地真源；空串 = 未设置）。
                // 🔴 与 `device.userDescription`（设备描述）**两个字段两个语义**，禁混用。
                "selfBio" -> selfBio.asJson,
                "device" -> Json.obj(
                  "id" -> id.deviceId.asJson,
                  "name" -> id.deviceName.asJson,
                  "platform" -> id.platform.asJson,
                  "capabilities" -> id.capabilities.asJson,
                  "userDescription" -> id.userDescription.asJson,
                  "avatarUrl" -> resolvedAvatarUrl.asJson,
                  "githubLogin" -> id.githubLogin.asJson,
                  "email" -> acctClaims.getOrElse("email", "").asJson,
                  "displayName" -> acctClaims.getOrElse("name", "").asJson,
                  "google" -> googleBinding.map(LogtoIdentityReader.toStatusJson).getOrElse(Json.Null)
                ),
                "peers" -> peersList
                  .map(p =>
                    Json.obj(
                      "deviceId" -> p.deviceId.asJson,
                      "deviceName" -> p.deviceName.asJson,
                      "platform" -> p.platform.asJson,
                      "address" -> p.address.asJson,
                      "capabilities" -> p.capabilities.asJson,
                      "userDescription" -> p.userDescription.asJson,
                      "lastSeen" -> p.lastSeen.asJson,
                      "online" -> peerOnline(p).asJson, // freshness: seen by server within the online window
                      "directOnline" -> directOnline(p.deviceId).asJson, // P2P WS reachable
                      "lastDialError" -> dialStatusOf(p.deviceId)
                        .flatMap(_.error)
                        .asJson, // C3: why not (None = last dial succeeded)
                      "lastDialAt" -> dialStatusOf(p.deviceId)
                        .map(_.atMs)
                        .asJson, // C3: when that dial happened (null = never dialed)
                      "dialEndpoint" -> dialStatusOf(p.deviceId)
                        .map(_.endpoint)
                        .asJson, // C1: candidate actually dialed / won
                      "relayAvailable" -> relayAvailable.asJson // our relay tunnel is up
                    )
                  )
                  .asJson
              )
            )
          yield r
        }

      // Own-account avatar proxy (2026-09-07 设置页头像加载态修复): the avatar
      // origin (neblink-server static host) sends no CORS headers, so the web
      // local-first cache (avatarCache.js) could never fetch it cross-origin and
      // never populated — every settings open fell back to a slow remote <img>.
      // Same-origin proxy fixes the cache build; fetches ONLY the current
      // identity avatarUrl (client supplies no URL — no open-proxy surface).
      //
      // 2026-11-04 两小件批 · 件二（旧域 301 批的收口）：**网关侧字节缓存**。
      // 对端路由 `/api/neblink/avatars/:userId` 在 a6b3ad30 批已接
      // `AvatarByteCache`（TTL 10 min / 64 条 / 16MB / 单条 2MB + 最旧淘汰 +
      // 失败不入缓存 + `X-Avatar-Cache: hit|miss` 自证头），本路由（**自己**的头像）
      // 当时明写「走的还是无缓存路径」，于是设置页/列表每次打开都要回源一次远端
      // 头像；上游一旦慢/跳转，本路由就恒 502 且缓存永远建不起来。现在与对端路由
      // 共用同一个 `AvatarByteCache.shared` 实例与同一套语义（按源 URL 键 ⇒ 换头像
      // 即 URL 变 ⇒ 自然 miss，无失效逻辑；失败不写条目 ⇒ 不记忆失败态）。
      // 保留本路由既有的 `private, max-age=300`（#538 家族保守值：5 分钟内浏览器
      // 零往返，叠上网关 10 分钟缓存 ⇒ 真正回源最多每 10 分钟一次）。
      case req @ GET -> Root / "neblink" / "avatar" =>
        withNeblink(req) { ms =>
          for
            id <- ms.identity
            resolvedAvatarUrl <- id.avatarUrl.filter(_.nonEmpty) match
              case some @ Some(_) => IO.pure(some)
              case None =>
                DeviceCredential.loadDiagnosed.map { res =>
                  res
                    .getOrElse(None)
                    .flatMap(_.logto)
                    .flatMap(_.idToken)
                    .flatMap(LogtoAuthCode.decodeIdTokenPicture)
                    .filter(_.nonEmpty)
                }
            resp <- resolvedAvatarUrl match
              case None => NotFound(Json.obj("error" -> "no avatar".asJson))
              case Some(url) =>
                val avatarCache = AvatarByteCache.shared
                def renderAvatar(entry: AvatarByteCache.Entry, cacheState: String): IO[Response[IO]] =
                  val inm = req.headers.get(CIString("If-None-Match")).map(_.head.value.trim).getOrElse("")
                  if inm.nonEmpty && inm.contains(entry.sha256) then
                    IO.pure(
                      Response[IO](Status.NotModified)
                        .withHeaders(
                          Headers(
                            Header.Raw(CIString("ETag"), entry.etag),
                            Header.Raw(CIString("X-Avatar-Cache"), cacheState),
                            Header.Raw(CIString("Cache-Control"), "private, no-cache"),
                            Header.Raw(CIString("Vary"), "Authorization, Cookie")
                          )
                        )
                    )
                  else
                    // Explicit byte-stream entity: bare Ok(Array[Byte]) resolves to
                    // the circe generic encoder in this scope (circe encodes byte
                    // arrays as JSON number arrays — the bytes would be mangled).
                    val ct = org.http4s.headers.`Content-Type`
                      .parse(entry.contentType)
                      .getOrElse(org.http4s.headers.`Content-Type`(MediaType.application.`octet-stream`))
                    IO.pure(
                      Response[IO](Status.Ok)
                        .withEntity(fs2.Stream.emits(entry.bytes).covary[IO])
                        .withHeaders(
                          Headers(
                            ct,
                            Header.Raw(CIString("ETag"), entry.etag),
                            Header.Raw(CIString("X-Avatar-Sha256"), entry.sha256),
                            // 自证头（客户端不消费；排障/验收可读）：hit = 零上游往返。
                            Header.Raw(CIString("X-Avatar-Cache"), cacheState),
                            // 跨设备切换隔离：禁止强缓存跨设备复用旧图，改用 no-cache + ETag 再验证 + Vary。
                            Header.Raw(CIString("Cache-Control"), "private, no-cache"),
                            Header.Raw(CIString("Vary"), "Authorization, Cookie")
                          )
                        )
                    )
                  end if
                end renderAvatar
                avatarCache.get(url).flatMap {
                  case Some(hit) => renderAvatar(hit, "hit")
                  case None =>
                    avatarCache
                      .getOrFetch(url)(AvatarProxy.fetch(AvatarProxy.jdkFetch)(url))
                      .flatMap {
                        case Right(entry) => renderAvatar(entry, "miss")
                        case Left(err) => BadGateway(Json.obj("error" -> err.asJson))
                      }
                }
          yield resp
        }

      // 对端头像同源只读路由（sessperf Phase B 前置项 · 作者 2026-09-20 18:55 令 B）。
      //
      // 为什么需要：网页本地层要给**对端**头像建「内容指纹双层缓存」（方案卡 §4③），
      // 而跨源头像源站**不发 CORS 头** ⇒ 浏览器直 fetch 恒失败（`AvatarProxy.scala`
      // 头注 2026-09-07 取证）；`GET /api/neblink/avatar` 只服务当前身份**自己**。
      // 本路由是「按 userId 取对端头像字节」的唯一取数面。
      //
      // 🔴 **出生即包鉴权闸**（作者令：新路由禁裸奔过夜；apiguard 批 38 路由同族口径）：
      //    判据与全部 `/friends*` / `/conversations*` 代理腿**逐字同款**——
      //    ① `withAuth`（网关 Bearer 令牌）在先：无令牌 ⇒ **403**，零上游往返；
      //    ② `friendService` 缺席 ⇒ **404 `NebLink not enabled`**（fail-closed）；
      //    ③ 上游 `Not logged in` ⇒ **401 `code=neblink_not_logged_in`**（`friendErr` 单点，
      //       与网关自身 403 的**有意分化**见 `friendErr` 注释）。
      //
      // 🔴 **不是开放代理 / SSRF 面为零**：客户端**只能给 `userId`**；具体 URL 由网关从
      //    **本账号好友档案**（`FriendSummary.avatar`）解出 —— 请求方无法让网关去取任意
      //    地址。够不着的好友（非好友 / 未知 id / 该好友无头像）⇒ **404 `no avatar`**。
      //
      // 响应面（方案卡 §3 前置项逐条）：字节 + `Content-Type` 原样透传，
      //   带 `X-Avatar-Sha256` + `ETag`（强 ETag = 内容 sha）+ `Cache-Control: private`；
      //    `If-None-Match` 命中 ⇒ **304**（零重传 —— 客户端「hash 未变 ⇒ 复用旧 blob」的
      //    判据面）。上游取不到字节 ⇒ 502（客户端按失败退避，不污染既有缓存）。
      //
      // 2026-11-04 旧域 301 批（本 case 的第二道修复，缺它则字节缓存永远建不起来）：
      //   ① **跟随跳转**：上游 3xx 不再当失败 —— 好友头像 URL 仍指旧域
      //      `mashiro.staging.nebflow.space`，域名迁移后该域 301 到
      //      `staging.mystand.space`（2026-11-04 20:50 CST 实测），旧体把 301 折成
      //      502 `upstream HTTP 301` ⇒ 浏览器直连自己会跟（画面看不出坏），
      //      服务端这条腿永远取不到字节。跳转策略（跳数上限 + 同源/产品域族白名单
      //      + 拒 https→http 降级）在 `AvatarProxy.jdkFetch`，**不**放宽本路由的
      //      「客户端只给 userId」的 SSRF 边界。
      //   ② **网关侧字节缓存**（`AvatarByteCache.shared`，按源 URL 键，TTL 10 min，
      //      条目数/总字节有界）：旧体在 `If-None-Match` 判定**之前**就回源，于是
      //      「第二次请求」与第一次等价、每次都回源。现在命中即零上游往返（304 也
      //      用条目里存的 sha 判），失败不入缓存。`X-Avatar-Cache: hit|miss`
      //      是这条通路自证用的响应头（客户端不消费，排障/验收可读）。
      case req @ GET -> Root / "avatars" / userId =>
        withAuth(req) {
          sharedResources.friendService match
            case None => NotFound(Json.obj("error" -> "NebLink not enabled".asJson))
            case Some(fs) =>
              val wanted = userId.trim
              if wanted.isEmpty then BadRequest(Json.obj("error" -> "userId required".asJson))
              else
                fs.listFriends.flatMap {
                  case Left(err) => friendErr(err)
                  case Right(resp) =>
                    val fromLists =
                      (resp.friends.iterator ++ resp.incoming.iterator.map(_.from) ++ resp.outgoing.iterator.map(_.to))
                        .find(_.userId == wanted)
                        .flatMap(_.avatar)
                        .filter(_.nonEmpty)
                    fromLists.orElse(fs.cachedSearchAvatar(wanted)) match
                      case None => NotFound(Json.obj("error" -> "no avatar".asJson))
                      case Some(url) =>
                        // 2026-11-04 旧域 301 批：**字节缓存优先** + `X-Avatar-Cache`
                        // 自证头。旧体每次请求都无条件回源（`AvatarProxy.fetch` 在
                        // `If-None-Match` 判定之前），上游一 301（旧域迁移后跳走）就
                        // 恒 502 且缓存永远建不起来。现在：命中 ⇒ 零上游往返（连 304
                        // 都靠条目里存的 sha，不回源算）；未命中 ⇒ 取一次并落
                        // `AvatarByteCache.shared`（TTL 10 min，按源 URL 键）。
                        def renderAvatar(entry: AvatarByteCache.Entry, cacheState: String): IO[Response[IO]] =
                          val inm = req.headers.get(CIString("If-None-Match")).map(_.head.value.trim).getOrElse("")
                          if inm.nonEmpty && inm.contains(entry.sha256) then
                            IO.pure(
                              Response[IO](Status.NotModified)
                                .withHeaders(
                                  Headers(
                                    Header.Raw(CIString("ETag"), entry.etag),
                                    Header.Raw(CIString("X-Avatar-Cache"), cacheState)
                                  )
                                )
                            )
                          else
                            // 显式字节流实体（同 /neblink/avatar 与附件下载先例：裸
                            // `Ok(Array[Byte])` 会命中 circe 的 byte 数组编码器，把字节
                            // 变成 JSON 数字数组 ⇒ 图片损坏）。
                            val ct = org.http4s.headers.`Content-Type`
                              .parse(entry.contentType)
                              .getOrElse(org.http4s.headers.`Content-Type`(MediaType.application.`octet-stream`))
                            IO.pure(
                              Response[IO](Status.Ok)
                                .withEntity(fs2.Stream.emits(entry.bytes).covary[IO])
                                .withHeaders(
                                  Headers(
                                    ct,
                                    Header.Raw(CIString("ETag"), entry.etag),
                                    Header.Raw(CIString("X-Avatar-Sha256"), entry.sha256),
                                    Header.Raw(CIString("X-Avatar-Cache"), cacheState),
                                    Header.Raw(CIString("Cache-Control"), "private, no-cache"),
                                    Header.Raw(CIString("Vary"), "Authorization, Cookie")
                                  )
                                )
                            )
                          end if
                        end renderAvatar

                        val avatarCache = AvatarByteCache.shared
                        avatarCache.get(url).flatMap {
                          case Some(hit) => renderAvatar(hit, "hit")
                          case None =>
                            avatarCache
                              .getOrFetch(url)(AvatarProxy.fetch(AvatarProxy.jdkFetch)(url))
                              .flatMap {
                                case Right(entry) => renderAvatar(entry, "miss")
                                case Left(err) => BadGateway(Json.obj("error" -> err.asJson))
                              }
                        }
                }
              end if
        }

      // Update neblink config (e.g. syncIntervalSec)
      case req @ PATCH -> Root / "neblink" / "config" =>
        withNeblink(req) { ms =>
          req.as[Json].flatMap { body =>
            val syncInterval = body.hcursor.downField("syncIntervalSec").as[Option[Int]].toOption.flatten
            ms.updateConfig { cfg =>
              cfg.copy(
                syncIntervalSec = syncInterval.getOrElse(cfg.syncIntervalSec)
              )
            } *> Ok(ApiJson.ok)
          }
        }

      // Logout — notify the server, stop tunnels, clear device credential,
      // disable NebLink (keep server address), stop the client, clear user info
      // and peers. Reverses the device-flow login.
      //
      // NOTE (RP-logout fix, 2026-09-06): this endpoint is LOCAL-only teardown
      // — it never touches the provider's browser SSO session, so a login
      // right after it silently redirects back into the original account.
      // The full logout (local teardown + Logto end-session handoff) is
      // POST /neblink/auth/end-session below (POST + token since the 2026-09-20
      // closeout batch; the old GET arm is a gated 405); the web logout button
      // drives that one. This endpoint stays for API compatibility and scripted use.
      case req @ POST -> Root / "neblink" / "logout" =>
        withNeblink(req) { ms =>
          AuthRoutes.performLocalLogout(ms) *> Ok(ApiJson.ok)
        }

      // 设备域退出（profile-multidevice 批）：个人资料页设备清单里「逐设备独立退出」
      // 的**唯一**后端面。前端 profileDevices.js 对**除本机外**的每一行按该行自己的
      // `deviceId` 调本端点（本机行走上面那条既有登出链 —— 它额外承担 provider RP
      // 登出，见 openEndSessionHandoff 的注记）。
      //
      // 判据（授权 + 隔离，本批红线）：
      //   · 授权 = `withNeblink`（与 /neblink/logout 同一凭据门）—— 控制台未带令牌
      //     不可达，侧效应面不漏给匿名。
      //   · 隔离 = 路径段 `deviceId` **必查花名册**：只认①本机 id（`ms.identity`），
      //     ②`ms.peers` 里真实存在的对端。其余一律 404 ⇒ 本端点**不是**任意 id 透传
      //     口（没有「猜一个 id 就去戳别的东西」的面）。
      //   · 设备域 = 本机腿只调 `performLocalLogout`（与 /neblink/logout **同一实现**，
      //     禁第二份拆除逻辑）：它清的是**本机那一份**设备凭据 + 本机 relay/presence，
      //     对端凭据各自存在于对端设备的凭据文件里，本进程无从触及 —— 这就是「退出
      //     一台不动另一台」的机制依据，不是靠前端不写代码。
      //
      // 对端腿的显式拒绝（非目标，见 openspec/changes/profile-multidevice/proposal.md
      // 的 non-goals）：跨设备远端凭据拆除需要收端配合的命令通道（「远端更新」那条
      // 通道已按作者令退役），本批不重建。故对已配对设备返回 **409 +
      // `code:"remote-sign-out-unsupported"`** —— 诚实读数，禁 200 假装已退出
      // （本仓禁止的「静默不达」缺陷族）。
      case req @ POST -> Root / "neblink" / "devices" / deviceId / "sign-out" =>
        withNeblink(req) { ms =>
          for
            id <- ms.identity
            peersList <- ms.peers
            selfId = id.deviceId
            isPeer = peersList.exists(_.deviceId == deviceId)
            resp <-
              if deviceId == selfId then
                AuthRoutes.performLocalLogout(ms) *> Ok(
                  Json.obj(
                    "ok" -> true.asJson,
                    "deviceId" -> selfId.asJson,
                    "scope" -> "local".asJson
                  )
                )
              else if isPeer then
                // 405 之外的第二诚实读数（见上注）：DSL 构件 `Conflict(…)` 本身已是
                // `IO[Response[IO]]`（http4s dsl + CirceEntityCodec），**再包一层
                // `IO.pure` 就是 IO[IO[Response]]** —— 与上面本机腿的
                // `IO[Response[IO]]` 取 lub 后落到 `Response[IO] | IO[Response[IO]]`，
                // 编译器在 `yield resp` 报 E007 type mismatch（2026-11-18 独立评审判
                // ③实锤：本 case 自 6b7b7328c 起从未通过编译）。此处直出 DSL 读数。
                Conflict(
                  Json.obj(
                    "ok" -> false.asJson,
                    "deviceId" -> deviceId.asJson,
                    "scope" -> "remote".asJson,
                    "code" -> "remote-sign-out-unsupported".asJson,
                    "error" -> "remote device sign-out is not supported".asJson
                  )
                )
              else
                NotFound(
                  Json.obj(
                    "ok" -> false.asJson,
                    "deviceId" -> deviceId.asJson,
                    "code" -> "unknown-device".asJson,
                    "error" -> "unknown device".asJson
                  )
                )
          yield resp
        }

      // RP-initiated logout (OIDC Session Management, RP-logout fix
      // 2026-09-06; POST + gate since the 2026-09-20 closeout batch) — local
      // teardown FIRST (same steps as POST /neblink/logout above, credential read
      // before it is cleared), then the provider's end_session_endpoint URL is
      // returned as DATA (`{"endSessionUrl": …}`) instead of a 302: the caller is
      // now a `fetch` (a cross-origin 302 cannot be followed by fetch — it is
      // CORS-blocked and the body is opaque, so the target URL would be
      // unreachable), and it navigates a popup it reserved in the same gesture
      // tick (top-level navigation = no CORS). The URL carries the persisted
      // id_token as `id_token_hint` (valid hint = no confirmation page) and the
      // local `/auth/logged-out` landing page as `post_logout_redirect_uri`
      // (ignored by the provider until the uri is allow-listed on the Logto app —
      // probed 2026-09-06, always safe). The browser-side Logto session cookie
      // dies at that navigation, so the NEXT login shows the account page instead
      // of silently re-entering the old account.
      //
      // 🔴 门控（2026-09-20 收尾批 = 作者裁定 + 分发器定形）：旧注记
      // 「No gateway checkAuth BY DESIGN」（理由 = 浏览器导航跳拿不到
      // Authorization）**已作废** —— 同一形态也是「GET 带副作用」的反模式（凭据删除
      // 可由一次导航 / 链接预取 / 扫描器触发）。现在 **POST + 令牌** 才可达：客户端
      // `web/js/neblink.js` `openEndSessionHandoff` 在手势内先预约空白窗、再 fetch
      // （带 Authorization）、拿到 URL 后导航该窗。旧 GET 面留下**门内 405**（下一条 arm）。
      case req @ POST -> Root / "neblink" / "auth" / "end-session" =>
        withAuth(req) {
          // Body（两字段皆可选；缺失 / 空 / 非 JSON body = 纯登出，容错与
          // POST /neblink/auth/start 同款）：
          //   {"scenario":"switch","uiLocales":"zh"|"en"}
          //
          // Scenario marker (one-window switch, 2026-09-16): `scenario=switch` is
          // sent ONLY by the switch-account entry; it arms the single-use handoff
          // so the landing page this hop ends on continues into the login in the
          // SAME window. A plain logout explicitly DISARMS, so a leftover marker
          // can never drag the plain-logout landing page into an auto-login.
          // `uiLocales` is whitelisted exactly like /neblink/auth/start (the
          // landing hop is a bare navigation — it cannot read the app's locale).
          // 两者都从 query 迁到 POST body（本批：GET 面退场）。arm/disarm 调用点语义不变。
          req.attemptAs[Json].value.map(_.toOption).flatMap { bodyJson =>
            val switchScenario = bodyJson
              .flatMap(_.hcursor.downField("scenario").as[String].toOption)
              .contains("switch")
            val uiLocales = bodyJson
              .flatMap(_.hcursor.downField("uiLocales").as[String].toOption)
              .filter(v => v == "zh" || v == "en")
              .getOrElse("")
            val armOrDisarm =
              if switchScenario then AuthRoutes.switchHandoff.arm(uiLocales) else AuthRoutes.switchHandoff.disarm
            neblinkService match
              case None =>
                armOrDisarm *> NotFound(Json.obj("error" -> "NebLink service not initialized".asJson))
              case Some(ms) =>
                val run =
                  for
                    _ <- armOrDisarm
                    logto <- ms.neblinkConfig.map(_.effectiveLogto)
                    // Read the hint BEFORE performLocalLogout deletes the file.
                    //
                    // 🔴 缺陷 A（上游 §8.2 第 4 项 / 判据 G5）：读失败**不得**跳过本地拆除。
                    // 修前这一读异常裸冒泡 ⇒ 整条路由 500、拆除一步没跑（凭据没删、config
                    // 没关、client 没置空），用户因此**无法通过「退出账号」自救**（上游 S3）。
                    // 现在：读失败 ⇒ 只跳过 `id_token_hint`（登录态可能不完整），拆除照跑；
                    // 分类读数由存储层的 WARN 留档（带分类码），无需在这里再判一次。
                    credentialRead <- DeviceCredential.loadDiagnosed
                    idToken = credentialRead.toOption.flatten.flatMap(_.logto).flatMap(_.idToken)
                    resp <- logto.flatMap(lc => lc.pkceClientId.map(_ => lc)) match
                      case Some(lc) =>
                        // Logout landing fork: the switch-account handoff must
                        // stay on the local face (its single-use marker is
                        // consumed by the local landing page, which continues
                        // into the re-login in the same window), while a plain
                        // logout lands on the website's /logged-out page
                        // (derived from the login URL's origin).
                        val logoutLanding =
                          if switchScenario then Some(s"http://127.0.0.1:$gatewayPort/auth/logged-out")
                          else
                            val origin = java.net.URI.create(Branding.loginUrl).resolve("/").toString.stripSuffix("/")
                            Some(s"$origin/logged-out")
                        val target = LogtoAuthCode.endSessionUrl(
                          lc.endpoint,
                          idToken,
                          logoutLanding
                        )
                        for
                          _ <- AuthRoutes.performLocalLogout(ms)
                          _ <- logger.info(
                            "RP-initiated logout: local teardown done, returning the provider end_session URL"
                          )
                          // 出口 = 200 + JSON（不再是 302）：见上方注释（fetch 无法消费跨域 302）。
                          r <- Ok(Json.obj("endSessionUrl" -> target.asJson))
                        yield r
                      // Same surface as auth/start: unconfigured provider (or AC app
                      // id missing) — the caller falls back to the local-only logout,
                      // and no landing hop will ever come back to consume the marker.
                      case _ =>
                        AuthRoutes.switchHandoff.disarm *> NotFound(Json.obj("error" -> "logto-not-configured".asJson))
                  yield resp
                // 意外失败（拆除腿异常等）⇒ **可判读的失败页**：三段式文案，绝不再把裸异常
                // 变成无解释的 500（`getMessage` 直出 = 上游 §4 第 3 处丢失点）。
                run.handleErrorWith { e =>
                  val diagnostic = nebflow.neblink.identity.CredentialDiagnostics.classifyFailure(
                    e,
                    nebflow.neblink.identity.CredentialFailure.Unclassified
                  )
                  logger.warn(diagnostic.logLine("end-session failed"), "code" -> diagnostic.code) *>
                    AuthRoutes.htmlResponse(
                      AuthRoutes.callbackPage(ok = false, diagnostic.message),
                      Status.InternalServerError
                    )
                }
            end match
          }
        }

      // 旧 GET 面（本批退场，分发器 2026-09-20 定形 ⒜(ii)：**门内 405**）—— 旧调用方
      // （书签 / 脚本 / 旧页缓存）拿到自解释的「方法不对」而不是模糊 404；且因为它**在门内**
      // （先过 checkAuth），加门后的未门控集仍 = 恰 4 条（4 条设计面豁免），不新增普查条目。
      // 🔴 副作用不可达：本 arm 只回状态码，不 arm/disarm 标记、不碰凭据。
      case req @ GET -> Root / "neblink" / "auth" / "end-session" =>
        withAuth(req) {
          // 显式构造（DSL 的 `MethodNotAllowed` 只接受 `Allow` 头、不带体）：体自解释
          // （`error` + 迁移目标），调用方拿到 405 而非模糊 404。
          IO.pure(
            Response[IO](status = Status.MethodNotAllowed).withEntity(
              Json.obj(
                "error" -> "method-not-allowed".asJson,
                "allow" -> "POST".asJson
              )
            )
          )
        }

      // Enroll device via pairing code — calls the NebLink Server's
      // /api/device/enroll, receives a long-lived device credential, and
      // completes enrollment through NeblinkEnrollment.persist（门户 MVP E6,
      // 2026-10-10）: config.json 单一权威写面 + discovery 客户端热换 + 隧道复活
      // + 即时重发现 ⇒ **免重启上线**（旧实现手写 save 块，必须重启才生效）。
      case req @ POST -> Root / "neblink" / "enroll" =>
        gate(req):
          req.as[Json].flatMap { body =>
            val serverOpt = body.hcursor
              .downField("server")
              .as[Option[String]]
              .toOption
              .flatten
              .map(_.stripSuffix("/"))
            // 空/空白 pairCode = 未给（6 位码永不为空）
            val pairCodeOpt =
              body.hcursor.downField("pairCode").as[Option[String]].toOption.flatten.map(_.trim).filter(_.nonEmpty)
            pairCodeOpt match
              case None => BadRequest(Json.obj("error" -> "Missing pairCode".asJson))
              case Some(pairCode) =>
                neblinkService match
                  case None => BadRequest(Json.obj("error" -> "NebLink service not initialized".asJson))
                  case Some(ms) =>
                    // E6 ①: server 解析降序 = 请求显式 > live config > 生产缺省。
                    // 缺省腿守 案 b① 单点闸（`neblinkServerUrl` →
                    // `EnrollGuard.prodDefaultTarget`）：隔离 root 拿到 None ⇒ 下方
                    // 可见 400，绝不静默继承生产缺省。
                    neblinkServerUrl(serverOpt).flatMap {
                      case None =>
                        BadRequest(Json.obj("error" -> EnrollGuard.prodFallbackRefusalReason.asJson))
                      case Some(server) =>
                        for
                          identity <- ms.identity
                          enrollBody = Json
                            .obj(
                              "pairCode" -> pairCode.asJson,
                              "deviceId" -> identity.deviceId.asJson,
                              "deviceName" -> identity.deviceName.asJson,
                              "platform" -> identity.platform.asJson
                            )
                            .noSpaces
                          result <- enrollWithServer(server, enrollBody, explicitUserAction = true)
                          resp <- result match
                            case Right(credJson) =>
                              // E6 ②: 成功腿走 persist（reloginHook=None：配对码腿不带
                              // Logto 令牌面）。explicitUserAction=true = 配对码提交是
                              // 用户显式动作 ⇒ 过 EnrollGuard 隔离闸（案 C，stable 安装
                              // 可入网）+ 解除被踢停摆。
                              val networkId = credJson.hcursor.downField("networkId").as[String].toOption.getOrElse("")
                              NeblinkEnrollment
                                .persist(
                                  ms,
                                  server,
                                  credJson,
                                  None,
                                  neblinkDiscovery,
                                  gatewayPort,
                                  None,
                                  explicitUserAction = true
                                )
                                .flatMap {
                                  case Right(_) =>
                                    // 未走 ApiJson 信封助手:{ok:true,message,networkId} 三键,非 {ok,message} 同形,保持手写(2026-09-25)
                                    Ok(
                                      Json.obj(
                                        "ok" -> true.asJson,
                                        "message" -> "Enrolled. Connected.".asJson,
                                        "networkId" -> networkId.asJson
                                      )
                                    )
                                  case Left(err) =>
                                    // persist 的 Left 通道 = 分类文案（护栏拒绝 / 凭据落盘失败 /
                                    // server 未发凭据），逐字透出
                                    BadRequest(Json.obj("error" -> err.asJson))
                                }
                            case Left(err) =>
                              BadRequest(Json.obj("error" -> s"Enrollment failed: $err".asJson))
                        yield resp
                    }
                end match
            end match
          }

      // D6 binding-transfer confirmation mint (phase 3c plan §8 component ①,
      // R-8 recommended flow): `nebflow bind confirm` (the OLD host's local
      // operator) asks this face to mint a 6-digit confirm code, report it up
      // the relay control plane (server hangs the pending confirmation), and
      // hand it back for one terminal print.
      //
      // 🔴 Auth rail = BearerFileOnly (the AuthAdmin verdict, NOT this file's
      // usual ApiFull gate): the confirm code is an OUT-OF-BAND reading — it
      // must be displayed on the old host's terminal, never mintable by a
      // browser session (a relay-minted session that could mint + read the
      // code here would defeat the whole out-of-band property).
      //
      // Every branchable outcome answers 200 + a `kind` discriminator so the
      // CLI can branch without parsing HTTP error bodies (GatewayClient turns
      // any non-2xx into a thrown message):
      //   - `pending`     — code minted AND the report was handed to a live
      //     relay socket (`{"kind","code","expiresInSec"}`). Handed-to-socket
      //     is all this face knows: server-side staging additionally requires
      //     the server's confirm-submission face (portal wire contract v1.2
      //     §3.3, deferred to the phase-5 freeze) — the CLI copy carries that
      //     dependency instead of promising portal acceptance;
      //   - `offline`     — no live relay tunnel: the confirm-code path needs
      //     the old host ONLINE (plan §8.1①); no code is minted and the CLI
      //     routes the operator to the portal (the guard's 72h grace branch
      //     is server-side — beyond it no code is needed at all);
      //   - `send_failed` — the tunnel was up but the frame write failed;
      //     nothing became pending, no code is displayed.
      // The code value itself is never logged (zero-echo beyond the one CLI
      // print); `arm` replaces any previous pending code (newest report wins).
      case req @ POST -> Root / "neblink" / "bind" / "confirm" =>
        tokenRef.get
          .flatMap(t => GatewayAuth.authenticate(req, t, sessions, GatewayAuth.Rails.BearerFileOnly))
          .flatMap {
            case None => Forbidden(Json.obj("error" -> "Unauthorized".asJson))
            case Some(_) =>
              neblinkService match
                case None => NotFound(Json.obj("error" -> "NebLink not enabled".asJson))
                case Some(ms) =>
                  val code = BindConfirmStore.newCode()
                  NeblinkRelayTunnel
                    .sendBindConfirmLive(ms.relayTunnelOpt, code, BindConfirmStore.DefaultTtlSec)
                    .flatMap {
                      case NeblinkRelayTunnel.AckOutcome.Sent =>
                        bindConfirmStore.arm(code, BindConfirmStore.DefaultTtlSec).flatMap { pending =>
                          logger.info(
                            s"bind confirm code armed and reported over the relay (ttl=${pending.ttlSec}s)"
                          )
                          Ok(
                            Json.obj(
                              "kind" -> "pending".asJson,
                              "code" -> pending.code.asJson,
                              "expiresInSec" -> pending.ttlSec.asJson
                            )
                          )
                        }
                      case NeblinkRelayTunnel.AckOutcome.NoLiveSocket =>
                        logger.info(
                          "bind confirm refused: no live relay tunnel — the confirm-code path needs the old host online"
                        )
                        Ok(
                          Json.obj(
                            "kind" -> "offline".asJson,
                            "reason" -> "no live relay tunnel to the NebLink server".asJson
                          )
                        )
                      case NeblinkRelayTunnel.AckOutcome.SendFailed(reason) =>
                        logger.warn(s"bind confirm report failed to send: $reason")
                        Ok(
                          Json.obj(
                            "kind" -> "send_failed".asJson,
                            "reason" -> reason.asJson
                          )
                        )
                    }
          }

      // ===== Headless first-party password login (统一登录·路径②, 台账 #924) =====
      //
      // `POST /neblink/auth/password` — the CLI's `stand login` hands the
      // account + password to THIS loopback face and the gateway performs the
      // Logto Experience dance ([[LogtoPasswordFlow]]): no browser, no device
      // code, and the credentials never leave first-party code (CLI → local
      // gateway over loopback → the first-party tenant over TLS). The
      // former RFC 8628 device-flow routes (`/neblink/device-flow/start|poll`)
      // are RETIRED with that flow (2026-10-26; issued legacy codes expire
      // naturally).
      //
      // Gate = [[bootstrapGate]] (the auth/start precedent): login initiation
      // is the bootstrap leg — a NEW device has no session yet, so the route
      // is anonymous BUT loopback-only (LoopbackLeg.isLoopback; LAN/tunnel
      // legs keep their relay-portal session in front of them).
      //
      // Convergence (作者令「注册汇聚点统一」): success lands on the SAME
      // register + persist + hot-swap client leg as the browser PKCE callback —
      // `LogtoTransport.register` (provider token → /api/device/register →
      // EnrollResponse, machine fingerprint included) then
      // `completeDeviceEnrollment(explicitUserAction = true)`: typed
      // credentials ARE the user action, the same class as the PKCE callback
      // and the pair-code submission. Device list / online state are
      // therefore identical for both paths.
      //
      // 🔴 Zero-echo: `account`/`password` are never logged — the log line
      // carries the attempt OUTCOME only. Failure bodies carry the provider's
      // stable error code (`invalid_credentials` etc.), never the input.
      case req @ POST -> Root / "neblink" / "auth" / "password" =>
        bootstrapGate(req):
          neblinkService match
            case None => BadRequest(Json.obj("error" -> "NebLink service not initialized".asJson))
            case Some(ms) =>
              req.as[Json].flatMap { body =>
                val account = body.hcursor.downField("account").as[String].toOption.map(_.trim).getOrElse("")
                val password = body.hcursor.downField("password").as[String].toOption.getOrElse("")
                val identifierType = body.hcursor
                  .downField("identifierType")
                  .as[String]
                  .toOption
                  .filter(v => v == "username" || v == "email" || v == "phone")
                  .getOrElse(LogtoPasswordFlow.identifierTypeOf(account))
                val remoteKey = req.remoteAddr.fold("inproc")(_.toString)
                if account.isEmpty || password.isEmpty then
                  BadRequest(
                    Json.obj("error" -> "Missing account or password".asJson, "code" -> "missing_fields".asJson)
                  )
                else
                  loginRateGuard.allow(remoteKey).flatMap { allowed =>
                    if !allowed then
                      logger
                        .warn("headless login rate-limited (local limiter)")
                        .as(
                          Response[IO](Status.TooManyRequests).withEntity(
                            Json
                              .obj("error" -> "Too many attempts, retry later".asJson, "code" -> "rate_limited".asJson)
                          )
                        )
                    else
                      // `takeover`（2026-11-26 作者令）：CLI `stand login --takeover`
                      // 显式要求在本机接管另一账号的 live 登录；缺省 false = 旧行为逐字不变。
                      performHeadlessLogin(
                        ms,
                        req,
                        account,
                        identifierType,
                        password,
                        body.hcursor.downField("takeover").as[Boolean].getOrElse(false)
                      )
                  }
                end if
              }

      // ===== Logto AC+PKCE login (stage 2, 2026-08-28) =====
      // Contract (Manager-frozen): start 200 = {authorizeUrl}; logto not
      // configured = 404 {error:"logto-not-configured"}; PKCE state machine
      // exposed via /auth/state {status: idle|pending|success|error, error?}.

      // Start a PKCE login: build verifier/challenge + state (in-memory,
      // single-flight), return the hosted authorize URL for window.open.
      // Optional body {"forceLogin":true} → authorize prompt "login consent"
      // (RP-logout fix, 2026-09-06): the switch-account entry — `login`
      // forces the hosted account page even with a live Logto SSO session;
      // `consent` re-asks for consent on that same hosted page (UX: the account
      // chooser must be reached even when the provider SSO session is alive).
      // [O5, 2026-09-11] The offline_access/refresh-token invariant this comment
      // used to cite NO LONGER EXISTS — authorize requests `openid email
      // profile`, no refresh token is issued for a new login, and the persisted
      // identity comes from the id_token (see LogtoAuthCode.authorizeUrl /
      // DeviceCredentialStore.LogtoRefresh). Body is optional:
      // absent/empty/unparsable → plain login.
      // Optional body {"uiLocales":"zh"|"en"} (BYUI handoff ①, 2026-09-09):
      // forwarded as the OIDC ui_locales hint so the hosted page matches the
      // client UI language. WHITELISTED to "zh"/"en" — any other value (or an
      // absent field) resolves to "" and the param is omitted, which is also
      // the byte-identical legacy behavior for old callers.
      // Optional body {"provider":"github"|"google"} (social one-click leg,
      // 2026-10-15 login-card batch): whitelisted the same way — the value
      // becomes `direct_sign_in=social:<provider>` on the authorize URL AND
      // the caller must pair it with forceLogin=true (the quick-social-entry
      // guardrail: forced fresh IdP auth against the automaticAccountLinking
      // silent merge; fix-plan §7.3). Any other value (or absent field)
      // resolves to "" — byte-identical legacy shape for old callers. The
      // direct leg was probed on the deployed tenant for THIS client before
      // wiring (both providers honored, 303 → /direct/social/<p> with
      // fallback=sign-in graceful degradation).
      case req @ POST -> Root / "neblink" / "auth" / "start" =>
        // 引导腿（2026-10-22 新设备引导修复批·作者令）：登录发起 = 引导面的存在
        // 意义，**匿名 + 环回腿**放行（判据与防滥用映射见 RestApiCtx.bootstrapGate
        // 的单点注释）。修前本面在 gate 后面 ⇒ 零凭据的新设备（无会话 cookie、
        // 无文件令牌 Bearer）永远拿不到 authorizeUrl——登录无法开始（作者 Windows
        // 实跑 403 实证的鸡生蛋缺陷）。体语义逐字不变（缺体/坏体 = 纯登录）；
        // 匿名调用与凭据调用同一条 beginPkceLogin（含 switch marker 的显式
        // disarm——与「新 start 顶替旧待决」同语义，单飞槽本来如此）。
        // 登录架构批（2026-12-02）：体加**可选** `returnTo`（官网回跳入口，CLI 两
        // 入口传 `Branding.profileUrl`，回调完成后按它 302；白名单 =
        // `LocalAutoLoginRoutes.validReturnTo` 单点）与 `takeover`（终端确认后的
        // 显式接管位，L7）；应答加 `slotId` —— 发起方持有槽 id，轮询
        // `/auth/state?slot=<id>` 读自己的槽（三入口并发不互踩）。
        bootstrapGate(req):
          neblinkService match
            case None => BadRequest(Json.obj("error" -> "NebLink service not initialized".asJson))
            case Some(ms) =>
              for
                // One body read feeds all optional fields (http4s streams a
                // request body once).
                bodyJson <- req
                  .attemptAs[Json]
                  .value
                  .map(_.toOption) // empty / non-JSON body = plain login
                forceLogin = bodyJson
                  .flatMap(_.hcursor.downField("forceLogin").as[Boolean].toOption)
                  .getOrElse(false)
                uiLocales = bodyJson
                  .flatMap(_.hcursor.downField("uiLocales").as[String].toOption)
                  .flatMap(v => if v == "zh" || v == "en" then Some(v) else None)
                  .getOrElse("")
                provider = bodyJson
                  .flatMap(_.hcursor.downField("provider").as[String].toOption)
                  .flatMap(v => if v == "github" || v == "google" then Some(v) else None)
                  .getOrElse("")
                takeover = bodyJson
                  .flatMap(_.hcursor.downField("takeover").as[Boolean].toOption)
                  .getOrElse(false)
                returnTo = bodyJson.flatMap(_.hcursor.downField("returnTo").as[String].toOption)
                resp <-
                  if returnTo.exists(t => !LocalAutoLoginRoutes.validReturnTo(t)) then
                    BadRequest(Json.obj("error" -> "invalid-returnTo".asJson))
                  else
                    // Embedded-default fallback: missing logto block resolves to the
                    // product's hosted auth service (fresh installs get PKCE login).
                    // The authorize URL itself has ONE builder — [[beginPkceLogin]] —
                    // shared with the switch-account landing continuation below.
                    // An explicit login start supersedes any pending switch handoff
                    // (the marker is single-use and must not survive a new attempt).
                    AuthRoutes.switchHandoff.disarm.flatMap { _ =>
                      AuthRoutes.beginPkceLogin(ms, forceLogin, uiLocales, provider, returnTo, takeover).flatMap {
                        case Some((url, slotId)) =>
                          Ok(Json.obj("authorizeUrl" -> url.asJson, "slotId" -> slotId.asJson))
                        // Logto unconfigured, or configured without the AC app id —
                        // the PKCE login surface treats both as "not configured".
                        // (Defensive: effectiveLogto always resolves via the embedded
                        // default, so this arm only fires if that invariant changes.)
                        case None => NotFound(Json.obj("error" -> "logto-not-configured".asJson))
                      }
                    }
              yield resp

      // Login-state poll for the frontend (pending while the hosted page is
      // open; success/error sticky until the next start).
      // 引导腿同批（2026-10-22）：发起面（auth/start）匿名放行后，结果轮询若仍
      // 要凭据，引导方（本机浏览器控制台 / 解锁命令）永远读不到 outcome——start
      // 与 state 是同一条引导腿的两半，缺一不可。只读单飞槽状态
      // （idle/pending/success/error + 分类诊断三段式，无凭据面），环回腿判据
      // 同 RestApiCtx.bootstrapGate。
      case req @ GET -> Root / "neblink" / "auth" / "state" =>
        // 登录架构批（2026-12-02）：可选 `?slot=<id>` —— 发起方持槽读自己的槽；
        // 未知/被淘汰的 id 回终态 `superseded`（轮询方停止等待）。无 slot =
        // latest 槽（legacy 形状，加法 slotId 字段），老消费方逐字兼容。
        bootstrapGate(req) {
          val slot = req.uri.query.params.get("slot").map(_.trim).filter(_.nonEmpty)
          AuthRoutes.pkceLogin.statusJsonFor(slot).flatMap(Ok(_))
        }

      // Switch-account handoff readout (one-window switch, 2026-09-16). The app
      // window watches this after a switch gesture to tell the two cases apart:
      //   · "consumed" — the logout window's landing page took the continuation
      //     over (one window total, nothing to do);
      //   · anything else past the client deadline — the continuation never
      //     arrived (e.g. the gateway port is not on the provider's
      //     post_logout_redirect_uri allow-list, which the provider answers with
      //     400), so the app shows the login panel as the visible failure face
      //     instead of retrying a window.
      // READ-ONLY by construction: it must never consume/arm the marker
      // (only GET /auth/logged-out consumes; only end-session arms — the POST
      // arm since the 2026-09-20 closeout batch; the retired GET arm is a gated
      // 405 and touches no marker).
      case req @ GET -> Root / "neblink" / "auth" / "handoff" =>
        gate(req)(AuthRoutes.switchHandoff.stateName.flatMap(s => Ok(Json.obj("state" -> s.asJson))))

      // Cloud session sync toggle — removed (session sync deleted)

      // Update device capabilities / user description
      case req @ PUT -> Root / "neblink" / "device-info" =>
        withNeblink(req) { ms =>
          req.as[Json].flatMap { body =>
            val userDesc = body.hcursor.downField("userDescription").as[Option[String]].toOption.flatten
            val caps = body.hcursor.downField("capabilities").as[Option[Map[String, String]]].toOption.flatten
            ms.updateDeviceInfo(userDescription = userDesc, capabilities = caps) *>
              Ok(ApiJson.ok)
          }
        }

      // Update a peer device's description (local override)
      case req @ PUT -> Root / "neblink" / "peer-description" =>
        withNeblink(req) { ms =>
          req.as[Json].flatMap { body =>
            val deviceId = body.hcursor.downField("deviceId").as[String].toOption
            val desc = body.hcursor.downField("userDescription").as[String].toOption.getOrElse("")
            deviceId match
              case Some(did) => ms.updatePeerDescription(did, desc) *> Ok(ApiJson.ok)
              case None => BadRequest(Json.obj("error" -> "missing deviceId".asJson))
          }
        }

      // File sync endpoints (fingerprints, file GET/PUT) — removed

      // Peer notification — lightweight ping to trigger immediate sync
      case req @ POST -> Root / "neblink" / "remote-exec" =>
        verifyPeerAccessWithSource(req).flatMap {
          case Left(resp) => IO.pure(resp)
          case Right((ms, req, authSource)) =>
            req.as[Json].flatMap { body =>
              val hc = body.hcursor
              val action = hc.downField("action").as[String].getOrElse("")
              // Expand ~ to this device's user.home — same rationale as the relay
              // path: the path must resolve on the local (receiving) filesystem.
              val params = PathUtil.expandPathParams(
                hc.downField("params").as[io.circe.JsonObject].getOrElse(io.circe.JsonObject.empty)
              )
              val projectRoot = hc.downField("projectRoot").as[String].getOrElse(System.getProperty("user.dir", "."))

              // Extended actions (FileTransfer, Notify, RemoteUpdate) share handlers
              // with the relay tunnel so P2P and relay paths behave identically.
              action match
                case "FileTransfer" =>
                  nebflow.neblink.misc.FileTransferAction.handle(params).flatMap {
                    case Right(json) => Ok(Json.obj("output" -> json.noSpaces.asJson))
                    case Left(err) => Ok(Json.obj("error" -> err.asJson, "output" -> "".asJson))
                  }
                case "BgCancel" =>
                  // P2 单任务取消远端腿（bg-cancel）：与 FileTransfer 同表同安全面
                  // （verifyPeerAccess 设备鉴权——与下发远端 Bash 同一通道）。
                  nebflow.neblink.misc.BgCancelAction.handle(params).flatMap {
                    case Right(json) => Ok(Json.obj("output" -> json.noSpaces.asJson))
                    case Left(err) => Ok(Json.obj("error" -> err.asJson, "output" -> "".asJson))
                  }
                case "RevealPath" =>
                  // 对端「在所在设备的文件浏览器中定位」（pop-file-card-ctx 批
                  // 2026-12-01）：与 BgCancel 同表同安全面；收端两道闸（共享白名单 +
                  // nf-file 判据）后执行平台打开器。旧引擎无本 case ⇒ 落到下方
                  // `Unknown tool` BadRequest——发送侧据此给「对端引擎过旧」显式文案。
                  nebflow.neblink.misc.RevealPathAction.handle(params).flatMap {
                    case Right(json) => Ok(Json.obj("output" -> json.noSpaces.asJson))
                    case Left(err) => Ok(Json.obj("error" -> err.asJson, "output" -> "".asJson))
                  }
                case "GitGraph" =>
                  nebflow.neblink.misc.GitGraphAction.handle(params).flatMap {
                    case Right(json) => Ok(Json.obj("output" -> json.noSpaces.asJson))
                    case Left(err) => Ok(Json.obj("error" -> err.asJson, "output" -> "".asJson))
                  }
                case _ =>
                  val toolOpt = nebflow.core.tools.ToolRegistry.TOOL_MAP.get(action)
                  toolOpt match
                    case Some(tool) if tool.requiresTrustedExecutionIdentity =>
                      BadRequest(Json.obj("error" -> "Tool requires trusted engine execution identity".asJson))
                    case Some(tool) =>
                      // 跨设备批（2026-10-25）：Bash 下发的 `cwd`（设备盘 workspace，
                      // 发送侧会话默认设备上下文注入）→ 对端会话初始 cwd——「派发任务
                      // 的命令 cwd 指向设备 workspace」。目录不存在 ⇒ BashTool
                      // resolveCwdOrFail fail-closed。relay 腿同款（NeblinkRelayTunnel）。
                      //
                      // S1 收口批（2026-11-29）：三键语义分开（协议单点 =
                      // [[nebflow.core.tools.RemoteShellLane]]）：`cwd` = 模型显式单次，
                      // `seatCwd` = 引擎座椅（仅会话初 cwd），`shellSession` = 车道键
                      // （= shell 会话键，跨 delegate 零共享）。私有键进工具面前剥离。
                      val (toolParams, ctx) =
                        nebflow.core.tools.RemoteShellLane.receiverContext(params, action, projectRoot, authSource)
                      val peerPlatform =
                        val osLower = sys.props.getOrElse("os.name", "").toLowerCase
                        if osLower.contains("win") then "windows"
                        else if osLower.contains("mac") then "macos"
                        else if osLower.contains("nux") || osLower.contains("nix") then "linux"
                        else "unknown"
                      tool.call(toolParams, ctx).attempt.flatMap {
                        case Right(Right(result)) =>
                          Ok(Json.obj("output" -> result.asJson, "platform" -> peerPlatform.asJson))
                        case Right(Left(err)) =>
                          Ok(
                            Json.obj(
                              "error" -> err.message.asJson,
                              "output" -> "".asJson,
                              "platform" -> peerPlatform.asJson
                            )
                          )
                        case Left(e) =>
                          Ok(
                            Json.obj(
                              "error" -> s"Tool execution failed: ${e.getMessage}".asJson,
                              "output" -> "".asJson,
                              "platform" -> peerPlatform.asJson
                            )
                          )
                      }
                    case None =>
                      BadRequest(Json.obj("error" -> s"Unknown tool: $action".asJson))
                  end match
              end match
            }
        }

      // ===== Remote Update (P2P — triggered by another Stand instance) =====
      // Delegates to UpdateOrchestrator (freeze -> install -> hot-restart -> health check / rollback).
      // The caller must be a trusted peer (verified by IP).
      case req @ POST -> Root / "neblink" / "update" =>
        verifyPeerAccess(req).flatMap {
          case Left(resp) => IO.pure(resp)
          case Right((_, req)) =>
            req.as[Json].flatMap { body =>
              val hc = body.hcursor
              val channelParam = hc.downField("channel").as[String].toOption.map(_.trim.toLowerCase)
              val beta = channelParam match
                case Some("beta") => true
                case Some("stable") => false
                case _ => hc.downField("beta").as[Boolean].getOrElse(false)
              val confirmed = hc.downField("confirm").as[Boolean].getOrElse(true)
              val idemKey = hc
                .downField("idempotencyKey")
                .as[String]
                .toOption
                .map(_.trim)
                .filter(_.nonEmpty)
                .orElse(hc.downField("clientRequestId").as[String].toOption.map(_.trim).filter(_.nonEmpty))
              val source = hc.downField("source").as[String].toOption.map(_.trim.toLowerCase) match
                case Some("website") => nebflow.core.hotupdate.UpdateSource.Website
                case Some("relay") => nebflow.core.hotupdate.UpdateSource.Relay
                case Some("heartbeat") => nebflow.core.hotupdate.UpdateSource.Heartbeat
                case _ => nebflow.core.hotupdate.UpdateSource.DeviceList
              val channel =
                if beta then nebflow.core.hotupdate.UpdateChannel.Beta
                else nebflow.core.hotupdate.UpdateChannel.Stable
              sharedResources.updateOrchestrator match
                case None =>
                  Ok(
                    Json.obj(
                      "ok" -> false.asJson,
                      "error" -> "Update orchestrator is unavailable in this instance".asJson
                    )
                  )
                case Some(orchestrator) =>
                  val updateReq = nebflow.core.hotupdate.UpdateRequest(
                    source = source,
                    confirm = confirmed,
                    channel = channel,
                    mode =
                      nebflow.core.hotrestart.RestartMode.WaitIdle(nebflow.core.hotupdate.UpdateDefaults.awaitIdleMs),
                    idempotencyKey = idemKey
                  )
                  logger.info(
                    s"[neblink] Remote update requested via P2P (source=${source.wire}, channel=${channel.wire}, key=${updateReq.effectiveKey})"
                  ) *>
                    orchestrator.request(updateReq).flatMap {
                      case nebflow.core.hotupdate.UpdateAdmission.Accepted(key) =>
                        Ok(
                          Json.obj(
                            "ok" -> true.asJson,
                            "accepted" -> true.asJson,
                            "status" -> "accepted".asJson,
                            "source" -> source.wire.asJson,
                            "channel" -> channel.wire.asJson,
                            "idempotencyKey" -> key.asJson,
                            "message" -> s"Update accepted (source=${source.wire})".asJson
                          )
                        )
                      case nebflow.core.hotupdate.UpdateAdmission.AlreadyInFlight(key, phase) =>
                        Ok(
                          Json.obj(
                            "ok" -> true.asJson,
                            "accepted" -> true.asJson,
                            "status" -> "already-in-flight".asJson,
                            "phase" -> phase.wire.asJson,
                            "source" -> source.wire.asJson,
                            "idempotencyKey" -> key.asJson,
                            "message" -> s"Update already in flight (phase=${phase.wire})".asJson
                          )
                        )
                      case nebflow.core.hotupdate.UpdateAdmission.Busy(phase, activeSource, key) =>
                        Ok(
                          Json.obj(
                            "ok" -> false.asJson,
                            "status" -> "busy".asJson,
                            "phase" -> phase.wire.asJson,
                            "activeSource" -> activeSource.wire.asJson,
                            "idempotencyKey" -> key.asJson,
                            "error" -> s"Update already in flight (phase=${phase.wire}, source=${activeSource.wire}, key=$key)".asJson
                          )
                        )
                      case nebflow.core.hotupdate.UpdateAdmission.Refused(reason, detail) =>
                        Ok(
                          Json.obj(
                            "ok" -> false.asJson,
                            "reason" -> reason.wire.asJson,
                            "error" -> s"${reason.wire}: $detail".asJson
                          )
                        )
                    }
            }
        }

      // ===== NebLink File Transfer (P2P — peer IP auth) =====

      // Push a file to this device
      case req @ POST -> Root / "neblink" / "transfer" =>
        verifyPeerAccess(req).flatMap {
          case Left(resp) => IO.pure(resp)
          case Right((ms, req)) =>
            req.as[Json].flatMap { body =>
              val path = body.hcursor.downField("path").as[String].getOrElse("")
              val contentB64 = body.hcursor.downField("content").as[String].getOrElse("")
              val overwrite = body.hcursor.downField("overwrite").as[Boolean].getOrElse(false)
              if path.isEmpty then BadRequest(Json.obj("error" -> "Missing path".asJson))
              else if contentB64.isEmpty then BadRequest(Json.obj("error" -> "Missing content".asJson))
              else
                val content = java.util.Base64.getDecoder.decode(contentB64)
                ms.receiveFile(path, content, overwrite)
                  // 未走 ApiJson 信封助手:成功/失败腿均带业务字段({ok:true,path,size} / {ok:false,error}),非裸 ok 信封同形,保持手写(2026-09-25)
                  .flatMap(size => Ok(Json.obj("ok" -> true.asJson, "path" -> path.asJson, "size" -> size.asJson)))
                  .handleErrorWith(e => Ok(Json.obj("ok" -> false.asJson, "error" -> e.getMessage.asJson)))
            }
        }

      // Pull a file from this device
      case req @ GET -> Root / "neblink" / "transfer" =>
        verifyPeerAccess(req).flatMap {
          case Left(resp) => IO.pure(resp)
          case Right((ms, req)) =>
            val path = req.params.getOrElse("path", "")
            if path.isEmpty then BadRequest(Json.obj("error" -> "Missing path parameter".asJson))
            else
              ms.sendFile(path).flatMap {
                case Some(content) =>
                  val b64 = java.util.Base64.getEncoder.encodeToString(content)
                  Ok(
                    Json.obj(
                      "path" -> path.asJson,
                      "content" -> b64.asJson,
                      "size" -> content.length.asJson
                    )
                  )
                case None => NotFound(Json.obj("error" -> s"File not found: $path".asJson))
              }
        }

      // ===== Dropbox: cross-device file transfer =====

      // Frontend uploads a file to send to a peer (gateway token auth)
      case req @ POST -> Root / "neblink" / "dropbox" / "upload" / transferId =>
        withAuth(req) {
          sharedResources.dropboxService match
            case None => NotFound(Json.obj("error" -> "Dropbox not enabled".asJson))
            case Some(svc) =>
              svc.uploadAndRelay(transferId, req.body).flatMap {
                case Right(_) => Ok(ApiJson.ok)
                case Left(err) =>
                  // xferb 批（P0-3）：失败响应带**结构化原因**（code + errorDetail 全文），
                  // 与 `dropboxError` / `dropbox-file-complete` 事件同形态 —— 前端据此回显
                  // 可判读原因，而不是一句人读文本（第二段上屏消费本字段）。
                  // 未走 ApiJson 信封助手:{ok:false,error,errorCode,errorDetail} 结构化四键,非裸 ok 信封同形,保持手写(2026-09-25)
                  Ok(
                    Json.obj(
                      "ok" -> false.asJson,
                      "error" -> err.render.asJson,
                      "errorCode" -> err.code.asJson,
                      "errorDetail" -> err.toJson
                    )
                  )
              }
        }

      // Peer pushes a file (or one chunk) via HTTP (peer IP auth).
      //
      // 附件腿批（2026-09-12）：同一端点承载两种形态，靠**分块头**区分 ——
      //   - 带 `X-Dropbox-Proto: 1` + index/total/chunk-size/chunk-sha/whole-sha ⇒ 分块模式
      //     （按 offset 追加、幂等重放、gap 拒绝、末块整件摘要**接收端自算**）；
      //   - 无该头 ⇒ **legacy 整件模式**，行为与今天逐字节一致（旧发送端零回归）。
      // 端点路径与鉴权不变（不放松）。
      case req @ POST -> Root / "neblink" / "dropbox" / "transfer" / transferId =>
        verifyPeerAccess(req).flatMap {
          case Left(resp) => IO.pure(resp)
          case Right((_, req)) =>
            sharedResources.dropboxService match
              case None => NotFound(Json.obj("error" -> "Dropbox not enabled".asJson))
              case Some(svc) =>
                val chunkHeaders = parseDropboxChunkHeaders(req)
                val receive: IO[Response[IO]] = chunkHeaders match
                  case Some(h) =>
                    // 分块模式：回执 = **接收端自算**的块摘要 + 权威 offset（R4：不是请求头回显
                    // —— 回显会让发送端 `ack.chunkSha256 == frame.chunkSha256` 的比对恒真）。
                    // 末块的 `wholeSha256` 同样只由接收端自算后写入（`ChunkAck.wholeSha256`）。
                    // 未走 ApiJson 信封助手:{ok:true,chunkSha256,bytesReceived,wholeSha256} 为分块回执载荷,非裸 ok 信封同形,保持手写(2026-09-25)
                    svc.receiveChunkFromPeer(transferId, req.body, h).map {
                      case Right(ack) =>
                        Response[IO](Status.Ok).withEntity(
                          Json.obj(
                            "ok" -> true.asJson,
                            "chunkSha256" -> ack.chunkSha256.asJson,
                            "bytesReceived" -> ack.bytesReceived.asJson,
                            "wholeSha256" -> ack.wholeSha256.map(_.asJson).getOrElse(Json.Null)
                          )
                        )
                      case Left(err) => chunkErrorResponse(err)
                    }
                  case None =>
                    svc.receiveFromPeer(transferId, req.body, None).map {
                      case Right(hash) => Response[IO](Status.Ok).withEntity(Json.obj("sha256" -> hash.asJson))
                      case Left(err) => chunkErrorResponse(err)
                    }
                receive.handleErrorWith(e =>
                  // 未走 ApiJson 信封助手:500+{ok:false,error},状态码与 ok=false 形态均为客户端可见契约,保持手写(2026-09-25)
                  IO.pure(
                    Response[IO](Status.InternalServerError)
                      .withEntity(Json.obj("ok" -> false.asJson, "error" -> e.getMessage.asJson))
                  )
                )
        }

      // 断点续传探针（peer IP auth）：返回接收端权威 offset 与其**重算**的前缀摘要。
      case req @ GET -> Root / "neblink" / "dropbox" / "probe" / transferId =>
        verifyPeerAccess(req).flatMap {
          case Left(resp) => IO.pure(resp)
          case Right((_, req)) =>
            sharedResources.dropboxService match
              case None => NotFound(Json.obj("error" -> "Dropbox not enabled".asJson))
              case Some(svc) =>
                svc.probeTransfer(transferId).map { probe =>
                  probe match
                    case Right(state) =>
                      Response[IO](Status.Ok).withEntity(
                        Json.obj(
                          "bytesReceived" -> state.bytesReceived.asJson,
                          "totalBytes" -> state.totalBytes.asJson,
                          "prefixSha256" -> state.prefixSha256.asJson
                        )
                      )
                    case Left(err) => Response[IO](Status.NotFound).withEntity(err.toJson)
                }
        }
      // Gateway-mediated remote update: CLI sends this, gateway does P2P first then relay
      case req @ POST -> Root / "neblink" / "remote-update" =>
        withAuth(req) {
          neblinkService match
            // 未走 ApiJson 信封助手:remote-update 族用 success 键(非 ok),字段名属跨端契约,保持手写(2026-09-25)
            case None => Ok(Json.obj("success" -> false.asJson, "error" -> "NebLink not enabled".asJson))
            case Some(ns) =>
              req.as[Json].flatMap { body =>
                val targetDevice = body.hcursor.downField("device").as[String].getOrElse("")
                val beta = body.hcursor.downField("beta").as[Boolean].getOrElse(false)
                // 幂等键（hotupdate 批 3 · G8）：**可选**读取（缺席 = 现行为逐字节不变）；
                // 空串归一成缺席（与「本次未带键」同语义，见契约 §B.2「缺席 = 本次未带键」）。
                val clientRequestId = body.hcursor
                  .downField("clientRequestId")
                  .as[String]
                  .toOption
                  .map(_.trim)
                  .filter(_.nonEmpty)
                doRemoteUpdate(ns, targetDevice, beta, clientRequestId).flatMap {
                  // 未走 ApiJson 信封助手:remote-update 族用 success 键(非 ok),字段名属跨端契约,保持手写(2026-09-25)
                  case Right(msg) => Ok(Json.obj("success" -> true.asJson, "message" -> msg.asJson))
                  case Left(err) => Ok(Json.obj("success" -> false.asJson, "error" -> err.asJson))
                }
              }
        }

      /**
       * MVP-2 设备会话域统一（2026-09-15）：**设备会话发送面**
       * （`POST /api/devices/{device_id}/messages` → neblink-server
       * `src/friends.rs:1300 device_send_message`）。
       *
       * 段名是 **`devices`（复数）**：与服务端路由表逐字对齐（`src/friends.rs:1788`），
       * 且与既有的单数 `/api/device/` 设备认证面（`device/code`、`device/token` 等）
       * **命名空间不相交** —— 两者共享前缀会让「设备授权流」与「设备消息」两条语义
       * 完全不同的面在路由分派上互相遮挡。
       *
       * 🔴 **`origin` 闸**（复用 [[GroupSendOriginVerdict]] 的**同一**判据，不新写一套）：
       * 本路由同样是**用户身份直发**面（web 前端是它的唯一调用者，前端不得自报
       * `origin:"agent"`——那会把非 agent 通道的消息落库成 agent 代发，而
       * 「收端禁采信 wire `origin`」正是本批 P3 红线）。缺席 / 逐字 `"user"` ⇒ 原文
       * 转发（= 服务端缺省语义，字节零变化）；其余值 ⇒ `400` 显式拒绝，**零上游往返**。
       * 显式拒绝而非静默改写：静默剔键会让一次越界自报**静默消失**（本仓禁止的
       * 「静默不达」缺陷族）。
       *
       * 🔴 **请求体按原文转发**（[[rawBody]]）：不解析、不重编码 —— 解析后再编码会
       * 重排键并丢掉未知键（`attachments` 等加性键），等于替冻结契约改了形态。
       * `{device_id}` 路径段先 [[encSeg]] 编码（段内 `/`、`?` 注入面）。
       *
       * 🔴 幂等语义原样交给服务端（契约 §8.6：同 `clientMsgId` 重复 ⇒ **仍是 201**，
       * `existing:true` 仅表示回放原行）。本层**不**把 `existing` 折成别的状态码。
       */
      case req @ POST -> Root / "devices" / deviceId / "messages" =>
        withAuth(req) {
          sharedResources.friendService match
            case None => NotFound(Json.obj("error" -> "NebLink not enabled".asJson))
            case Some(fs) =>
              rawBody(req).flatMap { body =>
                GroupSendOriginVerdict.check(body) match
                  case Left(reason) => BadRequest(Json.obj("error" -> reason.asJson))
                  case Right(()) =>
                    // 转发复用 [[groupProxy]] 的**同一实现**（同一 `(status, body)` 保留语义、
                    // 同一 live-client 缝、同一「身份只由 device session token 承载」纪律）。
                    // 该入口是「按原文转发任意上游路径」的通用代理口，群面只是它的第一个
                    // 调用方 ⇒ 设备面直接复用，**禁**为它复制第二份转发实现。
                    fs.groupProxy("POST", s"/api/devices/${encSeg(deviceId)}/messages", body)
                      .flatMap(groupProxyResult)
              }
        }
    }

  end routes

  /**
   * Shared remote-update logic: P2P HTTP first, relay fallback. Used by REST + WS handlers.
   *
   * `clientRequestId`（hotupdate 批 3 · G8）= **可选**幂等键：仅在 P2P 载荷里作为
   * 加法字段随行（老端对端 read 只见 `beta`，未知键静默忽略）；缺席 ⇒ 载荷与改前
   * 逐字节相同。🔴 中继腿（`relayUpdateFallback`）的隧道参数面保持 `{beta}` 不变
   * ——隧道动作 `RemoteUpdate` 的参数集由跨仓契约钉死（契约 §B.1.3），本批零越仓。
   */
  private def doRemoteUpdate(
    ns: nebflow.neblink.core.NeblinkService,
    targetDevice: String,
    beta: Boolean,
    clientRequestId: Option[String] = None
  )(using ctx: RestApiCtx): IO[Either[String, String]] =
    import ctx.*

    // fleet 批（2026-11-01）收口：P2P → 中继的派发**唯一实现**在
    // [[nebflow.neblink.relay.RemoteUpdateDispatch]]（批量推送与单台点击共用同一腿）。
    // 本方法保留为薄壳：调用方（REST 路由此处）零改动，派发语义逐字不变。
    nebflow.neblink.relay.RemoteUpdateDispatch.dispatchByName(ns, targetDevice, beta, clientRequestId)

  end doRemoteUpdate

  private def relayUpdateFallback(
    ns: nebflow.neblink.core.NeblinkService,
    peer: nebflow.shared.PeerInfo,
    beta: Boolean,
    p2pError: String
  )(using ctx: RestApiCtx): IO[Either[String, String]] =
    import ctx.*

    ns.relayClientOpt match
      case Some(client) =>
        logger.info(s"P2P update failed ($p2pError), trying relay to ${peer.deviceName}") *>
          client.relayUpdate(peer.deviceId, beta)
      case None => IO.pure(Left(p2pError))

  /** Run block only if NeblinkService is available and request is authenticated. */
  private def withNeblink(req: Request[IO])(f: NeblinkService => IO[Response[IO]])(using
    ctx: RestApiCtx
  ): IO[Response[IO]] =
    import ctx.*

    gate(req):
      neblinkService match
        case Some(ms) => f(ms)
        case None => NotFound(Json.obj("error" -> "NebLink not enabled".asJson))

  /**
   * withNeblink 的引导腿变体（2026-10-22 新设备引导修复批·作者令）：门换成
   * [[RestApiCtx.bootstrapGate]]——有凭据判据逐字不变；无凭据时仅环回腿放行。
   * 唯一调用点 = `GET /neblink/status`（引导链的状态读取面，见该路由注释）。
   */
  private def withNeblinkBootstrap(req: Request[IO])(f: NeblinkService => IO[Response[IO]])(using
    ctx: RestApiCtx
  ): IO[Response[IO]] =
    import ctx.*

    bootstrapGate(req):
      neblinkService match
        case Some(ms) => f(ms)
        case None => NotFound(Json.obj("error" -> "NebLink not enabled".asJson))

  /**
   * Verify peer-to-peer access.
   *
   * Primary check: is the caller IP in the trusted-peer list (populated from
   * NebLink Server discovery)? The NebLink Server is the trust boundary — only
   * devices on the same network can reach each other.
   *
   * Fallback: trust by device-ID network membership. The trusted IP list can be
   * stale or wrong (a peer's advertised endpoints didn't match its actual
   * source IP — NIC filtering, DHCP rotation, multi-homed host). When a caller
   * presents a deviceId we discovered via the NebLink Server (i.e. a confirmed
   * member of the same networkId), we accept it regardless of the IP list. The
   * relay path authenticates the same way with a server-issued token, so this
   * keeps the P2P-direct path on par with relay.
   *
   * The fallback is gated on a private/LAN source IP: a claimed deviceId alone
   * never grants access to internet-sourced requests (P2P-direct is LAN-only).
   *
   * ── v2.1 阶段 1（§A.4 HMAC 信任通道，2026-10-09 实施批）────────────────
   *
   * IP/网络判据之上叠加**配对 HMAC 判据**（[[nebflow.core.device.DeviceAuthMode]]，
   * nebflow.json 顶层 `deviceAuth` 键，**热读**——档位切换零重启）：
   *   - `off`（缺省）= 上文判据逐字节（不读体、不验签——存量零回归）；
   *   - `audit` = 灰度观察档：带**有效** HMAC 头（已配对 + ts/nonce/常数时间比对
   *     全过）⇒ 信任升级（配对即信任，IP 判据不设限）；无头/坏签 ⇒ 维持既有 IP
   *     判据 + 一条 `[deviceAuth]` 审计行（`would 401 under required`——灰度期
   *     的「收紧会破坏谁」观察面，不拒）；
   *   - `required` = 收紧档：无有效 HMAC 头一律 401（fail-closed；含已配对但头
   *     缺失/坏签/重放 nonce 的请求）。
   *
   * 判据单点 = [[nebflow.core.device.DeviceHmac.verifyHeaders]]（与发送侧
   * RemoteExecutor.p2pExecuteAt 同一实现）；nonce 防重放 = 进程内 per-device
   * LRU（[[nebflow.core.device.NonceCache]]，重启归零——诚实边界与 ts±90s 窗口
   * 分工见该类文档）。
   *
   * 返回类型（实施批语义变更）：`Right` 携带**可能重建的 Request**——HMAC 判据
   * 需要消费请求体算 SHA-256，消费后按原头重建体流交还调用方（`withBodyStream`
   * 保头不换 Content-Type；`off` 档零消费、原 req 原样返回）。七个调用点以
   * `case Right((ms, req))` 解构遮蔽同名形参，后续体零改动。
   */
  private def verifyPeerAccess(req: Request[IO])(using
    ctx: RestApiCtx
  ): IO[Either[Response[IO], (NeblinkService, Request[IO])]] =
    verifyPeerAccessWithSource(req).map(_.map { case (ms, r, _) => (ms, r) })

  private def verifyPeerAccessWithSource(req: Request[IO])(using
    ctx: RestApiCtx
  ): IO[Either[Response[IO], (NeblinkService, Request[IO], String)]] =
    import ctx.*

    // 既有 IP/网络判据（原体逐字，返回形按新签名包一层 (ms, req, authSource)；ms 显式入参——
    // 本 helper 定义在 neblinkService match 之前，不捕获 case 绑定）。
    def trustByIp(
      ms: NeblinkService,
      req: Request[IO]
    ): IO[Either[Response[IO], (NeblinkService, Request[IO], String)]] =
      val remoteIp = req.remoteAddr.fold("")(a => a.toString)
      if ms.isTrustedPeer(remoteIp) then IO.pure(Right((ms, req, s"p2p-ip-$remoteIp")))
      else
        val callerDeviceId =
          req.headers.get(CIString("x-neblink-device")).map(_.head.value).getOrElse("")
        isKnownNetworkDevice(ms, callerDeviceId, remoteIp).flatMap {
          case true =>
            logger.info(
              s"Peer $callerDeviceId trusted by device-ID membership (IP $remoteIp not in trusted list)"
            ) *> IO.pure(Right((ms, req, s"p2p-dev-${callerDeviceId.trim}")))
          case false =>
            IO.pure(
              Left(
                Response[IO](Status.Forbidden)
                  .withEntity(Json.obj("error" -> s"Not a trusted peer (from $remoteIp)".asJson))
              )
            )
        }
      end if
    end trustByIp

    neblinkService match
      case None =>
        IO.pure(Left(Response[IO](Status.NotFound).withEntity(Json.obj("error" -> "NebLink not enabled".asJson))))
      case Some(ms) =>
        IO.blocking(nebflow.core.device.DeviceAuthMode.read).flatMap { mode =>
          if mode == nebflow.core.device.DeviceAuthMode.Off then trustByIp(ms, req)
          else
            val remoteIp = req.remoteAddr.fold("")(a => a.toString)
            val hdrDevice = req.headers.get(CIString("x-neblink-device")).map(_.head.value).getOrElse("")
            val hdrTs = req.headers.get(CIString(nebflow.core.device.DeviceHmac.HeaderTs)).map(_.head.value)
            val hdrNonce = req.headers.get(CIString(nebflow.core.device.DeviceHmac.HeaderNonce)).map(_.head.value)
            val hdrSig = req.headers.get(CIString(nebflow.core.device.DeviceHmac.HeaderSignature)).map(_.head.value)
            val reqPath = req.uri.path.toString
            val reqMethod = req.method.name

            def hmacReject(reason: String): IO[Either[Response[IO], (NeblinkService, Request[IO], String)]] =
              mode match
                case nebflow.core.device.DeviceAuthMode.Required =>
                  logger.warn(
                    s"[deviceAuth] mode=required hmac=invalid device=$hdrDevice ip=$remoteIp path=$reqMethod $reqPath reason=$reason — 401 (fail-closed)"
                  ) *> IO.pure(
                    Left(
                      Response[IO](Status.Unauthorized)
                        .withEntity(Json.obj("error" -> s"HMAC verification failed: $reason".asJson))
                    )
                  )
                case _ =>
                  logger.info(
                    s"[deviceAuth] mode=audit hmac=invalid device=$hdrDevice ip=$remoteIp path=$reqMethod $reqPath " +
                      s"reason=$reason — accepted by existing IP criteria (would 401 under required)"
                  ) *> trustByIp(ms, req)

            def hmacValid(req2: Request[IO]): IO[Either[Response[IO], (NeblinkService, Request[IO], String)]] =
              logger.info(
                s"[deviceAuth] mode=$mode hmac=valid device=$hdrDevice ip=$remoteIp path=$reqMethod $reqPath — trusted by paired signature (IP criteria bypassed)"
              ) *> IO.pure(Right((ms, req2, s"p2p-dev-${hdrDevice.trim}")))

            if hdrTs.isEmpty && hdrNonce.isEmpty && hdrSig.isEmpty then
              // 无头：audit = 观察行 + 既有判据；required = fail-closed 401（不读体——判据不需要）。
              mode match
                case nebflow.core.device.DeviceAuthMode.Required =>
                  logger.warn(
                    s"[deviceAuth] mode=required hmac=absent device=$hdrDevice ip=$remoteIp path=$reqMethod $reqPath — 401 (fail-closed)"
                  ) *> IO.pure(
                    Left(
                      Response[IO](Status.Unauthorized)
                        .withEntity(
                          Json.obj(
                            "error" -> "HMAC verification failed: missing x-neblink-ts/nonce/signature headers".asJson
                          )
                        )
                    )
                  )
                case _ =>
                  logger.info(
                    s"[deviceAuth] mode=audit hmac=absent device=$hdrDevice ip=$remoteIp path=$reqMethod $reqPath — " +
                      "accepted by existing IP criteria (would 401 under required)"
                  ) *> trustByIp(ms, req)
            else
              // 带头（或 required 档）：验签需要请求体。读净 → 判据 → 按原头重建体流。
              req.body.through(fs2.text.utf8.decode).compile.string.flatMap { body =>
                val req2 = req.withBodyStream(Stream.emits(body.getBytes("UTF-8").toSeq).covary[IO])
                nebflow.core.device.DeviceRegistry.secretFor(hdrDevice).flatMap {
                  case None => hmacReject(s"device '$hdrDevice' is not paired (no shared key in devices.json)")
                  case Some(key) =>
                    // 纯 Option 判据（match 而非 flatMap——分支返回 IO，两套单组不混）。
                    // 顺序 = 验签过才占 nonce 位（坏签请求不消耗缓存槽）。
                    nebflow.core.device.DeviceHmac
                      .verifyHeaders(key, hdrDevice, hdrTs, hdrNonce, hdrSig, reqMethod, reqPath, body) match
                      case Some(reason) => hmacReject(reason)
                      case None =>
                        hdrNonce match
                          case Some(n) if !peerNonces.firstSeen(hdrDevice, n) =>
                            hmacReject("replayed nonce (already seen within the process-local window)")
                          case _ => hmacValid(req2)
                }
              }
            end if
        }

    end match

  end verifyPeerAccessWithSource

  /**
   * 解析 Dropbox 分块头。**只有** `X-Dropbox-Proto` 明确为 1（且其余必需头齐备）时才
   * 返回 `Some` —— 任何缺失 ⇒ `None` ⇒ 走 legacy 整件路径（向后兼容的判定依据，
   * 契约 §3.9「未知/缺失字段不得静默到看似成功」：这里「缺失」有明确定义的降级行为）。
   *
   * 🔴 **判据**（等值，非 `>=`）**与头值（恒 1）都不得改动** —— 本批契约升版（设备腿
   * `targetDir`，`AttachContract.ProtoAssignDir = 2`）**只升 JSON 面数值轴**。把发送端
   * 头值升成 `2` 会让旧接收端 guard 为假 ⇒ 走 legacy 整件 ⇒ 静默数据损坏；把 `==` 改成
   * `>=` 则让新头被本次实现接受、却对旧端仍无救（掩盖破坏面）。实现体已逐字抽到
   * [[nebflow.dropbox.DropboxChunkHeaderParser]]（可判定性抽出，语义零改动），
   * 常绿钉见 `AttachProtoHeaderPinSpec`。
   */
  private def parseDropboxChunkHeaders(req: Request[IO]): Option[nebflow.dropbox.DropboxService.ChunkHeaders] =
    nebflow.dropbox.DropboxChunkHeaderParser.parse(req.headers)

  /** 分块接收失败的结构化回执（会话不存在 ⇒ 404，其余 ⇒ 500）。 */
  private def chunkErrorResponse(err: nebflow.shared.AttachContract.AttachError): Response[IO] =
    val status =
      if err.code == nebflow.shared.AttachContract.Codes.SessionNotFound then Status.NotFound
      else Status.InternalServerError
    Response[IO](status).withEntity(err.toJson)

  /**
   * POST the enrollment body to the NebLink Server and parse the JSON reply.
   * Uses java.net.http directly (mirrors NeblinkClient) to avoid pulling an
   * http4s client dependency into this routes class. Bypasses the system proxy
   * so direct LAN access works.
   *
   * Isolation guard (2026-09-11): single choke point for the pairing-code
   * enroll path — an instance on a redirected data root does not auto-register
   * with the production network (see `EnrollGuard`). Refusal is returned on the
   * error channel (caller renders "Enrollment failed: …") AND logged, so it is
   * never silent; `NEBFLOW_ALLOW_PROD_ENROLL=1` restores the old behaviour.
   *
   * `explicitUserAction`（门户 MVP E6, 2026-10-10）: the pairing-code submission
   * IS a user action (they typed the code) — the route passes true, which lifts
   * the isolation gate via EnrollGuard's 案 C release (same class as the PKCE
   * loopback callback). Default false keeps the helper's automatic semantics.
   */
  private def enrollWithServer(
    serverUrl: String,
    body: String,
    explicitUserAction: Boolean = false
  )(using ctx: RestApiCtx): IO[Either[String, Json]] =
    import ctx.*

    nebflow.neblink.identity.EnrollGuard.enrollRefusal(serverUrl, explicitUserAction) match
      case Some(reason) =>
        logger.warn(s"enroll refused by the isolation guard: $reason").as(Left(reason))
      case None =>
        proxyPost(serverUrl, nebflow.neblink.core.Protocol.DeviceApi.enroll, body)

  /**
   * Shared completion for BOTH login paths (headless password login's Logto
   * register and the AC+PKCE callback): read the EnrollResponse
   * fields, persist the credential, switch the config, hot-swap the client,
   * and record the user's profile info. `logtoRefresh` carries the provider
   * refresh token (AC+PKCE / silent re-login) into the persisted credential.
   *
   * `explicitUserAction` (2026-09-14 案 C ①(b)) is forwarded to the isolation
   * gate; the PKCE callback — downstream of a matched, single-use login
   * state — passes `true`, and so does the headless password login (typed
   * credentials ARE the user action; 台账 #924). Default `false` = automatic
   * paths (boot client / silent re-login), which have no user in the loop.
   */
  private def completeDeviceEnrollment(
    ms: NeblinkService,
    resolvedUrl: String,
    json: Json,
    logtoRefresh: Option[String] = None,
    logtoIdToken: Option[String] = None,
    explicitUserAction: Boolean = false,
    takeover: Boolean = false
  )(using ctx: RestApiCtx): IO[org.http4s.Response[IO]] =
    import ctx.*

    completeDeviceEnrollmentDetailed(ms, resolvedUrl, json, logtoRefresh, logtoIdToken, explicitUserAction, takeover)
      .flatMap {
        case Right(networkId) =>
          // 未走 ApiJson 信封助手:{ok:true,networkId} 两键但非 message,与 {ok,message} 族不同形,保持手写(2026-09-25)
          Ok(
            Json.obj(
              "ok" -> true.asJson,
              "networkId" -> networkId.asJson
            )
          )
        // 案 C ①(a)：不再把失败压成泛化串——`err` 原文（隔离护栏拒绝时就是
        // `EnrollGuard` 的 reason）走调用方的渲染面。
        case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
      }

  end completeDeviceEnrollment

  /**
   * Generic POST proxy to the NebLink Server. Returns the parsed JSON on
   * success (2xx) or an error message on failure. Bypasses the system proxy.
   */
  private def proxyPost(serverUrl: String, path: String, body: String): IO[Either[String, Json]] =
    IO.blocking {
      // 阶段 1 收编（2026-12-02）：`OutboundHttpClients` 已退役，工厂在层内
      // `nebflow.net.HttpFaces`（outboundDirect15s：HTTP/1.1、直连、15s——语义同档）。
      val client = nebflow.net.HttpFaces.httpClient(nebflow.net.HttpFaces.outboundDirect15s)
      // proxy bypassed, 15 s connect. Previously built per call (device-flow
      // code/token/enroll) — now one memoized instance (D5, 2026-09-13; 阶段 1
      // 收编后单源在 `nebflow.net.HttpFaces`，per-policy memoized 语义保持).
      //
      // D1 — why HTTP/1.1 here, and what would flip it:
      //   · Evidence: this peer is the neblink-server, behind the SAME Caddy as
      //     NeblinkClient. The 2026-09-12 probe of that topology served 14/14
      //     requests 200 with ALPN=h2, 0 GOAWAY, 0 TLS alert, 5/5 TLS 1.3
      //     resumptions accepted ⇒ the old "HTTP/2 reuse + TLS 1.3 resumption
      //     clashes with Caddy" sentence has no support on this link; it was
      //     copied from the 2026-08-11 upstream (nginx/one-api) incident (42fd15b6
      //     self-describes it as "same TLS fix as 3773699b"). 未证 either way:
      //     the original symptom was intermittent and left no logs, so one
      //     green local window does not prove the trap absent.
      //   · Judge-red: a GOAWAY / closed-reset bucket on this non-idempotent
      //     POST in the outbound-failure counters, or a reproduced TLS alert,
      //     or same-window h2 p95 > h1 p95 × 1.2 (n ≥ 100/arm) — then re-review
      //     the pin (not before; no version decision moves on this evidence).
      val request = java.net.http.HttpRequest
        .newBuilder()
        .uri(java.net.URI.create(s"${serverUrl.stripSuffix("/")}$path"))
        .timeout(java.time.Duration.ofSeconds(15))
        .header("Content-Type", "application/json")
        .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body))
        .build()
      try
        val response = client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString())
        val status = response.statusCode()
        val respBody = response.body()
        if status >= 200 && status < 300 then
          parser.parse(respBody) match
            case Right(json) => Right(json)
            case Left(err) => Left(s"invalid JSON from server: ${err.message}")
        else
          // Surface the server's error message if it's JSON (e.g. authorization_pending).
          parser.parse(respBody) match
            case Right(json) =>
              json.hcursor.downField("error").as[String].toOption match
                case Some(errMsg) => Left(errMsg)
                case None => Left(s"HTTP $status")
            case Left(_) => Left(s"HTTP $status")
      catch case e: Exception => Left(e.getMessage)
      end try
    }.handleErrorWith(e => IO.pure(Left(e.getMessage)))

  // ── Headless password login (路径②) helpers ─────────────────────────────

  /**
   * Local brute-force dam for the headless login face (安全自查, 台账 #924):
   * per-remote-address FAILURE counter, in-memory fixed window, N failures
   * inside the window ⇒ deny (success resets). The face is loopback-only
   * ([[bootstrapGate]]), so this bounds a local runaway loop and future-
   * proofs the leg if exposure ever widens; it is NOT a substitute for the
   * provider's own anti-brute-force (tenant config — 只读边界, conclusions
   * in the 台账 #924 report). Shape mirrors the [[peerNonces]] precedent:
   * hand-rolled synchronized in-memory state, restart resets (fail-open).
   */
  private val loginRateGuard = new LoginRateGuard(maxFailures = 10, windowMs = 15L * 60L * 1000L)

  private final class LoginRateGuard(maxFailures: Int, windowMs: Long):
    private var state = Map.empty[String, (Int, Long)] // remote -> (failures, windowStartMs)

    /** Deny only when the CURRENT window already holds maxFailures. */
    def allow(key: String): IO[Boolean] = IO {
      synchronized {
        val now = System.currentTimeMillis()
        state.get(key) match
          case Some((n, start)) if now - start <= windowMs => n < maxFailures
          case _ => true // no history, or window expired (entry pruned lazily)
      }
    }

    def recordFailure(key: String): IO[Unit] = IO {
      synchronized {
        val now = System.currentTimeMillis()
        val next = state.get(key) match
          case Some((n, start)) if now - start <= windowMs => (n + 1, start)
          case _ => (1, now) // first failure, or new window
        state = state + (key -> next)
      }
    }

    def recordSuccess(key: String): IO[Unit] = IO {
      synchronized { state = state - key }
    }
  end LoginRateGuard

  /**
   * The dance + register + persist leg shared with the browser path. Every
   * provider/gateway failure lands on a STRUCTURED error body
   * `{error, code}` — the CLI's stable-code closed set keys off `code`.
   * 🔴 the log lines carry outcome codes only; `account`/`password` are
   * never logged, never echoed into an error body.
   */
  private def performHeadlessLogin(
    ms: NeblinkService,
    req: Request[IO],
    account: String,
    identifierType: String,
    password: String,
    takeover: Boolean = false
  )(using ctx: RestApiCtx): IO[Response[IO]] =
    import ctx.*

    val remoteKey = req.remoteAddr.fold("inproc")(_.toString)
    ms.neblinkConfig.map(_.effectiveLogto).flatMap {
      // Defensive parity with auth/start: effectiveLogto resolves via the
      // embedded default, so the unconfigured arms only fire if that
      // invariant changes.
      case None => NotFound(Json.obj("error" -> "logto-not-configured".asJson))
      case Some(lc) if lc.pkceClientId.isEmpty =>
        NotFound(Json.obj("error" -> "logto-not-configured".asJson))
      case Some(lc) =>
        val pkceClientId = lc.pkceClientId.getOrElse("")
        // Same loopback callback URI the browser path registers in
        // PkceLoginSession (AuthRoutes.loopbackCallbackUri is object-private;
        // the value is one line over ctx.gatewayPort — inline, don't widen).
        val loopbackCallbackUri = s"http://127.0.0.1:${ctx.gatewayPort}/auth/callback"
        neblinkServerUrl(None).flatMap {
          case None =>
            // 案 b①：无目标 ⇒ 零出站（不发起登录舞步，更不注册）。
            BadRequest(Json.obj("error" -> EnrollGuard.prodFallbackRefusalReason.asJson))
          case Some(serverUrl) =>
            LogtoPasswordFlow
              .signIn(LogtoPasswordFlow.jdkSend)(
                lc.endpoint,
                pkceClientId,
                loopbackCallbackUri,
                identifierType,
                account,
                password
              )
              .flatMap {
                case Left(LogtoPasswordFlow.Failure.InvalidCredentials) =>
                  loginRateGuard.recordFailure(remoteKey) *>
                    logger
                      .warn("headless login failed: invalid credentials")
                      .as(
                        Response[IO](Status.Unauthorized).withEntity(
                          Json.obj(
                            "error" -> "Invalid account or password".asJson,
                            "code" -> "invalid_credentials".asJson
                          )
                        )
                      )
                case Left(LogtoPasswordFlow.Failure.RateLimited) =>
                  loginRateGuard.recordFailure(remoteKey) *>
                    logger
                      .warn("headless login throttled by the provider")
                      .as(
                        Response[IO](Status.TooManyRequests).withEntity(
                          Json.obj("error" -> "Too many attempts, retry later".asJson, "code" -> "rate_limited".asJson)
                        )
                      )
                case Left(LogtoPasswordFlow.Failure.Transport(m)) =>
                  loginRateGuard.recordFailure(remoteKey) *>
                    logger
                      .warn(s"headless login transport failure")
                      .as(
                        Response[IO](Status.BadGateway)
                          .withEntity(Json.obj("error" -> m.asJson, "code" -> "transport_failed".asJson))
                      )
                case Left(LogtoPasswordFlow.Failure.Protocol(step, code, m)) =>
                  loginRateGuard.recordFailure(remoteKey) *>
                    logger
                      .warn(s"headless login protocol failure at $step (code=$code): $m")
                      .as(
                        Response[IO](Status.BadGateway).withEntity(
                          Json.obj("error" -> m.asJson, "code" -> "protocol_error".asJson, "step" -> step.asJson)
                        )
                      )
                case Right(tokens) =>
                  val incomingSub = tokens.idToken.flatMap(t =>
                    LogtoAuthCode
                      .decodeIdTokenClaims(t, Seq("sub"))
                      .get("sub")
                      .map(_.trim)
                      .filter(_.nonEmpty)
                  )
                  DeviceCredential.readAccountSubOnly.flatMap { existing =>
                    val accountRefusal = DeviceCredential
                      .accountRefusal(existing, incomingSub)
                      .orElse(
                        NeblinkEnrollment
                          .accountCutoverRefusal(
                            nebflow.core.root.RootLadder.current,
                            incomingSub,
                            explicit = true
                          )
                          .map(_ => "account-mismatch")
                      )
                    accountRefusal match
                      case Some(reason) =>
                        val activeOwner = existing.toOption.flatten.orElse {
                          nebflow.core.root.RootLadder.current match
                            case nebflow.core.root.RootLayer.Account(_, owner, _) => Some(owner)
                            case _ => None
                        }
                        val msg = activeOwner match
                          case Some(acct) =>
                            s"Currently running as '$acct'; switch accounts with 'stand account switch', or run 'stand logout' first"
                          case None =>
                            "This machine is signed in as another account; switch accounts with 'stand account switch', or run 'stand logout' first"
                        logger.warn(s"headless login refused: $reason") *>
                          Conflict(
                            Json.obj(
                              "error" -> msg.asJson,
                              "code" -> "account_switch_requires_logout".asJson
                            )
                          )
                      case None =>
                        ms.identity.flatMap { identity =>
                          LogtoTransport
                            .register(LogtoTransport.jdkSend)(
                              serverUrl,
                              tokens.accessToken,
                              identity.deviceId,
                              identity.deviceName,
                              identity.platform,
                              DeviceIdentity.machineFingerprint(),
                              takeover
                            )
                            .flatMap {
                              case Right(enrollJson) =>
                                loginRateGuard.recordSuccess(remoteKey) *>
                                  logger.info("headless login: registered, completing enrollment") *>
                                  completeDeviceEnrollment(
                                    ms,
                                    serverUrl,
                                    enrollJson,
                                    tokens.refreshToken,
                                    tokens.idToken,
                                    explicitUserAction = true,
                                    takeover = takeover
                                  )
                              case Left(rejection) =>
                                loginRateGuard.recordFailure(remoteKey) *>
                                  logger.warn(
                                    s"headless login register failed: status=${rejection.status}, " +
                                      s"reason=${rejection.reason.getOrElse("-")}"
                                  ) *>
                                  BadRequest(
                                    Json.obj(
                                      "error" -> rejection.message.asJson,
                                      "code" -> rejection.reason.getOrElse("register_failed").asJson
                                    )
                                  )
                            }
                        }
                  }
              }
        }
    }
  end performHeadlessLogin

end NeblinkRoutes
