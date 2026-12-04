package nebflow.social

import cats.effect.{IO, Ref}
import io.circe.Json
import munit.CatsEffectSuite
import nebflow.bridge.{BridgeContext, BridgeManager, BridgePlugin}
import nebflow.core.CredentialFileAcl
import nebflow.shared.SessionMeta

import scala.concurrent.duration.*

/**
 * feishu-guard 批 (#4023, 2026-12-04/05 现场) —— 三个独立缺陷的判红规格：
 *
 *   ① 守卫求值时机：启动日志恒为 `liveFp=-` / `fingerprintMatch=unknown`，而同一
 *      进程运行期 `GET /api/social/channels/feishu/connection` 答 `match`。差别只在
 *      时机 —— 守卫被当成 `*>` 的实参在 `startOne` 之前构造，方法体的 `val` 在构造期
 *      就读了 `creds`（=None）。
 *   ② 路由刷新腿：绑定被写掉之后路由表停在 0 永不自愈，因为
 *      `BridgeManager.refreshRoutes` 全仓无调用点。
 *   ③ 长连接半死：`18:06:46` 报 `long connection up` 后 5 小时 30 分零入站事件，
 *      `23:38:23` 重启重建 ws 后事件立刻到达 ⇒ 需要一个「静默即重建」的探测腿。
 *
 * 全部离线：`connectSeam` 顶替真实握手，不碰网络、不碰真实数据根。
 */
