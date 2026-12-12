package nebflow.neblink.core

import cats.effect.{Deferred, IO, Ref}
import io.circe.*
import io.circe.generic.semiauto.*
import io.circe.parser.decode
import io.circe.syntax.*
import nebflow.core.NeblinkClientPort
import nebflow.neblink.attachment.*
import nebflow.neblink.identity.*
import nebflow.neblink.logto.*
import nebflow.neblink.misc.*
import nebflow.neblink.relay.{PresenceCandidateProbe, *}
import nebflow.neblink.social.*
import nebflow.shared.{DeviceMail, NebflowLogger, RelayMailResult, TransferContract}

import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.net.{NetworkInterface, URI}

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** NebLink Server configuration. */
case class NeblinkServerConfig(
  url: String, // e.g. "http://192.168.1.200:9090"
  networkId: String,
  secret: String,
  /**
   * Long-lived per-device credential (pairing-code enrollment). When present,
   * the client authenticates via `/api/device/session` instead of the legacy
   * shared-secret `/api/device/login`.
   */
  deviceToken: Option[String] = None
)

object NeblinkServerConfig:
  given Encoder[NeblinkServerConfig] = deriveEncoder

  given Decoder[NeblinkServerConfig] = Decoder.instance { c =>
    for
      url <- c.downField("url").as[Option[String]].flatMap {
        case Some(u) => Right(u)
        case None => c.downField("server").as[String] // backward compat
      }
      networkId <- c.downField("networkId").as[String]
      secret <- c.downField("secret").as[Option[String]].map(_.getOrElse(""))
      deviceToken <- c.downField("deviceToken").as[Option[String]]
    yield NeblinkServerConfig(url, networkId, secret, deviceToken)
  }

// ===== Internal types (matching NebLink Server's JSON response format) =====

private[neblink] case class NeblinkEndpoint(address: String, port: Int, kind: String, label: String = "")

private[neblink] case class NeblinkPeerInfo(
  deviceId: String,
  deviceName: String,
  platform: String,
  endpoints: List[NeblinkEndpoint],
  online: Boolean
)

private case class LoginResponse(token: String, networkId: String, deviceId: String, peers: List[NeblinkPeerInfo])
// private[neblink]（M3 ③）：线解码对齐 spec 直接消费该 wire 类型（防字段漂移的
// 验收面）——包内可见，包外仍不可见。
private[neblink] case class HeartbeatResponse(peers: List[NeblinkPeerInfo], update: Option[NeblinkUpdateTarget])

/**
 * 心跳响应里的更新挂账提示（统一更新系统 M3 ③，DESIGN §7 pull-on-online）：
 * link-server 把网络的 update_target 搭心跳响应下发（`update.target`），**仅对未
 * 收敛设备出现**（已收敛设备连 `update` 键都没有）。字段名与 link-server M2
 * `UpdateTargetView` 逐字对齐（serde camelCase：`manifestUrl` / `publishedAt`，
 * 防漂移）；`manifestUrl` 为账面专用——engine 自动采纳的 target 为空，此时引擎
 * 用自己配置的 manifest 地址（DESIGN §7.1）。
 */
final case class NeblinkUpdateTarget(
  version: String,
  build: Option[String],
  channel: String,
  manifestUrl: Option[String],
  publishedAt: Option[String]
)

/** 心跳结果：对端列表 + 可选更新挂账（M3 ③收敛闭环的入口载荷）。 */
final case class HeartbeatOutcome(peers: List[NeblinkPeerInfo], updateTarget: Option[NeblinkUpdateTarget])

// ===== Circe Decoders =====

object NeblinkCodecs:

  given Decoder[NeblinkEndpoint] = Decoder.instance { c =>
    for
      address <- c.downField("address").as[String]
      port <- c.downField("port").as[Int]
      kind <- c.downField("kind").as[String]
      label <- c.downField("label").as[Option[String]].map(_.getOrElse(""))
    yield NeblinkEndpoint(address, port, kind, label)
  }

  given Decoder[NeblinkPeerInfo] = Decoder.instance { c =>
    for
      deviceId <- c.downField("deviceId").as[String]
      deviceName <- c.downField("deviceName").as[String]
      platform <- c.downField("platform").as[String]
      endpoints <- c.downField("endpoints").as[Option[List[NeblinkEndpoint]]].map(_.getOrElse(Nil))
      online <- c.downField("online").as[Option[Boolean]].map(_.getOrElse(true))
    yield NeblinkPeerInfo(deviceId, deviceName, platform, endpoints, online)
  }

  given Decoder[LoginResponse] = Decoder.instance { c =>
    for
      token <- c.downField("token").as[String]
      networkId <- c.downField("networkId").as[String]
      deviceId <- c.downField("deviceId").as[String]
      peers <- c.downField("peers").as[Option[List[NeblinkPeerInfo]]].map(_.getOrElse(Nil))
    yield LoginResponse(token, networkId, deviceId, peers)
  }

  given Decoder[NeblinkUpdateTarget] = Decoder.instance { c =>
    for
      version <- c.downField("version").as[String]
      build <- c.downField("build").as[Option[String]]
      channel <- c.downField("channel").as[Option[String]].map(_.getOrElse("stable"))
      manifestUrl <- c.downField("manifestUrl").as[Option[String]]
      publishedAt <- c.downField("publishedAt").as[Option[String]]
    yield NeblinkUpdateTarget(version, build, channel, manifestUrl, publishedAt)
  }

  given Decoder[HeartbeatResponse] = Decoder.instance { c =>
    c.downField("peers").as[Option[List[NeblinkPeerInfo]]].map(_.getOrElse(Nil)).map { peers =>
      // 统一更新系统 M3 ③：update.target 仅对未收敛设备出现（additive 字段，
      // 旧 server 无此键 ⇒ None）。宽容解码：**挂账畸形（如 version 缺失）⇒ 折
      // None，绝不拖垮整条心跳**（收账失败 ≠ 心跳失败——名册同步是主业务）。
      val update = c.downField("update").downField("target").as[NeblinkUpdateTarget].toOption
      HeartbeatResponse(peers, update)
    }
  }
end NeblinkCodecs

import NeblinkCodecs.{given, *}
import FriendCodecs.{given, *}
import nebflow.shared.{FriendListResponse, GroupSummary, PeerInfo}

/**
 * Client for the NebLink Server.
 * Handles device login, periodic heartbeat, and peer discovery.
 * NebLink Server is the discovery mechanism.
 *
 * @param onDeviceTokenRejected Logto silent re-login hook (stage 2): invoked
 *   when the server rejects the long-lived deviceToken on the **credential leg**
 *   (`POST /api/device/session`) — HTTP 401, or the credential-family 403
 *   `{"error":"Invalid device credential"}` (kaiauth 修法批 ①; the 401-only
 *   gate was the structural hole that made automatic recovery impossible).
 *   Performs refresh_token → register → persist + hot-swap
 *   and returns the NEW device token; the client swaps it in and retries the
 *   login ONCE. None (no hook) or a None result surfaces the original error —
 *   the frontend then prompts a fresh login.
 * @param identity Device identity source for the API-level session self-heal
 *   (2026-09-10 friend-search incident): withSession requests that hit a
 *   server-side auth rejection (401, or the "Missing or invalid token" 403 —
 *   one-live-session-per-(device,network) kicks the session on every fresh
 *   login/enrollment on this device) trigger ONE silent re-login + replay.
 *   None disables the heal (tests / pure-transport construction sites).
 * @param autoLoginParked 踢下线停摆位的**自动登录门**（2026-09-14 踢旧批 r2，
 *   作者 17:07 裁定 C+B·客户端一刀）。默认 `IO.pure(false)`（未停摆 ⇒ 零行为变化）。
 *   生产装配点传 `IO(ms.kickParked)`。停摆期本客户端**不发任何登录/会话交换请求**
 *   ——被服务端 `disconnect` 踢下线后，自动重登录会连带触发服务端 register
 *   （kick-on-re-enroll），那正是复核位判 fail 的那条腿。唯一解除口 = 用户显式登录
 *   （`NeblinkEnrollment.persist(explicitUserAction = true)` 清停摆位）。
 * @param onSessionMinted relay-honest 批（2026-10-20）A 修的**凭据腿收口钩**：
 *   每次 `POST /api/device/login|session` 成功（= 一次设备会话铸造）之后**无条件**
 *   发出的「确保 relay 隧道在跑」信号（生产装配点传 `NeblinkService.ensureRelayTunnel`
 *   —— 凭据 / silent-relogin / enrollment 三条腿统一收口到这一处 ensure，本客户端
 *   不做任何自行判断）。修前缺口：登出 `stop()` 掉隧道后，只有 enrollment /
 *   silent-relogin 腿（经 `NeblinkEnrollment.persistCredential`）会 ensure 重启；
 *   **凭据腿**只恢复 device session（只写 `sessionToken`），隧道从此没有任何重启
 *   触发器 ⇒ 门户永久判 relay 不可达。幂等性由单一 ensure 自带（信号量串行 +
 *   隧道 CAS 单飞）；钩子失败绝不影响登录结果。默认 None = 测试/纯传输装配点零
 *   行为变化。
 */
/**
 * E3 下载响应（4b 腿 A-3）：**状态码 + 原始字节 + 两个透传头**。
 *
 * 设计要点：非 2xx **不折叠成 `Left`** —— 410 `attachment_expired` / 404
 * `attachment_not_found` / 403 `not_friends` 是**三个语义不同的可判读态**
 * （§B.7 ③ 要求「已过期」与「下载失败」在客户端**可区分**），折叠会把它们
 * 压成一个「失败」。
 *
 * 已知代价（如实登记）：字节**整件进内存**（`BodyHandlers.ofByteArray()`）—— 4b 腿 A
 * 立项时上限 = 100,000,000 B，该代价按 100 MB 级登记并接受。
 *
 * 🔴 **上限升到 1024 MB = 1 GiB 后本代价放大 10.7 倍，已不再可接受**（2026-09-14
 * 附件上限批 r2 实测登记，**本批未改此腿**）：一次 1 GiB 附件的 E3 下载会在堆里
 * 一次分配 ≈1 GiB（`Array[Byte]`），叠加 `RestApiRoutes` 的 `Stream.emits(fetch.bytes)`
 * 还会再留一份引用。
 *
 * 推导前提复核（宿主保护第一期 2026-12-02，`JvmHeapPlan` 落地后）：
 *  - 旧文前提「宿主堆 = dev 面 `MaxRAMPercentage=12.5` ⇒ 2 GB；产品面无上限无看门狗」
 *    已失效——发行面现由产品内单点 `JvmHeapPlan` 拼装：自动档 `clamp(12.5%, 1, 4) GiB`
 *    + `-XX:+ExitOnOutOfMemoryError` 默认开 + 守护默认在岗（feat/hostprotect-guard）。
 *    「OOM = 硬退出且有人拉起」这半句从 dev 专属变成产品语义，前提**成立**。
 *  - 但**结构性风险未消**：自动档上限 4 GiB 时，1 GiB 单发分配 ≈ 堆的 25%（叠加
 *    emits 引用 ≈ 50%）仍是最大单点；作者开发机若按 `jvm.heapPercent=90` 放开
 *    （64 GiB ⇒ ≈57 GB 堆）则余量充足。结论不变：**流式落盘仍是正修**，登记为
 *    后续项；本复核只改「推导前提」的描述，不改任何行为。
 *  **修复方向（未实施，交下一批）**：E3 改流式落盘（`BodyHandlers.ofFile` /
 * 分块 GET），`AttachmentFetch` 由 `bytes: Array[Byte]` 换成临时文件句柄 + 响应
 * 完成即删；或对**好友下载腿**单列一个内存可承载的上限（与作者给定数解耦）。
 * 详见报告 `.nebflow/reports/20260914_dropbox-attach-fix-impl2-r2.md` 的开放项。
 */
case class AttachmentFetch(
  status: Int,
  bytes: Array[Byte],
  contentDisposition: Option[String] = None,
  sha256Header: Option[String] = None
)

/**
 * 统一传输幂等续传（§3.1/§3.3）：**保留响应头**的传输响应面 —— E1 幂等缝专用。
 *
 * 为什么需要它：既有 [[NeblinkClient.sendRequest]] 缝把非 2xx 折叠成
 * `Left("HTTP <code>: <body>")` 字符串、把 2xx 折叠成裸 body —— 两个方向都**丢掉
 * 响应头**，而能力明示头 `X-Transfer-Capabilities` 恰恰必须从**成功与错误两种
 * 响应**上都能读到（503 带能力头 = "服务端支持但暂不可用"，正是同键重试的许可）。
 * 本面保持状态码/体不折叠（判读权交调用方），头键统一小写化存取。
 */
final case class TransportReply(
  status: Int,
  body: String,
  headersLower: Map[String, String]
):
  def firstHeader(name: String): Option[String] = headersLower.get(name.toLowerCase)

/** E1 幂等缝的应答（2xx）：体 JSON + 能力明示原文（缺席 = None）。 */
final case class AttachmentCreateReply(
  json: io.circe.Json,
  transferCapabilities: Option[String]
)

/** E1 幂等缝的失败：既有左值文本形态逐字保留（`HTTP <code>: <body>`）+ 能力读点。 */
final case class AttachmentCreateErr(
  text: String,
  status: Option[Int],
  transferCapabilities: Option[String]
)

// 严格DAG第⑥步第二批裁定(2026-09-27,R8):RelayMailResult 整块自本处剪出下沉
// nebflow.shared(承载件 shared/PeerModels.scala);本包内与 core 侧引用改经
// import nebflow.shared.RelayMailResult(逐字)。

