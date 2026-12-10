package nebflow.cli

import cats.effect.{ExitCode, IO}
import io.circe.syntax.*
import io.circe.{Json, parser}
import nebflow.core.root.{MigrationPlan, MigrationReport, RootLadder, RootLayer, RootLayout}
import nebflow.neblink.identity.{DeviceCredential, NeblinkEnrollment}
import nebflow.neblink.logto.LogtoAuthCode
import nebflow.net.HttpFaces
import nebflow.shared.{Config, PathUtil, PortRefusal}
import sttp.client4.*

import java.time.format.DateTimeFormatter
import java.time.{Instant, ZoneId}

/**
 * `stand migrate [--force] [--dry-run] [--keep] [--json]` —— 平铺老用户显式迁移入口（步骤 3）：
 *
 *  - 已在 `Account` 或 `Unauthenticated` 布局 ⇒ 幂等返回、零写盘；
 *  - 在 `Flat` 平铺根：
 *    0. `--dry-run` ⇒ 只出预演（会迁哪些条目、多少文件、多少字节、落到哪），**零写盘**；
 *    1. 若网关在跑且未带 `--force`，先经 `POST /api/shutdown?intent=restart&dryRun=true`
 *       检查在跑后台任务；有阻塞任务时默认拒绝（零停机、零迁移）。
 *    2. 若网关在跑，先安全停机（`ProcessManager.stopHardened`），避免迁移期间
 *       「副本已建、原件仍在长」（禁止进程内热切）。
 *    3. 若本机已有登录凭据（`neblink/device.json` 含 `sub`），调用
 *       `NeblinkEnrollment.establishAccountRootAfterSignIn` 建账号根、迁移（**默认 move 省磁盘**，
 *       `--keep` 改为复制保留原件；逐条 sha256 记账）并写 `active-account` 指针（失败自动 rollback）。
 *       若尚未登录，调用 `RootLayout.migrate` 迁到 `pending-claim/<ts>/` 并写
 *       `layout.json`，待后续首次登录由 `FirstLoginCutover` 自动认领。
 *    4. 若迁移前网关在跑，重启网关以新有效根上线。
 *
 * 输出必带前后对照读数（条目数/字节数）与实际使用的方式，便于事后核对。
 */