class FeishuFingerprintGuardLazySpec extends CatsEffectSuite:

  private def tmpRoot(): os.Path = os.temp.dir(prefix = "nb-feishu-guard-")

  /** 一个已落盘、可机械验证的 feishu 卡片（合法 app_id 形状 + 已收紧权限的密钥文件）。 */
  private def verifiedRoot(appId: String): os.Path =
    val root = tmpRoot()
    val secret = root / "secrets" / "social-feishu-app-secret"
    os.write(secret, "spec-secret-value", createFolders = true)
    CredentialFileAcl.restrict(secret.toNIO) // 未收紧 ⇒ modeOk=false ⇒ verified 恒 false
    os.write(
      root / nebflow.shared.Branding.configFileName,
      s"""{"socialChannels":{"channels":{"feishu":{"enabled":true,"fields":{"app_id":"$appId",""" +
        """"app_secret_ref":"secrets/social-feishu-app-secret","region":"feishu"}}}}}"""
    )
    root

  private val noopCtx: BridgeContext = new BridgeContext:
    def injectMessage(
      sessionId: String,
      content: String,
      senderId: Option[String],
      origin: Option[nebflow.bridge.BridgeOrigin] = None
    ): IO[Unit] = IO.unit
    def interruptAgent(sessionId: String): IO[Unit] = IO.unit
    def sessionMeta(sessionId: String): IO[Option[SessionMeta]] = IO.none
    def listSessions: IO[List[SessionMeta]] = IO.pure(Nil)
    def updateBridgeConfig(sessionId: String, platform: String, config: Option[Json]): IO[Unit] = IO.unit

  /** 记录 refreshRoutes 被调用次数的假插件（sync 刷新腿的观测面）。 */
  private final class CountingPlugin(refreshes: Ref[IO, Int], starts: Ref[IO, Int]) extends BridgePlugin:
    def name: String = FeishuBridgePlugin.Name
    def start(ctx: BridgeContext): IO[Unit] = starts.update(_ + 1).void
    val stop: IO[Unit] = IO.unit
    def onAgentEvent(sessionId: String, event: Json): IO[Unit] = IO.unit
    override def refreshRoutes: IO[Unit] = refreshes.update(_ + 1).void

  /** `connectSeam` 的计数替身：每次「握手」记一笔，用来观测重建动作。 */
  private def seam(calls: java.util.concurrent.atomic.AtomicInteger): Option[() => Unit] =
    Some(() =>
      calls.incrementAndGet(); ()
    )

  // ───────────────────────────── ① 守卫时机 ─────────────────────────────

  test("FG-1 守卫必须在凭据就绪后判 match —— 启动期急求值给出 unknown 即红（#4023 现场缺陷）") {
    val root = verifiedRoot("cli_guardapp00000001")
    assume(SocialChannels.verified(root, "feishu"), "the spec card must verify on this host")
    val plugin = new FeishuBridgePlugin(root, connectSeam = Some(() => ()))
    for
      manager <- BridgeManager.create(noopCtx)
      // 凭据只在 start 执行期间才发布到 live 面；修复前 guardFingerprint 在构造期
      // 就求值，读到 creds=None ⇒ 恒 unknown。
      _ <- FeishuBridgePlugin.sync(manager, root, _ => plugin)
      live = plugin.liveAppId
      verdict = plugin.guardVerdict
      _ <- plugin.stop
    yield
      assertEquals(live, Some("cli_guardapp00000001"), "start 之后 live 面必须持有真实 app_id")
      assertEquals(
        verdict,
        Some("match"),
        "stored 与 live 指纹一致时守卫必须判 match —— unknown 只可能来自「连接前求值」"
      )
  }

  test("FG-1b 守卫本体不得在 IO 构造期下判断：构造完还没执行 ⇒ 判定词仍为空（闸门无关）") {
    // 与 FG-1 同源但不依赖配置闸门：把「构造期 vs 执行期」这一点单独钉死。
    // 急求值形态下，`guardFingerprint(plugin, root)` 返回时判定词已被写下 ⇒ 这里红。
    val root = verifiedRoot("cli_guardapp00000001")
    val plugin = new FeishuBridgePlugin(root, connectSeam = Some(() => ()))
    val io = FeishuBridgePlugin.guardFingerprint(plugin, root)
    assertEquals(plugin.guardVerdict, None, "构造 IO 不得有副作用 —— 判定必须发生在执行期")
    io.map(_ => assertEquals(plugin.guardVerdict, Some("unknown"), "无 live 面 ⇒ 执行期判 unknown"))
  }

  test("FG-2 只有 stored、没有 live ⇒ unknown：只告警，不抛、不丢（桥照旧可用）") {
    val root = verifiedRoot("cli_guardapp00000001")
    val plugin = new FeishuBridgePlugin(root, connectSeam = Some(() => ()))
    FeishuBridgePlugin.guardFingerprint(plugin, root).map { _ =>
      assertEquals(plugin.liveAppId, None)
      assertEquals(plugin.guardVerdict, Some("unknown"), "缺 live 面必须落 unknown")
    }
  }

  // ───────────────────────────── ② 路由刷新腿 ─────────────────────────────

  test("FG-3 sync 完成后必须触发一次路由刷新（refreshRoutes 此前全仓无调用点）") {
    val root = verifiedRoot("cli_guardapp00000001")
    assume(SocialChannels.verified(root, "feishu"), "the spec card must verify on this host")
    for
      refreshes <- Ref.of[IO, Int](0)
      starts <- Ref.of[IO, Int](0)
      manager <- BridgeManager.create(noopCtx)
      _ <- FeishuBridgePlugin.sync(manager, root, _ => CountingPlugin(refreshes, starts))
      n <- refreshes.get
      startedCount <- starts.get
    yield
      assertEquals(startedCount, 1, "the adapter is started exactly once")
      assertEquals(n, 1, "sync 的成功臂必须刷新一次路由表（绑定丢失后自愈的唯一时机）")
  }

  // ─────────────────────── ③ 长连接半死的健康探测 ───────────────────────

  test("FG-4 静默未过阈值 ⇒ 不动；越过阈值 ⇒ 重建一次连接（半死 ws 的唯一判据是事件缺席）") {
    val root = verifiedRoot("cli_guardapp00000001")
    // 先钉住两条会拦住 start 的前置：实例角色允许社交通道、凭据能解析（两者都是生产前提）。
    assertEquals(
      InstanceRoleStore.allowsSocialChannels(root),
      true,
      "temp root must be allowed to run social channels"
    )
    assertEquals(
      FeishuCredentials.resolve(root).map(_.appId),
      Right("cli_guardapp00000001"),
      s"spec root must resolve a credential: ${FeishuCredentials.resolve(root)}"
    )
    // 阈值 60s：刚 up 的连接不算静默 / 阈值 0：静默立即成立 ⇒ 必须重建
    val quiet = new java.util.concurrent.atomic.AtomicInteger(0)
    val silent = new java.util.concurrent.atomic.AtomicInteger(0)
    val p1 = new FeishuBridgePlugin(
      root,
      connectSeam = seam(quiet),
      healthProbeIntervalMillis = 3_600_000L,
      healthProbeSilenceMillis = 60_000L
    )
    val p2 = new FeishuBridgePlugin(
      root,
      connectSeam = seam(silent),
      healthProbeIntervalMillis = 3_600_000L,
      healthProbeSilenceMillis = 0L
    )
    for
      _ <- p1.start(noopCtx)
      _ <- p1.healthTick
      afterQuiet = quiet.get()
      _ <- p1.stop
      _ <- p2.start(noopCtx)
      upOnce = silent.get()
      _ <- p2.healthTick
      afterSilent = silent.get()
      _ <- p2.stop
    yield
      assertEquals(afterQuiet, 1, "阈值内的连接不得被重建（安静 ≠ 半死）")
      assertEquals(upOnce, 1, "start 只握手一次")
      assertEquals(afterSilent, 2, "静默越过阈值必须重建一次连接")
  }

  test("FG-5 start 起健康探测 fiber、stop 取消它（生产节拍真的会跑，不是摆设）") {
    val root = verifiedRoot("cli_guardapp00000001")
    val calls = new java.util.concurrent.atomic.AtomicInteger(0)
    val p = new FeishuBridgePlugin(
      root,
      connectSeam = seam(calls),
      healthProbeIntervalMillis = 25L,
      healthProbeSilenceMillis = 0L
    )
    for
      _ <- p.start(noopCtx)
      _ <- IO.sleep(600.millis)
      during = calls.get()
      _ <- p.stop
      afterStop = calls.get()
      _ <- IO.sleep(150.millis)
      settled = calls.get()
    yield
      assert(during >= 2, s"the probe must fire on its own cadence, saw $during handshakes")
      assert(settled <= afterStop, s"stop must cancel the probe fiber (after=$afterStop settled=$settled)")
  }

end FeishuFingerprintGuardLazySpec