class NeblinkClient(
  config: NeblinkServerConfig,
  serverPort: Int,
  onDeviceTokenRejected: Option[IO[Option[String]]] = None,
  identity: Option[IO[DeviceIdentity]] = None,
  autoLoginParked: IO[Boolean] = IO.pure(false),
  onSessionMinted: Option[IO[Unit]] = None,
  /**
   * 凭据族拒收的**上报表**（2026-11-26 批 ③ 真机往返补丁）。
   *
   * 真机实测（生产 `neblink.nebflow.space`，镜像 `d9b5cff`）：服务端 `DELETE
   * /api/network/{n}/devices/{d}` 之后**不发 `disconnect` 帧**——relay WS 被直接关掉，
   * 下一次升级/交换只回 `403 {"error":"Invalid or expired token"}`。因此把吊销判定
   * 只挂在「收到 `disconnect` 帧」这一条腿上，真机永远不会触发（`device.json` 留存、
   * `loggedIn` 仍为 true，只多了 `authRejected`）。
   *
   * 本钩子是那条缺失的接缝：凭据族拒收（401/403 on the credential leg）发生时**上报**
   * 给服务层，由它跑既有的证据判定（[NeblinkService.reportServerDisconnect] →
   * 一次 `proveSessionExchange`：仍能换 ⇒ 只是被顶掉的旧会话，保留凭据；换不动 ⇒
   * 真吊销 ⇒ 清凭据 + 停摆）。
   *
   * 🔴 只在 `allowRelogin = true` 的主登录腿触发（即本类里凭据族拒收的唯一收口点）：
   * 证据交换本身走 `allowRelogin = false` ⇒ 钩子不会自我递归。
   */
  onCredentialRejected: Option[IO[Unit]] = None,
  /**
   * 统一传输幂等续传（`unified-transfer-idempotency` §5.3 双端验收）：
   * **测试/子进程验收驱动专用**的会话令牌注入缝 —— 生产恒 `None`（登录链仍是
   * `sessionToken` 的唯一写点）。双端验收里驱动进程拿不到真实 enroll 流程，它
   * 用服务端自持的 `NEBFLOW_JWT_SECRET` 铸 HS256 用户 JWT 直灌此缝，其余传输面
   * （真 HTTP、真 E1/E2）不受影响。
   */
  sessionTokenOverride: Option[String] = None
) extends NeblinkClientPort
    with CloudSyncTransport:
  private val logger = NebflowLogger.forName("nebflow.neblink.client")

  // HTTP client: force HTTP/1.1 and bypass system proxy (direct LAN/WAN access).
  //
  // ── D1: why HTTP/1.1 here — evidence, then judge-red ──────────────────────
  // The sentence that used to stand here ("HTTP/2 connection-reuse + TLS 1.3
  // session resumption clash with the Caddy reverse proxy … connect timeouts /
  // bad_record_mac TLS alerts") was a causal claim with **no evidence bound to
  // it**, copied verbatim into 8 sites.
  //
  // Evidence (2026-09-12 read-only probe of this exact topology, Caddy in
  // front of neblink.nebflow.space): the default version (i.e. h2, ALPN=h2
  // signed by this Caddy) served 14/14 requests 200 with 0 GOAWAY and 0 TLS
  // alert, TLS 1.3 ticket resumption was accepted 5/5, and the connection
  // reuse boundary measured (28.6 s, 32.8 s]. Source chain: the neblink pin
  // landed as 42fd15b6, whose own message says "same TLS fix as 3773699b" —
  // i.e. it is an analogy carried over from the 2026-08-11 upstream LLM gateway
  // (nginx/one-api style reverse proxy), not a reproduction here.
  // 未证 (both directions): the original failure was intermittent and no log
  // of it survives, so a green local window does NOT prove the trap is absent
  // — it only says "not triggered here, in this window, on this JDK build".
  //
  // Judge-red (any one ⇒ reopen the pin + a rollback review; until then
  // 阶段 1 收编（2026-12-02）：构造进层（`HttpFaces.httpClient`，per-policy
  // memoized 单例语义同改前的 `private val`）。HTTP/1.1 stays and no h1/h2 decision
  // moves)：
  //   ① the outbound-failure buckets logged by sendRequestTimed report
  //      IOException(GOAWAY) or IOException(closed/reset) on a non-idempotent
  //      POST (those are never retried);
  //   ② bad_record_mac or any TLS alert reproduces against this topology;
  //   ③ a same-window h1-vs-h2 comparison (n ≥ 100 per arm) shows h2 p95 >
  //      h1 p95 × 1.2.
  // 直连面：改前挂 `OutboundHttpClients.directOrFallbackProxySelector`（部署 JVM
  // 死路 ⇒ 恒直连），层内 `Bypass`（`of(null)`）行为逐字节一致。
  private val httpClient = nebflow.net.HttpFaces.httpClient(
    nebflow.net.HttpPolicy("neblink-link-client", 15.seconds)
  )

  @volatile private var sessionToken: Option[String] = sessionTokenOverride

  /**
   * 统一传输幂等续传（§3.3 #2）：本进程内「亲眼见过」该服务端的
   * `X-Transfer-Capabilities` 幂等能力明示。置位点 = [[createAttachmentIdempotent]]
   * 的**每一条**E1 响应（成功与错误都算——503 带能力头同样证明服务端支持，只是
   * 暂时不可用）。跨进程持久化由 [[nebflow.neblink.attachment.UploadOpKeyStore]]
   * 的能力账本承担（24 h 有效性），本旗标只覆盖进程内。
   */
  @volatile private var e1IdempotencyAdvertised: Boolean = false

  /** E1 幂等能力是否已被本进程（或构造注入）证实。 */
  def e1IdempotencyCapabilityKnown: Boolean = e1IdempotencyAdvertised

  /** 本端点的服务端 origin（账本按 origin 记能力证据；[[config]] 对外只读这一个字段）。 */
  def serverOrigin: String = config.url

  /** C1: own `/24` prefixes from the last [[detectLocalEndpoints]] run (see [[localPrefixes]]). */
  @volatile private var cachedLocalPrefixes: Set[String] = Set.empty

  /**
   * Active long-lived device credential — starts from config, replaced by
   * the silent re-login hook when the server rejects the old one.
   */
  @volatile private var activeDeviceToken: Option[String] = config.deviceToken

  /** Expose current session token for NeblinkRelayTunnel (live read on each reconnect). */
  def currentSessionToken: Option[String] = sessionToken

  /**
   * Detect local IPv4 addresses for endpoint reporting to the NebLink Server.
   *
   * Filters out virtual NICs (Hyper-V, WSL2, Docker, VMware, VirtualBox) whose
   * addresses are unreachable from the real LAN — e.g. `192.0.2.10` on a
   * Windows `vEthernet (WSL)` adapter. If filtering would remove every
   * endpoint, falls back to the unfiltered list so P2P still has a chance.
   *
   * C1 (2026-09-11 P2P 直连修复批): also labels each endpoint with a `kind`
   * (`tailscale` for `100.64.0.0/10`, else `lan`) and the NIC name, and caches
   * our own `/24` prefixes so inbound namelists can be preference-ordered
   * without re-enumerating NICs. `NeblinkEndpoint` already carried `kind`/`label`
   * — no protocol change (方案 §3.3, 与 `updateTrustedIps` 全端点口径一致).
   */
  def detectLocalEndpoints: IO[List[NeblinkEndpoint]] = IO.blocking {
    try
      val allNics = NetworkInterface.getNetworkInterfaces.asScala.toList
        .filter(_.isUp)
        .filterNot(_.isLoopback)

      def toEndpoints(nics: List[NetworkInterface]): List[NeblinkEndpoint] =
        nics.flatMap { nic =>
          val label = Option(nic.getDisplayName).filter(_.nonEmpty).orElse(Option(nic.getName)).getOrElse("")
          nic.getInetAddresses.asScala.toList
            // IPv6 优先批（2026-11-04）：改前只取 `Inet4Address`，双栈主机的 v6 面整条被
            // 丢掉（对端在有 v6 的链路上只能看到一条 v4 候选）。现在 v4/v6 都收，由
            // `PresenceCandidateProbe.preferV6` 统一排序（v6 优先、v4 必留槽）。
            // 判据边界（别把 v6 塞进只认 v4 的地方）：
            //   - `EndpointPreference.subnet24` / `DialBudget.isPrivateOrLoopbackHost` 只认
            //     v4 字面量 ⇒ v6 天然落到 `rank 2` / `Other` 档，不会被当成「同网段」；
            //   - 候选 URL 一律经 `EndpointPreference.urlOf` 拼装（v6 自动加方括号）；
            //   - **信任 IP 面（`peerAddresses` → `updateTrustedIps`）保持 v4 专属**——那里
            //     是「连接源地址字符串精确匹配」，全仓没有 v6 文本规范化，塞进去只会制造
            //     「同一地址两种写法」的假阴性。
            .filter(addr => addr.isInstanceOf[java.net.Inet4Address] || addr.isInstanceOf[java.net.Inet6Address])
            .map(addr => NeblinkEndpoint(addr.getHostAddress, serverPort, classifyKind(addr.getHostAddress), label))
        }

      val physical = allNics.filterNot(isLikelyVirtualNic)
      val preferred = toEndpoints(physical)
      val raw = if preferred.nonEmpty then preferred else toEndpoints(allNics) // never lose all endpoints
      // 上报面卫生（presence-direct 批 C-3）：丢链路本地/未指定/组播地址、丢隧道网卡的非 tailnet
      // 地址、去重、封顶 4 条；过滤后为空则原样返回 ⇒ 永不失去全部候选。保序，排序权仍在 EndpointPreference。
      // IPv6 优先（本批）：在卫生过滤**之前**把 v6 提到前面，且**永远给 v4 留槽位**（见 preferV6）。
      val chosen = PresenceCandidateProbe.sanitizeReported(PresenceCandidateProbe.preferV6(raw))
      cachedLocalPrefixes = EndpointPreference.localPrefixesOf(chosen.map(_.address))
      chosen
    catch case _: Exception => Nil
  }

  /** C1 地址口径 (§3.3): `100.64/10` 与 v6 ULA `fd7a:115c:a1e0::/48` ⇒ `tailscale`，其余 ⇒ `lan`。 */
  private def classifyKind(address: String): String =
    if EndpointPreference.isTailscaleHost(address) || EndpointPreference.isTailnetV6(address) then "tailscale"
    else "lan"

  /**
   * Local `/24` prefixes seen by the most recent [[detectLocalEndpoints]] run.
   *
   * Both caller paths that produce a namelist run it first — `login`
   * (`doLogin` detects when the caller passes no endpoints) and `heartbeat`
   * (re-detects every beat) — so this is warm by the time
   * [[toNeblinkPeers]] maps a server response.
   */
  def localPrefixes: Set[String] = cachedLocalPrefixes

  /**
   * Heuristic virtual-NIC detector. `NetworkInterface.isVirtual()` is
   * unreliable across OSes (returns false for Hyper-V/WSL on Windows), so we
   * combine it with name-pattern matching against the common virtual adapter
   * display names. Conservative: only flags well-known virtual markers.
   */
  private def isLikelyVirtualNic(nic: NetworkInterface): Boolean =
    val names = Seq(nic.getDisplayName, nic.getName).map(n => Option(n).getOrElse("").toLowerCase)
    val virtualMarkers =
      Seq("virtual", "vethernet", "vmware", "docker", "wsl", "hyper-v", "virtualbox", "loopback pseudo")
    nic.isVirtual || names.exists(n => virtualMarkers.exists(n.contains))

  /**
   * Login to NebLink Server. Stores session token. Returns initial peer list.
   *
   * If a per-device credential (`deviceToken`) is configured (pairing-code
   * enrollment), authenticates via `/api/device/session`. Otherwise falls
   * back to the legacy shared-secret `/api/device/login`.
   */
  def login(
    deviceId: String,
    deviceName: String,
    platform: String,
    endpoints: List[NeblinkEndpoint]
  ): IO[Either[String, List[NeblinkPeerInfo]]] =
    doLogin(deviceId, deviceName, platform, endpoints, allowRelogin = true)

  private def doLogin(
    deviceId: String,
    deviceName: String,
    platform: String,
    endpoints: List[NeblinkEndpoint],
    allowRelogin: Boolean
  ): IO[Either[String, List[NeblinkPeerInfo]]] =
    autoLoginBlocked("login").flatMap {
      case Some(refused) => IO.pure(Left(refused))
      case None =>
        doLoginUnparked(deviceId, deviceName, platform, endpoints, allowRelogin)
    }

  /**
   * 踢下线停摆门（2026-09-14 踢旧批 r2）——**自动登录入口的公共前置**。
   *
   * 返回 `Some(err)` = 停摆中，调用方必须原样返回该错误（**零 HTTP 请求**）；
   * `None` = 未停摆，照常走原路径。
   *
   * 为什么门必须比「persist 失败」更深一层：服务端 register 里的
   * kick-on-re-enroll 发生在**客户端 persist 之前**（`LogtoSilentRelogin` 的
   * `.register` 先于 `NeblinkEnrollment.persist`）⇒ 只堵 persist / 只堵隧道，
   * 被踢端照样每 ~24s（心跳周期）把 register 打到服务端。本门挡住的是
   * **登录/会话交换本身**，register 因此没有机会起飞（第二道门在
   * `LogtoSilentRelogin.refreshAndRegister`，那是 register 的最近前驱）。
   *
   * 调用面（列全，全为自动路径）：`login` ← `discover`（心跳失效后的 re-login）
   * 与 `silentRelogin`（API/隧道自愈）。用户显式登录不经过本客户端
   * （`POST /api/neblink/auth/start` → PKCE 回环 → `RestApiRoutes.handleAuthCallback`
   * → `LogtoTransport.register`，与 `NeblinkClient` 无关）。
   *
   * `entry` 只用于日志归因（哪个消费者发现停摆），不参与判定。
   */
  private def autoLoginBlocked(entry: String): IO[Option[String]] =
    autoLoginParked.flatMap {
      case false => IO.pure(None)
      case true =>
        logger
          .warn(
            s"NebLink auto-login suppressed [$entry]: this device was signed out elsewhere " +
              "(server-forced disconnect) — waiting for an explicit user login"
          )
          .as(Some(NeblinkClient.KickParkedAutoLoginRefusal))
    }

  private def doLoginUnparked(
    deviceId: String,
    deviceName: String,
    platform: String,
    endpoints: List[NeblinkEndpoint],
    allowRelogin: Boolean
  ): IO[Either[String, List[NeblinkPeerInfo]]] =
    for
      localEndpoints <- if endpoints.isEmpty then detectLocalEndpoints else IO.pure(endpoints)
      endpointJson = localEndpoints.map { e =>
        Json.obj(
          "address" -> e.address.asJson,
          "port" -> e.port.asJson,
          "kind" -> e.kind.asJson
        )
      }
      // Choose path + body based on whether we have a device credential.
      //
      // 🔴 `deviceTokenAtAttempt` 是**判据的调用面锚**（kaiauth 修法批 ①，2026-09-16）：
      // 下面 `reloginAllowed(..., credentialLeg)` 靠它区分「本次失败发生在哪条腿」——
      // `Some` = `/api/device/session`（**凭据腿**，服务端唯一以 403
      // `{"error":"Invalid device credential"}` 作答的腿，跨仓只读
      // `neblink-server/src/routes.rs:1366-1379`）；`None` = legacy
      // `/api/device/login`（共享秘密腿，其失败同样是 403，但**不属**凭据族）。
      // 逐拍现读一次、两条腿共用同一读数 ⇒ 判据与实际发出的请求**必然同源**。
      deviceTokenAtAttempt = activeDeviceToken
      credentialLeg = deviceTokenAtAttempt.isDefined
      (path, body) = deviceTokenAtAttempt match
        case Some(token) =>
          (
            Protocol.DeviceApi.session,
            Json
              .obj(
                "networkId" -> config.networkId.asJson,
                "deviceId" -> deviceId.asJson,
                "deviceToken" -> token.asJson,
                "deviceName" -> deviceName.asJson,
                "platform" -> platform.asJson,
                "endpoints" -> endpointJson.asJson
              )
              .noSpaces
          )
        case None =>
          (
            Protocol.DeviceApi.login,
            Json
              .obj(
                "networkId" -> config.networkId.asJson,
                "secret" -> config.secret.asJson,
                "deviceId" -> deviceId.asJson,
                "deviceName" -> deviceName.asJson,
                "platform" -> platform.asJson,
                "endpoints" -> endpointJson.asJson
              )
              .noSpaces
          )
      result <- sendRequest("POST", s"${config.url}$path", body, None).flatMap {
        case Right(respBody) =>
          decode[LoginResponse](respBody) match
            case Right(login) =>
              IO { sessionToken = Some(login.token) } *>
                logger.info(s"Logged into NebLink Server: ${login.peers.size} peer(s)") *>
                // 🔴 relay-honest 批（2026-10-20）A 修 —— 会话铸造后的**唯一收口点**：
                // 每次成功的设备登录/会话交换（本分支是全类唯一的 sessionToken 写点）
                // 都**无条件**发一次「确保 relay 隧道在跑」。不做任何「要不要发」的腿内
                // 判断（幂等由单一 ensure 自带）；钩子失败只留一行 WARN，**绝不**改变
                // 登录结果（凭据腿的职责仍是恢复 device session，隧道复活是它顺带的
                // 通知义务，不是它的新前置条件）。
                onSessionMinted
                  .fold(IO.unit)(
                    _.handleErrorWith(e =>
                      logger.warn(
                        "relay tunnel ensure after session mint failed (login result unaffected): " +
                          e.getClass.getSimpleName
                      )
                    )
                  )
                  .as(Right(login.peers))
            case Left(err) =>
              logger
                .warn(s"NebLink Server login decode error: ${err.getMessage}")
                .as(Left(s"Decode error: ${err.getMessage}"))
        // Stage 2: the server rejected the long-lived deviceToken (revoked /
        // rotated out) — attempt ONE silent Logto re-login, then retry the
        // session exchange with the fresh token. NeblinkClient.reloginAllowed
        // is the ONLY route to the hook: the retry call passes
        // `allowRelogin = false`, so a repeated 401 can never re-enter the
        // hook (single-shot anti-loop guarantee — spec'd + mutation-nailed in
        // NeblinkClientReloginSpec; an unbounded loop would re-send the login
        // and re-run the refresh-token rotation forever).
        //
        // 🔴 认入面**含凭据族 403**（kaiauth 修法批 ①，2026-09-16 作者「治本」已批）：
        // 修前只认 `HTTP 401`，而服务端踢出语义（凭据被新注册覆盖 / 无凭据行）恰恰是
        // `/api/device/session` 的 **403** ⇒ 自愈腿整条够不着（诊断报告 §1-Q3：
        // 「403 不进任何自愈闸 ⇒ 自动重登与重启都不换新凭据」）。判据的**结构性锚 =
        // 调用面**（`credentialLeg`，见上方绑定），403 与业务 403 天然不交叉：
        // 业务 403（`not_blocker` / `not_friend`）只出现在 `withSession` 的 API 面，
        // 那条腿走 `sessionRecoverable`（要求 body 含 `token`），**不经过本判据**。
        case Left(err) =>
          if NeblinkClient.reloginAllowed(err, allowRelogin, credentialLeg) then
            // 凭据族拒收 = 真值已变（被吊销或被顶掉），无论本腿能否自愈都要**上报一次**
            // （真机往返补丁：吊销后服务端只给 403，不给 disconnect 帧 ⇒ 这是唯一接缝）。
            // 上报失败不改变本腿结果（登录结果照旧由 token 决定）。
            val report = onCredentialRejected.fold(IO.unit)(
              _.handleErrorWith(e =>
                logger.debug(
                  s"credential-rejected report failed (login result unaffected): ${e.getClass.getSimpleName}"
                )
              )
            )
            report *>
              (onDeviceTokenRejected match
                case None => IO.pure(Left(err))
                case Some(hook) =>
                  logger.info("Device token rejected by NebLink Server — attempting Logto silent re-login") *>
                    hook.flatMap { newToken =>
                      NeblinkClient.reloginOutcome(newToken, err) match
                        case Right(fresh) =>
                          IO { activeDeviceToken = Some(fresh) } *>
                            doLogin(deviceId, deviceName, platform, endpoints, allowRelogin = false)
                        case Left(original) =>
                          logger
                            .warn("Logto silent re-login unavailable — surfacing login required")
                            .as(Left(original))
                    })
          else IO.pure(Left(err))
      }
    yield result

  /**
   * Send heartbeat and get updated peer list. Requires prior login.
   *
   * Re-detects local endpoints on every heartbeat so the server sees our current
   * IP — after a network change (e.g. laptop moved to a different Wi-Fi), the
   * server's stored address becomes stale and peers can't reach us via P2P.
   * Including endpoints in the body lets the server update our address even
   * when it doesn't change (idempotent).
   * 统一更新系统 M3 ③：返回体从裸对端列表升级为 [[HeartbeatOutcome]]（对端列表 +
   * 可选更新挂账 update.target）——旧 server 无 update 键 ⇒ None，零回归。
   */
  def heartbeat: IO[Either[String, HeartbeatOutcome]] =
    sessionToken match
      case None => IO.pure(Left("Not logged in"))
      case Some(token) =>
        detectLocalEndpoints.flatMap { endpoints =>
          val body = Json
            .obj(
              "endpoints" -> endpoints.map { e =>
                Json.obj("address" -> e.address.asJson, "port" -> e.port.asJson, "kind" -> e.kind.asJson)
              }.asJson,
              "version" -> nebflow.Version.string.asJson,
              // 统一更新系统 M3 ①（DESIGN §9 M2 引擎半边）：心跳带构建身份 build
              // （git short sha，BUILD_SHA 资源）与通道 channel（install-manifest.json
              // 记录 → 版本串启发）。字段名与 link-server M2 收侧 HeartbeatRequest
              // 逐字对齐（`build` / `channel`，serde camelCase 单词不变形，防漂移）。
              // server 旧版 serde 宽容忽略未知字段，新旧互兼容。
              "build" -> nebflow.Version.build.asJson,
              "channel" -> nebflow.Version.channel.asJson,
              // 门户 MVP E5（2026-10-10）：心跳带网关端口（方案 §7 契约冻结键
              // `uiPort`，number）——门户用它拼本机控制台地址（不带凭据）。
              // server 旧版 serde 宽容忽略未知字段，新旧互兼容。
              "uiPort" -> serverPort.asJson
            )
            .noSpaces
          sendRequest("POST", s"${config.url}/api/device/heartbeat", body, Some(token)).flatMap {
            case Right(respBody) =>
              decode[HeartbeatResponse](respBody) match
                case Right(hb) => IO.pure(Right(HeartbeatOutcome(hb.peers, hb.update)))
                case Left(err) => IO.pure(Left(s"Decode error: ${err.getMessage}"))
            case Left(err) => IO.pure(Left(err))
          }
        }

  /**
   * Smart discovery: login if needed, otherwise heartbeat.
   *
   * 会话回收面**收窄**（devoscfix 批 2026-09-17，作者三答① / 诊断报告 §7 F-A）：
   * 只有**认证类**失败才允许置空 token + 重做整会话交换；**传输类**失败保持
   * token、原地等既有退避梯重试。
   *
   * 分类判据（🔴 实现处判据，防日后回归 —— 与 `withSession` 自愈链同源，
   * 见 [[NeblinkClient.sessionRecoverable]]）：
   *  - 落**认证类**（⇒ 置空 token + 重做会话交换）：
   *      · `HTTP 401 …`（无条件：401 = 会话/令牌问题）；
   *      · `HTTP 403 …` **且** 响应体含 `token` 字（服务端令牌拒收原文
   *        `{"error":"Invalid or expired token"}`）。
   *  - 落**传输类**（⇒ **保持 token**，仅返回 `Left`）：
   *      · 无 `HTTP ` 前缀的传输异常（`request timed out` /
   *        `HTTP connect timed out` / 连接复位 / 裸 `ConnectException` 等），
   *        由 [[sendRequestTimed]] 的 catch 与 `handleErrorWith` 折成 `Left(e.getMessage)`；
   *      · 非 2xx 且**非认证**者（如 `HTTP 404: {"error":"not found"}`、5xx）。
   *  - 🔴 **业务 403**（`not_friend` / `not_blocker` 之类，体里无 `token`）**不算**
   *    认证类 —— 既有注释（`sessionRecoverable`）已自陈：重登会以「同设备一活会话」
   *    踢掉自己的旧会话，故只有真令牌拒收才准入。
   *
   * WHY（诊断 H-1 结构放大链）：服务端「同 (deviceId, network) 一活会话」策略下，
   * 任何一次**网络抖动**触发的重登都会 kick 旧会话，并在该路由**显式拆隧道 + 广播
   * offline**（neblink-server `routes.rs:1399-1406` / `store.rs:3165-3168`）⇒ 隧道
   * 以新 token 重连注册 + 广播 online（`relay.rs:649/694`）⇒ **一次抖动 = 一对
   * 「设备 removed/added」**（实测耦合 ≤2s）。传输失败**并不**意味着 token 失效，
   * 重登既无必要、又制造可见振荡。
   *
   * 覆盖面无缺口：token 真失效时下一拍心跳会拿到 401 ⇒ 自然走回认证类分支；
   * `withSession` 自愈链（401/403）与隧道 401 自愈（`NeblinkRelayTunnel`）是
   * **独立**的两条腿，不受本次收窄影响。
   *
   * 🔴 传输类分支**只**返回 `Left`：不新增任何重试/并发腿 —— 节奏交给既有退避梯
   * （[[NeblinkDiscovery.delayForFailures]]，cap 45s，`NeblinkDiscovery.scala:195-201`）
   * 与隧道自身重连梯（`NeblinkRelayTunnel.scala:720-740`）。
   */
  def discover(
    deviceId: String,
    deviceName: String,
    platform: String,
    endpoints: List[NeblinkEndpoint]
  ): IO[Either[String, List[NeblinkPeerInfo]]] =
    sessionToken match
      case None => login(deviceId, deviceName, platform, endpoints)
      case Some(_) =>
        heartbeat.flatMap {
          // discover 只取对端列表（挂账走 heartbeat 腿直达收敛组件；login 响应无
          // update 键 ⇒ 首拍心跳自然补齐）。
          case Right(outcome) => IO.pure(Right(outcome.peers))
          // 认证类：既有行为逐字保留（置空 token + 重做整会话交换）
          case Left(err) if NeblinkClient.sessionRecoverable(err) =>
            logger.info(s"Heartbeat failed ($err), re-logging in...") *>
              IO { sessionToken = None } *>
              login(deviceId, deviceName, platform, endpoints)
          // 传输类：保持 token，原地重试（退避梯在调用方）
          case Left(err) =>
            logger
              .info(
                s"Heartbeat failed ($err); transport-class failure — keeping the session " +
                  "token and retrying on the existing backoff"
              )
              .as(Left(err): Either[String, List[NeblinkPeerInfo]])
        }

  /**
   * Logout from NebLink Server. Returns TRUE only when the device logout
   * verifiably landed (server acknowledged, or there was NO server session
   * to end); FALSE = the notify did NOT reach the server (transport failure).
   * 登出收尾批（logout-fin）：这个真值是上行排队点的记账依据 —— false ⇒
   * `performLocalLogout` 第 11 步在机器层落一条账号域待发记录（设计 §3.5.2 ⑤
   * 「离线也记账」），不再把吞掉的传输失败当成「已通知」。运输失败照旧**不抛**
   * —— logout 永远不在网络面上失败（既有契约），改变的只是失败从「静默」变
   * 「可见于返回值」。
   */
  def logout: IO[Boolean] =
    sessionToken match
      case None => IO.pure(true) // 无服务端会话 = 无可通知 ⇒ 视为已落地
      case Some(token) =>
        // sendRequest 的失败契约 = **内层** Left（传输异常不抛，走 Left(err)）⇒
        // 判送达必须拆两层；attempt 只兜 sendRequest 自己都不抛的意外。
        sendRequest("DELETE", s"${config.url}/api/device/logout", "", Some(token)).attempt
          .flatMap {
            case Right(Right(_)) => IO.pure(true)
            case other =>
              val cause = other match
                case Right(Left(err)) => err
                case Left(t) => Option(t.getMessage).getOrElse(t.toString)
                case _ => "unexpected response shape"
              logger
                .warn(
                  s"device logout notify did NOT reach the server (logout continues; " +
                    s"pending uplink row will record it): ${cause.take(160)}"
                )
                .as(false)
          }
          .guarantee(IO { sessionToken = None })

  // ===== A2A 好友与消息 API（spec §6.1，Bearer device session token） =====

  /** 查号：精确匹配 neblink_id（默认=邮箱），大小写不敏感。 */
  def lookupUser(q: String): IO[Either[String, Json]] =
    withSession { token =>
      sendRequest("GET", s"${config.url}/api/users/lookup?q=${java.net.URLEncoder.encode(q, "UTF-8")}", "", Some(token))
        .map(_.flatMap(body => decode[Json](body).left.map(_.getMessage)))
    }

  /**
   * 搜索：username OR email 双键 NOCASE 精确（neblink-server /api/users/search，
   * friend-search-contract §4.1——唯一搜索入口，替代已移除的 /api/users/lookup）。
   * 命中 {found:true,user:{username,display_name,avatar},relation_status}；
   * 未命中统一 {found:false}；>256 字符 422 invalid_query、超频 429 —— 均由上游折叠，
   * 网关透传不变形。
   */
  def searchUser(q: String): IO[Either[String, Json]] =
    withSession { token =>
      sendRequest("GET", s"${config.url}/api/users/search?q=${java.net.URLEncoder.encode(q, "UTF-8")}", "", Some(token))
        .map(_.flatMap(body => decode[Json](body).left.map(_.getMessage)))
    }

  /**
   * [U3] 自定义 NebLink 号（PUT /api/users/me/neblink-id）。200 {neblinkId} /
   * 上游 409 taken / 422 invalid 折叠为 Left("HTTP <code>: <body>")。
   */
  def setNeblinkId(neblinkId: String): IO[Either[String, Json]] =
    withSession { token =>
      sendRequest(
        "PUT",
        s"${config.url}/api/users/me/neblink-id",
        Json.obj("neblinkId" -> neblinkId.asJson).noSpaces,
        Some(token)
      )
        .map(_.flatMap(body => decode[Json](body).left.map(_.getMessage)))
    }

  /**
   * [U3] 号可用性实时检测（GET /api/users/me/neblink-id/available?q=）。
   * 200 {available, reason?}（reason: taken | invalid）；限速与查号同桶。
   */
  def neblinkIdAvailable(q: String): IO[Either[String, Json]] =
    withSession { token =>
      sendRequest(
        "GET",
        s"${config.url}/api/users/me/neblink-id/available?q=${java.net.URLEncoder.encode(q, "UTF-8")}",
        "",
        Some(token)
      )
        .map(_.flatMap(body => decode[Json](body).left.map(_.getMessage)))
    }

  /** 好友列表（accepted + 双向 pending 分组）。 */
  def listFriends: IO[Either[String, FriendListResponse]] =
    withSessionJson[FriendListResponse]("GET", "/api/friends", "")

  /** 发好友请求（按 NebLink 号寻址，服务器 get-or-create 会话于首条消息）。 */
  def sendFriendRequest(query: String, note: Option[String] = None): IO[Either[String, Json]] =
    withSession { token =>
      val body = Json.obj("query" -> query.asJson, "note" -> note.asJson).noSpaces
      sendRequest("POST", s"${config.url}/api/friends/requests", body, Some(token))
        .map(_.flatMap(resp => decode[Json](resp).left.map(_.getMessage)))
    }

  def acceptFriendRequest(requestId: String): IO[Either[String, Json]] =
    withSessionJson[Json]("POST", s"/api/friends/requests/$requestId/accept", "")

  def declineFriendRequest(requestId: String): IO[Either[String, String]] =
    withSessionRaw("POST", s"/api/friends/requests/$requestId/decline", "")

  def removeFriend(friendUserId: String): IO[Either[String, String]] =
    val encoded = java.net.URLEncoder.encode(friendUserId, "UTF-8").replace("+", "%20")
    withSessionRaw("DELETE", s"/api/friends/$encoded", "")

  /** 拉黑好友（#290 §1.2 WeChat 式黑名单；上游 upsert 到 blocked）。 */
  def blockFriend(friendUserId: String): IO[Either[String, String]] =
    withSessionRaw("POST", s"/api/friends/$friendUserId/block", "")

  /** 移出黑名单（仅拉黑方；上游非拉黑方 403 not_blocker）。 */
  def unblockFriend(friendUserId: String): IO[Either[String, String]] =
    withSessionRaw("POST", s"/api/friends/$friendUserId/unblock", "")

  /** 设置或清除好友备注（PUT /api/friends/{friendUserId}/remark）。 */
  def setFriendRemark(friendUserId: String, remark: String): IO[SetFriendRemarkOutcome] =
    val body = Json.obj("remark" -> remark.asJson).noSpaces
    withSession { token =>
      sendRequestJsonWithStatus(
        "PUT",
        s"${config.url}/api/friends/${enc(friendUserId)}/remark",
        body,
        Some(token)
      ).map {
        case Right((status, respBody)) if NeblinkClient.sessionRecoverable(s"HTTP $status: $respBody") =>
          Left(s"HTTP $status: $respBody")
        case other => other
      }
    }.map {
      case Left(err) => SetFriendRemarkOutcome.Failed(err)
      case Right((status, respBody)) if status >= 200 && status < 300 =>
        decode[Json](respBody) match
          case Right(j) =>
            val r = j.hcursor.get[Option[String]]("remark").toOption.flatten.map(_.trim).filter(_.nonEmpty)
            val ts = j.hcursor.get[Long]("updatedAt").getOrElse(System.currentTimeMillis())
            SetFriendRemarkOutcome.Synced(r, ts)
          case Left(_) =>
            SetFriendRemarkOutcome.Synced(Option(remark.trim).filter(_.nonEmpty), System.currentTimeMillis())
      case Right((status @ (404 | 501), _)) =>
        SetFriendRemarkOutcome.UnsupportedByServer(status)
      case Right((status, respBody)) if status >= 400 && status < 500 =>
        val code = decode[Json](respBody).toOption
          .flatMap(_.hcursor.get[String]("error").toOption)
          .getOrElse(s"http_$status")
        SetFriendRemarkOutcome.Rejected(status, code, respBody)
      case Right((status, respBody)) =>
        SetFriendRemarkOutcome.Failed(s"HTTP $status: $respBody")
    }

  /** 会话列表（按 last_message_id 倒序，含 unreadCount）。 */
  def listConversations: IO[Either[String, List[ConversationSummary]]] =
    withSessionJson[List[ConversationSummary]]("GET", "/api/conversations", "")

  /**
   * 群会话列表（`GET /api/groups`，**裸数组**，与 `GET /api/conversations` 同约定）。
   *
   * 消费方 = 群目标解析（gmsgsend 批 · 补充卡 §6.2）：`SendMessage(to="group:<…>")`
   * 需要「本用户所属、未解散群会话」的 `groupId`/`title` 表。
   *
   * 契约边界（逐条，全部落在**跨仓真源**上，本层零判定）：
   *  - **解散态不在表内**：服务端契约「Disbanded groups never appear」
   *    ⇒ 已解散的群在解析层结构上不可命中；终态判定的权威仍是服务端的
   *    403 `group_disbanded`（本层**不**复制该判定，禁双实现）。
   *  - **非成员不在表内**：服务端按鉴权身份出表 ⇒ 解析层无从构造「非本群成员」
   *    的成功寻址；成员闸的权威同样在服务端（403 `not_member`）。
   *  - 身份**只**由 `withSession` 的 `Authorization: Bearer <device session token>`
   *    承载（与全部既有 friends / conversations 面逐字一致，客户端**不得**自报身份）。
   *  - 本方法只做「取表 + 解码」，任何筛选/排序不在本层。
   */
  def listGroups: IO[Either[String, List[GroupSummary]]] =
    withSessionJson[List[GroupSummary]]("GET", "/api/groups", "")

  /** keyset 分页拉消息（after=0 全量，limit 默认 50）。 */
  def listMessages(
    conversationId: String,
    after: Long = 0L,
    limit: Int = 50
  ): IO[Either[String, List[MessageSummary]]] =
    withSessionJson[List[MessageSummary]](
      "GET",
      s"/api/conversations/$conversationId/messages?after=$after&limit=$limit",
      ""
    )

  /**
   * 发消息（好友寻址，服务器 get-or-create 会话）。
   *
   * `origin` 透传给服务器落库（#290 spec v1.1 wire 契约：缺省 "user"，
   * 非法值 422）。agent 代发链（FriendService.sendAsAgent → doSend）必须
   * 传 Some("agent")——否则 agent 发的消息被标成 user，origin 语义
   * （前端徽章/审计/spec §7.2 限速区分）整体失效。
   */
  def sendFriendMessage(
    friendUserId: String,
    body: String,
    origin: Option[String] = None,
    attachmentIds: List[String] = Nil,
    clientMsgId: Option[String] = None,
    replyToMessageId: Option[Long] = None,
    senderBot: Option[SenderBotIdentity] = None
  ): IO[Either[String, Json]] =
    withSession { token =>
      val fields = List(
        Some("body" -> body.asJson),
        origin.map(o => "origin" -> o.asJson),
        // 4b 腿 A-4（§B.2 M4）：`attachments` = **attachmentId 列表**，顺序即展示顺序，
        // 键缺省 = 现状（旧服务端也据此走原校验 ⇒ 旧端容忍，§B.3）。空列表 ⇒ **省键**
        // （与 `None` 同形：不带附件的消息逐字节等于今天）。
        Option.when(attachmentIds.nonEmpty)("attachments" -> attachmentIds.asJson),
        clientMsgId.map(id => "clientMsgId" -> id.asJson),
        // quotejump 批（作者裁 (c) 双写双读）：**引用坐标**（被引消息 id）透传位。
        // 🔴 本列表就是**出站字段白名单**（`Json.fromFields` 按表重建、未知键静默丢弃）
        // ⇒ 不加这一行，客户端带来的 `replyToMessageId` 会在本层**静默消失**（表现 =
        // 跨会话跳转不可达而同会话仍可跳，缺陷隐蔽）。键名逐字取自外仓请求侧实形
        // （`neblink-server/src/model.rs`：`#[serde(rename_all = "camelCase")]` +
        // `pub reply_to_message_id: Option<i64>`）⇒ 线上键 = `replyToMessageId`，值为
        // **整数**；会话坐标**不是**请求字段（服务端写事务内自行解析被引行）。
        // 🔴 `None` ⇒ **省键**（不是 `null`）⇒ 无引用消息的请求体与加键前**逐字节同形**
        // （旧服务端 / 旧网关形态零变化）。追加在**末位**（既有键序不变）。
        // 🔴 仅好友腿：群 / 设备腿走**原文转发**（[[sendGroupMessage]] 不发该键）。
        replyToMessageId.map(id => "replyToMessageId" -> id.asJson),
        // 批5（作者令 2026-12-12）加性可选键：代发 bot 身份 `{id, name?}`。
        // 🔴 本列表是**出站字段白名单** —— 不加这行，身份在本层静默消失。
        // `None` ⇒ 省键（非代发消息的请求体与加键前逐字节同形）。
        senderBot.map(b =>
          "senderBot" -> Json.fromFields(List("id" -> b.id.asJson) ++ b.name.map(n => "name" -> n.asJson))
        )
      ).flatten
      sendRequest(
        "POST",
        s"${config.url}/api/friends/$friendUserId/messages",
        Json.fromFields(fields).noSpaces,
        Some(token)
      )
        .map(_.flatMap(resp => decode[Json](resp).left.map(_.getMessage)))
    }

  /**
   * 发好友消息（**保留状态码**通道）—— rcptcode 批：好友腿终态码 502 折叠点 ① 的修复。
   *
   * 🔴 与 [[sendFriendMessage]] 的**唯一**差别 = 走 [[sendRequestJsonWithStatus]]
   * （上游 `(statusCode, body)` **逐字保留**），而**不是** [[sendRequest]] 的折叠通道
   * （后者把任何非 2xx 压成 `Left("HTTP <code>: <body>")` —— 状态码**降级成文本**）。
   * 折叠的后果是可量化的：调用方只剩一个字符串，无法区分「已不是好友 / 引用目标无效 /
   * 限速」，网关层也因此只能把任何非「Not logged in」的失败统一答 **502**。
   *
   * 字段白名单 / 键序与 [[sendFriendMessage]] **逐字同源**（同一构造：`body` 恒在；
   * `origin` / `attachments` / `clientMsgId` / `replyToMessageId` **缺席即省键**、追加
   * 顺序不变）⇒ 本方法只换**通道**，线上请求体**逐字节不变**。⚠ 两处字段表互为镜像
   * （`sendFriendMessage` 按本批「零改」纪律未抽公共构造）⇒ 未来加键必须**两处同改**。
   *
   * 🔴 既有 [[sendFriendMessage]] **零改**：agent 代发腿（[[nebflow.neblink.social.FriendService]]
   * 的 `doSend`）继续走折叠通道 —— 它有独立的**文本回执**面，换通道 = 改 tool result
   * 文案，属另一批。
   * 🔴 成功码**不归一**：上游 2xx（如 201）原样返回（客户端只判 `resp.ok` 与
   * `messageId`，见 `web/js/messages.js`）—— 状态码面零新增判据、零改写。
   *
   * 同族先例（本仓既有，非新形态）：[[sendGroupMessage]]（群腿）与 [[proxyWithStatus]]
   * / [[sendRequestJsonWithStatus]]（E4 回执）。
   */
  def sendFriendMessageWithStatus(
    friendUserId: String,
    body: String,
    origin: Option[String] = None,
    attachmentIds: List[String] = Nil,
    clientMsgId: Option[String] = None,
    replyToMessageId: Option[Long] = None,
    senderBot: Option[SenderBotIdentity] = None
  ): IO[Either[String, (Int, String)]] =
    withSession { token =>
      val fields = List(
        Some("body" -> body.asJson),
        origin.map(o => "origin" -> o.asJson),
        Option.when(attachmentIds.nonEmpty)("attachments" -> attachmentIds.asJson),
        clientMsgId.map(id => "clientMsgId" -> id.asJson),
        replyToMessageId.map(id => "replyToMessageId" -> id.asJson),
        // 批5（作者令 2026-12-12）加性可选键：代发 bot 身份 `{id, name?}`。
        // 🔴 本列表是**出站字段白名单** —— 不加这行，身份在本层静默消失。
        // `None` ⇒ 省键（非代发消息的请求体与加键前逐字节同形）。
        senderBot.map(b =>
          "senderBot" -> Json.fromFields(List("id" -> b.id.asJson) ++ b.name.map(n => "name" -> n.asJson))
        )
      ).flatten
      sendRequestJsonWithStatus(
        "POST",
        s"${config.url}/api/friends/$friendUserId/messages",
        Json.fromFields(fields).noSpaces,
        Some(token)
      )
    }

  /**
   * 发群消息（`POST /api/groups/{groupId}/messages` —— 跨仓**冻结群发契约**，
   * 真源 = neblink-server `src/groups.rs` `group_send_message`）。
   *
   * 与 [[sendFriendMessage]] 的**唯一**差别 = 目标寻址段（`/api/groups/{id}` vs
   * `/api/friends/{uid}`）+ **保留状态码**（见下）；请求体键集与语义逐字同源
   * （`body` 必填 / `origin` 可选，`"agent" | "user"`，缺席 = `"user"`，
   * 非法值 ⇒ 422 `invalid_origin`；`clientMsgId` 幂等键语义同款）。
   *
   * 🔴 **为什么保留状态码**（本方法**不**走 [[sendFriendMessage]] 的 `Left` 折叠）：
   * 群域三个错误码是**群终态**，折叠成 `Left("HTTP <code>: <body>")` 后调用方只能靠
   * 解析字符串区分「群不存在 / 群已解散 / 我不是成员」——而补充卡 §6.4 要求回执
   * **显式给出原因**（🔴 禁静默）。同族先例（本仓既有，非新形态）：
   * [[proxyWithStatus]]（网关群路由代理腿）与 [[sendRequestJsonWithStatus]]（E4 回执）。
   * `origin` 的 agent 语义由调用侧（[[nebflow.neblink.social.FriendService]]，
   * `origin = Some("agent")`）**唯一**给定——本层不自作判断、不给缺省 "agent"。
   *
   * 附件腿**不在本批**（补充卡 §6.1 一期文本）：本方法**不发** `attachments` 键
   * ⇒ 无附件群消息的请求体与「服务端默认」逐字节同形。
   */
  def sendGroupMessage(
    groupId: String,
    body: String,
    origin: Option[String] = None,
    clientMsgId: Option[String] = None,
    senderBot: Option[SenderBotIdentity] = None
  ): IO[Either[String, (Int, String)]] =
    withSession { token =>
      val fields = List(
        Some("body" -> body.asJson),
        origin.map(o => "origin" -> o.asJson),
        clientMsgId.map(id => "clientMsgId" -> id.asJson),
        // 批5（作者令 2026-12-12）加性可选键：代发 bot 身份 `{id, name?}`。
        // 🔴 本列表是**出站字段白名单** —— 不加这行，身份在本层静默消失。
        // `None` ⇒ 省键（非代发消息的请求体与加键前逐字节同形）。
        senderBot.map(b =>
          "senderBot" -> Json.fromFields(List("id" -> b.id.asJson) ++ b.name.map(n => "name" -> n.asJson))
        )
      ).flatten
      sendRequestJsonWithStatus(
        "POST",
        s"${config.url}/api/groups/${enc(groupId)}/messages",
        Json.fromFields(fields).noSpaces,
        Some(token)
      )
    }

  // ===== 4b 好友附件（腿 A）：能力探测 / 声明 / 分块上传 / 鉴权取字节 =====
  //
  // 全部经同一 `withSession` 缝（401/403 会话自愈语义与其余好友面逐字相同）。
  // 线面逐字对齐跨仓契约件 §B.1（E1–E4）；本仓**不新增**任何端点号/协议号
  // （红线：4b 不占 `AttachContract` proto 号）。

  /**
   * A-5：**服务端附件能力存在性探测** —— 裁定④（不加自报字段）下唯一判据，
   * 三态语义/理由见 [[AttachmentCapability]]。
   *
   * 探测体故意非法（`name` 空 + `size = 0`）⇒ 按 §B.1 E1 的校验顺序，新服务端
   * **零副作用**地答 422；老服务端（无该路由）答 404。两码互斥 ⇒ 判据单调。
   */
  def probeAttachmentCapability(friendUserId: String): IO[AttachmentCapability] =
    val path = AttachmentCapability.probePath(friendUserId)
    withSession(token => sendRequest("POST", s"${config.url}$path", AttachmentCapability.ProbeBody, Some(token)))
      .map(AttachmentCapability.judge)

  /**
   * E1 申报体的**唯一**构造点（幂等批自 [[createAttachment]] 抽出，原逻辑逐字）：
   * `preview` 在场 ⇒ 申报体**追加** `preview` 键（**末位**），内层拼写由
   * `previewDialectId` 选定 —— 键名/键序全部由方言登记表算出。`None` ⇒ 载荷与
   * 改前逐字节相同；未登记方言 / 不可表达 ⇒ `Left`（显式拒绝，禁静默换方言、禁崩）。
   */
  private def attachmentCreatePayload(
    name: String,
    size: Long,
    sha256: String,
    preview: Option[AttachmentPreview],
    previewDialectId: String
  ): Either[String, String] =
    val base = List("name" -> name.asJson, "size" -> size.asJson, "sha256" -> sha256.asJson)
    preview match
      case None => Right(Json.fromFields(base).noSpaces)
      case Some(p) =>
        if AttachmentPreviewContract.previewDialect(previewDialectId).isEmpty then
          Left(
            s"unknown preview dialect '$previewDialectId' (registered: ${AttachmentPreviewContract.dialectIds.mkString(", ")})"
          )
        else
          AttachmentPreviewContract
            .encodeInDialect(previewDialectId, p)
            .map(js => Json.fromFields(base :+ (AttachmentPreviewContract.PreviewKey -> js)).noSpaces)
            .toRight(
              s"preview not expressible in dialect '$previewDialectId' (mime=${p.mime}, digest=${p.sha256.isDefined})"
            )

  /**
   * E1 创建上传会话（§B.1）：`{name,size,sha256}` → 201 `{attachmentId,receivedBytes,state}`。
   * 错误码逐字按 §E.3（403 `not_friends` / 422 `ATTACH_TOO_LARGE`/`INVALID_ARGUMENT` / 429）。
   *
   * 字段方言双兼容批（2026-09-22）：载荷构造已抽到 [[attachmentCreatePayload]]
   * （幂等批重构，行为逐字不变）—— 对端 `#[serde(default)]` + `Option`（两版皆然）
   * ⇒ 旧服务端忽略多出的 `preview` 键 = §B.7 #14 的回落面，本方法零额外分支。
   */
  def createAttachment(
    friendUserId: String,
    name: String,
    size: Long,
    sha256: String,
    preview: Option[AttachmentPreview] = None,
    previewDialectId: String = AttachmentPreviewContract.DefaultSendDialectId
  ): IO[Either[String, Json]] =
    attachmentCreatePayload(name, size, sha256, preview, previewDialectId) match
      case Left(err) => IO.pure(Left(err))
      case Right(payload) =>
        withSession { token =>
          sendRequest("POST", s"${config.url}/api/friends/${enc(friendUserId)}/attachments", payload, Some(token))
        }.map(_.flatMap(json(_)))

  /**
   * E1 幂等缝（统一传输幂等续传 §3.2/§3.3 —— 本批唯一的新建会话入口）：
   * 请求体与 [[createAttachment]] 逐字同源（[[attachmentCreatePayload]]），
   * 差别有三：
   *   1. `idempotencyKey` 在场 ⇒ 请求带 `X-Idempotency-Key` 头（create-or-status：
   *      未命中 201 / 同声明命中 200 权威视图 / 异声明 409 永久拒绝）；缺席 ⇒
   *      请求线与旧客户端逐字节相同（网页腿 keyless 零回归）。
   *   2. 应答保留状态码与**响应头**（[[TransportReply]]）——能力明示从**任何**
   *      E1 响应可读，读到即置进程内旗标 [[e1IdempotencyCapabilityKnown]]。
   *   3. 失败形态 = `AttachmentCreateErr(text, status, caps)`：`text` 与既有
   *      `Left("HTTP <code>: <body>")` **逐字同形** ⇒
   *      [[nebflow.neblink.attachment.AttachmentCapability.httpStatus]] 与
   *      [[nebflow.shared.TransferContract.classifyHttpError]] 的既有解析零改动。
   */
  def createAttachmentIdempotent(
    friendUserId: String,
    name: String,
    size: Long,
    sha256: String,
    preview: Option[AttachmentPreview] = None,
    previewDialectId: String = AttachmentPreviewContract.DefaultSendDialectId,
    idempotencyKey: Option[String] = None
  ): IO[Either[AttachmentCreateErr, AttachmentCreateReply]] =
    attachmentCreatePayload(name, size, sha256, preview, previewDialectId) match
      case Left(err) => IO.pure(Left(AttachmentCreateErr(err, None, None)))
      case Right(payload) =>
        withSession { token =>
          sendRequestWithHeaders(
            "POST",
            s"${config.url}/api/friends/${enc(friendUserId)}/attachments",
            payload,
            Some(token),
            // 统一传输幂等续传 §3.3: the operation key rides its OWN header —
            // the body stays byte-identical to the legacy create (the keyless
            // request line is untouched: no key ⇒ empty map ⇒ zero extra
            // headers, the legacy wire shape is preserved verbatim).
            idempotencyKey.map(k => TransferContract.IdempotencyKeyHeader -> k).toMap
          )
        }.map {
          case Left(transport) => Left(AttachmentCreateErr(transport, None, None))
          case Right(reply) =>
            val caps = reply.firstHeader(TransferContract.CapabilitiesHeader)
            if TransferContract.supportsKeyedCreate(TransferContract.parseCapabilities(caps)) then
              e1IdempotencyAdvertised = true
            if reply.status >= 200 && reply.status < 300 then
              decode[Json](reply.body) match
                case Right(j) => Right(AttachmentCreateReply(j, caps))
                case Left(e) => Left(AttachmentCreateErr(e.getMessage, Some(reply.status), caps))
            else Left(AttachmentCreateErr(s"HTTP ${reply.status}: ${reply.body}", Some(reply.status), caps))
        }

  /**
   * E1 幂等缝的**真实传输面**（本批唯一新增 seam）：与 [[sendRequestTimed]] 的
   * 差别只有两处 —— 非全状态码折叠（2xx/非 2xx 都是 `Right`，判读权在调用方）+
   * 响应头随行（小写化）。既有测试桩的覆写点仍是 [[sendRequest]]（本方法不走它，
   * 不动任何既有桩语义）。传输层异常仍是 `Left`，文案口径与既有通道逐字同形。
   */
  protected def sendRequestWithHeaders(
    method: String,
    url: String,
    body: String,
    token: Option[String],
    extraHeaders: Map[String, String] = Map.empty
  ): IO[Either[String, TransportReply]] =
    IO.blocking {
      try
        val builder = HttpRequest
          .newBuilder()
          .uri(URI.create(url))
          .timeout(java.time.Duration.ofMillis(nebflow.shared.DefaultRelayTimeout.toMillis))
        token.foreach(t => builder.header("Authorization", s"Bearer $t"))
        extraHeaders.foreach { (name, value) => builder.header(name, value) }
        if method == "POST" then
          builder.header("Content-Type", "application/json")
          if body.nonEmpty then builder.POST(HttpRequest.BodyPublishers.ofString(body))
          else builder.POST(HttpRequest.BodyPublishers.noBody())
        else builder.method(method, HttpRequest.BodyPublishers.ofString(body))
        val response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        val hs = response
          .headers()
          .map()
          .entrySet()
          .asScala
          .map(e => e.getKey.toLowerCase -> e.getValue.asScala.mkString(","))
          .toMap
        Right(TransportReply(response.statusCode(), response.body(), hs))
      catch
        case e: Exception =>
          NeblinkClient.noteOutboundFailure(e, method, url, logger)
          Left(if e.getMessage == null then e.toString else e.getMessage)
    }.handleErrorWith(e => IO.pure(Left(e.getMessage)))

  /**
   * E2 追加一块（§B.1）：raw bytes + `X-Chunk-Sha256` 头；`offset` 由
   * [[nebflow.dropbox.AttachContract.plan]] 推导（**唯一**来源，禁自由填）。
   * `offset < receivedBytes` 的重传语义由服务端负责（截断重写）⇒ 本方法天然可重试。
   */
  def uploadAttachmentChunk(
    attachmentId: String,
    offset: Long,
    bytes: Array[Byte],
    chunkSha256: String
  ): IO[Either[String, Json]] =
    withSession { token =>
      val url = s"${config.url}/api/attachments/${enc(attachmentId)}/chunks?offset=$offset"
      sendRequestBytes("POST", url, bytes, Some(token), Map("X-Chunk-Sha256" -> chunkSha256))
        .map(_.flatMap(json(_)))
    }

  /**
   * E3 下载（腿 A-3）：**应用内鉴权**取字节。
   *
   * 只被网关的鉴权代理路由（`GET /api/friends/attachments/{id}`）调用 ⇒ 前端拿不到
   * 服务端地址/凭证，也不存在任何静态/公开 URL 面（裁定②；服务端附件目录不挂 Caddy）。
   * 非 2xx **不抛**：调用方按状态码分派可判读态（410 已过期 / 404 不存在 / 403 非好友）。
   */
  def downloadAttachment(attachmentId: String): IO[Either[String, AttachmentFetch]] =
    withSession(token => sendRequestBinary("GET", s"${config.url}/api/attachments/${enc(attachmentId)}", Some(token)))

  /**
   * E4 接收完毕回执（补件批 4b1 · §B.1 / §F.1b ②）：`POST /api/attachments/{id}/received`，
   * body **逐字** `{"wholeSha256":"<64 位小写 hex>"}`。
   *
   * 调用方 = 网关鉴权路由 → `FriendService.ackAttachmentReceived`（**唯一**调用链；
   * 前端只上报证据，判定在引擎侧 [[AttachmentAck]]）。本方法**不含任何判定**：
   * 「能不能发」在闸里，「发出去成没成」由状态码回给调用方。
   *
   * 三态**不折叠**（同 E3 的设计要点，理由见 [[AttachmentFetch]] 的注释）：
   *   - `200` ⇒ 服务端已置 `deleted`（含 `state='deleted'` 的**幂等**重复 ack，§B.1）；
   *   - `404`/`410` ⇒ **无需回执**（未就绪 `uploading`/`staged` §F.1b ⑥ / 已按瞬态口径删除）
   *     ⇒ 调用方记**信息级**日志，不是失败；
   *   - `422` ⇒ `WHOLE_DIGEST_MISMATCH`（本地与服务端 digest 不符 ⇒ 服务端零副作用）。
   *
   * 鉴权/自愈缝 = 既有 `withSession`（禁新造 HTTP 客户端、禁复制鉴权与关系闸——禁双实现）。
   * 超时 = `DefaultRelayTimeout`（10 s）：回执是**尽力而为**面，**不给**它长尾
   * （失败静默容忍 + 24 h TTL 兜底，§F.1b 规则 4）。
   */
  def confirmAttachmentReceived(attachmentId: String, wholeSha256: String): IO[Either[String, (Int, String)]] =
    withSession(token =>
      sendRequestJsonWithStatus(
        "POST",
        s"${config.url}/api/attachments/${enc(attachmentId)}/received",
        Json.obj("wholeSha256" -> wholeSha256.asJson).noSpaces,
        Some(token)
      )
    )

  private def enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")

  private def json(body: String): Either[String, Json] = decode[Json](body).left.map(_.getMessage)

  /**
   * 二进制**请求**通道（E2 分块上传专用；本批唯一新增传输面）。
   * 返回约定与 [[sendRequest]] 逐字同形：非 2xx ⇒ `Left("HTTP <code>: <body>")`。
   */
  protected def sendRequestBytes(
    method: String,
    url: String,
    body: Array[Byte],
    token: Option[String],
    headers: Map[String, String]
  ): IO[Either[String, String]] =
    IO.blocking {
      try
        val builder = HttpRequest
          .newBuilder()
          .uri(URI.create(url))
          .timeout(java.time.Duration.ofMillis(NeblinkClient.ChunkUploadTimeout.toMillis))
          .header("Content-Type", "application/octet-stream")
        token.foreach(t => builder.header("Authorization", s"Bearer $t"))
        headers.foreach { case (k, v) => builder.header(k, v) }
        val response = httpClient.send(
          builder.method(method, HttpRequest.BodyPublishers.ofByteArray(body)).build(),
          HttpResponse.BodyHandlers.ofString()
        )
        if response.statusCode() >= 200 && response.statusCode() < 300 then Right(response.body())
        else Left(s"HTTP ${response.statusCode()}: ${response.body()}")
      catch
        case e: Exception =>
          NeblinkClient.noteOutboundFailure(e, method, url, logger)
          Left(if e.getMessage == null then e.toString else e.getMessage)
    }.handleErrorWith(e => IO.pure(Left(e.getMessage)))

  /**
   * 二进制**响应**通道（E3 下载专用）。与 [[sendRequestBytes]] 的差别只有一处：
   * **非 2xx 也返回 `Right`**（携状态码 + 原始字节）—— 410/404/403 是**可判读态**，
   * 不是「失败」；只有传输层异常才是 `Left`。
   */
  protected def sendRequestBinary(
    method: String,
    url: String,
    token: Option[String]
  ): IO[Either[String, AttachmentFetch]] =
    IO.blocking {
      try
        val builder = HttpRequest
          .newBuilder()
          .uri(URI.create(url))
          .timeout(java.time.Duration.ofMillis(NeblinkClient.AttachmentDownloadTimeout.toMillis))
        token.foreach(t => builder.header("Authorization", s"Bearer $t"))
        val response = httpClient.send(
          builder.method(method, HttpRequest.BodyPublishers.noBody()).build(),
          HttpResponse.BodyHandlers.ofByteArray()
        )
        val hs = response.headers()
        Right(
          AttachmentFetch(
            status = response.statusCode(),
            bytes = response.body(),
            contentDisposition = Option(hs.firstValue("content-disposition").orElse(null)),
            sha256Header = Option(hs.firstValue("x-attachment-sha256").orElse(null))
          )
        )
      catch
        case e: Exception =>
          NeblinkClient.noteOutboundFailure(e, method, url, logger)
          Left(if e.getMessage == null then e.toString else e.getMessage)
    }.handleErrorWith(e => IO.pure(Left(e.getMessage)))

  /**
   * JSON **请求**通道，**保留状态码**（E4 回执专用）。与 [[sendRequestTimed]] 的差别
   * 只有一处：非 2xx **不是** `Left`，而是 `Right((<code>, <body>))` —— `404`/`410`
   * 是**可判读态**（无需回执）而非失败，折叠成 `Left` 会让调用方只能靠解析字符串
   * 区分它们（同 [[sendRequestBinary]] 与 [[sendRequestBytes]] 的关系）。只有传输层
   * 异常才是 `Left`（其文案与 [[sendRequestTimed]] 逐字同形，下游日志口径不变）。
   *
   * 超时**按调用传**：默认 `DefaultRelayTimeout`，与 [[sendRequest]] 同值 ⇒ 不动任何
   * 既有语义（E2/E3 的长超时各有自己的常量，本通道不碰）。
   */
  protected def sendRequestJsonWithStatus(
    method: String,
    url: String,
    body: String,
    token: Option[String],
    timeout: scala.concurrent.duration.FiniteDuration = nebflow.shared.DefaultRelayTimeout
  ): IO[Either[String, (Int, String)]] =
    IO.blocking {
      try
        val builder = HttpRequest
          .newBuilder()
          .uri(URI.create(url))
          .timeout(java.time.Duration.ofMillis(timeout.toMillis))
        token.foreach(t => builder.header("Authorization", s"Bearer $t"))
        builder.header("Content-Type", "application/json")
        val request =
          if method == "POST" then builder.POST(HttpRequest.BodyPublishers.ofString(body)).build()
          else builder.method(method, HttpRequest.BodyPublishers.ofString(body)).build()
        val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
        Right((response.statusCode(), response.body()))
      catch
        case e: Exception =>
          NeblinkClient.noteOutboundFailure(e, method, url, logger)
          Left(if e.getMessage == null then e.toString else e.getMessage)
    }.handleErrorWith(e => IO.pure(Left(e.getMessage)))

  /** 更新未读 cursor（仅本地角标口径，无回执）。 */
  def markConversationRead(conversationId: String, lastReadMessageId: Long): IO[Either[String, String]] =
    withSessionRaw("POST", s"/api/conversations/$conversationId/read", s"""{"lastReadMessageId":$lastReadMessageId}""")

  // ===== MVP-2 设备会话域统一（2026-09-15）：新增**读**面 =====
  //
  // 跨仓契约真源 = neblink-server `main`@`4fceff4`：
  //   · `GET  /api/conversations/{id}/receipts`   → `src/friends.rs:1712` `conversation_receipts`
  //   · `GET  /api/conversations/{id}/messages`   → 既有 [[listMessages]]（设备行多出
  //     `senderDeviceId`，由 `MessageSummary` 的加性字段承载）
  //   · `POST /api/conversations/{id}/read`       → 既有 [[markConversationRead]]（设备会话
  //     上服务端按设备身份写 `device_read_cursors`，见契约 §8.7）
  // 本层**只做透传**，不复制第二套语义判定（分派由服务端按 `conversations.kind` 完成）。

  /**
   * `GET /api/conversations/{id}/receipts` —— 会话级 送达/已读 回执（P2-C1 面）。
   *
   * MVP-2 加性面（契约 §8.7 逐字）：「设备维度回执读自 `device_message_receipts`；
   * state ∈ {`sent`,`read`}（`read` 为终态）」——服务端**同形状**返回
   * （`ReceiptsResponse`：`receipts[{messageId,state}]` + `lastSentMessageId` +
   * `lastReadMessageId`），故客户端**一个解析器读两个面**（服务端逐字承诺
   * 「Same response shape and same high-water semantics as the legacy branch, so
   * one client parser reads both faces」，`src/friends.rs:1725-1726`）。
   *
   * 🔴 **保留状态码**（走 [[sendRequestJsonWithStatus]] 而非 `withSessionRaw`）：
   * 设备会话上 `403 device_identity_required`（契约 §8.7）是一个**可判读的语义态**
   * ——「本次调用的凭证没有设备身份」，折叠成 `Left("HTTP 403: …")` 后调用方只能
   * 解析字符串。同族先例 = [[proxyWithStatus]]（群路由）/ [[sendRequestJsonWithStatus]]
   * （E4 回执）；两者均非新形态。
   *
   * 🔴 设备 id 走路径段时**必须 URL 编码**（[[enc]]）：`device_id` 来自服务端，本层
   * 不假定它只含 URL 安全字符。
   */
  def conversationReceipts(conversationId: String): IO[Either[String, (Int, String)]] =
    withSession(token =>
      sendRequestJsonWithStatus(
        "GET",
        s"${config.url}/api/conversations/${enc(conversationId)}/receipts",
        "",
        Some(token)
      )
    )

  // 注：设备会话**发送**面（`POST /api/devices/{device_id}/messages`，契约 §8.6）**不**在
  // 本层新增方法。理由：它的请求体含 `attachments` 等加性键，必须**按原文转发**
  // （[[proxyWithStatus]] 的形态）——结构化构造会丢未知键、更会漏掉后续加性扩面；
  // 而无附件时它与 [[sendFriendMessage]] 的差别只是寻址段。参考口径（下一批补面时用）：
  // 成功 = **201**（同 `clientMsgId` 幂等重复**仍是 201**，`existing:true` 只表示回放
  // 原行，不是失败）；拒绝面 = `403 not_my_device` / `422 invalid_origin` /
  // `422 invalid_length`（三者均为可判读终态）。

  /**
   * 群路由代理腿（gwroutes 批，2026-09-15）：**保留上游状态码**的会话内转发口。
   *
   * 与 [[withSessionRaw]] 的**唯一**差别：非 2xx 不折叠成
   * `Left("HTTP <code>: <body>")`，而是 `Right((<code>, <body>))`。理由 = 群域的
   * `404 group_not_found` / `403 group_disbanded` / `403 not_member` 是**群终态**
   * （客户端 `web/js/friendGroups.js` 的 `groupErrToast` 按语义码分态），折叠后
   * 统一压成 502 ⇒ 客户端再也分不出「群不存在 / 群已解散 / 我被踢了」。
   *
   * 同族先例（本仓既有，非新形态）：[[sendRequestJsonWithStatus]]（E4 回执）与
   * [[sendRequestBinary]]（E3 下载）—— 可判读的非 2xx 走 `Right`，**只有传输层
   * 异常**才是 `Left`（其文案口径与既有通道逐字同形，下游日志不受影响）。
   *
   * `path` 为**相对段**（含 `/api` 前缀，形如 `/api/groups/invites`），与
   * [[withSessionRaw]] / [[withSessionJson]] 同形。鉴权身份仍**只**由 `withSession`
   * 的 `Authorization: Bearer <device session token>` 承载——与全部既有 friends /
   * conversations 代理逐字一致：本层**不发** `sender` / `uid` 类自定义头（服务端
   * 由 session token 自行解身份，客户端不得自报身份）。
   */
  def proxyWithStatus(method: String, path: String, body: String): IO[Either[String, (Int, String)]] =
    withSession(token => sendRequestJsonWithStatus(method, s"${config.url}$path", body, Some(token)))

  // ---- helpers ----

  private def withSession[A](f: String => IO[Either[String, A]]): IO[Either[String, A]] =
    withSessionPlain(f).flatMap {
      case Left(err) if NeblinkClient.sessionRecoverable(err) => selfHeal(err, f)
      case other => IO.pure(other)
    }

  private def withSessionPlain[A](f: String => IO[Either[String, A]]): IO[Either[String, A]] =
    sessionToken match
      case None => IO.pure(Left("Not logged in"))
      case Some(token) => f(token)

  // ===== API-level session self-heal (2026-09-10 friend-search incident) =====
  //
  // Server-side one-live-session-per-(device, network) means any fresh
  // login/enrollment on this device KICKS the current session (store.rs
  // kick_sessions_where). The kicked session then 403s "Missing or invalid
  // token" forever: the discover() heartbeat re-login loop only runs on the
  // discovery-held client, so plain API consumers (FriendService search/list)
  // had no recovery path — the gateway had to be restarted (F2 of the
  // incident report; F1 unifies the client reference on top of this).
  //
  // Trigger is deliberately NARROW: a re-login kicks our own previous session
  // server-side, so business 403s (not_blocker etc.) must never enter this
  // path — only 401 or the server's auth-rejection 403 body shape qualifies.
  //
  // Anti-loop: the replay goes through withSessionPlain, NOT withSession —
  // a fresh 401/403 after healing surfaces as-is (per-request single shot,
  // mirroring doLogin's allowRelogin = false pattern).

  /**
   * Single-flight gate: N concurrent auth rejections must produce exactly ONE
   * re-login (each login kicks the previous session server-side — racing
   * logins would kick each other in a loop). Losers await the winner's
   * outcome and reuse it. Shared by EVERY heal caller through
   * ensureFreshSession.
   *
   * 🔴 **闸是进程级的**（kaiauth 修法批 ③，2026-09-16 作者「治本」已批）：修前它是
   * 本类的实例级 `Ref`，而 hot-swap（`NeblinkEnrollment.persist` 建新 client）会把
   * 闸**重置为空** ⇒ 旧实例在飞的 re-login/enroll 不受新实例约束，两次并发 enroll
   * 互相作废服务端的 `INSERT OR REPLACE` 凭据行（诊断报告 §6 的一条口子）。
   * 现在闸落在 [[NeblinkSingleFlight]]（companion 级、JVM 内共享）⇒ 同一
   * `(url, networkId)` 维度**跨 hot-swap 不重置**。类注释里的前提
   * 「all consumers share one instance」不再需要成立。
   *
   * 键取 `url + networkId`（构造期可得，无需 identity IO）：`url` + `networkId`
   * 就是服务端「一设备一活会话」判据的地址面（deviceId 在单数据根下唯一）。
   * 命名空间 `session` **故意**与 enroll 的 `enroll` 不同——enroll 的 body 内部会
   * 发起会话交换，同键会让同一 fiber 在自己的闸上自等（死锁）。
   */
  private val sessionGateKey: String =
    NeblinkSingleFlight.key("session", config.url, config.networkId)

  /**
   * Single-flight session self-heal — ONE re-login per concurrent burst,
   * regardless of how many independent consumers noticed the rejection.
   *
   * Entry points (both feed the SAME gate by construction):
   *   - the API-level path (`withSession` → selfHeal) for REST consumers;
   *   - the relay-tunnel upgrade path (`NeblinkRelayTunnel.handleAuthRejection`),
   *     which is the tunnel's ONLY way to refresh a token the server kicked.
   *
   * WHY the gate must be shared rather than per-caller: every login kicks our
   * own previous session server-side (one-live-session-per-device), so two
   * gates = two racing logins = each kicking the other's fresh session, which
   * is exactly the self-inflicted churn this batch exists to prevent.
   * Single-flight is **process-level** (kaiauth 修法批 ③): the gate lives in
   * [[NeblinkSingleFlight]] keyed by `(url, networkId)`, so a hot-swap that
   * builds a FRESH client does NOT reset it — the old premise ("F1 guarantees
   * every consumer shares one instance") is no longer needed for this gate to
   * hold.
   *
   * `trigger` only labels the log line (attribution: which consumer noticed).
   * Returns true when a usable fresh session exists afterwards.
   */
  def ensureFreshSession(trigger: String): IO[Boolean] =
    autoLoginBlocked(s"self-heal:$trigger").flatMap {
      // 停摆期（被服务端 kick 后的自愈入口）：**不发任何登录请求**，直接报 false
      // ⇒ 调用方拿到原始 401/403 原文（前端提示需显式登录）。
      // 落点选择：门在 single-flight 闸**之前**——停摆期连闸都不该被占用
      // （否则并发消费者的 losers 会等在闸上，直到一次注定失败的登录走完。
      // r1 的失败点正是这条腿：闸本身不拦停摆，登录照发，register 照打。
      case Some(_) => IO.pure(false)
      case None =>
        // 单飞：赢家跑一次 silentRelogin，并发输家等它的 Bool 并复用。
        // `handleErrorWith ⇒ false`：silentRelogin 自身从不抛，唯一可能的错误是
        // **赢家 fiber 被取消**（闸会在 CancellationException 上发布并释放，
        // 输家由此得到可判读的失败，而不是在一个永不会有结果的 Deferred 上永久挂等）
        // ——取消 ≠ 新会话已建立，故如实报 false。
        NeblinkSingleFlight
          .serialize(sessionGateKey)(silentRelogin(trigger))
          .handleErrorWith(e => logger.warn(s"NebLink silent re-login did not complete: ${e.getMessage}").as(false))
    }

  /**
   * **证明性会话交换**（一次，无重登腿）—— 唯一调用面 =
   * `NeblinkEnrollment.persistImpl` 的「停摆门证据式解除」步骤。
   *
   * 语义 = 「用**当前** `activeDeviceToken` 走一次 `doLoginUnparked`，只看成不成」。
   * 返回 `true` 的**唯一**含义：这一刻本实例的凭据与服务端的凭据行**对得上**
   * （换取会话成功）。这正是「新凭据已铸成**且经一次成功交换证明有效**」里的后半句。
   *
   * 🔴 为什么**绕过**自动登录停摆门（`autoLoginBlocked`）：
   *  - 本方法只在「刚铸成新凭据 + 本进程已停摆」时被调用（见 persistImpl 的守卫），
   *    而停摆恰是**因为这次 enroll 自己**踢掉了自己的旧会话（服务端
   *    kick-on-re-enroll → `disconnect` 帧 → `markKickParked`）⇒ 若这里也走停摆门，
   *    新凭据**永远无法被证明**、停摆门永远无法带证据解除 ⇒ 回到「只有人显式登录能
   *    解锁」的死循环（本批要修的就是它）。
   *  - **有界**：恰一次请求；`allowRelogin = false` ⇒ **不**进 Logto hook、**不**发
   *    register、**不**判 401/403 重登；调用点在 enroll 单飞闸内
   *    （[[NeblinkEnrollment]] 的 `(deviceId, networkId)` 单飞）⇒ 一次 enroll
   *    ≤ 一次证明交换。**失败路径不解锁**（返回 false ⇒ 停摆门保持）。
   */
  def proveSessionExchange(deviceId: String, deviceName: String, platform: String): IO[Boolean] =
    doLoginUnparked(deviceId, deviceName, platform, Nil, allowRelogin = false).map(_.isRight)

  /**
   * 本客户端此刻手上的设备凭据（只读读数；2026-11-26 批 ③ 的吊销判据需要它判断
   * 「有没有可证明的凭据」—— `None` = legacy 共享秘密腿 / 已登出 ⇒ 无可证明者）。
   * 与 [[proveSessionExchange]] 同源：后者用的正是这个值。
   */
  def deviceTokenInHand: Option[String] = activeDeviceToken

  private def selfHeal[A](err: String, f: String => IO[Either[String, A]]): IO[Either[String, A]] =
    ensureFreshSession("api-auth-reject").flatMap {
      case true => replayAfterHeal(f, err)
      case false => IO.pure(Left(err))
    }

  /**
   * One replay attempt with the (possibly refreshed) session token. Reads the
   * token live so a re-login that swapped it in is picked up; no session
   * means the heal didn't produce one — surface the ORIGINAL error.
   */
  private def replayAfterHeal[A](f: String => IO[Either[String, A]], originalErr: String): IO[Either[String, A]] =
    sessionToken match
      case None => IO.pure(Left(originalErr))
      case Some(token) => f(token)

  /**
   * Silent re-login for the self-heal path. Uses the full public login chain
   * (allowRelogin = true): the kicked-session case re-exchanges the still
   * valid deviceToken; the revoked-deviceToken case additionally runs the
   * Logto hook. Never throws — failures map to false. `trigger` name-tags the
   * log line so a burst can be attributed to its consumer (API vs relay
   * tunnel).
   */
  private def silentRelogin(trigger: String): IO[Boolean] =
    identity match
      case None => IO.pure(false)
      case Some(getId) =>
        logger.warn(s"NebLink session rejected by server (401/403 auth) — attempting silent re-login [$trigger]") *>
          getId
            .flatMap { id =>
              login(id.deviceId, id.deviceName, id.platform, Nil).flatMap {
                case Right(_) => IO.pure(true)
                case Left(e) => logger.warn(s"NebLink silent re-login failed: $e").as(false)
              }
            }
            .handleErrorWith(e => logger.warn(s"NebLink silent re-login errored: ${e.getMessage}").as(false))

  private def withSessionRaw(method: String, path: String, body: String): IO[Either[String, String]] =
    withSession(token => sendRequest(method, s"${config.url}$path", body, Some(token)))

  private def withSessionJson[A](method: String, path: String, body: String)(using
    d: io.circe.Decoder[A]
  ): IO[Either[String, A]] =
    withSessionRaw(method, path, body).map(_.flatMap(resp => decode[A](resp).left.map(_.getMessage)))

  /**
   * Execute a tool on a remote device via the NebLink Server relay tunnel.
   * Used as fallback when P2P direct connection is unreachable (cross-network).
   * The request goes: this device -> Server -> target device's WS tunnel.
   */
  def relayExec(
    targetDeviceId: String,
    action: String,
    params: JsonObject,
    timeout: scala.concurrent.duration.FiniteDuration = nebflow.shared.DefaultRelayTimeout
  ): IO[Either[String, String]] =
    // B3（契约 2.16）：请求方声明「能解 relay_response 输出压缩」——server Box<RawValue>
    // 原样回放（零 relay 改动），旧应答端忽略未知键回 raw（混版安全）。params 不可变
    // ⇒ addDeclaration 返回新对象，调用方原值不动。总闸关 ⇒ 不声明。
    val wireParams = RelayRespGzip.addDeclaration(params)
    val body = Json
      .obj(
        "action" -> action.asJson,
        "params" -> wireParams.asJson,
        "projectRoot" -> System.getProperty("user.dir", ".").asJson
      )
      .noSpaces
    // 2026-09-10 隧道鉴权自愈批: this used to read sessionToken directly and
    // was therefore the one cross-device dispatch path WITHOUT the 401/403
    // self-heal (the friend batch registered it as a leftover). It now goes
    // through withSession, so "control the remote computer" recovers from a
    // kicked session exactly like search/list do — same shared gate, same
    // per-request single shot. The heal wraps ONLY the HTTP call: the decoded
    // `error` field is a remote-tool error, not an auth signal, and must never
    // feed the trigger.
    withSession(token =>
      dispatchRequest("POST", s"${config.url}/api/relay/$targetDeviceId/exec", body, Some(token), timeout)
    ).flatMap {
      case Right(respBody) =>
        // P6 诊断探针（delegate 断点追查，腿3 定案后）③A 侧 relay 响应 body 不再丢弃：
        // 200 回包的原始 body（{output,error}）是服务端 D3 盲区（服务端不记 body）在
        // 客户端的唯一读数——下次复现直接读出 B 回了 output 还是 error。relayNotify
        // 响应 body 同经本路径（relayNotify → relayExec），无需第二桩。DEBUG 级 +
        // 512B 截断防刷屏；下方 decode/output/error 提取语义零改动。
        // ⚠ 冲突面：本桩位于作者 WIP 文件（NeblinkClient.scala），合并时将与其 WIP 冲突。
        // P6 步2 修复（2026-10-14）：原 `logger.debug` 返回 IO[Unit]，在语句位置被
        // 丢弃 ⇒ 探针从未输出（步2 复现实证）。改用 debugSync 真打。
        logger.debugSync(
          s"P6 probe: relay exec response http=OK target=$targetDeviceId action=$action " +
            s"body=${respBody.take(512)}"
        )
        decode[Json](respBody) match
          case Right(json) =>
            val output = json.hcursor.downField("output").as[String].getOrElse("")
            val error = json.hcursor.downField("error").as[String].getOrElse("")
            if error.nonEmpty then IO.pure(Left(error))
            else
              // B3（契约 2.16）：标记形态 ⇒ 严格解码；任何解码失败＝协议错，整请求
              // 报错（绝不投半截数据）。无标记 ⇒ 原样通过（旧应答端/未压缩合法面）。
              RelayRespGzip.decode(output) match
                case Right(text) => IO.pure(Right(text))
                case Left(reason) => IO.pure(Left(s"relay_response output decode failed: $reason"))
          case Left(err) => IO.pure(Left(s"Decode error: ${err.getMessage}"))
      case Left(err) => IO.pure(Left(err))
    }

  end relayExec

  /**
   * 唯一出口：**默认超时**走可覆写的 `sendRequest`（既有测试桩零改动），
   * **自定义超时**走真实传输 `sendRequestTimed`（分块腿专用）。
   *
   * WHY 分流：把超时做成第 5 个参数会改掉 `sendRequest` 的签名 —— 而它是 5 个既有
   * 测试桩的覆写点，签名一变全部编译失败（本次实施实测命中）。分流让「既有语义零改动」
   * 与「分块腿按调用传超时」同时成立。
   */
  private def dispatchRequest(
    method: String,
    url: String,
    body: String,
    token: Option[String],
    timeout: scala.concurrent.duration.FiniteDuration
  ): IO[Either[String, String]] =
    if timeout == nebflow.shared.DefaultRelayTimeout then sendRequest(method, url, body, token)
    else sendRequestTimed(method, url, body, token, timeout)

  /**
   * Convert NebLink Server peers to neblink PeerInfo.
   *
   * C1 (2026-09-11 P2P 直连修复批): **keeps every declared endpoint**, ordered by
   * [[EndpointPreference]] (Tailscale → 同网段 → 其余), with `address` =
   * `endpoints.head` (the best candidate). Previously only `endpoints.head` was
   * kept and the rest discarded — in the incident that head was an unreachable
   * LAN address while the working Tailscale endpoint sat at index 1, so
   * `connect` had nothing to fall back to and `directOnline` stayed false
   * (方案 §1.2 (A), §3.2 结论 2). Consistent with the全端点 口径 already used by
   * [[peerAddresses]] (→ `NeblinkService.updateTrustedIps`).
   *
   * Presence v2: a peer the server explicitly flags online=false (lazy TTL
   * judgement) maps to lastSeen=0 — non-fresh, so the C3 freshness predicate
   * reports it offline. Without this mapping, an offline-flagged device would
   * refresh itself back to "online" on every heartbeat just by appearing in
   * the response, fighting the DeviceStatusUpdate push (C6).
   */
  def toNeblinkPeers(serverPeers: List[NeblinkPeerInfo], selfDeviceId: Option[String] = None): List[PeerInfo] =
    val prefixes = localPrefixes
    serverPeers
      // 卡②（2026-09-21）：self 过滤对称化——与 NeblinkService.handleAnnounce 的
      // `info.deviceId == id.deviceId ⇒ ignore self-announce` 同一判据；服务端名册回传
      // 本机自身时不得进设备面（否则本机会把自己列进设备面并拨通自己）。默认参 None ⇒
      // 既有调用点/测试零改，向后兼容。信任面 peerAddresses 不在本改动面。
      .filterNot(p => selfDeviceId.contains(p.deviceId))
      .filter(_.endpoints.nonEmpty)
      .map { p =>
        val urls = EndpointPreference.order(
          // IPv6 优先批：唯一拼装点 `EndpointPreference.urlOf`（v6 自动加方括号）——
          // 改前这里是裸的 `s"http://${ep.address}:${ep.port}"`，v6 地址会拼出不可解析的
          // 形态（`http://fd7a:115c:a1e0::1:6138`），等于「v6 地址塞进只认 v4 的地方」。
          p.endpoints.map(ep => EndpointPreference.urlOf(ep.address, ep.port)),
          prefixes
        )
        PeerInfo(
          deviceId = p.deviceId,
          deviceName = p.deviceName,
          platform = p.platform,
          address = urls.head,
          lastSeen = if p.online then System.currentTimeMillis() else 0L,
          endpoints = urls
        )
      }

  end toNeblinkPeers

  /**
   * Extract all peer IP addresses from NebLink Server peer list.
   *
   * 🔴 IPv4 专属（IPv6 优先批 2026-11-04）：本集合的唯一消费者是
   * `NeblinkService.updateTrustedIps` → `isTrustedPeer(remoteAddr)`，那是**连接源地址字符串
   * 精确匹配**。全仓没有 v6 文本规范化（压缩/展开/scope id 三种写法都合法），把 v6 塞进
   * 信任面只会制造「同一地址两种写法 ⇒ 匹配不上」的假阴性——那不会安全开洞，但会把一条
   * 已配对链路判成不可信。故 v6 只进**拨号候选面**（`endpoints`），不进信任面。
   */
  def peerAddresses(serverPeers: List[NeblinkPeerInfo]): Set[String] =
    serverPeers
      .flatMap(_.endpoints.map(_.address))
      .filterNot(EndpointPreference.isIpv6Literal)
      .toSet

  // ===== 跨设备 Nebula 邮件（device-mail 批，2026-09-15；契约 v2）=====

  /**
   * `POST {url}/api/relay/{target_device_id}/mail` —— 设备邮件发送端点（契约 v2 钉死形态：
   * **目标走路径**，body = 契约五键载荷本体；禁查询串、禁 body 内带 target、禁第二端点）。
   *
   * 鉴权/自愈面与 `relayExec` **同一缝**（`withSession` ⇒ 401/403 静默重登单发；
   * `dispatchRequest` ⇒ 默认超时走既有测试桩覆写点 `sendRequest`，自定义超时走
   * `sendRequestTimed`）——本方法**不新建**传输层、不改既有签名。
   *
   * 定向语义（v2 ②）：路径里的 `targetDeviceId` 是**唯一**投递目标，本方法无
   * fan-out 分支、无「找不到就广播」兜底（由调用方保证 id 已解析自对端名册）。
   *
   * 返回：`Right(RelayMailResult(id, delivered))`——`id` 用于 ack 的 `eventId`
   * （`"message-<id>"`）关联；响应体未携带可判读 id 时 `id` = `""`（**不伪造 id**，
   * 调用方据此登记「ack 无法关联」）。`delivered` = 服务端活体推送读数（B 批
   * 2026-09-16 加性取用；键缺席降级口径见 [[RelayMailResult]] scaladoc）。
   * `Left(可读错误)` = HTTP/鉴权/远端 error 面失败 ⇒ **未送达**
   * （由调用方如实报错，禁静默成功）。
   */
  /**
   * 设备邮件端点 URL（**唯一构造点**，契约 v2 ①：目标走路径）。
   * 纯函数 ⇒ spec 可直接断言形态（禁查询串、禁 body 内带 target、禁第二端点）。
   */
  def mailUrl(targetDeviceId: String): String =
    s"${config.url}/api/relay/$targetDeviceId/mail"

  def relayAgentMail(
    targetDeviceId: String,
    payload: Json,
    timeout: scala.concurrent.duration.FiniteDuration = nebflow.shared.DefaultRelayTimeout
  ): IO[Either[String, RelayMailResult]] =
    withSession(token =>
      dispatchRequest(
        "POST",
        mailUrl(targetDeviceId),
        payload.noSpaces,
        Some(token),
        timeout
      )
    ).flatMap {
      case Right(respBody) =>
        decode[Json](respBody) match
          case Right(json) =>
            val err = json.hcursor.downField("error").as[String].getOrElse("")
            if err.nonEmpty then IO.pure(Left(err))
            else
              // id 键名未在契约里冻结（契约只冻结 ack 的 `eventId` 前缀 `"message-<id>"`）
              // ⇒ 宽容读取 `messageId` → `eventId` → `id`，缺席即空串（**不伪造 id**；
              // 调用方据此登记「ack 无法关联」并留读数）。
              val hc = json.hcursor
              val rawId = hc
                .downField("messageId")
                .as[String]
                .toOption
                .orElse(hc.downField("eventId").as[String].toOption)
                .orElse(hc.downField("id").as[String].toOption)
                .getOrElse("")
              // B 批（2026-09-16 作者裁定「路径 B」）：**加性**取用服务端 `delivered`
              // 键（活体推送读数）。🔴 只在**显式** `true` 时才声称推送；键缺席 /
              // 非布尔 ⇒ `false`（保守支，逐字口径见 [[RelayMailResult]] scaladoc）。
              // 既有键（`error` / id 三候选）的判读**逐字不变**。
              val delivered = hc.downField("delivered").as[Boolean].toOption.getOrElse(false)
              IO.pure(Right(RelayMailResult(DeviceMail.stripMessagePrefix(rawId), delivered)))
            end if
          case Left(_) =>
            // 非 JSON 响应（例如纯文本 ack）⇒ 原样交出（调用方按 ack 形态再判一次）；
            // `delivered` 无读数 ⇒ 保守支 `false`（与键缺席**同**口径）。
            IO.pure(Right(RelayMailResult(DeviceMail.stripMessagePrefix(respBody), false)))
      case Left(err) => IO.pure(Left(err))
    }

  // ===== Relay file transfer (FileTransfer action) =====

  /** Pull a file from a remote device via relay. Returns (base64 content, size). */
  def relayTransferGet(targetDeviceId: String, path: String): IO[Either[String, (String, Long)]] =
    val params = JsonObject("direction" -> "get".asJson, "path" -> path.asJson)
    relayExec(targetDeviceId, "FileTransfer", params).flatMap {
      case Right(output) =>
        decode[Json](output) match
          case Right(json) =>
            val contentB64 = json.hcursor.downField("content").as[String].getOrElse("")
            val size = json.hcursor.downField("size").as[Long].getOrElse(0L)
            if contentB64.isEmpty then IO.pure(Left("Empty response"))
            else IO.pure(Right((contentB64, size)))
          case Left(err) => IO.pure(Left(s"Decode error: ${err.getMessage}"))
      case Left(err) => IO.pure(Left(err))
    }

  /** Push a file to a remote device via relay. Returns size in bytes. */
  def relayTransferPut(
    targetDeviceId: String,
    path: String,
    contentB64: String,
    overwrite: Boolean
  ): IO[Either[String, Long]] =
    val params = JsonObject(
      "direction" -> "put".asJson,
      "path" -> path.asJson,
      "content" -> contentB64.asJson,
      "overwrite" -> overwrite.asJson
    )
    relayExec(targetDeviceId, "FileTransfer", params).flatMap {
      case Right(output) =>
        decode[Json](output) match
          case Right(json) =>
            val size = json.hcursor.downField("size").as[Long].getOrElse(0L)
            IO.pure(Right(size))
          case Left(err) => IO.pure(Left(s"Decode error: ${err.getMessage}"))
      case Left(err) => IO.pure(Left(err))
    }
  end relayTransferPut

  // ===== Relay 分块腿（附件腿批，2026-09-12）=====
  //
  // 语义**收紧**（relay 腿不再是「整块 base64 + 自证 hash」）：
  //   - 逐块承载（单块有界，不整件驻留 —— 不变量 I4）；
  //   - 接收端**自算**并回传块摘要与（末块）整件摘要 —— 不变量 I2，禁自证；
  //   - **按调用传超时**（禁把全局 10 s 放宽 —— 该方法是所有 relay 调用的共用路径，
  //     放宽会改掉工具执行/好友消息的既有语义）。
  //
  // 通道能力**保留**：`FileTransferAction` / `relayTransferGet|Put` /
  // `/api/neblink/transfer` / `NeblinkService.receiveFile|sendFile` 一个不删，
  // 本组方法只是给同一条 relay 腿加上分块参数。

  /**
   * 推**一块**给远端（relay 腿）。返回远端自算的摘要回执。
   *
   * `transferId`（dropnam 批，**可选键**）：本次块所属的 transfer —— 接收端据此判
   * 「这条路径上已有字节是**本次的续传**还是**别人的件**」。旧接收端忽略未知键 ⇒ 向后兼容；
   * 缺省 `None` = 不声明归属（接收端对已存在非空目标一律 fail-closed 拒绝，见
   * `AttachContract.Codes.FileExistsRefusingAppend`）。
   */
  def relayTransferPutChunk(
    targetDeviceId: String,
    path: String,
    contentB64: String,
    chunkIndex: Int,
    totalBytes: Long,
    chunkSize: Int,
    chunkSha256: String,
    wholeSha256: String,
    overwrite: Boolean,
    timeout: scala.concurrent.duration.FiniteDuration,
    transferId: Option[String] = None
  ): IO[Either[String, Json]] =
    val baseParams = JsonObject(
      "direction" -> "put".asJson,
      "path" -> path.asJson,
      "content" -> contentB64.asJson,
      "overwrite" -> overwrite.asJson,
      // 分块参数：缺失 ⇒ 旧端按整件语义处理（向后兼容矩阵 §3.9）
      "chunkIndex" -> chunkIndex.asJson,
      "totalBytes" -> totalBytes.asJson,
      "chunkSize" -> chunkSize.asJson,
      "chunkSha256" -> chunkSha256.asJson,
      "wholeSha256" -> wholeSha256.asJson
    )
    val params = transferId.map(t => baseParams.add("transferId", t.asJson)).getOrElse(baseParams)
    relayExec(targetDeviceId, "FileTransfer", params, timeout).flatMap {
      case Right(output) =>
        decode[Json](output) match
          case Right(json) => IO.pure(Right(json))
          case Left(err) => IO.pure(Left(s"Decode error: ${err.getMessage}"))
      case Left(err) => IO.pure(Left(err))
    }

  end relayTransferPutChunk

  /** 续传探针（relay 腿）：问远端当前 offset 与其自算的前缀摘要。 */
  def relayTransferProbe(
    targetDeviceId: String,
    path: String,
    timeout: scala.concurrent.duration.FiniteDuration
  ): IO[Either[String, Json]] =
    val params = JsonObject(
      "direction" -> "probe".asJson,
      "path" -> path.asJson
    )
    relayExec(targetDeviceId, "FileTransfer", params, timeout).flatMap {
      case Right(output) =>
        decode[Json](output) match
          case Right(json) => IO.pure(Right(json))
          case Left(err) => IO.pure(Left(s"Decode error: ${err.getMessage}"))
      case Left(err) => IO.pure(Left(err))
    }

  end relayTransferProbe

  /** Send a notification message to a remote device via relay (Notify action). */
  def relayNotify(targetDeviceId: String, channel: String, payload: Json): IO[Either[String, String]] =
    val params = JsonObject(
      "channel" -> channel.asJson,
      "payload" -> payload
    )
    relayExec(targetDeviceId, "Notify", params)

  /** Trigger a remote update on a device via relay (RemoteUpdate action). */
  def relayUpdate(targetDeviceId: String, beta: Boolean): IO[Either[String, String]] =
    val params = JsonObject("beta" -> beta.asJson)
    relayExec(targetDeviceId, "RemoteUpdate", params)

  // ===== Private helpers =====

  /**
   * HTTP transport seam. `protected` (not private) so NeblinkClientReloginSpec's
   * stub subclass can inject a canned transport and observe the full retry
   * chain — hook entry count + retry-request body — without real sockets.
   *
   * ⚠️ 附件腿批（2026-09-12）：本方法的**签名与语义保持不变** —— 它仍是既有
   * 测试桩的**唯一覆写点**，并承担**默认超时**（`DefaultRelayTimeout` = 10 s）的
   * 全部调用。分块腿要「按调用传超时」，但它**不得**改掉这个共用路径的既有语义
   * （设计件 §3.5：全局放宽会连带改掉工具执行 / 好友消息的行为）。
   */
  protected def sendRequest(
    method: String,
    url: String,
    body: String,
    token: Option[String]
  ): IO[Either[String, String]] =
    sendRequestTimed(method, url, body, token, nebflow.shared.DefaultRelayTimeout)

  /**
   * 真实 HTTP 传输实现，**超时按调用传**。默认值 = 10 s（与既有行为一致）。
   * 分块腿传更长超时（块级 30 s / 60 s），服务端 waiter 120 s 是其硬上界。
   */
  protected def sendRequestTimed(
    method: String,
    url: String,
    body: String,
    token: Option[String],
    timeout: scala.concurrent.duration.FiniteDuration
  ): IO[Either[String, String]] =
    IO.blocking {
      try
        val builder = HttpRequest
          .newBuilder()
          .uri(URI.create(url))
          .timeout(java.time.Duration.ofMillis(timeout.toMillis))
        token.foreach(t => builder.header("Authorization", s"Bearer $t"))
        if method == "POST" then
          builder.header("Content-Type", "application/json")
          if body.nonEmpty then builder.POST(HttpRequest.BodyPublishers.ofString(body))
          else builder.POST(HttpRequest.BodyPublishers.noBody())
        else if method == "PUT" then
          builder.header("Content-Type", "application/json")
          builder.PUT(HttpRequest.BodyPublishers.ofString(body))
        else if method == "DELETE" then builder.DELETE()
        else builder.GET()
        val request = builder.build()
        val response = nebflow.net.HttpFaces.neblinkRestSend(
          request,
          HttpResponse.BodyHandlers.ofString(),
          timeout.toMillis,
          idempotent = method == "GET" || method == "HEAD"
        )
        NeblinkClient.noteTransportRecovered(url) // 条目 5：有应答 = 传输面活着（只加日志）
        if response.statusCode() >= 200 && response.statusCode() < 300 then Right(response.body())
        else Left(s"HTTP ${response.statusCode()}: ${response.body()}")
      catch
        case e: Exception =>
          // D4(a) instrument: bucket + count + log before the value is
          // collapsed (the Left text below is deliberately unchanged).
          NeblinkClient.noteOutboundFailure(e, method, url, logger)
          // Some JDK-native exceptions (e.g. bare ConnectException) carry a
          // null message — fall back to toString so downstream Left values
          // never NPE on encoding/logging.
          Left(if e.getMessage == null then e.toString else e.getMessage)
    }.handleErrorWith(e => IO.pure(Left(e.getMessage)))

  /**
   * 账号域「我登出了」补投端点（步骤 4，`LogoutNotifyOutbox.drain` 消费端）：
   * 向中继上报待决账号登出通知（携带幂等键 `id`）；2xx / 409(已处理) 视为送达，
   * 其余状态码或传输异常抛出以令 `LogoutNotifyOutbox` 留盘 + 递增 `attempts`。
   */
  def sendLogoutNotify(entry: nebflow.neblink.identity.LogoutNotifyOutbox.Entry): IO[Unit] =
    val payload = io.circe.Json
      .obj(
        "id" -> entry.id.asJson,
        "accountSub" -> entry.accountSub.asJson,
        "email" -> entry.email.asJson,
        "reason" -> entry.reason.asJson,
        "enqueuedAt" -> entry.enqueuedAt.asJson
      )
      .noSpaces
    withSession { token =>
      sendRequestJsonWithStatus(
        "POST",
        s"${config.url}${NeblinkClient.LogoutNotifyEndpoint}",
        payload,
        Some(token)
      ).flatMap {
        case Left(err) => IO.pure(Left(err))
        case Right((status, body)) =>
          NeblinkClient.interpretLogoutNotifyResponse(entry, status, body).attempt.map {
            case Right(()) => Right(())
            case Left(e) => Left(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))
          }
      }
    }.flatMap {
      case Right(()) => IO.unit
      case Left(err) => IO.raiseError(new java.io.IOException(s"logout-notify failed: $err"))
    }

  // ── 账号级 E2EE 盲密文同步（M1） ──────────────────────────────────────────

  private def sendSyncHttp(
    method: String,
    url: String,
    body: String,
    token: Option[String],
    extraHeaders: List[(String, String)] = Nil
  ): IO[Either[String, (Int, String, Option[String])]] =
    IO.blocking {
      try
        val timeout = nebflow.shared.DefaultRelayTimeout
        val builder = HttpRequest
          .newBuilder()
          .uri(URI.create(url))
          .timeout(java.time.Duration.ofMillis(timeout.toMillis))
        token.foreach(t => builder.header("Authorization", s"Bearer $t"))
        extraHeaders.foreach { case (k, v) => builder.header(k, v) }
        if method == "POST" then
          builder.header("Content-Type", "application/json")
          if body.nonEmpty then builder.POST(HttpRequest.BodyPublishers.ofString(body))
          else builder.POST(HttpRequest.BodyPublishers.noBody())
        else if method == "PUT" then
          builder.header("Content-Type", "application/json")
          builder.PUT(HttpRequest.BodyPublishers.ofString(body))
        else if method == "DELETE" then builder.DELETE()
        else builder.GET()
        val response = nebflow.net.HttpFaces.neblinkRestSend(
          builder.build(),
          HttpResponse.BodyHandlers.ofString(),
          timeout.toMillis,
          idempotent = method == "GET" || method == "HEAD"
        )
        NeblinkClient.noteTransportRecovered(url)
        val etag =
          val opt = response.headers().firstValue("ETag")
          if opt.isPresent then Some(opt.get()) else None
        Right((response.statusCode(), response.body(), etag))
      catch
        case e: Exception =>
          NeblinkClient.noteOutboundFailure(e, method, url, logger)
          Left(if e.getMessage == null then e.toString else e.getMessage)
    }.handleErrorWith(e => IO.pure(Left(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))))

  override def syncPull(
    since: Option[String] = None,
    family: Option[String] = None,
    ifNoneMatch: Option[String] = None
  ): IO[Either[String, CloudSyncPullResult]] =
    withSession { token =>
      val qp = List(
        Some(s"mode=${CloudSyncCodec.SyncModeManaged}"),
        since.filter(_.nonEmpty).map(s => s"since=${enc(s)}"),
        family.filter(_.nonEmpty).map(f => s"family=${enc(f)}")
      ).flatten
      val qs = "?" + qp.mkString("&")
      val headers = ifNoneMatch.filter(_.nonEmpty).map(e => "If-None-Match" -> e).toList
      sendSyncHttp("GET", s"${config.url}${CloudSyncCodec.SyncEndpointPath}$qs", "", Some(token), headers).map {
        case Left(err) => Left(err)
        case Right((304, _, etag)) =>
          Right(
            CloudSyncPullResult(
              notModified = true,
              etag = etag.orElse(ifNoneMatch),
              serverTime = System.currentTimeMillis(),
              items = Nil
            )
          )
        case Right((status, body, etag)) if status >= 200 && status < 300 =>
          CloudSyncCodec.decodePullResult(body, etag)
        case Right((status, _, _)) =>
          Left(s"HTTP $status")
      }
    }

  override def syncPush(items: List[CloudSyncPushItem]): IO[Either[String, CloudSyncPushResult]] =
    if items.isEmpty then IO.pure(Right(CloudSyncPushResult(None, System.currentTimeMillis(), 0)))
    else
      withSession { token =>
        val payload = CloudSyncCodec.encodePushRequest(items)
        sendSyncHttp("PUT", s"${config.url}${CloudSyncCodec.SyncEndpointPath}", payload, Some(token)).map {
          case Left(err) => Left(err)
          case Right((status, body, etag)) if status >= 200 && status < 300 =>
            CloudSyncCodec.decodePushResult(body, etag, items.size)
          case Right((status, _, _)) =>
            Left(s"HTTP $status")
        }
      }