object MigrateCommand extends CliCommand:
  def name = "migrate"
  private[cli] val DeprecationNotice = "已改名，请用 stand account migrate"

  def description =
    "[deprecated — use 'stand account migrate'] Migrate a legacy flat data root into an isolated account root (moves by default; --keep keeps the originals)"
  def subcommands = List(MigrateRun)

  def examples = List(
    "stand account migrate --dry-run",
    "stand account migrate",
    "stand account migrate --keep",
    "stand account migrate --force",
    "stand account migrate --json"
  )

  case class MigrateDeps(
    machineRoot: () => os.Path,
    resolveLayer: os.Path => RootLayer,
    readCredentialIdentity: os.Path => IO[Option[(String, String)]],
    isEngineRunning: () => IO[Boolean],
    checkTasks: () => IO[Either[SwitchCommand.SwitchTaskBlocker, Unit]],
    stopEngine: () => IO[Either[String, Unit]],
    migrateSignedIn: (os.Path, String, String, String) => IO[Either[String, os.Path]],
    migratePending: (os.Path, RootLayout.MigrateMode) => IO[Either[String, MigrationReport]],
    plan: os.Path => IO[MigrationPlan] = mr => IO.blocking(RootLayout.plan(mr)),
    startEngine: () => IO[Either[String, Unit]]
  )

  private val IsoUtcFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneId.of("UTC"))

  private object MigrateRun extends CliSubcommand:
    def name = "run"
    def description = MigrateCommand.description

    def params = List(
      CliParam("force", None, "Stop running background tasks along with the engine before migrating", isFlag = true),
      CliParam("dry-run", None, "Preview what would move (entries/files/bytes/target) — writes nothing", isFlag = true),
      CliParam("keep", None, "Keep the original flat root (copy instead of the default move)", isFlag = true),
      CliParam("json", None, "Output result as JSON", isFlag = true)
    )

    def run(ctx: CliContext): IO[CliResult] =
      IO.blocking(System.err.println(DeprecationNotice)) *> runMigrate(ctx)
  end MigrateRun

  private[cli] def runMigrate(ctx: CliContext): IO[CliResult] =
    val force = ctx.args.get("force").contains("true")
    val json = ctx.json || ctx.args.get("json").contains("true")
    val dryRun = ctx.args.get("dry-run").contains("true")
    val mode =
      if ctx.args.get("keep").contains("true") then RootLayout.MigrateMode.Copy else RootLayout.MigrateMode.Move
    GatewayClient.readPort
      .flatMap { port =>
        executeMigrate(force, json, dryRun, mode, defaultDeps(port, mode))
      }
      .handleErrorWith {
        case e: PortRefusal => IO.pure(CliResult.Error(e.getMessage, 1))
        case e => IO.pure(CliResult.Error(s"migrate failed: ${e.getMessage}", 1))
      }

  private[cli] def executeMigrate(
    force: Boolean,
    json: Boolean,
    dryRun: Boolean,
    mode: RootLayout.MigrateMode,
    deps: MigrateDeps
  ): IO[CliResult] =
    val mr = deps.machineRoot()
    if dryRun then executeDryRun(mr, json, deps)
    else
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
                    IO.pure(
                      CliResult.Error(s"Failed to stop running engine before migration (nothing changed): $err", 1)
                    )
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
                                  val originalsNote =
                                    if mode == RootLayout.MigrateMode.Move then s"originals moved out of '$mr'"
                                    else s"originals preserved at '$mr'"
                                  CliResult.Text(
                                    List(
                                      s"Migrated flat data root to account root '$accountDir' for '$label' " +
                                        s"(mode=${
                                            if mode == RootLayout.MigrateMode.Move then RootLayout.ModeMove
                                            else RootLayout.ModeCopy
                                          }; " +
                                        s"$originalsNote).$tail"
                                    )
                                  )
                            }
                        }

                      case None =>
                        deps.migratePending(mr, mode).flatMap {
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
                                      "mode" -> report.mode.asJson,
                                      "keptOriginals" -> report.keptOriginals.asJson,
                                      "beforeEntries" -> report.beforeEntries.asJson,
                                      "beforeBytes" -> report.beforeBytes.asJson,
                                      "afterEntries" -> report.afterEntries.asJson,
                                      "afterBytes" -> report.afterBytes.asJson,
                                      "sourceEntriesLeft" -> report.sourceEntriesLeft.asJson,
                                      "movedEntries" -> report.movedEntries.asJson,
                                      "restarted" -> running.asJson
                                    )
                                  )
                                else
                                  CliResult.Text(
                                    List(
                                      s"Migrated flat data root to pending-claim directory '${report.accountRoot}' " +
                                        s"(mode=${report.mode}, originals kept=${report.keptOriginals}).",
                                      s"Entries: ${report.beforeEntries} -> ${report.afterEntries}, " +
                                        s"bytes: ${report.beforeBytes} -> ${report.afterBytes} " +
                                        s"(source entries left: ${report.sourceEntriesLeft.size}).",
                                      "Sign in with 'stand login' (or 'stand start' and sign in via web) to claim it " +
                                        "into your account root."
                                    )
                                  )
                            }
                        }
                    }
                }
            }
          }

  /**
   * `--dry-run` 分支（P3 的预演档）：**零写盘**，只报会迁什么、多大、落到哪。
   * 已在账号/未登录布局 ⇒ 明说「无需迁移」并退出 0（与前两档的幂等口径一致）。
   */
  private[cli] def executeDryRun(mr: os.Path, json: Boolean, deps: MigrateDeps): IO[CliResult] =
    deps.plan(mr).map { p =>
      if json then
        CliResult.Json(
          Json.obj(
            "dryRun" -> true.asJson,
            "wouldMigrate" -> (!p.alreadyMigrated).asJson,
            "alreadyMigrated" -> p.alreadyMigrated.asJson,
            "machineRoot" -> p.machineRoot.toString.asJson,
            "pendingClaim" -> p.pendingClaim.asJson,
            "targetRoot" -> p.targetRoot.toString.asJson,
            "accountSub" -> p.accountSub.asJson,
            "entries" -> p.entries.asJson,
            "files" -> p.files.asJson,
            "bytes" -> p.bytes.asJson
          )
        )
      else if p.alreadyMigrated then CliResult.Text(List(s"Nothing to migrate - already on an account layout ($mr)."))
      else
        CliResult.Text(
          List(
            "DRY RUN - nothing was written.",
            s"Would migrate ${p.entries.size} entries (${p.files} files, ${p.bytes} bytes) from $mr " +
              s"to ${p.targetRoot}${if p.pendingClaim then " (pending claim - no account signed in)" else ""}.",
            s"Entries: ${p.entries.mkString(", ")}",
            "Re-run without --dry-run to perform it (moves by default; add --keep to keep the originals)."
          )
        )
    }

  private def defaultDeps(port: Int, mode: RootLayout.MigrateMode): MigrateDeps =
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

    val isRunning: () => IO[Boolean] = () => IO.blocking(ProcessManager.readPid().exists(ProcessManager.isRunning))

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
      IO.blocking(NeblinkEnrollment.establishAccountRootAfterSignIn(mr, sub, email, now, mode = mode))
        .attempt
        .map(_.left.map(_.getMessage))

    val migratePending: (os.Path, RootLayout.MigrateMode) => IO[Either[String, MigrationReport]] = (mr, m) =>
      IO.blocking(RootLayout.migrate(mr, m)).attempt.map(_.left.map(_.getMessage))

    val planDeps: os.Path => IO[MigrationPlan] = mr => IO.blocking(RootLayout.plan(mr))

    val startEngine: () => IO[Either[String, Unit]] = () =>
      DaemonSpawn.launch(PathUtil.dataRoot, port, noBrowser = Config.noBrowser).map { ec =>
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
      plan = planDeps,
      startEngine = startEngine
    )

end MigrateCommand
