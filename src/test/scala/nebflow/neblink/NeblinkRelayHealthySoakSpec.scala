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
 * 健康路径 soak（neblink-client-tuning，2026-12-01）：假连接快速重试的**零误杀**
 * 反证面。fixture 回 pong（= 真服务端 relay.rs 的 Pong 分支）、正常排空，
 * ≥5 分钟观察窗内：
 *  - 恰好 1 次 101（无重连、无 flap、无假连接判死误杀）；
 *  - `isAlive` 每个采样点恒真（pong 窗口判据不误杀常连）；
 *  - ≥90 个心跳拍被应答（≈15 拍/分钟 × 5min，20% 调度裕量）。
 *
 * 与既有 `NeblinkRelayTunnelZombieHealSpec` 的 45s 健康反证互补：本窗 ≥5 分钟，
 * 覆盖 ≥100 个判死节拍与 ≥100 次装连级判定（`FirstHeartbeatDeadlineMs` 每连接
 * 只判一次，长连不反复进判——钉的就是「首个入向帧之后死线永久退场」的语义）。
 */
class NeblinkRelayHealthySoakSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 12.minutes

  private val Net = "qa-net"
  private val Device = "qa-device"
  private val Soak: FiniteDuration = 5.minutes

  private var tmpDir: java.nio.file.Path = null
  private var savedRoot: os.Path = scala.compiletime.uninitialized

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    savedRoot = PathUtil.dataRoot
    tmpDir = Files.createTempDirectory("nb-relay-healthy-soak-spec")
    PathUtil.setDataRoot(os.Path(tmpDir, os.pwd))

  override def afterEach(context: AfterEach): Unit =
    PathUtil.setDataRoot(savedRoot)
    os.remove.all(os.Path(tmpDir, os.pwd))
    super.afterEach(context)

  private def withFixture[A](body: RelayAuthFixtureServer => IO[A]): IO[A] =
    IO.blocking(new RelayAuthFixtureServer()).flatMap(f => body(f).guarantee(IO.blocking(f.close())))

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

  test("健康路径 soak ≥5min：单次 101、isAlive 恒真、≥90 拍应答、零误杀") {
    withFixture { fix =>
      fix.relayMode = RelayAuthFixtureServer.RelayMode.AcceptIfLive
      fix.pongReplies = true
      fix.freezeAfterUpgrade = false
      withStack(fix) { (_, client, tunnel) =>
        for
          _ <- client.login(Device, "qa-host", "macos", Nil)
          _ <- tunnel.connect()
          _ <- IO.sleep(2.seconds) // 首个 pong 往返（装连 + 首拍）
          base101 = fix.attemptCount(101)
          _ <- IO(assertEquals(base101, 1, s"基线必须恰好 1 次装连：${fix.relayAttempts}"))
          samples <- (IO.monotonic).flatMap { start =>
            def loop(acc: Vector[(FiniteDuration, Boolean, Int)]): IO[Vector[(FiniteDuration, Boolean, Int)]] =
              IO.monotonic.flatMap { now =>
                val s = (now - start, tunnel.isAlive, fix.attemptCount(101))
                if now - start >= Soak then IO.pure(acc :+ s)
                else IO.sleep(5.seconds) *> loop(acc :+ s)
              }
            loop(Vector.empty)
          }
        yield
          val elapsed = samples.last._1
          assert(elapsed >= Soak, s"soak 窗口必须 ≥5 分钟，实测 ${elapsed.toSeconds}s")
          assert(
            samples.forall(_._2),
            s"isAlive 必须全程恒真（false 采样 ${samples.count(!_._2)}/${samples.size}）— 健康连接零误杀"
          )
          assert(
            samples.map(_._3).distinct == List(1),
            s"soak 窗口必须零重连（101 读数 ${samples.map(_._3).distinct}）— 无假连接判死误杀、无 flap"
          )
          assert(
            fix.pongsSent.get() >= 90,
            s"≥5min ≈ 100 个 3s 心跳拍，至少 90 拍被应答（20% 裕量），实测 ${fix.pongsSent.get()}"
          )
      }
    }
  }

end NeblinkRelayHealthySoakSpec