end NeblinkClient

object NeblinkClient:

  /** 账号域登出补投专用契约端点（受权、按 `id` 幂等）。 */
  val LogoutNotifyEndpoint: String = "/api/device/logout-notify"

  /** 2xx 与 409（幂等重复）均视为服务端已确认消费，其余状态码保盘待下次重放。 */
  def interpretLogoutNotifyResponse(
    entry: nebflow.neblink.identity.LogoutNotifyOutbox.Entry,
    status: Int,
    body: String
  ): IO[Unit] =
    if (status >= 200 && status < 300) || status == 409 then IO.unit
    else IO.raiseError(new java.io.IOException(s"logout-notify(${entry.id}) HTTP $status: ${body.take(160)}"))

  // 严格DAG第⑥步第二批裁定(2026-09-27,R7):DefaultRelayTimeout 自本处剪出下沉
  // nebflow.shared(承载件 shared/PeerModels.scala,顶层 val);NeblinkClient 内部与
  // core.NeblinkClientPort 的 relayExec/relayAgentMail 成员默认参统一引用该 shared
  // 常量(签名逐字一致因两侧同改指,行为等值)。

  /**
   * E2 单块上传超时（工程值，非冻结口径）：一块 ≤ `AttachContract.ChunkSize`
   * （4 MiB）；60 s 对局域网/公网都留足余量，且**不**改动 [[DefaultRelayTimeout]]。
   */
  val ChunkUploadTimeout: scala.concurrent.duration.FiniteDuration =
    scala.concurrent.duration.FiniteDuration(60, scala.concurrent.duration.SECONDS)

  /**
   * E3 整件下载超时（工程值）：单件上限 = 作者给定数 1,073,741,824 B（1024 MB = 1 GiB）。
   *
   * ⚠️ 上限升到 1 GiB 后本超时的**有效含义变了**（2026-09-14 r2 登记，本批未改值）：
   * 300 s 走完 1 GiB 需要 ≥3.6 MB/s 的持续吞吐；更慢的链路会在中途 `HttpTimeout`
   * 失败（该腿是**整件一个请求**，不是分块 ⇒ 没有断点续传兜底）。是否放宽/改分块
   * 属设计裁定，见报告开放项。
   */
  val AttachmentDownloadTimeout: scala.concurrent.duration.FiniteDuration =
    scala.concurrent.duration.FiniteDuration(300, scala.concurrent.duration.SECONDS)

  /**
   * 自动登录被停摆门拒绝时的错误原文（2026-09-14 踢旧批 r2）。它走 `Left(...)`
   * 通道，与网络/服务端失败在调用方侧可区分（自愈把它翻成 `false` ⇒ 用户看到
   * 原始 401 并被告知需显式登录），且**不含任何 URL / 凭据**，可安全落日志。
   */
  val KickParkedAutoLoginRefusal: String =
    "Signed out on another device — automatic re-login and re-registration are parked " +
      "until an explicit user login"

  // ────────────────────────────────────────────────────────────────────────
  // Outbound failure buckets — the D4(a) instrument (clientperf 批, 2026-09-13)
  // ────────────────────────────────────────────────────────────────────────
  //
  // WHY: every transport failure in sendRequestTimed used to collapse into one
  // `String` (`Left(e.getMessage)`), so nothing downstream could tell a connect
  // timeout from a GOAWAY from a closed connection. Without that separation the
  // h1/h2 re-evaluation (设计件 §3.4 R4) has no judge-red signal at all — one
  // green run proves nothing about an intermittent failure.
  //
  // WHAT is unchanged (hard constraints of this batch): the returned value keeps
  // exactly the same shape (`Left(message)` text untouched), no wire change (no
  // request/response/header touched), no new file, no protocol change, no new
  // dependency — the buckets only ADD one WARN line each through the existing
  // NebflowLogger pipeline.

  /** Bucket labels — the judge-red vocabulary (设计件 §3.1/§3.2). */
  object Bucket:
    val ConnectTimeout = "HttpConnectTimeoutException"
    val Timeout = "HttpTimeoutException"
    val Goaway = "IOException(GOAWAY)"
    val ConnClosed = "IOException(closed/reset)"
    val Other = "other"

  private val outboundFailureCounts =
    new java.util.concurrent.ConcurrentHashMap[String, java.util.concurrent.atomic.AtomicLong]()

  /**
   * Classify one transport failure. NOTE the order: `HttpConnectTimeoutException`
   * extends `HttpTimeoutException` extends `IOException`, so the most specific
   * class must be matched first or every connect timeout would land in the
   * plain-timeout bucket. A GOAWAY is only distinguishable by message text
   * (the JDK raises a bare `IOException`), hence the message probes.
   */
  private[neblink] def bucketOf(e: Throwable): String =
    e match
      case _: java.net.http.HttpConnectTimeoutException => Bucket.ConnectTimeout
      case _: java.net.http.HttpTimeoutException => Bucket.Timeout
      case io: java.io.IOException =>
        val m = Option(io.getMessage).getOrElse("").toLowerCase
        if m.contains("goaway") then Bucket.Goaway
        else if m.contains("closed") || m.contains("reset") then Bucket.ConnClosed
        else Option(io.getCause).filter(_ ne io).map(bucketOf).getOrElse(Bucket.Other)
      case _ => Bucket.Other

  /**
   * One classified failure: bump the bucket, then log the raw evidence line.
   * Called from inside `sendRequestTimed`'s catch — sync logger on purpose
   * (we are already on `IO.blocking`). Never throws: the instrument must not
   * be able to change the request outcome.
   *
   * 条目 5（2026-12-01 relay-exec 观测面，只加日志）：桶同时落一条
   * `conn-event layer=link-server dir=out event=retry reason=<bucket>`（经注入
   * sink → ConnectionEventLog；重复风暴由其 60s 窗聚合承担）。注意 `503 no_tunnel`
   * 这类**应用层**响应不进桶——有 HTTP 应答 = 传输面没死，桶面只收传输类失败。
   */
  private[neblink] def noteOutboundFailure(e: Exception, method: String, url: String, logger: NebflowLogger): Unit =
    try
      val bucket = bucketOf(e)
      val count = outboundFailureCounts
        .computeIfAbsent(bucket, _ => new java.util.concurrent.atomic.AtomicLong(0L))
        .incrementAndGet()
      lastOutboundFailureAtMs = System.currentTimeMillis()
      connEventSink(
        nebflow.shared.ConnectionEvent(
          "link-server",
          "out",
          hostShapeOf(url),
          "-",
          -1,
          "retry",
          bucket,
          pathShapeOf(url),
          -1L,
          -1L
        )
      )
      // Single self-contained line (the 1-arg `warnSync`) so all fields form one
      // greppable token stream for the judge-red greps. Style choice, not a
      // workaround: the kv overload renders its pairs fine (probe-measured —
      // see the clientperf evidence dir, 19-temp-kvprobe.log).
      logger.warnSync(
        s"NebLink outbound request failed bucket=$bucket bucketCount=$count method=$method" +
          s" path=${pathShapeOf(url)} at=${java.time.Instant.now()}" +
          s" errorClass=${e.getClass.getSimpleName} error=${scrub(Option(e.getMessage).getOrElse(e.toString))}"
      )
    catch case _: Throwable => ()

  /**
   * 传输面恢复行（条目 5，只加日志）：一次**有 HTTP 应答**的成功（任意状态码 =
   * 传输面活着）之后，若此前 60s 内真有过传输类失败 ⇒ 落一条
   * `conn-event layer=link-server event=up reason=transport-recovered`。间隔超窗
   * ⇒ 不发（陈旧恢复不刷屏）；与失败行同走注入 sink。
   */
  private[neblink] def noteTransportRecovered(url: String): Unit =
    try
      val last = lastOutboundFailureAtMs
      if last > 0L then
        lastOutboundFailureAtMs = 0L
        val now = System.currentTimeMillis()
        if now - last < TransportRecoveredWindowMs then
          connEventSink(
            nebflow.shared.ConnectionEvent(
              "link-server",
              "out",
              hostShapeOf(url),
              "-",
              -1,
              "up",
              "transport-recovered",
              "",
              0L,
              -1L
            )
          )
    catch case _: Throwable => ()

  /** 传输失败→恢复行的观察窗（60s：与 ConnectionEventLog 风暴窗同量级）。 */
  private[neblink] val TransportRecoveredWindowMs: Long = 60_000L

  @volatile private var lastOutboundFailureAtMs: Long = 0L

  /** conn-event 出口缝（默认 = ConnectionEventLog 单例；spec 注入记录桩保证确定性）。 */
  @volatile private var connEventSink: nebflow.shared.ConnectionEvent => Unit =
    e => nebflow.shared.ConnectionEventLog.current.logEvent(e)

  private[neblink] def setConnEventSink(s: nebflow.shared.ConnectionEvent => Unit): Unit = connEventSink = s

  private[neblink] def resetConnEventSink(): Unit =
    connEventSink = e => nebflow.shared.ConnectionEventLog.current.logEvent(e)

  /** spec 缝：把「上次传输失败时刻」拨老（验证恢复行的超窗不发臂）。 */
  private[neblink] def ageLastOutboundFailureForSpec(ageMs: Long): Unit =
    lastOutboundFailureAtMs = math.max(0L, lastOutboundFailureAtMs - ageMs)

  /** URL 的 host（conn-event 的 peer 字段标准词汇；解析失败 ⇒ "-"）。 */
  private def hostShapeOf(url: String): String =
    try
      val u = URI.create(url)
      Option(u.getHost).filter(_.nonEmpty).getOrElse("-")
    catch case _: Throwable => "-"

  /** Per-bucket totals since JVM start (observation seam). */
  private[neblink] def outboundFailureSnapshot: Map[String, Long] =
    outboundFailureCounts.asScala.map { case (k, v) => k -> v.get() }.toMap

  /** Test seam — the counters are JVM-global, so specs reset them. */
  private[neblink] def resetOutboundFailureCounters(): Unit = outboundFailureCounts.clear()

  /**
   * Path SHAPE only, for logs: no query string, no host, no token. Segments
   * that look like identifiers (any digit, or a non `[A-Za-z0-9._-]` byte —
   * UUIDs, hex ids, percent-encoded values) collapse to `:id`, so
   * `/api/friends/<id>/messages?token=…` logs as `/api/friends/:id/messages`.
   */
  private[neblink] def pathShapeOf(url: String): String =
    val cut =
      val q = url.indexOf('?')
      val h = url.indexOf('#')
      List(q, h).filter(_ >= 0).minOption.getOrElse(url.length)
    val pathOnly = url.substring(0, cut)
    val schemeEnd = pathOnly.indexOf("://")
    val path =
      if schemeEnd >= 0 then
        val slash = pathOnly.indexOf('/', schemeEnd + 3)
        if slash < 0 then "/" else pathOnly.substring(slash)
      else pathOnly
    if path.isEmpty then "/" else path.split("/", -1).map(maskPathSegment).mkString("/")

  private def maskPathSegment(s: String): String =
    if s.isEmpty then ""
    else if s.exists(_.isDigit) then ":id"
    else if s.forall(c => c.isLetter || c == '-' || c == '_' || c == '.') then s
    else ":id"

  /**
   * Belt-and-braces scrub for the logged message: a query string, a bearer
   * token or a `secret=…` pair must never reach the log line (the path shape
   * is already host- and query-free, this covers the free-text message).
   */
  private def scrub(s: String): String =
    s.replaceAll("(?i)bearer\\s+\\S+", "Bearer <redacted>")
      .replaceAll("(?i)(token|secret|password|api[_-]?key)=[^\\s&]+", "$1=<redacted>")
      .replaceAll("(?i)(https?://[^\\s]*)\\?[^\\s]*", "$1?<redacted>")

  /** HTTP 401 marker from sendRequest's `HTTP <code>: <body>` error shape. */
  private[neblink] def isUnauthorized(err: String): Boolean =
    err.startsWith("HTTP 401")

  /**
   * Self-heal trigger for withSession requests (2026-09-10 friend-search
   * incident, F2). Narrow by design: a re-login kicks our own previous
   * session server-side (one-live-session policy), so ONLY server auth
   * rejections may enter the heal path —
   *  - 401: unconditional (unauthorized = session/token problem);
   *  - 403: only when the body carries the server's token-rejection shape
   *    ("Missing or invalid token", friends.rs require_user_or_device).
   *    Business 403s ("not_blocker", "not_friend", ...) contain no "token"
   *    and stay untouched.
   */
  private[neblink] def sessionRecoverable(err: String): Boolean =
    isUnauthorized(err) || (err.startsWith("HTTP 403") && err.toLowerCase.contains("token"))

  /**
   * Phase-1 gate for the deviceToken-rejected path — the ONLY route to the
   * silent re-login hook (single call site in doLogin, grep-audited).
   *
   * The single-shot anti-loop guarantee lives here: `allowRelogin` is true
   * only on the first attempt; the post-relogin retry passes false, so a
   * fresh 401 can never re-enter the hook. An unbounded retry loop would
   * re-send the full login request and re-run the refresh-token rotation
   * forever, burning provider tokens. Regression nails (NeblinkClientReloginSpec):
   * pure-gate quadrants + full-chain single-shot + mutation red for
   * both the gate check and the `allowRelogin = false` call-site constant.
   *
   * 🔴 **凭据族 403**（kaiauth 修法批 ①，2026-09-16 作者「治本」已批）：
   * 修前本闸只认 `HTTP 401`，而服务端「凭据被覆盖 / 无凭据行」的踢出语义是
   * `POST /api/device/session` 的 **403** `{"error":"Invalid device credential"}`
   * （跨仓只读 `neblink-server/src/routes.rs:1366-1379`；客户端发它的唯一处 =
   * `doLoginUnparked` 的凭据腿）⇒ 该 403 落不到任何自愈腿，每拍只剩
   * `discover → login → 403`。
   *
   * 判据形态 = **调用面映射**（作者给二选一里的**更窄者 (a)**）：`credentialLeg`
   * 由**本次请求实际走的那条腿**决定（`Some` = `/api/device/session`，
   * `None` = legacy `/api/device/login`），因此
   *   - **不**依赖响应体字面（与服务端信封无耦合，服务端改文案不失效）；
   *   - **不**可能把业务 403 纳入：业务 403 只出现在 `withSession` 的 API 面，那条
   *     腿的闸是 [[sessionRecoverable]]（要求 body 含 `token`），**不调用本方法**；
   *   - legacy 共享秘密腿的 403（`/api/device/login` 的 `forbidden(&err)`，同源只读
   *     `routes.rs:1252`）**不**算凭据族 ⇒ 不触发重登（与修前逐字一致）。
   *
   * 401 的语义**逐字不变**（无条件通过，与 `credentialLeg` 无关）——
   * `NeblinkClientReloginSpec` 的纯函数四象限是该语义的回归钉。
   */
  private[neblink] def reloginAllowed(err: String, allowRelogin: Boolean, credentialLeg: Boolean = false): Boolean =
    allowRelogin && (isUnauthorized(err) || (credentialLeg && isCredentialFamilyRejection(err)))

  /**
   * 凭据族拒收的**状态码判据**（403 = 服务端 `verify_device_credential` 失败的唯一
   * 应答码）。**单独拆出来**是为了让「调用面 + 状态码」两个因子各自可测：调用面锚
   * （`credentialLeg`）在 [[reloginAllowed]] 的调用点，状态码在场函数里。
   *
   * ⚠️ 本判据**只在凭据腿的失败分支**上有意义（`doLoginUnparked`，
   * grep 可核唯一调用面）——它不是「任何 403 都该重登」的许可。
   */
  private[neblink] def isCredentialFamilyRejection(err: String): Boolean =
    err.startsWith("HTTP 403")

  /**
   * Phase-2 decision after the hook ran: a fresh token retries the session
   * exchange exactly once; None (hook not configured / unavailable / failed)
   * surfaces the ORIGINAL error so the frontend prompts a fresh login.
   */
  private[neblink] def reloginOutcome(hookResult: Option[String], originalErr: String): Either[String, String] =
    hookResult.toRight(originalErr)

end NeblinkClient
