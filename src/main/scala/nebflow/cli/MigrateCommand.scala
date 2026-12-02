package nebflow.cli

import cats.effect.{ExitCode, IO}
import io.circe.parser
import io.circe.syntax.*
import io.circe.Json
import nebflow.core.root.{MigrationReport, RootLadder, RootLayer, RootLayout}
import nebflow.gateway.GatewayConfig
import nebflow.neblink.identity.{DeviceCredential, NeblinkEnrollment}
import nebflow.neblink.logto.LogtoAuthCode
import nebflow.net.HttpFaces
import nebflow.shared.{PathUtil, PortRefusal}
import sttp.client4.*

import java.time.{Instant, ZoneId}
import java.time.format.DateTimeFormatter

/**
 * `stand migrate [--force] [--json]` —— 平铺老用户显式迁移入口（步骤 3）：
 *
 *  - 已在 `Account` 或 `Unauthenticated` 布局 ⇒ 幂等返回、零写盘；
 *  - 在 `Flat` 平铺根：
 *    1. 若网关在跑且未带 `--force`，先经 `POST /api/shutdown?intent=restart&dryRun=true`
 *       检查在跑后台任务；有阻塞任务时默认拒绝（零停机、零迁移）。
 *    2. 若网关在跑，先安全停机（`ProcessManager.stopHardened`），避免迁移期间
 *       「副本已建、原件仍在长」（禁止进程内热切）。
 *    3. 若本机已有登录凭据（`neblink/device.json` 含 `sub`），调用
 *       `NeblinkEnrollment.establishAccountRootAfterSignIn` 建账号根、复制迁移
 *       （原件不动 + sha256 记账）并写 `active-account` 指针（失败自动 rollback）。
 *       若尚未登录，调用 `RootLayout.migrate` 复制到 `pending-claim/<ts>/` 并写
 *       `layout.json`，待后续首次登录由 `FirstLoginCutover` 自动认领。
 *    4. 若迁移前网关在跑，重启网关以新有效根上线。
 */
