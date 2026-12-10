package nebflow.core.dataroot

import cats.effect.unsafe.implicits.global
import nebflow.cli.ProcessManager
import nebflow.core.root.{
  AccountProfile,
  AccountRoot,
  AccountStatus,
  ActiveAccount,
  IsolationGuards,
  RootLayer,
  RootLayout
}
import nebflow.neblink.core.{DeviceIdentity, DeviceIdentity as DeviceIdObj}
import nebflow.shared.PathUtil

import java.nio.file.Files

/**
 * 账号数据隔离批（2026-12-06）· 先红后绿取证 spec（**红档**：只用改前已存在的 API 表达行为面，
 * 这样「改前 FAIL」是真运行失败，不是「引用新符号 ⇒ 编译不过」的伪红）。
 *
 * 用例名按本批派单的切片号（P1–P5）与不变量号（I1–I5）写，不沿用 B1 批的 V3/V5 编号。
 *
 * 隔离纪律：样本根一律 `Files.createTempDirectory("acct-iso-")`，用完即删；进程级换根在 finally 恢复。
 */
class AccountIsolationBatchSpec extends munit.FunSuite:

  private val Ts = "2026-12-06T09:00:00Z"

  private def tempRoot(): os.Path = os.Path(Files.createTempDirectory("acct-iso-"))

  private def dirEntries(dir: os.Path): List[String] =
    if !os.exists(dir) then Nil else os.list(dir).map(_.last).toList.sorted

  // ── P5 · 单实例约束：pid 钉设备层 ─────────────────────────────────────────

  test("P5: .pid 必须落在设备层（machineRoot），切账号后仍能读回同一 pid") {
    val prevMachine = PathUtil.machineRoot
    val machineRoot = tempRoot()
    try
      // 账号档（指针驱动 ⇒ 有效根 = 账号根；不能用 setDataRoot —— 它是「平铺钉死」语义，
      // 会同时把机器层根改成那个值，测不到「设备层 vs 账号层」的分家）
      AccountRoot.writeLayoutMarker(machineRoot)
      val acctA = AccountRoot.ensureAccountDir(machineRoot, "acct-a")
      val acctB = AccountRoot.ensureAccountDir(machineRoot, "acct-b")
      AccountRoot.writeProfile(acctA, AccountProfile("acct-a", "a@example.com", Ts, None))
      AccountRoot.writeProfile(acctB, AccountProfile("acct-b", "b@example.com", Ts, None))
      AccountRoot.writePointer(machineRoot, ActiveAccount("acct-a", "a@example.com", Ts))
      PathUtil.setMachineRoot(machineRoot)
      assertEquals(PathUtil.dataRoot, acctA, "前提：有效根 = 账号 A")

      ProcessManager.writePid(4242L)
      assert(
        os.exists(machineRoot / ".pid"),
        s"pid 台账必须在设备层 $machineRoot/.pid（实际账号根里 ${os.exists(acctA / ".pid")}）"
      )
      assert(!os.exists(acctA / ".pid"), "账号根里不得再有 pid 台账（否则两账号各一份、互不可见）")
      assertEquals(ProcessManager.readPid(), Some(4242L), "账号 A 的有效根上必须读回 4242")

      // 切到 B：设备层台账不随账号换根而消失（「一机一实例」的判据面）
      AccountRoot.writePointer(machineRoot, ActiveAccount("acct-b", "b@example.com", Ts))
      PathUtil.setMachineRoot(machineRoot)
      assertEquals(PathUtil.dataRoot, acctB, "前提：切到账号 B")
      assertEquals(ProcessManager.readPid(), Some(4242L), "切到账号 B 后仍必须从设备层读回同一个 pid")
    finally
      PathUtil.setMachineRoot(prevMachine)
      PathUtil.setDataRoot(prevMachine)
      os.remove.all(machineRoot)
    end try
  }

  // ── P3 · 迁移：默认 move 省磁盘 ──────────────────────────────────────────

  test("P3: 默认迁移必须是移动（源条目迁完即消失），不是复制") {
    val machineRoot = tempRoot()
    try
      AccountRoot.writeLayoutMarker(machineRoot)
      val acct = AccountRoot.ensureAccountDir(machineRoot, "acct-move")
      AccountRoot.writeProfile(acct, AccountProfile("acct-move", "m@example.com", Ts, None))
      AccountRoot.writePointer(machineRoot, ActiveAccount("acct-move", "m@example.com", Ts))

      os.makeDir.all(machineRoot / "sessions" / "s1")
      os.write.over(machineRoot / "sessions" / "s1" / "log.jsonl", "x" * 1024)
      os.write.over(machineRoot / "usage-log.jsonl", "y" * 512)

      val report = RootLayout.migrate(machineRoot)

      assertEquals(report.movedEntries.sorted, List("sessions", "usage-log.jsonl"), "报告的迁移条目清单")
      assert(
        !os.exists(machineRoot / "sessions"),
        s"默认 move 后源 sessions/ 必须已消失（省磁盘）。实际残留：${dirEntries(machineRoot)}"
      )
      assert(!os.exists(machineRoot / "usage-log.jsonl"), "默认 move 后源 usage-log.jsonl 必须已消失")
      assert(os.exists(acct / "sessions" / "s1" / "log.jsonl"), "数据必须完整出现在账号根里")
    finally os.remove.all(machineRoot)
    end try
  }

  // ── P2 · 设备身份：注册留设备层，账号资料随账号 ─────────────────────────

  test("P2: device 注册件落设备层，账号资料随账号根（不进设备层文件）") {
    val prevMachine = PathUtil.machineRoot
    val machineRoot = tempRoot()
    try
      AccountRoot.writeLayoutMarker(machineRoot)
      val acct = AccountRoot.ensureAccountDir(machineRoot, "acct-p2")
      AccountRoot.writeProfile(acct, AccountProfile("acct-p2", "p2@example.com", Ts, None))
      AccountRoot.writePointer(machineRoot, ActiveAccount("acct-p2", "p2@example.com", Ts))
      PathUtil.setMachineRoot(machineRoot)
      assertEquals(PathUtil.dataRoot, acct, "前提：有效根 = 该账号根")

      val id = DeviceIdentity(
        deviceId = "dev-1",
        deviceName = "box",
        platform = "windows",
        deviceSecret = "s3cret",
        userDescription = "我是谁",
        avatarUrl = Some("https://x/a.png"),
        githubLogin = Some("Mashiro")
      )
      DeviceIdObj.save(id).attempt.unsafeRunSync()

      assert(
        os.exists(machineRoot / "device.json"),
        s"设备注册件必须在设备层 $machineRoot/device.json（实际账号根里 ${os.exists(acct / "device.json")}）"
      )
      assert(
        os.exists(acct / DeviceIdObj.AccountProfileFileName),
        "账号资料必须落账号根 account-profile.json（随账号隔离）"
      )
      val raw = os.read(machineRoot / "device.json")
      assert(!raw.contains("Mashiro"), s"设备层注册件不得再带账号资料 githubLogin：$raw")
      assert(raw.contains("acct-p2"), s"设备层注册件必须记着绑定的是哪个账号：$raw")
    finally
      PathUtil.setMachineRoot(prevMachine)
      PathUtil.setDataRoot(prevMachine)
      os.remove.all(machineRoot)
    end try
  }

  // ── I1 · 有效根必须落在账号分区内（绿档守卫：改前成立，改后不得回退）──────
  test("I1: 账号档有效根必须在 accounts/<dir> 分区内且真实存在") {
    val machineRoot = tempRoot()
    try
      AccountRoot.writeLayoutMarker(machineRoot)
      val acct = AccountRoot.ensureAccountDir(machineRoot, "acct-i1")
      AccountRoot.writeProfile(acct, AccountProfile("acct-i1", "i1@example.com", Ts, None))
      AccountRoot.writePointer(machineRoot, ActiveAccount("acct-i1", "i1@example.com", Ts))

      PathUtil.setMachineRoot(machineRoot)
      val root = PathUtil.dataRoot
      assertEquals(root, acct, "账号档有效根必须等于该账号根")
      assert(os.isDir(root), "有效根必须真实存在于盘上")
      assert(
        root.toString.replace('\\', '/').startsWith((machineRoot / "accounts").toString.replace('\\', '/') + "/"),
        s"有效根必须落在 accounts/ 分区内，实际：$root"
      )
    finally
      PathUtil.setMachineRoot(PathUtil.machineRoot)
      os.remove.all(machineRoot)
    end try
  }

  // ── P5 · 第二进程必须显式拒绝（单实例闸）─────────────────────────────────

  test("P5: 设备根已有活实例 ⇒ 第二进程被拒（稳定码 DEVICE-ROOT-BUSY + 点名 pid 与设备根）") {
    val prevMachine = PathUtil.machineRoot
    val machineRoot = tempRoot()
    try
      PathUtil.setMachineRoot(machineRoot)
      PathUtil.setDataRoot(machineRoot)
      val foreign = java.lang.ProcessHandle.current().pid() + 1L
      os.write.over(machineRoot / ".pid", foreign.toString, createFolders = true)

      ProcessManager.claimDeviceInstance(selfPid = foreign + 10L, alive = _ => true) match
        case Left(msg) =>
          assert(msg.contains("DEVICE-ROOT-BUSY"), s"拒绝文案必须带稳定码，实际：$msg")
          assert(msg.contains(foreign.toString), s"拒绝文案必须点名占用者 pid，实际：$msg")
          assert(msg.contains(machineRoot.toString), s"拒绝文案必须点名设备根，实际：$msg")
        case Right(()) => fail("设备层已有活 pid 时第二进程必须被拒绝，实际放行")

      assertEquals(
        ProcessManager.claimDeviceInstance(selfPid = foreign, alive = _ => true),
        Right(()),
        "台账记的是自己时必须放行（幂等重启臂）"
      )
      assertEquals(
        ProcessManager.claimDeviceInstance(selfPid = foreign + 10L, alive = _ => false),
        Right(()),
        "台账 pid 已退出时必须放行（清账接手）"
      )
    finally
      PathUtil.setMachineRoot(prevMachine)
      PathUtil.setDataRoot(prevMachine)
      os.remove.all(machineRoot)
    end try
  }

  // ── P3 · 预演 / 保留原件 / 前后读数 / 回滚 ───────────────────────────────

  test("P3: --dry-run 预演零写盘，并给出条目/文件/字节/目标读数") {
    val machineRoot = tempRoot()
    try
      AccountRoot.writeLayoutMarker(machineRoot)
      val acct = AccountRoot.ensureAccountDir(machineRoot, "acct-dry")
      AccountRoot.writeProfile(acct, AccountProfile("acct-dry", "d@example.com", Ts, None))
      AccountRoot.writePointer(machineRoot, ActiveAccount("acct-dry", "d@example.com", Ts))
      os.makeDir.all(machineRoot / "projects" / "p1")
      os.write.over(machineRoot / "projects" / "p1" / "project.json", "{}")

      val plan = RootLayout.plan(machineRoot)
      assertEquals(plan.entries, List("projects"), "预演必须列出待迁条目")
      assertEquals(plan.files, 1, "预演必须给出文件数")
      assertEquals(plan.bytes, 2L, "预演必须给出字节数（'{}' = 2 字节）")
      assertEquals(plan.targetRoot, acct, "预演必须点名目标账号根")
      assert(!plan.alreadyMigrated, "平铺档有待迁条目 ⇒ 不是 alreadyMigrated")
      assert(os.exists(machineRoot / "projects"), "dry-run 必须零写盘（源不动）")
      assert(!os.exists(acct / "projects"), "dry-run 必须零写盘（账号根不建）")
    finally os.remove.all(machineRoot)
    end try
  }

  test("P3: --keep 档保留原件 + 报前后读数；move 档报告 sourceEntriesLeft 只剩布局物") {
    val machineRoot = tempRoot()
    try
      AccountRoot.writeLayoutMarker(machineRoot)
      val acct = AccountRoot.ensureAccountDir(machineRoot, "acct-keep")
      AccountRoot.writeProfile(acct, AccountProfile("acct-keep", "k@example.com", Ts, None))
      AccountRoot.writePointer(machineRoot, ActiveAccount("acct-keep", "k@example.com", Ts))
      os.makeDir.all(machineRoot / "usage-records")
      os.write.over(machineRoot / "usage-records" / "d.json", "abc")

      val keep = RootLayout.migrate(machineRoot, RootLayout.MigrateMode.Copy)
      assertEquals(keep.mode, RootLayout.ModeCopy)
      assert(keep.keptOriginals, "keep 档必须自述原件已保留")
      assertEquals(keep.beforeEntries, 1, "读数：迁移前条目数")
      assertEquals(keep.beforeBytes, 3L, "读数：迁移前字节数")
      assertEquals(keep.afterEntries, 1, "读数：迁移后落地文件数")
      assertEquals(keep.afterBytes, 3L, "读数：迁移后落地字节数")
      assert(os.exists(machineRoot / "usage-records" / "d.json"), "keep 档原件必须仍在")
      assert(os.exists(acct / "usage-records" / "d.json"), "keep 档副本必须也在")
    finally os.remove.all(machineRoot)
    end try
  }

  test("P3: move 档回滚必须把数据搬回平铺根（不是删了了事）") {
    val machineRoot = tempRoot()
    try
      AccountRoot.writeLayoutMarker(machineRoot)
      val acct = AccountRoot.ensureAccountDir(machineRoot, "acct-rb")
      AccountRoot.writeProfile(acct, AccountProfile("acct-rb", "r@example.com", Ts, None))
      AccountRoot.writePointer(machineRoot, ActiveAccount("acct-rb", "r@example.com", Ts))
      os.makeDir.all(machineRoot / "sessions" / "s1")
      os.write.over(machineRoot / "sessions" / "s1" / "log.jsonl", "payload")

      val report = RootLayout.migrate(machineRoot) // 默认 move
      assertEquals(report.mode, RootLayout.ModeMove)
      assert(!(report.keptOriginals), "move 档不得声称原件保留")
      assert(!os.exists(machineRoot / "sessions"), "move 后源必须已移走")
      assertEquals(report.sourceEntriesLeft, Nil, "move 成功后源根不应再有待迁条目")

      RootLayout.rollback(report)
      assertEquals(
        os.read(machineRoot / "sessions" / "s1" / "log.jsonl"),
        "payload",
        "回滚必须把数据搬回平铺根（move 档的回滚是搬回，不是删副本）"
      )
      assert(!os.exists(acct / "sessions"), "回滚后账号根副本必须已清掉")
      assert(!os.exists(machineRoot / "layout.json"), "回滚必须删掉 layout.json")
    finally os.remove.all(machineRoot)
    end try
  }

  // ── P1 · 当前账号与有效根可见 ───────────────────────────────────────────

  test("P1: account status 显示当前账号与真实存在的有效根，并点名设备层残留") {
    val prevMachine = PathUtil.machineRoot
    val machineRoot = tempRoot()
    try
      AccountRoot.writeLayoutMarker(machineRoot)
      val acct = AccountRoot.ensureAccountDir(machineRoot, "acct-status")
      AccountRoot.writeProfile(acct, AccountProfile("acct-status", "s@example.com", Ts, None))
      AccountRoot.writePointer(machineRoot, ActiveAccount("acct-status", "s@example.com", Ts))
      os.write.over(machineRoot / "device.json", "{}")
      os.makeDir.all(machineRoot / "sessions") // 未迁移的残留：该随账号却在设备层

      PathUtil.setMachineRoot(machineRoot)
      val report = AccountStatus.render(machineRoot)
      assertEquals(report.layer, "account", "status 必须报出当前档位")
      assertEquals(report.accountSub, Some("acct-status"), "status 必须报出当前账号")
      assertEquals(report.email, Some("s@example.com"))
      assertEquals(report.effectiveRoot, acct.toString, "status 必须报出有效根路径")
      assert(report.effectiveRootExists, "status 报的有效根必须真实存在于盘上")
      assert(report.inExpectedPartition, "有效根必须在该档分区内")
      assert(report.ok, s"status 自检必须通过，实际问题：${report.problems}")
      assert(report.machineLayerExtras.contains("sessions"), "设备层残留必须在 extras 里点名")
      assert(report.machineLayerPresent.contains("device.json"), "设备注册件属白名单")
    finally
      PathUtil.setMachineRoot(prevMachine)
      PathUtil.setDataRoot(prevMachine)
      os.remove.all(machineRoot)
    end try
  }

  // ── I2 / I4 / I5 · 跨账号读取、渠道归属、secrets 分区 ────────────────────

  test("I2: 跨账号路径读取被断言挡住；本账号内路径放行") {
    val machineRoot = tempRoot()
    try
      val acctA = machineRoot / "accounts" / "a"
      val acctB = machineRoot / "accounts" / "b"
      os.makeDir.all(acctA)
      os.makeDir.all(acctB)
      assertEquals(IsolationGuards.assertWithinRoot(acctA, acctA / "sessions" / "x.json"), Right(()))
      assertEquals(
        IsolationGuards.assertWithinRoot(acctA, acctA).isRight,
        true,
        "根自身必须放行"
      )
      IsolationGuards.assertWithinRoot(acctA, acctB / "sessions" / "y.json") match
        case Left(msg) => assert(msg.contains("CROSS-ACCOUNT-PATH"), s"稳定码缺失：$msg")
        case Right(()) => fail("读 B 的路径必须被 I2 断言挡住")
      // 前缀陷阱：/accounts/ab 不是 /accounts/a 的子路径
      IsolationGuards.assertWithinRoot(acctA, machineRoot / "accounts" / "ab" / "z").isLeft match
        case true => ()
        case false => fail("前缀相似但不同账号的路径必须被挡住（归一化 + 分隔符判据）")
    finally os.remove.all(machineRoot)
    end try
  }

  test("I4: 渠道根与当前账号不一致即报 CHANNEL-ACCOUNT-MISMATCH；一致则放行") {
    val machineRoot = tempRoot()
    try
      val acctA = machineRoot / "accounts" / "a"
      val acctB = machineRoot / "accounts" / "b"
      os.makeDir.all(acctA)
      os.makeDir.all(acctB)
      assertEquals(IsolationGuards.assertChannelRoot("weixin", acctA, acctA), Right(()))
      IsolationGuards.assertChannelRoot("weixin", acctA, acctB) match
        case Left(msg) => assert(msg.contains("CHANNEL-ACCOUNT-MISMATCH"), s"稳定码缺失：$msg")
        case Right(()) => fail("旧账号的 sidecar 根 vs 新账号有效根必须被挡住")
    finally os.remove.all(machineRoot)
    end try
  }

  test("I5: secrets 目录与元数据必须都在本账号有效根内") {
    val machineRoot = tempRoot()
    try
      val acctA = machineRoot / "accounts" / "a"
      val acctB = machineRoot / "accounts" / "b"
      os.makeDir.all(acctA / "secrets")
      os.makeDir.all(acctB / "secrets")
      assertEquals(
        IsolationGuards.assertSecretsPartitioned(acctA, acctA / "secrets", acctA / "secrets-meta.json"),
        Right(())
      )
      assert(
        IsolationGuards
          .assertSecretsPartitioned(acctA, acctA / "secrets", acctB / "secrets-meta.json")
          .isLeft,
        "B 的 secrets 元数据被当成 A 的，必须被挡住"
      )
    finally os.remove.all(machineRoot)
    end try
  }

  test("I3: 切换失败必须回到原账号且数据根不变（档位/账号/路径三元组比对）") {
    val machineRoot = tempRoot()
    try
      val acctA = machineRoot / "accounts" / "a"
      os.makeDir.all(acctA)
      val before = RootLayer.Account(machineRoot, "a", acctA)
      assertEquals(
        IsolationGuards.assertSwitchRolledBack(before, RootLayer.Account(machineRoot, "a", acctA)),
        Right(())
      )
      IsolationGuards.assertSwitchRolledBack(
        before,
        RootLayer.Account(machineRoot, "b", machineRoot / "accounts" / "b")
      ) match
        case Left(msg) => assert(msg.contains("SWITCH-NOT-ROLLED-BACK"), s"稳定码缺失：$msg")
        case Right(()) => fail("切换没回到原账号，必须被 I3 断言抓住")
      IsolationGuards.assertSwitchRolledBack(before, RootLayer.Flat(machineRoot, machineRoot)) match
        case Left(msg) => assert(msg.contains("SWITCH-NOT-ROLLED-BACK"))
        case Right(()) => fail("掉到平铺档也是「没回到原账号」，必须被抓住")
    finally os.remove.all(machineRoot)
    end try
  }

  test("P2: 切到另一个账号后读不到前一账号的账号资料（githubLogin/头像/描述）") {
    val prevMachine = PathUtil.machineRoot
    val machineRoot = tempRoot()
    try
      AccountRoot.writeLayoutMarker(machineRoot)
      val acctA = AccountRoot.ensureAccountDir(machineRoot, "a")
      val acctB = AccountRoot.ensureAccountDir(machineRoot, "b")
      AccountRoot.writeProfile(acctA, AccountProfile("a", "a@example.com", Ts, None))
      AccountRoot.writeProfile(acctB, AccountProfile("b", "b@example.com", Ts, None))
      AccountRoot.writePointer(machineRoot, ActiveAccount("a", "a@example.com", Ts))
      val idA =
        DeviceIdentity("dev-a", "box", "windows", "s1", userDescription = "我是A", githubLogin = Some("Mashiro"))

      PathUtil.setMachineRoot(machineRoot)
      assertEquals(PathUtil.dataRoot, acctA)
      DeviceIdObj.save(idA).unsafeRunSync()
      assertEquals(
        os.read(acctA / DeviceIdObj.AccountProfileFileName).contains("Mashiro"),
        true,
        "A 的账号资料必须落 A 的账号根"
      )
      assertEquals(DeviceIdObj.readDeviceIdOnly, Some("dev-a"), "设备层注册件可读")

      // 切到 B：B 的账号根里没有 A 的账号资料件
      AccountRoot.writePointer(machineRoot, ActiveAccount("b", "b@example.com", Ts))
      PathUtil.setMachineRoot(machineRoot)
      assertEquals(PathUtil.dataRoot, acctB)
      assert(
        !os.exists(acctB / DeviceIdObj.AccountProfileFileName),
        "B 的账号根里不得出现 A 的账号资料"
      )
      val deviceRaw = os.read(machineRoot / "device.json")
      assert(deviceRaw.contains("dev-a"), "设备层注册件保存的是设备身份")
      assert(!deviceRaw.contains("我是A"), "设备层注册件不得再带账号描述")
    finally
      PathUtil.setMachineRoot(prevMachine)
      PathUtil.setDataRoot(prevMachine)
      os.remove.all(machineRoot)
    end try
  }

end AccountIsolationBatchSpec
