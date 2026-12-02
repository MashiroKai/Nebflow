package nebflow.core.project

import cats.effect.IO
import io.circe.parser.parse
import munit.CatsEffectSuite
import nebflow.shared.PathUtil

import scala.concurrent.duration.*

/**
 * ProjectStore 单测（#28 阶段 0，§1.1）——项目定义 + 工作区脚手架：
 * - create：projects/<name>/project.json + 工作区根 AGENTS.md（agent 指令模板）+ .nebflow/（.gitignore）
 * - 重复 create 拒绝（防覆盖）
 * - load 往返
 */
class ProjectStoreSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 30.seconds

  private val tempRoot: os.Path = os.pwd / "target" / "test-project-store"
  private val ws: os.Path = tempRoot / "workspace"

  // 每个 test 前重置 dataRoot + 清空工作区（setDataRoot 是全局态，类级设一次）
  PathUtil.setDataRoot(tempRoot)
  os.remove.all(tempRoot)
  os.makeDir.all(ws)

  private val template =
    """# demo — AGENTS.md
项目级 agent 指令。
"""

  test("create writes project.json + workspace .nebflow scaffolding") {
    for
      created <- ProjectStore.create("demo", ws.toString, Some("demo project"), template)
      pd <- ProjectStore.load("demo")
    yield
      assert(created.isRight)
      val right = created.toOption.get
      assertEquals(right.name, "demo")
      assertEquals(right.workspace, ws.toString)
      assert(os.exists(ProjectStore.projectJsonPath("demo")))
      assert(os.exists(ws / "AGENTS.md"), "AGENTS.md template must be at workspace root")
      assert(!os.exists(ws / ".nebflow" / ".gitignore"), ".gitignore must NOT be inside .nebflow/ (R6 position fix)")
      assert(os.exists(ws / ".gitignore"), ".gitignore must be at workspace root (R6)")
      assertEquals(os.read(ws / ".gitignore"), ".nebflow/\n.stand/worktrees/\n.stand/tmp/\n")
      assert(os.isDir(ws / ".stand" / "worktrees"))
      assert(os.isDir(ws / ".stand" / "tmp"))
      assertEquals(pd.map(_.name), Some("demo"))
  }

  test("duplicate create rejected (no overwrite)") {
    for
      _ <- ProjectStore.create("dup", ws.toString, None, template)
      second <- ProjectStore.create("dup", ws.toString, None, template)
    yield assert(second.isLeft)
  }

  test("invalid name (path traversal) rejected") {
    ProjectStore.create("../evil", ws.toString, None, template).map { r =>
      assert(r.isLeft)
    }
  }

  test("load: absent project → None") {
    ProjectStore.load("no-such-project").map(r => assertEquals(r, None))
  }

  test("list returns created projects") {
    for
      _ <- ProjectStore.create("listme", (ws / "listme").toString, None, template)
      all <- ProjectStore.list()
    yield assert(all.exists(_.name == "listme"))
  }

  test("R6: existing workspace .gitignore keeps user content and appends .nebflow/") {
    val ws2 = tempRoot / "ws-existing-gi"
    os.makeDir.all(ws2)
    os.write.over(ws2 / ".gitignore", "# user rules\nnode_modules/\n") // 无尾换行
    for created <- ProjectStore.create("gi-append", ws2.toString, None, template)
    yield
      assert(created.isRight)
      val content = os.read(ws2 / ".gitignore")
      assert(content.startsWith("# user rules\nnode_modules/\n"), "user content must be preserved")
      assert(content.contains(".nebflow/"), "must append .nebflow/")
      assertEquals(os.read(ws2 / "AGENTS.md"), template)
  }

  test("R6: existing workspace .gitignore already containing .nebflow/ is not duplicated") {
    val ws3 = tempRoot / "ws-has-gi"
    os.makeDir.all(ws3)
    os.write.over(ws3 / ".gitignore", "node_modules/\n.nebflow/\n")
    for created <- ProjectStore.create("gi-existing", ws3.toString, None, template)
    yield
      assert(created.isRight)
      val content = os.read(ws3 / ".gitignore")
      assertEquals(
        content,
        "node_modules/\n.nebflow/\n.stand/worktrees/\n.stand/tmp/\n",
        "must append only missing workspace entries"
      )
  }

  test("R6: fresh workspace gets root .gitignore with .nebflow/ entry") {
    val ws4 = tempRoot / "ws-ignore-check"
    os.makeDir.all(ws4)
    for created <- ProjectStore.create("gi-ignore-check", ws4.toString, None, template)
    yield
      assert(created.isRight)
      val gi = ws4 / ".gitignore"
      assert(os.exists(gi))
      assertEquals(os.read(gi), ".nebflow/\n.stand/worktrees/\n.stand/tmp/\n")
  }

  // S2 2026-09-17 12:09 裁定单 ③-8：「缺件即补、既有永不覆盖」——既有件是**不可覆写**的
  // （变异面：若把 ensureScaffold 改成无条件覆写，本条必红）。
  test("③-8: pre-existing AGENTS.md is never overwritten (additive-only)") {
    val ws5 = tempRoot / "ws-existing-agents"
    os.makeDir.all(ws5)
    val userMd = "# 用户自定 AGENTS.md\n别动我\n"
    os.write.over(ws5 / "AGENTS.md", userMd)
    for created <- ProjectStore.create("agents-keep", ws5.toString, None, template)
    yield
      assert(created.isRight)
      assertEquals(os.read(ws5 / "AGENTS.md"), userMd, "既有 AGENTS.md 必须逐字节不变")
  }

  test("③-8: pre-existing .nebflow/ directory content is never touched by create") {
    val ws6 = tempRoot / "ws-existing-nebflow"
    os.makeDir.all(ws6 / ".nebflow")
    os.write.over(ws6 / ".nebflow" / "user-note.md", "keep\n")
    for created <- ProjectStore.create("nebflow-keep", ws6.toString, None, template)
    yield
      assert(created.isRight)
      assertEquals(os.read(ws6 / ".nebflow" / "user-note.md"), "keep\n", "既有 .nebflow/ 内容必须不动")
      assert(!os.exists(ws6 / ".nebflow" / "flow-map.json"), "创建面禁预写 flow-map.json（由挂载首写）")
  }

  // S2 2026-09-17 12:09 裁定单 ③-8/③-9：脚手架单点 + 逐件报告 + 占用扫描的全量读源。
  test("③-8/③-9: ensureScaffold is per-item additive — only the missing piece is backfilled") {
    val ws7 = tempRoot / "ws-ensure-additive"
    os.makeDir.all(ws7)
    for
      first <- ProjectStore.ensureScaffold(ws7, template)
      _ <- IO(os.remove(ws7 / "AGENTS.md"))
      second <- ProjectStore.ensureScaffold(ws7, template)
    yield
      assertEquals(
        first.items.map(i => i.item -> i.created),
        List(".nebflow/" -> true, "AGENTS.md" -> true, ".gitignore" -> true),
        "首次补缺：三件全 created"
      )
      assert(first.render.contains("3 created, 0 skipped"), first.render)
      assertEquals(
        second.items.map(i => i.item -> i.created),
        List(".nebflow/" -> false, "AGENTS.md" -> true, ".gitignore" -> false),
        "二次：只补缺的 AGENTS.md，其余 skipped"
      )
      assertEquals(os.read(ws7 / "AGENTS.md"), template)
      assertEquals(second.render.contains("AGENTS.md created"), true, second.render)
      assert(second.render.contains("1 created, 2 skipped"), second.render)
      assert(!os.exists(ws7 / ".nebflow" / "flow-map.json"), "创建面禁预写 flow-map.json（由挂载首写）")
    end for
  }

  test("③-9: .gitignore append / already-present is reported honestly (no duplicate line, user bytes kept)") {
    val ws8 = tempRoot / "ws-ensure-gitignore"
    os.makeDir.all(ws8)
    os.write.over(ws8 / ".gitignore", "node_modules/\n")
    for
      appended <- ProjectStore.ensureScaffold(ws8, template)
      afterFirst <- IO(os.read(ws8 / ".gitignore"))
      again <- ProjectStore.ensureScaffold(ws8, template)
      afterSecond <- IO(os.read(ws8 / ".gitignore"))
    yield
      val giFirst = appended.items.find(_.item == ".gitignore").getOrElse(fail("item missing"))
      assert(giFirst.created, "既有 .gitignore 缺行 ⇒ 追加 = created")
      assert(giFirst.detail.contains("appended"), giFirst.detail)
      assertEquals(
        afterFirst,
        "node_modules/\n.nebflow/\n.stand/worktrees/\n.stand/tmp/\n",
        "preserve user content and append workspace entries"
      )
      val giSecond = again.items.find(_.item == ".gitignore").getOrElse(fail("item missing"))
      assert(!giSecond.created, "已含 .nebflow/ 行 ⇒ skipped")
      assert(giSecond.detail.contains("already lists"), giSecond.detail)
      assertEquals(afterSecond, afterFirst, "字节不变、不重复追加")
  }

  test("③-8: createWithScaffold reports per-item, keeps create's Left semantics (no exists-and-write)") {
    val ws9 = tempRoot / "ws-create-with-scaffold"
    os.makeDir.all(ws9)
    for
      first <- ProjectStore.createWithScaffold("cw-one", ws9.toString, None, template)
      second <- ProjectStore.createWithScaffold("cw-one", ws9.toString, None, template)
    yield
      assert(first.isRight)
      val (pd, report) = first.toOption.get
      assertEquals(pd.name, "cw-one")
      assertEquals(pd.workspace, ws9.toString)
      assertEquals(report.createdCount, 4, "workspace 三件 + 注册目录文档库 .stand/docs/")
      assert(report.items.exists(i => i.item == ".stand/docs/" && i.created), report.render)
      assert(
        os.isDir(PathUtil.dataRoot / "projects" / "cw-one" / ".stand" / "docs"),
        "新建项目必须自动建注册目录文档库（作者令 2026-11-03）"
      )
      assert(report.render.contains("AGENTS.md created"), report.render)
      assert(second.isLeft, "定义已存在仍返 Left —— 防覆盖语义不变（禁改成「已存在也写」）")
      assert(second.swap.toOption.get.contains("already exists"), second.swap.toOption.get)
    end for
  }

  test("④-4: listAll() carries archived definitions (occupancy scan source) while list() still filters") {
    val wsA = tempRoot / "ws-listall-a"
    val wsB = tempRoot / "ws-listall-b"
    List(wsA, wsB).foreach(os.makeDir.all)
    for
      _ <- ProjectStore.create("la-one", wsA.toString, None, template)
      _ <- ProjectStore.create("la-two", wsB.toString, None, template)
      _ <- ProjectStore.archive("la-two")
      all <- ProjectStore.listAll()
      visible <- ProjectStore.list()
    yield
      assert(all.exists(_.name == "la-two"), "占用扫描必须看见归档定义（保守默认：宁误拒不误建）")
      assert(all.find(_.name == "la-two").exists(_.archived.contains(true)))
      assert(visible.exists(_.name == "la-one"), "list() 语义不变：非归档仍在列")
      assert(!visible.exists(_.name == "la-two"), "list() 语义不变：归档不在列")
  }

  // ── 台账 #913 ② + S1 host-migration：设备归属显式标注（deviceId 替代 self/local）────────

  private def withSelfDevice[A](id: String, name: String = "Test-Host")(f: => IO[A]): IO[A] =
    IO {
      ProjectStore.selfDeviceIdProvider = () => Some(id)
      ProjectStore.selfDeviceNameProvider = () => Some(name)
    } *> f.guarantee(IO {
      ProjectStore.selfDeviceIdProvider = () => None
      ProjectStore.selfDeviceNameProvider = () => None
    })

  test("S1: create annotates local projects with concrete selfDeviceId (never self/local)"):
    val wsD = tempRoot / "ws-dev-self"
    os.makeDir.all(wsD)
    withSelfDevice("self-uuid-001") {
      for
        _ <- ProjectStore.create("dev-self", wsD.toString, None, template)
        onDisk <- IO(os.read(ProjectStore.projectJsonPath("dev-self")))
        loaded <- ProjectStore.load("dev-self")
      yield
        assert(onDisk.contains("self-uuid-001"), onDisk)
        assert(!onDisk.contains("\"self\"") && !onDisk.contains("\"local\""), onDisk)
        assertEquals(loaded.flatMap(_.device), Some("self-uuid-001"))
    }

  test("#913②: create with remote origin annotates device=origin.device"):
    val wsR = tempRoot / "ws-dev-remote"
    os.makeDir.all(wsR)
    for
      r <- ProjectStore.createWithScaffold(
        "dev-remote",
        "/Users/kaiyu/remote-ws",
        None,
        template,
        origin = Some(ProjectOrigin("peer-device-uuid-1234", "/Users/kaiyu/remote-ws"))
      )
      loaded <- ProjectStore.load("dev-remote")
    yield
      assert(r.isRight)
      assertEquals(r.toOption.get._1.device, Some("peer-device-uuid-1234"))
      assertEquals(loaded.flatMap(_.device), Some("peer-device-uuid-1234"))

  test("S1: load backfills missing, 'self', and 'local' device keys into selfDeviceId (surgical, idempotent)"):
    val wsL = tempRoot / "ws-dev-legacy"
    os.makeDir.all(wsL)
    val legacyMissing =
      """{"name":"dev-legacy","description":"旧定义","workspace":"WORKSPACE","agentFile":"WORKSPACE/AGENTS.md","createdAt":1700000000000}"""
    val legacySelf =
      """{"name":"dev-legacy-self","description":"旧self","workspace":"WORKSPACE","agentFile":"WORKSPACE/AGENTS.md","createdAt":1700000000000,"device":"self"}"""
    val legacyLocal =
      """{"name":"dev-legacy-local","description":"旧local","workspace":"WORKSPACE","agentFile":"WORKSPACE/AGENTS.md","createdAt":1700000000000,"device":"local"}"""
    val dir1 = tempRoot / "projects" / "dev-legacy"
    val dir2 = tempRoot / "projects" / "dev-legacy-self"
    val dir3 = tempRoot / "projects" / "dev-legacy-local"
    List(dir1, dir2, dir3).foreach(os.makeDir.all)
    val wsEsc = wsL.toString.replace("\\", "\\\\")
    os.write.over(dir1 / "project.json", legacyMissing.replace("WORKSPACE", wsEsc))
    os.write.over(dir2 / "project.json", legacySelf.replace("WORKSPACE", wsEsc))
    os.write.over(dir3 / "project.json", legacyLocal.replace("WORKSPACE", wsEsc))
    withSelfDevice("self-uuid-backfill") {
      for
        l1 <- ProjectStore.load("dev-legacy")
        l2 <- ProjectStore.load("dev-legacy-self")
        l3 <- ProjectStore.load("dev-legacy-local")
        _ <- IO {
          assertEquals(l1.flatMap(_.device), Some("self-uuid-backfill"))
          assertEquals(l2.flatMap(_.device), Some("self-uuid-backfill"))
          assertEquals(l3.flatMap(_.device), Some("self-uuid-backfill"))
          val after1 = os.read(dir1 / "project.json")
          assert(after1.contains("self-uuid-backfill"), after1)
          assert(after1.contains("旧定义"), "existing description kept byte-for-byte")
          assert(after1.contains("1700000000000"), "existing createdAt kept")
          val after2 = os.read(dir2 / "project.json")
          assert(after2.contains("self-uuid-backfill") && !after2.contains("\"self\""), after2)
          val after3 = os.read(dir3 / "project.json")
          assert(after3.contains("self-uuid-backfill") && !after3.contains("\"local\""), after3)
        }
        // 幂等：二次 load 零重写（mtime 不再前进）
        mtime1 <- IO(os.mtime(dir1 / "project.json"))
        _ <- IO(Thread.sleep(5))
        _ <- ProjectStore.load("dev-legacy")
        mtime2 <- IO(os.mtime(dir1 / "project.json"))
      yield assertEquals(mtime2, mtime1, "second load must not rewrite (idempotent backfill)")
    }

  test("S1: effectiveDevice normalizes explicit > origin > selfDeviceId (retiring self/local)"):
    val wsE = tempRoot / "ws-eff"
    os.makeDir.all(wsE)
    val base = ProjectDef(name = "eff", workspace = wsE.toString, agentFile = "x", createdAt = 1L)
    withSelfDevice("self-uuid-eff") {
      IO {
        // ① 无任何标注 → selfDeviceId
        assertEquals(ProjectStore.effectiveDevice(base), "self-uuid-eff")
        // ② origin 回导（非 self 字面）
        val withOrigin =
          base.copy(origin = Some(ProjectOrigin("peer-origin-id", "/remote/ws")))
        assertEquals(ProjectStore.effectiveDevice(withOrigin), "peer-origin-id")
        // ③ 显式 device 字段优先于 origin
        assertEquals(ProjectStore.effectiveDevice(withOrigin.copy(device = Some("explicit-id"))), "explicit-id")
        // ④ self/local 字面量回退到 selfDeviceId
        assertEquals(ProjectStore.effectiveDevice(base.copy(device = Some("self"))), "self-uuid-eff")
        assertEquals(ProjectStore.effectiveDevice(base.copy(device = Some("local"))), "self-uuid-eff")
        assertEquals(ProjectStore.effectiveDevice(base.copy(origin = Some(ProjectOrigin("self", wsE.toString)))), "self-uuid-eff")
        // ⑤ 空串 device 视作缺席
        assertEquals(ProjectStore.effectiveDevice(base.copy(device = Some("  "))), "self-uuid-eff")
      }
    }

  test("S1: displayDevice never returns 'local' — resolves roster hit→name, miss→raw id, self→selfName"):
    withSelfDevice("self-uuid-disp", "My-Workstation") {
      IO {
        assertEquals(ProjectStore.displayDevice("self-uuid-disp", Map("self-uuid-disp" -> "Renamed-Host").get), "Renamed-Host")
        assertEquals(ProjectStore.displayDevice("self", _ => None), "My-Workstation")
        assertEquals(ProjectStore.displayDevice("", _ => None), "My-Workstation")
        assertEquals(ProjectStore.displayDevice("id-9", Map("id-9" -> "Mac").get), "Mac")
        assertEquals(ProjectStore.displayDevice("id-9", _ => None), "id-9")
        assert(ProjectStore.displayDevice("self", _ => Some("X")) != "local")
      }
    }

  test("S1: deviceOrigin & isLocalDevice detect migrated projects from old host even when origin is None"):
    val wsM = tempRoot / "ws-migrated"
    os.makeDir.all(wsM)
    val migrated = ProjectDef(
      name = "migrated-proj",
      workspace = "C:\\Users\\old\\proj",
      agentFile = "C:\\Users\\old\\proj\\AGENTS.md",
      createdAt = 1L,
      origin = None,
      device = Some("old-host-uuid")
    )
    val localOnNew = migrated.copy(workspace = wsM.toString, device = Some("new-host-uuid"))
    withSelfDevice("new-host-uuid", "New-Host") {
      IO {
        assert(!ProjectStore.isLocalDevice(migrated))
        assertEquals(ProjectStore.deviceOrigin(migrated), Some(ProjectOrigin("old-host-uuid", "C:\\Users\\old\\proj")))
        assert(ProjectStore.isLocalDevice(localOnNew))
        assertEquals(ProjectStore.deviceOrigin(localOnNew), None)
      }
    }

  // ── 台账 #913 ④：description 单字段 update ────────────────────────

  test("#913④: updateDescription sets the field; every other project.json field is byte-stable"):
    val wsU = tempRoot / "ws-update"
    os.makeDir.all(wsU)
    for
      _ <- ProjectStore.create("upd-one", wsU.toString, Some("旧的"), template)
      before <- IO(os.read(ProjectStore.projectJsonPath("upd-one")))
      r1 <- ProjectStore.updateDescription("upd-one", "新的描述")
      after <- IO(os.read(ProjectStore.projectJsonPath("upd-one")))
      loaded <- ProjectStore.load("upd-one")
    yield
      assertEquals(r1, Right("updated"))
      assertEquals(loaded.flatMap(_.description), Some("新的描述"))
      // 其余字段值稳定（键序无关：deepMerge 重排键序，语义=除 description 外逐字段保值）
      val fieldsB = parse(before).toOption.flatMap(_.asObject).map(_.toMap)
      val fieldsA = parse(after).toOption.flatMap(_.asObject).map(_.toMap)
      assertEquals(
        fieldsA.map(_.removed("description")),
        fieldsB.map(_.removed("description")),
        s"non-description fields must survive: before=$before after=$after"
      )
      assert(after.contains("新的描述"), after)

    end for

  test("#913④: updateDescription is idempotent — same value returns unchanged with zero write"):
    val wsU2 = tempRoot / "ws-update-2"
    os.makeDir.all(wsU2)
    for
      _ <- ProjectStore.create("upd-two", wsU2.toString, Some("初始描述"), template)
      // 首次 update 必须是真实变更（create 值 ≠ 目标值），否则首调即正确地 no-op
      r1 <- ProjectStore.updateDescription("upd-two", "同一句")
      mtime1 = os.mtime(ProjectStore.projectJsonPath("upd-two"))
      r2 <- ProjectStore.updateDescription("upd-two", "同一句")
      mtime2 = os.mtime(ProjectStore.projectJsonPath("upd-two"))
    yield
      assertEquals(r1, Right("updated"))
      assertEquals(r2, Right("unchanged"), "same value → idempotent no-op")
      assertEquals(mtime1, mtime2, "zero write on the idempotent path")

  test("#913④: empty description clears the field (decodes back to None)"):
    val wsU3 = tempRoot / "ws-update-3"
    os.makeDir.all(wsU3)
    for
      _ <- ProjectStore.create("upd-three", wsU3.toString, Some("将被清空"), template)
      r1 <- ProjectStore.updateDescription("upd-three", "   ")
      onDisk <- IO(os.read(ProjectStore.projectJsonPath("upd-three")))
      loaded <- ProjectStore.load("upd-three")
    yield
      assertEquals(r1, Right("updated"))
      assert(!onDisk.contains("\"description\""), "cleared = key removed (empty string never written)")
      assertEquals(loaded.flatMap(_.description), None)

  test("#913④: updateDescription errors follow the archive/markUnmounted family"):
    for
      missing <- ProjectStore.updateDescription("no-such-project", "x")
      invalid <- ProjectStore.updateDescription("../evil", "x")
    yield
      assert(missing == Left("Project 'no-such-project' not found"), missing.toString)
      assert(invalid.isLeft, "path traversal refused")

  // ── 文档库落位单源（作者令 2026-11-03 20:02）─────────────────────────

  test("ledgerDocs: registration-dir vault path + idempotent scaffold + AGENTS.md landing section"):
    val name = "ledger-one"
    val wsL = tempRoot / "ws-ledger"
    os.makeDir.all(wsL)
    for
      first <- ProjectStore.ensureLedgerDocs(name)
      second <- ProjectStore.ensureLedgerDocs(name)
      _ <- ProjectStore.create(name, wsL.toString, None, "# t")
    yield
      // ① 路径公式：projects/<name>/.stand/docs（与 project.json 同级，不在 workspace）
      assertEquals(ProjectStore.ledgerDocsDir(name), PathUtil.dataRoot / "projects" / name / ".stand" / "docs")
      assertEquals(ProjectStore.ledgerDocsAttachments(name), ProjectStore.ledgerDocsDir(name) / "attachments")
      // ② 幂等：首建 created、再建 skipped（语义两态不退化）
      assert(first.created, first.detail)
      assert(!second.created, second.detail)
      // ③ 落位说明节（人读面载体）：新路径 + 反旧路径 + 校验命令三件齐
      val sec = ProjectStore.docsLandingSection
      assert(sec.contains(".stand/docs/"), sec)
      assert(sec.contains("--project"), sec)
      assert(sec.contains("NOT the knowledge vault"), sec)

    end for

  test("localVault read-side resolution: ledger first, workspace fallback, ledger when both empty"):
    val name = "vault-res"
    val wsV = tempRoot / "ws-vault-res"
    os.makeDir.all(wsV)
    ProjectStore.create(name, wsV.toString, None, "# t").unsafeRunSync()
    val pd = ProjectStore.load(name).unsafeRunSync().getOrElse(fail("project missing"))
    val ledger = ProjectStore.ledgerDocsDir(name)
    val wsVault = wsV / "docs"

    // ① 两侧都空 ⇒ ledger（canonical 写面）
    assertEquals(ProjectStore.localVault(pd), ledger, "both empty → registration dir (new writes land here)")
    // ② 只有 workspace docs ⇒ 回落（未迁移项目零影响）
    os.makeDir.all(wsVault)
    os.write.over(wsVault / "legacy.md", "# legacy\n")
    assertEquals(ProjectStore.localVault(pd), wsVault, "not-yet-migrated project keeps reading the workspace vault")
    // ③ 注册目录有文档 ⇒ 优先（迁移完成后落位单源生效）
    os.write.over(ledger / "migrated.md", "# migrated\n")
    assertEquals(ProjectStore.localVault(pd), ledger, "ledger wins once it has docs")
    // ④ 非文档件不算 vault（hasDocs 只认 .md/.markdown/.html）
    assert(ProjectStore.hasDocs(wsVault))
    os.makeDir.all(tempRoot / "not-a-vault")
    os.write.over(tempRoot / "not-a-vault" / "x.txt", "x")
    assert(!ProjectStore.hasDocs(tempRoot / "not-a-vault"), "txt/二进制不算文档库里的一篇")

end ProjectStoreSpec
