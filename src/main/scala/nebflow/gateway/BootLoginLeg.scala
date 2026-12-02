package nebflow.gateway

import cats.effect.IO
import scala.concurrent.duration.*

import nebflow.core.root.{LoginGuard, Refusal}
import nebflow.neblink.core.NeblinkService
import nebflow.neblink.identity.{DeviceCredential, EnrollGuard}
import nebflow.neblink.logto.PkceLoginSession
import nebflow.shared.{Branding, NebflowLogger}

/**
 * Boot 登录腿（登录架构落地批 L1，2026-12-02）。
 *
 * 作者架构口径：控制台零登录 UI、入口只有官网；`stand start` 是登录的两入口之一
 * —— boot 后查本机**未登录** ⇒ 不开控制台门，而是：`auth/start` 挂新槽 → 本机
 * 浏览器开 authorizeUrl（auth.mystand.space 的 Logto BYUI 页，D3：不开
 * mystand.space/login）→ 轮询**自己的槽**（多槽批：发起方持槽 id）→ 落盘由回调
 * 既有链收口（`completeDeviceEnrollmentDetailed` → `NeblinkEnrollment.persist`，
 * 本对象零新增落盘）。登录完成后回调按 `returnTo`（= `Branding.profileUrl`，
 * 官网个人主页）302，浏览器落官网；控制台由作者从官网进入（「入口只有官网」）。
 *
 * 已登录（D1）⇒ 本腿不发起，调用方走既有开门腿（门户 ?device=… → 控制台）。
 * D4（作者裁定 4 之 4）：自动登录只在默认数据根生效 —— 隔离根不发起（EnrollGuard
 * **只读**判定：案 b① 无目标 / 闸 1 拒绝 ⇒ 跳过），开门腿照旧。
 */
private[gateway] object BootLoginLeg:

  private val logger = NebflowLogger.forName("nebflow.gateway.boot-login")

  /** 槽轮询节拍：1s（CLI 轮询同量级；进程内读，无网络开销）。 */
  val PollInterval: FiniteDuration = 1.second

  /** 登录窗上限 = CLI 网页腿同款 5 分钟。 */
  val LoginTimeoutMs: Long = 5 * 60 * 1000L

  /**
   * 未登录 boot 的网页登录发起。返回 `true` = 登录腿已接管浏览器（调用方跳过
   * 既有开门腿）；`false` = 未发起（已登录 D1 / D4 闸挡 / logto 未配置），调用方
   * 照走既有开门腿。
   *
   * ctx 由调用方显式传入（GatewayMain 装配层经 holder 桥接，见该文件
   * `bootCtxHolder`）—— 本对象只按名取 [[RestApiCtx.neblinkServerUrl]]，不
   * `import ctx.*`（与 [[logger]] 同名歧义，2026-12-02 编译实证）。
   */
  def launch(
    ms: NeblinkService,
    ctxHolder: Option[RestApiCtx],
    openBrowser: String => IO[Unit],
    loginGate: String => IO[Either[Refusal, Unit]] = LoginGuard.checkLoginAllowed
  ): IO[Boolean] =
    ctxHolder match
      // 装配顺序保证 Some（RestApiRoutes 在服务 Resource 装配期构造，早于 boot
      // 门执行）；None = 防御臂：不发起登录，回落既有开门腿。
      case None => logger.info("[boot-login] skipped: no rest api ctx (defensive)").as(false)
      case Some(ctx) => launchWith(ctx)(ms, openBrowser, loginGate)

  private def launchWith(ctx: RestApiCtx)(
    ms: NeblinkService,
    openBrowser: String => IO[Unit],
    loginGate: String => IO[Either[Refusal, Unit]]
  ): IO[Boolean] =
    import ctx.neblinkServerUrl
    for
      // 本机登录态：凭据文件可读出账号 sub = 已登录（D1 直开门）。读失败按未登录
      // 处理？不 —— 读失败（local-state-invalid）说明凭据件坏档：发起登录 = 自愈
      // 正道（persist 重建凭据），照常进入登录腿。
      enrolled <- DeviceCredential.readAccountSubOnly
        .map {
          case Right(Some(_)) => true
          case _ => false
        }
        .handleError(_ => false)
      launched <-
        if enrolled then IO.pure(false)
        else
          // D4：自动登录只在默认数据根生效（EnrollGuard 只读判定，闸 1 零改动）。
          neblinkServerUrl(None).flatMap {
            case None =>
              logger.info("[boot-login] skipped: no enrollment target (isolated home / 案 b①)").as(false)
            case Some(server)
                if EnrollGuard.prodFallbackRefusal.nonEmpty || EnrollGuard.enrollRefusal(server).nonEmpty =>
              logger
                .info("[boot-login] skipped: isolation guard (non-default home × prod target)")
                .as(false)
            case Some(_) =>
              loginGate("").flatMap {
                case Left(refusal) =>
                  logger.warn(s"[boot-login] refused by LoginGuard: ${refusal.message}").as(false)
                case Right(()) =>
                  AuthRoutes
                    .beginPkceLogin(
                      ms,
                      forceLogin = false,
                      uiLocales = "",
                      provider = "",
                      // 登录完成 → 官网个人主页（D2/D3：官网回跳入口；不开 /login）。
                      returnTo = Some(Branding.profileUrl)
                    )(using ctx)
                    .flatMap {
                      case None => logger.info("[boot-login] skipped: logto not configured").as(false)
                      case Some((authorizeUrl, slotId)) =>
                        logger.info(
                          s"event=boot_login_start slot=${slotId.take(6)}… returnTo=${Branding.profileUrl}"
                        ) *>
                          openBrowser(authorizeUrl) *>
                          waitForSlot(slotId).as(true)
                    }
              }
          }
    yield launched

  /**
   * 轮询发起方自己的槽直至终态。结果**只落日志**：浏览器侧已由回调的 returnTo
   * 302 接管（成功→官网个人主页；失败→官网带 bind=failed 标记），本地落盘由回调
   * 链收口 —— boot 腿不再另开任何门（作者口径：登录后入口只有官网）。
   */
  private def waitForSlot(slotId: String): IO[Unit] =
    val deadline = System.currentTimeMillis() + LoginTimeoutMs
    def poll: IO[Unit] =
      AuthRoutes.pkceLogin.statusOf(slotId).flatMap {
        case Some(PkceLoginSession.Status.Success) =>
          logger.info("event=boot_login_result outcome=success")
        case Some(PkceLoginSession.Status.Error(d)) =>
          logger.warn(s"event=boot_login_result outcome=failure code=${d.code}")
        case None =>
          logger.warn("event=boot_login_result outcome=failure reason=slot_superseded")
        case Some(_) =>
          if System.currentTimeMillis() >= deadline then logger.warn("event=boot_login_result outcome=timeout")
          else IO.sleep(PollInterval) *> poll
      }
    poll

end BootLoginLeg