object MigrateCommand extends CliCommand:
  def name = "migrate"
  private[cli] val DeprecationNotice = "已改名，请用 stand account migrate"
  def description = "[deprecated — use 'stand account migrate'] Migrate a legacy flat data root into an isolated account root (originals preserved)"
  def subcommands = List(MigrateRun)
  def examples = List("stand account migrate", "stand account migrate --force", "stand account migrate --json")

  case class MigrateDeps(
    machineRoot: () => os.Path,
    resolveLayer: os.Path => RootLayer,
    readCredentialIdentity: os.Path => IO[Option[(String, String)]],
    isEngineRunning: () => IO[Boolean],
    checkTasks: () => IO[Either[SwitchCommand.SwitchTaskBlocker, Unit]],
    stopEngine: () => IO[Either[String, Unit]],
    migrateSignedIn: (os.Path, String, String, String) => IO[Either[String, os.Path]],
    migratePending: os.Path => IO[Either[String, MigrationReport]],
    startEngine: () => IO[Either[String, Unit]]
  )

  private val IsoUtcFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneId.of("UTC"))

  private object MigrateRun extends CliSubcommand:
    def name = "run"
    def description = MigrateCommand.description

    def params = List(
      CliParam("force", None, "Stop running background tasks along with the engine before migrating", isFlag = true),
      CliParam("json", None, "Output result as JSON", isFlag = true)
    )

    def run(ctx: CliContext): IO[CliResult] =
      IO.blocking(System.err.println(DeprecationNotice)) *> runMigrate(ctx)
  end MigrateRun

  private[cli] def runMigrate(ctx: CliContext): IO[CliResult] =
    val force = ctx.args.get("force").contains("true")
    val json = ctx.json || ctx.args.get("json").contains("true")
    GatewayConfig.load
      .flatMap { cfg =>
        executeMigrate(force, json, defaultDeps(cfg.port.value))
      }
      .handleErrorWith {
        case e: PortRefusal => IO.pure(CliResult.Error(e.getMessage, 1))
        case e => IO.pure(CliResult.Error(s"migrate failed: ${e.getMessage}", 1))
      }

  private[cli] def executeMigrate(
    force: Boolean,
    json: Boolean,
    deps: MigrateDeps
  ): IO[CliResult] =
    val mr = deps.machineRoot()
    deps.resolveLayer(mr) match
      case RootLayer.Account(_, sub, accountRoot) =>
        if json then
          IO.pure(
            CliResult.Json(
              Json.obj(
                "migrated" -> false.asJson,
                "alreadyMigrated" -> true.asJson,
                "rootLayer" -> RootLayer.AccountName.asJson,
                "accountSub" -> sub.asJson,
                "accountRoot" -> accountRoot.toString.asJson
              )
            )
          )
        else
          IO.pure(
            CliResult.Text(
              List(s"Already on account root ($accountRoot) for '$sub' — no migration needed.")
            )
          )

      case RootLayer.Unauthenticated(_, unauthRoot) =>
        if json then
          IO.pure(
            CliResult.Json(
              Json.obj(
                "migrated" -> false.asJson,
                "alreadyMigrated" -> true.asJson,
                "rootLayer" -> RootLayer.UnauthenticatedName.asJson,
                "root" -> unauthRoot.toString.asJson
              )
            )
          )
        else
          IO.pure(
            CliResult.Text(
              List(
                s"Already using multi-tenant layout (unauthenticated at $unauthRoot). " +
                  "Run 'stand login' (or 'stand start' and sign in) to establish your account root."
              )
            )
          )

      case RootLayer.Flat(_, _) =>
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
                    s"Cannot migrate while background tasks are running (nothing changed):\n$taskLines\n" +
                      "Wait for them to finish or re-run with '--force' to stop them together with the engine."
                  Left(CliResult.Error(msg, 1))
              }

          taskGate.flatMap {
            case Left(err) => IO.pure(err)
            case Right(()) =>
              val stopStep: IO[Either[String, Unit]] =
                if running then deps.stopEngine() else IO.pure(Right(()))
              stopStep.flatMap {
                case Left(err) =>
                  IO.pure(CliResult.Error(s"Failed to stop running engine before migration (nothing changed): $err", 1))
                case Right(()) =>
                  deps.readCredentialIdentity(mr).flatMap {
                    case Some((sub, email)) =>
                      val now = IsoUtcFormatter.format(Instant.now())
                      deps.migrateSignedIn(mr, sub, email, now).flatMap {
                        case Left(err) =>
                          IO.pure(
                            CliResult.Error(
                              s"Migration failed (rolled back; original flat root at $mr is untouched): $err",
                              1
                            )
                          )
                        case Right(accountDir) =>
                          val restartStep: IO[Either[String, Unit]] =
                            if running then deps.startEngine() else IO.pure(Right(()))
                          restartStep.map {
                            case Left(err) =>
                              CliResult.Error(
                                s"Migration to $accountDir succeeded (originals preserved at $mr), " +
                                  s"but restarting the engine failed: $err. Run 'stand start' manually.",
                                1
                              )
                            case Right(()) =>
                              val label = if email.nonEmpty then email else sub
                              if json then
                                CliResult.Json(
                                  Json.obj(
                                    "migrated" -> true.asJson,
                                    "pendingClaim" -> false.asJson,
                                    "accountSub" -> sub.asJson,
                                    "accountRoot" -> accountDir.toString.asJson,
                                    "machineRoot" -> mr.toString.asJson,
                                    "restarted" -> running.asJson
                                  )
                                )
                              else
                                val tail =
                                  if running then " Engine restarted on the new account root."
                                  else " Run 'stand start' to launch with the new account root."
                                CliResult.Text(
                                  List(
                                    s"Migrated flat data root to account root '$accountDir' for '$label' " +
                                      s"(originals preserved at '$mr').$tail"
                                  )
                                )
                          }
                      }

                    case None =>
                      deps.migratePending(mr).flatMap {
                        case Left(err) =>
                          IO.pure(
                            CliResult.Error(
                              s"Migration failed (original flat root at $mr is untouched): $err",
                              1
                            )
                          )
                        case Right(report) =>
                          val restartStep: IO[Either[String, Unit]] =
                            if running then deps.startEngine() else IO.pure(Right(()))
                          restartStep.map {
                            case Left(err) =>
                              CliResult.Error(
                                s"Migrated to pending-claim '${report.accountRoot}' (originals preserved at $mr), " +
                                  s"but restarting the engine failed: $err. Run 'stand start' manually.",
                                1
                              )
                            case Right(()) =>
                              if json then
                                CliResult.Json(
                                  Json.obj(
                                    "migrated" -> true.asJson,
                                    "pendingClaim" -> true.asJson,
                                    "pendingClaimRoot" -> report.accountRoot.toString.asJson,
                                    "machineRoot" -> mr.toString.asJson,
                                    "movedEntries" -> report.movedEntries.asJson,
                                    "restarted" -> running.asJson
                                  )
                                )
                              else
                                CliResult.Text(
                                  List(
                                    s"Migrated flat data root to pending-claim directory '${report.accountRoot}' " +
                                      s"(originals preserved at '$mr'). Sign in with 'stand login' (or 'stand start' " +
                                      "and sign in via web) to claim it into your account root."
                                  )
                                )
                          }
                      }
                  }
              }
          }
        }

  private def defaultDeps(port: Int): MigrateDeps =
    val readIdentity: os.Path => IO[Option[(String, String)]] = mr =>
      IO.blocking {
        val credFile = mr / "neblink" / "device.json"
        if !os.isFile(credFile) then None
        else
          parser.decode[DeviceCredential](os.read(credFile)).toOption.flatMap { cred =>
            cred.logto.flatMap(_.idToken).flatMap { tok =>
              val claims = LogtoAuthCode.decodeIdTokenClaims(tok, Seq("sub", "email"))
              claims.get("sub").map(_.trim).filter(_.nonEmpty).map { sub =>
                (sub, claims.getOrElse("email", "").trim)
              }
            }
          }
      }.handleError(_ => None)

    val isRunning: () => IO[Boolean] = () =>
      IO.blocking(ProcessManager.readPid().exists(ProcessManager.isRunning))

    val checkTasks: () => IO[Either[SwitchCommand.SwitchTaskBlocker, Unit]] = () =>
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
              val detail = parsed.flatMap(_.hcursor.downField("detail").as[String].toOption).getOrElse(resp.body)
              val tasks = parsed.flatMap(_.hcursor.downField("tasks").as[List[String]].toOption).getOrElse(Nil)
              Left(SwitchCommand.SwitchTaskBlocker(detail, tasks))
            else Right(())
          }.handleError(_ => Right(()))
      }

    val stopEngine: () => IO[Either[String, Unit]] = () =>
      ProcessManager.stopHardened(ProcessManager.StopOptions(force = true)).map {
        case ProcessManager.StopOutcome.Stopped(_) | ProcessManager.StopOutcome.NotRunning => Right(())
        case ProcessManager.StopOutcome.Refused(r) => Left(r)
        case ProcessManager.StopOutcome.Failed(r) => Left(r)
      }

    val migrateSignedIn: (os.Path, String, String, String) => IO[Either[String, os.Path]] = (mr, sub, email, now) =>
      IO.blocking(NeblinkEnrollment.establishAccountRootAfterSignIn(mr, sub, email, now))
        .attempt
        .map(_.left.map(_.getMessage))

    val migratePending: os.Path => IO[Either[String, MigrationReport]] = mr =>
      IO.blocking(RootLayout.migrate(mr)).attempt.map(_.left.map(_.getMessage))

    val startEngine: () => IO[Either[String, Unit]] = () =>
      DaemonSpawn.launch(PathUtil.dataRoot, port, noBrowser = GatewayConfig.noBrowser).map { ec =>
        if ec == ExitCode.Success then Right(())
        else Left(s"engine failed to start (exit ${ec.code})")
      }

    MigrateDeps(
      machineRoot = () => PathUtil.machineRoot,
      resolveLayer = RootLadder.resolve,
      readCredentialIdentity = readIdentity,
      isEngineRunning = isRunning,
      checkTasks = checkTasks,
      stopEngine = stopEngine,
      migrateSignedIn = migrateSignedIn,
      migratePending = migratePending,
      startEngine = startEngine
    )

end MigrateCommand
