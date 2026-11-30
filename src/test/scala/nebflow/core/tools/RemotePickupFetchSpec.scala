package nebflow.core.tools

import cats.effect.IO
import cats.effect.std.Dispatcher
import cats.effect.unsafe.implicits.global
import io.circe.Json
import munit.FunSuite
import nebflow.core.{DeviceIdentityView, NeblinkClientPort, NeblinkServicePort, PresenceServicePort, RelayTunnelPort}
import nebflow.shared.{PathUtil, PeerInfo}

import java.nio.file.Files

/**
 * RemotePickupFetch —— 跨机 Pop 取件编排的**防御性组件测试**（跨机 Pop 批
 * 2026-11-29）。合成对端（假名册 + 不可达地址 + 无 relay），全部断言落在
 * 「失败必须诚实」面上：
 *
 *  ① 探测失败（= 对端拒绝/离线的合成形态）⇒ **绝不**放行本机持久层旧缓存
 *     ——预埋一份指纹吻合的缓存条目，fetch 仍必须走拉取腿并以 Left 收场
 *     （对端出口闸收回授权后，旧缓存不能继续出件——TTL 不是权限撤销的替代品）；
 *  ② 对端不可达 ⇒ Left 携带**可读**的传输原因（绝不静默回落本机路径）。
 *
 * 成功拉取腿（分块协议/逐块校验/断点续传）由既有 M2 车道 spec 覆盖；本套件
 * 只钉编排层的诚实语义，不伪造传输成功。
 */
class RemotePickupFetchSpec extends FunSuite:

  private lazy val dispatcher: Dispatcher[IO] =
    Dispatcher.parallel[IO].allocated.map(_._1).unsafeRunSync()

  private val Peer = PeerInfo(
    deviceId = "peer-device-id",
    deviceName = "peer-box",
    platform = "test",
    address = "http://127.0.0.1:1", // 端口 1 = 合成不可达
    deviceSecret = "secret-for-tests"
  )

  private val remotePath = "/srv/exports/report.md"

  /** 静态假名册：identity 是「本机」，peers 恒返回那个不可达合成对端。 */
  private final class StaticNeblink extends NeblinkServicePort:

    def identity: IO[DeviceIdentityView] = IO.pure(new DeviceIdentityView:
      def deviceId: String = "self-device-id"
      def deviceName: String = "self-box"
      def userDescription: String = ""
      def platform: String = "test"
      def capabilities: Map[String, String] = Map.empty)
    def peers: IO[List[PeerInfo]] = IO.pure(List(Peer))
    def scanNow: IO[List[PeerInfo]] = IO.pure(List(Peer))
    def addDataHandler(handler: Json => IO[Unit]): IO[Unit] = IO.unit
    def sendData(deviceId: String, channel: String, payload: Json): IO[Boolean] = IO.pure(false)
    def relayClientOpt: Option[NeblinkClientPort] = None

    private[nebflow] def httpBackend: sttp.client4.SyncBackend =
      sttp.client4.httpclient.HttpClientSyncBackend()
    def relayTunnelOpt: Option[RelayTunnelPort] = None
    def presenceServiceOpt: Option[PresenceServicePort] = None
    def syncIntervalSec: IO[Int] = IO.pure(45) // rosterflag 批 A1 端口成员：stub 与谓词无关，给中性窗口

  // dataRoot 隔离（FileOpenCache 持久层全进临时根；套件间零串扰）——LaneSpec 同款。
  private var savedRoot: os.Path = os.pwd

  override def beforeEach(context: munit.BeforeEach): Unit =
    super.beforeEach(context)
    savedRoot = PathUtil.dataRoot
    PathUtil.setDataRoot(os.Path(Files.createTempDirectory("nb-pop-fetch-root")))

  override def afterEach(context: munit.AfterEach): Unit =
    PathUtil.setDataRoot(savedRoot)
    FileOpenCache.dropProcessStateForTest()
    super.afterEach(context)

  test("probe failure NEVER serves the local persistent cache (revocation honesty — TTL is not revocation)"):
    val re = new RemoteExecutor(new StaticNeblink, dispatcher, None)
    val stale = "STALE-BYTES-THAT-MUST-NOT-RESURFACE".getBytes("UTF-8")
    // 预埋：与「探测应得」指纹吻合的持久层条目（模拟撤销前的最近一次成功取件）。
    FileOpenCache.putRemote(
      Peer.deviceId,
      remotePath,
      FileOpenCache.Fingerprint(size = stale.length.toLong, mtimeMs = 1700000000000L),
      stale,
      sha16 = "0123456789abcdef"
    )
    val result = RemotePickupFetch.fetch(re, Peer, remotePath).unsafeRunSync()
    result match
      case Left(err) =>
        assert(err.nonEmpty, "the failure reason must stay readable")
      case Right(f) =>
        fail(
          s"probe failure must NOT serve cached bytes, got cached=${f.cached} " +
            s"pickup=${f.pickup} — TTL must never stand in for peer revocation"
        )

  test("unreachable peer → Left with a readable transport reason (no silent local fallback)"):
    val re = new RemoteExecutor(new StaticNeblink, dispatcher, None)
    RemotePickupFetch.fetch(re, Peer, remotePath).unsafeRunSync() match
      case Left(err) =>
        assert(err.nonEmpty, "the failure reason must be readable, not empty")
      case Right(f) => fail(s"an unreachable peer must fail explicitly, got pickup=${f.pickup}")

end RemotePickupFetchSpec
