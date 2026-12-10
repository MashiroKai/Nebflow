package nebflow.cli

import cats.effect.{ExitCode, IO}
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{Json, parser}
import nebflow.core.root.{AccountRoot, AccountStatus, ActiveAccount, IsolationGuards, RootLadder, RootLayer}
import nebflow.neblink.identity.{DeviceCredential, LogoutNotifyOutbox}
import nebflow.net.HttpFaces
import nebflow.shared.{Config, PathUtil, PortRefusal}
import sttp.client4.*

/**
 * `stand switch [account] [--force] [--json]` —— 显式切号流程（步骤 2）：
 *
 *   0. 若 A 引擎在跑且未带 `--force`，先经 `POST /api/shutdown?intent=restart&dryRun=true`
 *      检查在跑后台任务；有阻塞任务时默认拒绝并列出它们（零登出、零停机）。
 *   1. 登出 A（引擎在线走 `POST /api/neblink/logout`：清指针、按账号吊销控制台会话、
 *      通知入队；引擎已离线则清理本机凭据与指针）。
 *   2. 停 A 引擎（`ProcessManager.stopHardened`）。
 *   3. 在未登录层起临时无浏览器网关 → 沿用现有网页登录卡入口（`auth/start` +
 *      `openBrowser` + 轮询 `auth/state`）完成 B 登录。
 *   4. 校验 B 的账号根与 `active-account` 指针已由回调状态机（`FirstLoginCutover`）
 *      最后就位，停掉临时网关。
 *   5. 重启引擎以 B 的账号根上线。
 *
 * 每一步失败均有明确状态输出与回退：最坏情况＝停在「未登录层」（指针为空，
 * 账号 A/B 数据目录均不动）。
 */
