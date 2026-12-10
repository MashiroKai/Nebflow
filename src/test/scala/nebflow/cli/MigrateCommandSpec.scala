package nebflow.cli

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.parser
import nebflow.core.root.{
  AccountProfile,
  AccountRoot,
  ActiveAccount,
  FirstLoginCutover,
  RootLadder,
  RootLayer,
  RootLayout
}
import nebflow.neblink.identity.NeblinkEnrollment

import java.nio.file.Files
import java.security.MessageDigest

class MigrateCommandSpec extends munit.FunSuite:

  private def tempRoot(): os.Path = os.Path(Files.createTempDirectory("migrate-cmd-"))

  private def sha256(p: os.Path): String =
    MessageDigest.getInstance("SHA-256").digest(os.read.bytes(p)).map("%02x".format(_)).mkString

  private def flatSample(root: os.Path): Map[String, String] =
    val files = Map(
      "projects/proj-a/project.json" -> """{"name":"proj-a"}""",
      "secrets/tok" -> "secret-123",
      "tasks-v2.json" -> """{"version":1,"tasks":[],"nextId":0}""",
      "sessions/s-1.json" -> """{"id":"s-1"}""",
      "memory/User.md" -> "# User\n"
    )
    files.foreach { case (rel, body) =>
      val p = root / os.RelPath(rel)
      os.makeDir.all(p / os.up)
      os.write.over(p, body)
    }
    files

  test("CommandRegistry & CliRouter: migrate 已注册且离线可用"):
    val cmd = CommandRegistry.get("migrate")
    assert(cmd.isDefined, "migrate must be registered in CommandRegistry")
    assertEquals(cmd.get.subcommands.size, 1)
    assert(CliRouter.isOfflineCmd(cmd.get))

  test("Account 层运行 stand migrate：幂等跳过、零写盘"):
    val mr = tempRoot()
    try
      val dir = AccountRoot.ensureAccountDir(mr, "sub-1")
      AccountRoot.writeProfile(dir, AccountProfile("sub-1", "a@example.com", "2026-12-02T10:00:00Z", None))
      AccountRoot.writeLayoutMarker(mr)
      AccountRoot.writePointer(mr, ActiveAccount("sub-1", "a@example.com", "2026-12-02T10:00:00Z"))

      var migrateCalled = false
      val deps = MigrateCommand.MigrateDeps(
        machineRoot = () => mr,
        resolveLayer = RootLadder.resolve,
        readCredentialIdentity = _ => IO.pure(None),
        isEngineRunning = () => IO.pure(false),
        checkTasks = () => IO.pure(Right(())),
        stopEngine = () => IO.pure(Right(())),
        migrateSignedIn = (_, _, _, _) => IO { migrateCalled = true; Right(dir) },
        migratePending = (_, _) => IO { migrateCalled = true; Right(RootLayout.migrate(mr)) },
        startEngine = () => IO.pure(Right(()))
      )

      val res = MigrateCommand
        .executeMigrate(force = false, json = true, dryRun = false, mode = RootLayout.MigrateMode.Move, deps = deps)
        .unsafeRunSync()
      assert(!migrateCalled)
      res match
        case CliResult.Json(j) =>
          assertEquals(j.hcursor.downField("migrated").as[Boolean], Right(false))
          assertEquals(j.hcursor.downField("alreadyMigrated").as[Boolean], Right(true))
          assertEquals(j.hcursor.downField("rootLayer").as[String], Right("account"))
        case other => fail(s"expected Json, got $other")
    finally os.remove.all(mr)

  test("Flat 层在跑且有后台任务、未带 --force：默认拒绝、零停机、零迁移"):
    val mr = tempRoot()
    try
      flatSample(mr)
      var stopped = false
      var migrated = false
      val deps = MigrateCommand.MigrateDeps(
        machineRoot = () => mr,
        resolveLayer = RootLadder.resolve,
        readCredentialIdentity = _ => IO.pure(Some(("sub-1", "a@example.com"))),
        isEngineRunning = () => IO.pure(true),
        checkTasks = () => IO.pure(Left(SwitchCommand.SwitchTaskBlocker("busy", List("task-1 (running)")))),
        stopEngine = () => IO { stopped = true; Right(()) },
        migrateSignedIn = (_, _, _, _) => IO { migrated = true; Right(mr) },
        migratePending = (_, _) => IO { migrated = true; Right(RootLayout.migrate(mr)) },
        startEngine = () => IO.pure(Right(()))
      )

      val res = MigrateCommand
        .executeMigrate(force = false, json = false, dryRun = false, mode = RootLayout.MigrateMode.Move, deps = deps)
        .unsafeRunSync()
      assert(!stopped, "must not stop engine when tasks are running without --force")
      assert(!migrated, "must not migrate when blocked by running tasks")
      res match
        case CliResult.Error(msg, code) =>
          assertEquals(code, 1)
          assert(msg.contains("task-1"), msg)
          assert(msg.contains("--force"), msg)
        case other => fail(s"expected Error, got $other")
    finally os.remove.all(mr)

  test("Flat 层已登录老用户：停引擎 → migrate(move) 到账号根 + 写指针 → 数据逐字节搬入 → 重启引擎"):
    val mr = tempRoot()
    try
      val sample = flatSample(mr)
      val originals = sample.map { case (rel, _) => rel -> sha256(mr / os.RelPath(rel)) }
      val events = scala.collection.mutable.ListBuffer.empty[String]

      val deps = MigrateCommand.MigrateDeps(
        machineRoot = () => mr,
        resolveLayer = RootLadder.resolve,
        readCredentialIdentity = _ => IO.pure(Some(("sub-legacy", "legacy@example.com"))),
        isEngineRunning = () => IO.pure(true),
        checkTasks = () => IO.pure(Right(())),
        stopEngine = () => IO { events += "stop"; Right(()) },
        migrateSignedIn = (m, sub, email, now) =>
          IO.blocking {
            events += "migrate"
            Right(NeblinkEnrollment.establishAccountRootAfterSignIn(m, sub, email, now))
          },
        migratePending = (_, _) => IO.pure(Left("unexpected pending")),
        startEngine = () => IO { events += "start"; Right(()) }
      )

      val res = MigrateCommand
        .executeMigrate(force = false, json = true, dryRun = false, mode = RootLayout.MigrateMode.Move, deps = deps)
        .unsafeRunSync()
      assertEquals(events.toList, List("stop", "migrate", "start"))
      res match
        case CliResult.Json(j) =>
          assertEquals(j.hcursor.downField("migrated").as[Boolean], Right(true))
          assertEquals(j.hcursor.downField("pendingClaim").as[Boolean], Right(false))
          assertEquals(j.hcursor.downField("restarted").as[Boolean], Right(true))
        case other => fail(s"expected Json, got $other")

      // 默认 move（2026-12-06 作者裁定「移动省磁盘」）：原件已移走、账号根里的数据逐字节相等
      val acctRoot = AccountRoot.accountRoot(mr, "sub-legacy")
      originals.foreach { case (rel, digest) =>
        assert(!os.exists(mr / os.RelPath(rel)), s"move 档迁移后原件必须已移走：$rel")
        assertEquals(sha256(acctRoot / os.RelPath(rel)), digest, s"迁移后的数据必须逐字节相等：$rel")
      }
      RootLadder.resolve(mr) match
        case RootLayer.Account(_, sub, r) =>
          assertEquals(sub, "sub-legacy")
          assertEquals(r, acctRoot)
        case other => fail(s"expected Account layer after migration, got $other")
    finally os.remove.all(mr)

  test("Flat 层未登录老用户：migrate 到 pending-claim/<ts>/、写 layout.json，随后首次登录自动认领"):
    val mr = tempRoot()
    try
      val sample = flatSample(mr)
      val originals = sample.map { case (rel, _) => rel -> sha256(mr / os.RelPath(rel)) }

      val deps = MigrateCommand.MigrateDeps(
        machineRoot = () => mr,
        resolveLayer = RootLadder.resolve,
        readCredentialIdentity = _ => IO.pure(None),
        isEngineRunning = () => IO.pure(false),
        checkTasks = () => IO.pure(Right(())),
        stopEngine = () => IO.pure(Right(())),
        migrateSignedIn = (_, _, _, _) => IO.pure(Left("unexpected signed-in")),
        migratePending = (m, _) => IO.blocking(Right(RootLayout.migrate(m))),
        startEngine = () => IO.pure(Right(()))
      )

      val res = MigrateCommand
        .executeMigrate(force = false, json = true, dryRun = false, mode = RootLayout.MigrateMode.Move, deps = deps)
        .unsafeRunSync()
      res match
        case CliResult.Json(j) =>
          assertEquals(j.hcursor.downField("migrated").as[Boolean], Right(true))
          assertEquals(j.hcursor.downField("pendingClaim").as[Boolean], Right(true))
        case other => fail(s"expected Json, got $other")

      // 阶梯切到 Unauthenticated
      assertEquals(RootLadder.resolve(mr).name, RootLayer.UnauthenticatedName)

      // 随后首次登录（FirstLoginCutover.prepare + commit）自动认领 pending-claim 数据
      val (j1, acctDir) = FirstLoginCutover.prepare(mr, "sub-new", "new@example.com", "2026-12-02T10:05:00Z")
      val j2 = FirstLoginCutover.markIdentityMinted(mr, j1, "2026-12-02T10:05:01Z")
      val j3 = FirstLoginCutover.markRegisteredAndPersisted(mr, j2, "2026-12-02T10:05:02Z")
      FirstLoginCutover.commit(mr, j3, ActiveAccount("sub-new", "new@example.com", "2026-12-02T10:05:03Z"))

      originals.foreach { case (rel, digest) =>
        assertEquals(sha256(acctDir / os.RelPath(rel)), digest, s"claimed file mismatch: $rel")
      }
      assertEquals(RootLadder.resolve(mr).name, RootLayer.AccountName)
    finally os.remove.all(mr)

end MigrateCommandSpec
