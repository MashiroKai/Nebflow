package nebflow.neblink

import cats.effect.IO
import cats.effect.std.Dispatcher
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import munit.CatsEffectSuite
import nebflow.neblink.core.*
import nebflow.neblink.relay.*
import nebflow.shared.PathUtil

import java.nio.file.Files

import scala.concurrent.duration.*

/**
 * 假连接快速重试（neblink-client-tuning，2026-12-01）。
 *
 * 被测形态 = 2026-12-01 断联窗口的**假连接**（RCA §1.1：5 次重连 3 次假连接，
 * 各滞留 68–93s）：TLS/101 全过、装连后**零入向帧**、且上行被堵死（fixture
 * `freezeAfterUpgrade=true` + 客户端侧注入一帧大 bind 上行把 JDK 单发位永久
 * 占住）。在该形态下既有 9s 僵尸判据被饿死——判据要求「确有 ping 问出去且等满
 * 一拍」（`pingOutstanding`），而 ping 全部 "Send pending" 跳拍并回滚
 * `lastPingSentAt` ⇒ 前提永不成立 ⇒ 重连循环停在 `closed` 闩上。
 *
 * 修后语义（本批钉死）：
 *  - 装连后 `FirstHeartbeatDeadlineMs`（= LivenessTimeoutMs，9s = 3 拍）内**零
 *    入向帧** ⇒ 判假连接：abort + 看门狗补闩 + **立即重连**（本拍零退避）；
 *  - 假连接判死**不重置退避**：下一拍梯位 = `max(1, attempt+1)`（连败连续数不
 *    归零），由 `pendingAttempt` 读数钉住（第 3 次拨号梯位 = 2，修前语义 = 1）；
 *  - 健康路径零误杀由 `NeblinkRelayHealthySoakSpec`（≥5min soak）承担。
 *
 * fixture 全程 127.0.0.1 临时端口；不触碰生产 VPS、不起任何网关实例、不碰 8080。
 */
class NeblinkRelayTunnelFakeConnSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 6.minutes

  private val Net = "qa-net"
  private val Device = "qa-device"

  /** 假连接判死期限 + 收尾余量：deadline(9s) + 拍对齐(≤3s) + 看门狗(≤5s) + 拨号(<3s)。 */
  private val KillBoundSec: Int = 20

  private var tmpDir: java.nio.file.Path = null
  private var savedRoot: os.Path = scala.compiletime.uninitialized

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    savedRoot = PathUtil.dataRoot
    tmpDir = Files.createTempDirectory("nb-tunnel-fake-conn-spec")
    PathUtil.setDataRoot(os.Path(tmpDir, os.pwd))

  override def afterEach(context: AfterEach): Unit =
    PathUtil.setDataRoot(savedRoot)
    os.remove.all(os.Path(tmpDir, os.pwd))
    super.afterEach(context)

  private def waitUntil(timeout: FiniteDuration)(cond: IO[Boolean]): IO[Boolean] =
    IO.monotonic.flatMap { start =>
      def loop: IO[Boolean] =
        cond.flatMap { ok =>
          if ok then IO.pure(true)
          else
            IO.monotonic.flatMap { now =>
              if now - start > timeout then IO.pure(false) else IO.sleep(50.millis) *> loop
            }
        }
      loop
    }

  private def withFixture[A](body: RelayAuthFixtureServer => IO[A]): IO[A] =
    IO.blocking(new RelayAuthFixtureServer()).flatMap(f => body(f).guarantee(IO.blocking(f.close())))

  /** 与 GatewayMain 等价的最小栈（同 NeblinkRelayTunnelZombieHealSpec.withStack）。 */
  private def withStack[A](fix: RelayAuthFixtureServer)(
    body: (NeblinkService, NeblinkClient, NeblinkRelayTunnel) => IO[A]
  ): IO[A] =
    Dispatcher.parallel[IO].use { dispatcher =>
      for
        ms <- NeblinkService.create(0, dispatcher)
        client = new NeblinkClient(
          NeblinkServerConfig(url = fix.url, networkId = Net, secret = "qa-secret"),
          0,
          identity = Some(IO.pure(DeviceIdentity(Device, "qa-host", "macos")))
        )
        _ = ms.setRelayClient(Some(client))
        ps = new NeblinkPresenceService(ms, 0)(dispatcher)
        discovery = new NeblinkDiscovery(ms, 0, ps, Some(client))
        tunnel = new NeblinkRelayTunnel(
          ms,
          () => discovery.currentClient.map(_.flatMap(_.currentSessionToken))
        )(dispatcher)
        _ = ms.setRelayTunnel(tunnel)
        _ <- ms.setRelayTunnelStarter(tunnel.ensure())
        _ <- ms.updateConfig(
          _.copy(
            enabled = true,
            neblinkServer = Some(NeblinkServerConfig(url = fix.url, networkId = Net, secret = "qa-secret"))
          )
        )
        out <- body(ms, client, tunnel).guarantee(tunnel.stop())
      yield out
    }

  test("假连接（升级成功·零入向帧·上行堵死）：≤20s 判死并立即重连（修前滞留形态 >90s）") {
    withFixture { fix =>
      fix.relayMode = RelayAuthFixtureServer.RelayMode.AcceptIfLive
      fix.pongReplies = false
      fix.freezeAfterUpgrade = true // 假连接形态：装连后零入向帧、服务端不读
      withStack(fix) { (_, client, tunnel) =>
        for
          _ <- client.login(Device, "qa-host", "macos", Nil)
          _ <- tunnel.connect()
          first <- waitUntil(20.seconds)(IO(fix.attemptCount(101) >= 1))
          _ <- IO(assert(first, s"基线连接失败：${fix.relayAttempts}"))
          // 注入一帧 2MiB 上行（bind-confirm 载荷）：fixture 冻结不读 ⇒ 写进内核缓冲后
          // 永久滞留 ⇒ JDK 单发位被占 ⇒ 此后每个心跳拍 "Send pending" 跳拍并回滚
          // lastPingSentAt ⇒ 既有 pingOutstanding 判据饿死。必须在第 1 拍（3s）前生效。
          _ <- tunnel
            .sendBindConfirm("x" * (2 * 1024 * 1024), 60L)
            .void
            .handleErrorWith(_ => IO.unit)
            .background
            .use { _ =>
              val t0 = IO.monotonic
              for
                start <- t0
                reconnected <- waitUntil(90.seconds)(IO(fix.attemptCount(101) >= 2))
                end <- IO.monotonic
                elapsed = (end - start).toSeconds
                _ <- IO {
                  assert(
                    reconnected,
                    s"假连接必须在判死期限内重连：90s 观察窗内 101=${fix.attemptCount(101)} " +
                      s"（修前滞留形态：观察窗内零重连，实测滞留 >90s；真实事故 68–93s）"
                  )
                  assert(
                    elapsed <= KillBoundSec.toLong,
                    s"判死+立即重连必须 ≤${KillBoundSec}s（期限 9s + 余量），实测 ${elapsed}s"
                  )
                }
              yield ()
            }
        yield ()
      }
    }
  }

  test("假连接判死不重置退避：连续两次假连接后第 3 次拨号梯位 = 2（修前语义 = 1，连败不归零）") {
    withFixture { fix =>
      fix.relayMode = RelayAuthFixtureServer.RelayMode.AcceptIfLive
      fix.pongReplies = false
      fix.freezeAfterUpgrade = true
      withStack(fix) { (_, client, tunnel) =>
        for
          _ <- client.login(Device, "qa-host", "macos", Nil)
          _ <- tunnel.connect()
          first <- waitUntil(20.seconds)(IO(fix.attemptCount(101) >= 1))
          _ <- IO(assert(first, s"基线连接失败：${fix.relayAttempts}"))
          // 第 1 次假连接判死 → 立即重连（101#2，梯位 1）；fixture 仍冻结 → 第 2 次判死
          // → 立即重连（101#3，梯位 2）。本形态无需上行注塞：判死线只看「零入向帧」。
          second <- waitUntil(60.seconds)(IO(fix.attemptCount(101) >= 2))
          _ <- IO(assert(second, s"第 1 次假连接判死重连失败：101=${fix.attemptCount(101)}"))
          attemptAtDial2 <- IO(tunnel.pendingAttemptForTest)
          third <- waitUntil(60.seconds)(IO(fix.attemptCount(101) >= 3))
          _ <- IO(assert(third, s"第 2 次假连接判死重连失败：101=${fix.attemptCount(101)}"))
          attemptAtDial3 <- IO(tunnel.pendingAttemptForTest)
          _ <- IO {
            assertEquals(attemptAtDial2, 1, "第 2 次拨号梯位 = max(1, 0+1) = 1（首个假连接也不归零）")
            assertEquals(attemptAtDial3, 2, "第 3 次拨号梯位 = max(1, 1+1) = 2（失败连续数不归零；修前语义 = 1）")
            assertEquals(
              fix.attemptCount(101),
              3,
              "观察窗内恰好 3 次装连（判死→立即重连的节拍由死线自身钳制，无风暴）"
            )
          }
        yield ()
      }
    }
  }

  test("期限与梯位纯函数：死线 = 既有僵尸窗口（3 拍 9s）；假连接梯位不归零（对照普通短命掉线归零）") {
    assertEquals(
      NeblinkRelayTunnel.FirstHeartbeatDeadlineMs,
      NeblinkRelayTunnel.LivenessTimeoutMs,
      "死线与既有僵尸判据同一阈值轴（不引入第二个数值）"
    )
    assertEquals(NeblinkRelayTunnel.FirstHeartbeatDeadlineMs, 9000L, "9s = 3 拍 3s 心跳")
    assertEquals(NeblinkRelayTunnel.nextAttemptAfterFakeKill(0), 1, "首个假连接判死：梯位前进不归零")
    assertEquals(NeblinkRelayTunnel.nextAttemptAfterFakeKill(1), 2)
    assertEquals(NeblinkRelayTunnel.nextAttemptAfterFakeKill(6), 7, "深梯位继续前进（修后真失败不回落 1s）")
    assertEquals(
      NeblinkRelayTunnel.nextAttemptAfterDrop(0, 5_000L, 0),
      0,
      "对照：普通首个短命掉线仍归零立即重试（既有语义不变）"
    )
  }

end NeblinkRelayTunnelFakeConnSpec