object SwitchCommand extends CliCommand:
  def name = "switch"
  private[cli] val DeprecationNotice = "已改名，请用 stand account switch"

  def description =
    "[deprecated — use 'stand account switch'] Switch this machine to another account (logout -> stop -> web sign-in -> restart)"
  def subcommands = List(SwitchRun)
  def examples = List("stand account switch", "stand account switch b@example.com", "stand account switch --force")

  case class SwitchTaskBlocker(detail: String, tasks: List[String])

  /**
   * 渠道停机的可见读数（P4）：切号时必须先停掉旧账号的渠道 sidecar，再起新账号的。
   * 三条稳定值：`stopped` / `not-running` / `failed: …`；`problems` 非空 ⇒ 切换中止。
   */
  final case class ChannelStopReport(
    weixin: String,
    feishu: String,
    problems: List[String]
  ):
    def ok: Boolean = problems.isEmpty
    def summary: String = s"weixin=$weixin; feishu=$feishu"

  case class SwitchDeps(
    isEngineRunning: () => IO[Boolean],
    checkTasks: () => IO[Either[SwitchTaskBlocker, Unit]],
    logoutA: () => IO[Either[String, Unit]],
    stopEngine: () => IO[Either[String, Unit]],
    startUnauthEngine: () => IO[Either[String, Unit]],
    stopUnauthEngine: () => IO[Unit],
    loginBWeb: Option[String] => IO[Either[String, String]],
    verifyPointerReady: () => IO[Either[String, ActiveAccount]],
    startEngine: () => IO[Either[String, Unit]]
  )

  private object SwitchRun extends CliSubcommand:
    def name = "run"
    def description = "[deprecated — use 'stand account switch'] Switch this machine to another account"

    def params = List(
      CliParam("force", None, "Stop running background tasks along with the engine", isFlag = true),
      CliParam("json", None, "Output result as JSON", isFlag = true)
    )

    def run(ctx: CliContext): IO[CliResult] =
      IO.blocking(System.err.println(DeprecationNotice)) *> runSwitch(ctx)

  end SwitchRun

  private[cli] def checkSwitchLayout(machineRoot: os.Path): Either[String, Unit] =
    RootLadder.resolve(machineRoot) match
      case RootLayer.Flat(_, _) =>
        Left(
          "Cannot run 'stand account switch' on a flat data root (layout=flat): flat layout stores credentials directly in neblink/device.json without an 'active-account' pointer or 'accounts/' directory.\n" +
            "How to proceed:\n" +
            "  1. Migrate to multi-account layout first: 'stand account migrate'\n" +
            "  2. Or switch in-place on flat layout: 'stand logout' then 'stand login' (or 'stand login --takeover --yes')"
        )
      case _ => Right(())

  private[cli] def verifyPointerReadyFor(machineRoot: os.Path): Either[String, ActiveAccount] =
    AccountRoot.readPointer(machineRoot) match
      case Some(acct) => Right(acct)
      case None =>
        RootLadder.resolve(machineRoot) match
          case RootLayer.Flat(_, root) =>
            AccountStatus.readFlatCredentialIdentity(root) match
              case Some((sub, emailOpt)) =>
                Right(ActiveAccount(sub, emailOpt.getOrElse(""), switchedAt = ""))
              case None =>
                Left("credential was not written to neblink/device.json after sign-in")
          case _ =>
            Left("active-account pointer was not written after sign-in")

  private[cli] def runSwitch(ctx: CliContext): IO[CliResult] =
    val target = ctx.positionalArgs.headOption.map(_.trim).filter(_.nonEmpty)
    val force = ctx.args.get("force").contains("true")
    val json = ctx.json || ctx.args.get("json").contains("true")
    checkSwitchLayout(PathUtil.machineRoot) match
      case Left(err) =>
        IO.pure(CliResult.Error(err, 1))
      case Right(()) =>
        GatewayClient.readPort
          .flatMap { port =>
            val deps = defaultDeps(port)
            executeSwitch(target, force, json, deps)
          }
          .handleErrorWith {
            case e: PortRefusal => IO.pure(CliResult.Error(e.getMessage, 1))
            case e => IO.pure(CliResult.Error(s"switch failed: ${e.getMessage}", 1))
          }

  private[cli] def executeSwitch(
    targetAccount: Option[String],
    force: Boolean,
    json: Boolean,
    deps: SwitchDeps
  ): IO[CliResult] =
    deps.isEngineRunning().flatMap { running =>
      val taskGate: IO[Either[CliResult, Unit]] =
        if !running || force then IO.pure(Right(()))
        else
          deps.checkTasks().map {
            case Right(()) => Right(())
            case Left(blocker) =>
              val taskLines =
                if blocker.tasks.nonEmpty then blocker.tasks.map(t => s"  - $t").mkString("\n")
                else s"  - ${blocker.detail}"
              val msg =
                s"Cannot switch accounts while background tasks are running (nothing changed):\n$taskLines\n" +
                  "Wait for them to finish or re-run with '--force' to stop them together with the engine."
              Left(CliResult.Error(msg, 1))
          }

      taskGate.flatMap {
        case Left(err) => IO.pure(err)
        case Right(()) =>
          // Step 1: 登出 A（指针、控制台会话、通知入队；数据不动）
          deps.logoutA().flatMap {
            case Left(err) =>
              val stateNote =
                if running then "engine is still running and all account data is untouched"
                else "local state is untouched"
              IO.pure(CliResult.Error(s"Step 1/5 (logout current account) failed: $err ($stateNote)", 1))

            case Right(()) =>
              // Step 2: 停 A 引擎
              val stopStep: IO[Either[String, Unit]] =
                if running then deps.stopEngine() else IO.pure(Right(()))
              stopStep.flatMap {
                case Left(err) =>
                  IO.pure(
                    CliResult.Error(
                      s"Step 2/5 (stop engine) failed: $err. " +
                        "Account A has been signed out and the machine is now in the unauthenticated layer (data untouched). " +
                        "Stop the remaining process manually ('stand stop --force') and run 'stand account switch' or 'stand login'.",
                      1
                    )
                  )

                case Right(()) =>
                  // Step 3: 启动未登录层网关 + 网页登录 B
                  deps.startUnauthEngine().flatMap {
                    case Left(err) =>
                      IO.pure(
                        CliResult.Error(
                          s"Step 3/5 (start unauthenticated login gateway) failed: $err. " +
                            "The machine is stopped in the unauthenticated layer and all account data is untouched. " +
                            "Run 'stand account switch' or 'stand start' to sign in.",
                          1
                        )
                      )

                    case Right(()) =>
                      deps.loginBWeb(targetAccount).flatMap {
                        case Left(err) =>
                          deps
                            .stopUnauthEngine()
                            .as(
                              CliResult.Error(
                                s"Step 3/5 (web sign-in for new account) failed: $err. " +
                                  "Stopped the temporary login gateway; the machine remains in the unauthenticated layer " +
                                  "and all account data is untouched. Run 'stand account switch' or 'stand login' to retry.",
                                1
                              )
                            )

                        case Right(signedInLabel) =>
                          // Step 4: 校验 B 账号根与指针已由 FirstLoginCutover 最后就位，再停临时网关
                          deps.verifyPointerReady().flatMap {
                            case Left(err) =>
                              deps
                                .stopUnauthEngine()
                                .as(
                                  CliResult.Error(
                                    s"Step 4/5 (verify account pointer) failed: $err. " +
                                      "Stopped the temporary login gateway; the machine remains in the unauthenticated layer " +
                                      "and all account data is untouched.",
                                    1
                                  )
                                )

                            case Right(acctB) =>
                              val displayLabel =
                                if acctB.email.nonEmpty then acctB.email
                                else if signedInLabel.nonEmpty then signedInLabel
                                else acctB.accountSub
                              deps.stopUnauthEngine() *>
                                // Step 5: 重启引擎以 B 上线
                                deps.startEngine().map {
                                  case Left(err) =>
                                    CliResult.Error(
                                      s"Step 5/5 (restart engine) failed: $err. " +
                                        s"Account '$displayLabel' (${acctB.accountSub}) is signed in and ready, " +
                                        "and all data is intact. Run 'stand start' to launch the engine.",
                                      1
                                    )
                                  case Right(()) =>
                                    if json then
                                      CliResult.Json(
                                        Json.obj(
                                          "switched" -> true.asJson,
                                          "account" -> displayLabel.asJson,
                                          "accountSub" -> acctB.accountSub.asJson
                                        )
                                      )
                                    else
                                      CliResult.Text(
                                        List(
                                          s"Switched account to '$displayLabel' (${acctB.accountSub}) and restarted engine."
                                        )
                                      )
                                }
                          }
                      }
                  }
              }
          }
      }
    }

  private def defaultDeps(port: Int): SwitchDeps =
    val isRunning: () => IO[Boolean] = () => IO.blocking(ProcessManager.readPid().exists(ProcessManager.isRunning))

    val checkTasks: () => IO[Either[SwitchTaskBlocker, Unit]] = () =>
      GatewayClient.readToken.flatMap {
        case None => IO.pure(Right(()))
        case Some(token) =>
          IO.blocking {
            val backend = HttpFaces.sttpSyncBare()
            val uri = uri"http://127.0.0.1:$port/api/shutdown?intent=restart&dryRun=true"
            val resp = basicRequest
              .post(uri)
              .header("Authorization", s"Bearer $token")
              .response(asStringAlways)
              .send(backend)
            if resp.code.code == 409 then
              val parsed = parser.parse(resp.body).toOption
              val detail = parsed
                .flatMap(_.hcursor.downField("detail").as[String].toOption)
                .getOrElse(resp.body)
              val tasks = parsed
                .flatMap(_.hcursor.downField("tasks").as[List[String]].toOption)
                .getOrElse(Nil)
              Left(SwitchTaskBlocker(detail, tasks))
            else Right(())
          }.handleError(_ => Right(()))
      }

    val logoutA: () => IO[Either[String, Unit]] = () =>
      isRunning().flatMap {
        case true =>
          GatewayClient.readToken.flatMap {
            case None => IO.pure(Left("missing gateway auth token (~/.nebflow/auth.json)"))
            case Some(token) =>
              val client = new GatewayClient(s"http://127.0.0.1:$port", token)
              client
                .post(LoginFlow.LogoutPath, Json.obj())
                .as(Right(()))
                .handleError(e => Left(e.getMessage))
          }
        case false =>
          IO.blocking {
            val ptr = AccountRoot.readPointer(PathUtil.machineRoot)
            ptr.foreach { acct =>
              LogoutNotifyOutbox
                .enqueue(acct.accountSub, acct.email, LogoutNotifyOutbox.ReasonAccountTransportPending)
                .unsafeRunSync()(using cats.effect.unsafe.implicits.global)
            }
            AccountRoot.clearPointer(PathUtil.machineRoot)
          } *> DeviceCredential.clearForLogout.attempt.void.as(Right(()))
      }

    /**
     * P4（渠道随账号）：切号前必须先停掉**旧账号**的渠道 sidecar，再停引擎。微信 sidecar 是
     * 独立进程（`Start-Process` 派生，不在引擎进程树里），引擎退出它不会自己死 —— 不停就会
     * 用旧账号的绑定继续收发，正是「A 的微信消息进 B 的会话」。飞书适配器在网关进程内，
     * 随引擎退出，这里只记账。
     *
     * I4 断言在现场取真值：`resolveStopConfig` 解析出的 `cfg.home` 必须是当前有效根，否则
     * 说明停的是别人的 sidecar ⇒ 进 `problems`，切换中止（数据与引擎一律不动）。
     */
    val stopChannels: () => IO[ChannelStopReport] = () =>
      IO.blocking {
        val root = PathUtil.dataRoot
        val weixin =
          nebflow.social.WeixinSidecarSupervisor.resolveStopConfig(root, None) match
            case Left(reason) => s"skipped ($reason)"
            case Right(cfg) =>
              IsolationGuards.assertChannelRoot("weixin", cfg.home, root) match
                case Left(problem) => s"failed: $problem"
                case Right(()) =>
                  nebflow.social.WeixinSidecarSupervisor.stopOwned(
                    cfg,
                    nebflow.social.WeixinSidecarSupervisor.LiveDeps
                  ) match
                    case Right(()) => "stopped"
                    case Left(err) => s"failed: $err"
        val problems =
          if weixin.startsWith("failed:") then List(s"weixin sidecar: $weixin") else Nil
        ChannelStopReport(weixin = weixin, feishu = "in-process (stops with the engine)", problems = problems)
      }

    val stopEngine: () => IO[Either[String, Unit]] = () =>
      stopChannels().flatMap { channels =>
        if !channels.ok then
          IO.pure(
            Left(
              s"channels of the current account refused to stop (${channels.problems.mkString("; ")}); " +
                "the engine is still running and nothing else changed"
            )
          )
        else
          IO.println(s"[switch] channels: ${channels.summary}") *>
            ProcessManager.stopHardened(ProcessManager.StopOptions(force = true)).map {
              case ProcessManager.StopOutcome.Stopped(_) | ProcessManager.StopOutcome.NotRunning => Right(())
              case ProcessManager.StopOutcome.Refused(r) => Left(r)
              case ProcessManager.StopOutcome.Failed(r) => Left(r)
            }
      }

    val startUnauthEngine: () => IO[Either[String, Unit]] = () =>
      DaemonSpawn.launch(PathUtil.dataRoot, port, noBrowser = true).map { ec =>
        if ec == ExitCode.Success then Right(())
        else Left(s"unauthenticated gateway exited with code ${ec.code}")
      }

    val stopUnauthEngine: () => IO[Unit] = () =>
      ProcessManager.stopHardened(ProcessManager.StopOptions(force = true)).attempt.void

    val loginBWeb: Option[String] => IO[Either[String, String]] = targetOpt =>
      GatewayClient.readToken.flatMap {
        case None => IO.pure(Left("missing gateway auth token after starting unauthenticated gateway"))
        case Some(token) =>
          val client = new GatewayClient(s"http://127.0.0.1:$port", token)
          val hintNote = targetOpt.map(t => s" for '$t'").getOrElse("")
          val ctx = CliContext.offline()
          LoginFlow
            .signInWebWith(
              ctx,
              post = (p, b) => client.post(p, b).attempt,
              getAuthState = slot => client.get(s"${LoginFlow.AuthStatePath}?slot=$slot").attempt,
              getStatus = () => client.get(LoginFlow.StatusPath).attempt,
              openBrowser =
                url => IO.println(s"Signing in$hintNote via browser...") *> LoginFlow.openBrowserDefault(url),
              takeover = false
            )
            .map {
              case CliResult.Error(msg, _) => Left(msg)
              case CliResult.Text(lines) => Right(lines.headOption.getOrElse(""))
              case CliResult.Json(j) =>
                Right(j.hcursor.downField("account").as[String].getOrElse(""))
              case _ => Right("")
            }
      }

    val verifyPointerReady: () => IO[Either[String, ActiveAccount]] = () =>
      IO.blocking(verifyPointerReadyFor(PathUtil.machineRoot))

    val startEngine: () => IO[Either[String, Unit]] = () =>
      DaemonSpawn.launch(PathUtil.dataRoot, port, noBrowser = Config.noBrowser).map { ec =>
        if ec == ExitCode.Success then Right(())
        else Left(s"engine failed to start (exit ${ec.code})")
      }

    SwitchDeps(
      isEngineRunning = isRunning,
      checkTasks = checkTasks,
      logoutA = logoutA,
      stopEngine = stopEngine,
      startUnauthEngine = startUnauthEngine,
      stopUnauthEngine = stopUnauthEngine,
      loginBWeb = loginBWeb,
      verifyPointerReady = verifyPointerReady,
      startEngine = startEngine
    )

end SwitchCommand
