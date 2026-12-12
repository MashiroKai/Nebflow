package nebflow.core

import io.circe.Json
import munit.FunSuite

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

/**
 * Bot 默认模型槽搬迁迁移（模型类与根 agent 身份解耦批，2026-12-11 拍板）。
 *
 * 钉住五条用户可感知的契约：
 *   ① 只搬模型字段 `agents/Nebula/agent.json` → `agents/bot-default/agent.json`，源文件
 *      其余字段（`name` / `displayName` / `identityUpdatedAt` / 插件字段）与同目录
 *      `system.md` / `memory.md` 一字不动；
 *   ② 动手前把原始字节逐字备份进 `<dataRoot>/migrations/bot-default-slot/...`，并写
 *      `manifest.json`（sha256 / sizeBytes / existedBefore / rollbackNote）；
 *   ③ 幂等：二次运行 `auditDir = None`、`already-clean`、审计备份不变；
 *   ④ `restoreFromAudit` 逐字节回滚源文件，并删除迁移前不存在的目标文件（恢复「无此槽」）；
 *   ⑤ 目标槽已有非空模型链 ⇒ `target-kept`，用户显式设置永不被历史搬迁覆盖。
 */
class BotDefaultSlotMigrationSpec extends FunSuite:

  private val RootRel = "migrations/bot-default-slot"
  private val SystemMd = "# Bot default system prompt\n\nidentity home — do not touch me\n"
  private val MemoryMd = "# memory\n\n- 2026-12-11 记住了这件事\n"

  private val ModelFieldNames = Set("model", "modelChain", "preferredModel", "fallbackModels")
  private val LegacyModelStrings = List("legacy/model", "legacy/modelChain", "legacy/preferredModel", "legacy/fallback")

  /** 现网形态的根 `agent.json`：身份字段 + 模型字段混住（正是要拆的两个真相面）。 */
  private def legacyRootAgentJson: String =
    s"""{
       |  "name": "Nebula",
       |  "displayName": "Spider",
       |  "identityUpdatedAt": 1792904866655,
       |  "enabled": true,
       |  "skills": ["plan", "review"],
       |  "model": { "preferred": "legacy/model", "fallbacks": ["legacy/fallback"] },
       |  "modelChain": { "preferred": "legacy/modelChain" },
       |  "preferredModel": "legacy/preferredModel",
       |  "fallbackModels": ["legacy/fallback"]
       |}""".stripMargin

  private def seedRoot(root: os.Path): Array[Byte] =
    val body = legacyRootAgentJson.getBytes(UTF_8)
    os.write.over(root / "agents" / "Nebula" / "agent.json", body, createFolders = true)
    body

  private def parseJson(p: os.Path): Json =
    io.circe.parser.parse(os.read(p)).toOption.getOrElse(fail(s"unreadable json at $p"))

  private def objOf(p: os.Path): io.circe.JsonObject =
    parseJson(p).asObject.getOrElse(fail(s"$p must stay a JSON object"))

  private def sha256Hex(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString

  private def auditDirsUnder(root: os.Path): List[os.Path] =
    val base = root / os.RelPath(RootRel)
    if !os.exists(base) then Nil else os.list(base).filter(os.isDir).toList

  private def entryOf(report: BotDefaultSlotMigration.MigrationReport, role: String): BotDefaultSlotMigration.Entry =
    report.entries.find(_.role == role).getOrElse(fail(s"report entry for $role"))

  test("migrate moves the model chain into the bot-default slot and leaves the identity home untouched") {
    val root = os.temp.dir(prefix = "nb-botdefault-migrate-")
    val originals = seedRoot(root)
    val systemMd = root / "agents" / "Nebula" / "system.md"
    val memoryMd = root / "agents" / "Nebula" / "memory.md"
    os.write.over(systemMd, SystemMd.getBytes(UTF_8), createFolders = true)
    os.write.over(memoryMd, MemoryMd.getBytes(UTF_8), createFolders = true)
    val systemBytes = os.read.bytes(systemMd)
    val memoryBytes = os.read.bytes(memoryMd)

    val report = BotDefaultSlotMigration.migrate(root)

    // 槽名与目录单点：源 = 根身份目录，目标 = 规范槽（改名/迁移必须有唯一落点）。
    assertEquals(BotDefaultSlotMigration.SourceRole, "Nebula")
    assertEquals(BotDefaultSlotMigration.TargetRole, "bot-default")
    assertEquals(BotDefaultSlotMigration.TargetRole, ModelRoles.BotDefaultSlot)

    val source = entryOf(report, "Nebula")
    val target = entryOf(report, "bot-default")
    assertEquals(source.status, "migrated")
    assertEquals(source.movedFields.sorted, ModelFieldNames.toList.sorted)
    assertEquals(source.originalPath, "agents/Nebula/agent.json")
    assertEquals(source.sha256, Some(sha256Hex(originals)))
    assertEquals(source.sizeBytes, originals.length.toLong)
    assert(source.existedBefore, "source existed before")
    assertEquals(target.status, "migrated")
    assertEquals(target.originalPath, "agents/bot-default/agent.json")
    assertEquals(target.existedBefore, false, "slot did not exist before the migration")
    assertEquals(target.backupPath, None)
    assertEquals(target.movedFields, List("model"))

    // (a) 目标槽只承载模型链，且链值逐字取自源文件的 model 键。
    val slot = objOf(root / "agents" / "bot-default" / "agent.json")
    assertEquals(
      slot("model").flatMap(_.hcursor.downField("preferred").as[String].toOption),
      Some("legacy/model")
    )
    assertEquals(
      slot("model").flatMap(_.hcursor.downField("fallbacks").as[List[String]].toOption),
      Some(List("legacy/fallback"))
    )
    ModelFieldNames.foreach(f => assert(!slot.contains(f) || f == "model", s"slot carries no '$f' remnant"))

    // (b) 源文件：模型字段（含 raw 文本）必须消失，身份字段逐一保留。
    val identity = objOf(root / "agents" / "Nebula" / "agent.json")
    ModelFieldNames.foreach(f => assert(!identity.contains(f), s"root agent.json: '$f' must be stripped"))
    assertEquals(identity("name").flatMap(_.asString), Some("Nebula"))
    assertEquals(identity("displayName").flatMap(_.asString), Some("Spider"))
    assertEquals(identity("identityUpdatedAt").flatMap(_.asNumber).flatMap(_.toLong), Some(1792904866655L))
    assertEquals(identity("enabled").flatMap(_.asBoolean), Some(true))
    assertEquals(identity("skills").flatMap(_.asArray).map(_.flatMap(_.asString)), Some(Vector("plan", "review")))
    val rawIdentity = os.read(root / "agents" / "Nebula" / "agent.json")
    assert(!rawIdentity.contains("\"modelChain\""), "raw text still carries modelChain")
    assert(!rawIdentity.contains("\"preferredModel\""), "raw text still carries preferredModel")
    assert(!rawIdentity.contains("\"fallbackModels\""), "raw text still carries fallbackModels")
    LegacyModelStrings.foreach(s =>
      assert(!rawIdentity.contains(s), s"model value '$s' must be gone from the identity home")
    )

    // (c) 同目录其它文件一个字节不动。
    assertEquals(os.read.bytes(systemMd).toList, systemBytes.toList, "system.md untouched")
    assertEquals(os.read.bytes(memoryMd).toList, memoryBytes.toList, "memory.md untouched")

    // (d) 审计：逐字备份源文件 + manifest（sha256 / sizeBytes / existedBefore / rollbackNote）。
    val auditDir = os.Path(report.auditDir.getOrElse(fail("audit dir must exist when something migrated")))
    assertEquals(auditDirsUnder(root), List(auditDir))
    val sourceBackup = auditDir / "Nebula" / "agent.json"
    assert(os.exists(sourceBackup), s"source backup exists at $sourceBackup")
    assertEquals(os.read.bytes(sourceBackup).toList, originals.toList, "backup must be the exact pre-migration bytes")
    assert(!os.exists(auditDir / "bot-default" / "agent.json"), "no target backup when the slot did not exist")

    val manifestPath = auditDir / "manifest.json"
    assert(os.exists(manifestPath), "manifest.json exists")
    val manifest = parseJson(manifestPath).hcursor
    assertEquals(manifest.downField("schemaVersion").as[Int].toOption, Some(BotDefaultSlotMigration.SchemaVersion))
    assertEquals(manifest.downField("dataRoot").as[String].toOption, Some(root.toString))
    assert(manifest.downField("migratedAt").as[String].toOption.exists(_.nonEmpty), "migratedAt recorded")
    assert(manifest.downField("epochMs").as[Long].toOption.exists(_ > 0L), "epochMs recorded")
    assert(
      manifest.downField("rollbackNote").as[String].toOption.exists(_.contains("restoreFromAudit")),
      "rollback note names the recovery entry point"
    )
    val manifestEntries = manifest.downField("entries").as[List[Json]].getOrElse(fail("manifest entries"))
    assertEquals(manifestEntries.size, 2)
    val manifestSource = manifestEntries
      .find(_.hcursor.downField("role").as[String].toOption.contains("Nebula"))
      .getOrElse(fail("manifest entry for the source role"))
    assertEquals(manifestSource.hcursor.downField("sha256").as[String].toOption, Some(sha256Hex(originals)))
    assertEquals(manifestSource.hcursor.downField("sizeBytes").as[Long].toOption, Some(originals.length.toLong))
    assertEquals(manifestSource.hcursor.downField("existedBefore").as[Boolean].toOption, Some(true))
    val manifestTarget = manifestEntries
      .find(_.hcursor.downField("role").as[String].toOption.contains("bot-default"))
      .getOrElse(fail("manifest entry for the target role"))
    assertEquals(manifestTarget.hcursor.downField("existedBefore").as[Boolean].toOption, Some(false))
  }

  test("re-running migrate is idempotent: auditDir = None, already-clean, audit backup untouched") {
    val root = os.temp.dir(prefix = "nb-botdefault-idem-")
    val originals = seedRoot(root)
    val first = BotDefaultSlotMigration.migrate(root)
    val auditDir = os.Path(first.auditDir.getOrElse(fail("first run must create an audit dir")))
    val backupBefore = os.read.bytes(auditDir / "Nebula" / "agent.json").toList
    val manifestBefore = os.read(auditDir / "manifest.json")
    val slotBefore = os.read.bytes(root / "agents" / "bot-default" / "agent.json").toList

    val second = BotDefaultSlotMigration.migrate(root)

    assertEquals(second.auditDir, None, "no second audit directory")
    // 无待搬字段时报告只剩源条目（already-clean）——目标槽不再被 inspect（零写面）。
    assertEquals(second.entries.map(_.role), List("Nebula"))
    assertEquals(second.entries.map(_.status).toSet, Set("already-clean"))
    second.entries.foreach { e =>
      assertEquals(e.backupPath, None)
      assertEquals(e.movedFields, Nil)
    }
    assertEquals(auditDirsUnder(root), List(auditDir), "exactly one audit directory")
    assertEquals(os.read.bytes(auditDir / "Nebula" / "agent.json").toList, backupBefore, "audit backup untouched")
    assertEquals(os.read(auditDir / "manifest.json"), manifestBefore, "manifest untouched")
    assertEquals(
      os.read.bytes(root / "agents" / "bot-default" / "agent.json").toList,
      slotBefore,
      "slot chain unchanged"
    )
    // Sanity: the fixture really did carry model fields (the idempotency run is not vacuous).
    assert(new String(originals, UTF_8).contains("\"model\""), "fixture carried model fields")
  }

  test("restoreFromAudit puts the original bytes back and removes the slot it created") {
    val root = os.temp.dir(prefix = "nb-botdefault-restore-")
    val originals = seedRoot(root)
    val systemMd = root / "agents" / "Nebula" / "system.md"
    os.write.over(systemMd, SystemMd.getBytes(UTF_8), createFolders = true)
    val systemBytes = os.read.bytes(systemMd)
    val report = BotDefaultSlotMigration.migrate(root)
    val auditDir = os.Path(report.auditDir.getOrElse(fail("audit dir")))
    val slotFile = root / "agents" / "bot-default" / "agent.json"
    assert(os.exists(slotFile), "slot exists after the migration")

    val restored = BotDefaultSlotMigration.restoreFromAudit(auditDir)

    assertEquals(restored, 2, "source restored + slot removed")
    assertEquals(
      os.read.bytes(root / "agents" / "Nebula" / "agent.json").toList,
      originals.toList,
      "identity home restored byte-for-byte (model fields back inside)"
    )
    assert(!os.exists(slotFile), "slot file removed: it did not exist before the migration")
    assertEquals(os.read.bytes(systemMd).toList, systemBytes.toList, "system.md still untouched")

    // 回滚后再次迁移必须重新搬（幂等只在「已干净」时短路，不抑制回滚后的重跑）。
    val again = BotDefaultSlotMigration.migrate(root)
    assertEquals(again.entries.count(_.status == "migrated"), 2)
  }

  test("a slot that already carries a user chain is kept as-is (target-kept), source still stripped") {
    val root = os.temp.dir(prefix = "nb-botdefault-keep-")
    seedRoot(root)
    val slotFile = root / "agents" / "bot-default" / "agent.json"
    os.write.over(
      slotFile,
      """{"name":"bot-default","model":{"preferred":"user/chosen","fallbacks":["user/backup"]}}""".getBytes(UTF_8),
      createFolders = true
    )
    val userBytes = os.read.bytes(slotFile)

    val report = BotDefaultSlotMigration.migrate(root)

    assertEquals(entryOf(report, "bot-default").status, "target-kept")
    assertEquals(entryOf(report, "Nebula").status, "migrated")
    assertEquals(os.read.bytes(slotFile).toList, userBytes.toList, "user chain never overwritten")
    val identity = objOf(root / "agents" / "Nebula" / "agent.json")
    ModelFieldNames.foreach(f => assert(!identity.contains(f), s"source '$f' still stripped"))
    val auditDir = os.Path(report.auditDir.getOrElse(fail("audit dir")))
    assertEquals(
      os.read.bytes(auditDir / "bot-default" / "agent.json").toList,
      userBytes.toList,
      "the pre-existing slot bytes are audited too"
    )
    val targetEntry = parseJson(auditDir / "manifest.json").hcursor
      .downField("entries")
      .as[List[Json]]
      .getOrElse(Nil)
      .find(_.hcursor.downField("role").as[String].toOption.contains("bot-default"))
      .getOrElse(fail("manifest target entry"))
    assertEquals(targetEntry.hcursor.downField("existedBefore").as[Boolean].toOption, Some(true))
    assertEquals(targetEntry.hcursor.downField("sha256").as[String].toOption, Some(sha256Hex(userBytes)))
  }

  test("missing or unreadable source files are skipped, never rewritten, and never create an audit dir") {
    // 全新数据根：没有任何 agents 树。
    val empty = os.temp.dir(prefix = "nb-botdefault-empty-")
    val emptyReport = BotDefaultSlotMigration.migrate(empty)
    assertEquals(emptyReport.auditDir, None)
    assertEquals(entryOf(emptyReport, "Nebula").status, "skipped-missing")
    assertEquals(entryOf(emptyReport, "Nebula").sizeBytes, 0L)
    assert(!os.exists(empty / "agents"), "no agents tree conjured")
    assert(!os.exists(empty / os.RelPath(RootRel)), "no audit tree when nothing migrated")

    // 已干净的数据根（模型链早在槽里）：源缺席 ⇒ skipped-missing，且不建审计目录。
    val slotOnly = os.temp.dir(prefix = "nb-botdefault-slotonly-")
    os.write.over(
      slotOnly / "agents" / "bot-default" / "agent.json",
      """{"model":{"preferred":"slot/model","fallbacks":[]}}""".getBytes(UTF_8),
      createFolders = true
    )
    val slotOnlyReport = BotDefaultSlotMigration.migrate(slotOnly)
    assertEquals(slotOnlyReport.auditDir, None)
    assertEquals(entryOf(slotOnlyReport, "Nebula").status, "skipped-missing")
    assertEquals(
      os.read(slotOnly / "agents" / "bot-default" / "agent.json"),
      """{"model":{"preferred":"slot/model","fallbacks":[]}}""",
      "an existing slot chain is never rewritten by a source-less run"
    )

    // 读不懂的源文件：保守不改写（字节原样），也不搬出半个链。
    val garbled = os.temp.dir(prefix = "nb-botdefault-garbled-")
    val badBytes = "{ not json at all".getBytes(UTF_8)
    os.write.over(garbled / "agents" / "Nebula" / "agent.json", badBytes, createFolders = true)
    val garbledReport = BotDefaultSlotMigration.migrate(garbled)
    assertEquals(entryOf(garbledReport, "Nebula").status, "skipped-unreadable")
    assertEquals(garbledReport.auditDir, None)
    assertEquals(
      os.read.bytes(garbled / "agents" / "Nebula" / "agent.json").toList,
      badBytes.toList,
      "garbled bytes intact"
    )
    assert(!os.exists(garbled / "agents" / "bot-default" / "agent.json"), "no slot created from unreadable source")
  }

  test("runAtBoot never throws on a bare data root and migrates a real-shaped one") {
    val bare = os.temp.dir(prefix = "nb-botdefault-boot-bare-")
    BotDefaultSlotMigration.runAtBoot(bare)
    assert(!os.exists(bare / os.RelPath(RootRel)))

    val root = os.temp.dir(prefix = "nb-botdefault-boot-")
    seedRoot(root)
    BotDefaultSlotMigration.runAtBoot(root)
    assertEquals(
      objOf(root / "agents" / "bot-default" / "agent.json")("model")
        .flatMap(_.hcursor.downField("preferred").as[String].toOption),
      Some("legacy/model")
    )
    assertEquals(objOf(root / "agents" / "Nebula" / "agent.json")("displayName").flatMap(_.asString), Some("Spider"))
  }

end BotDefaultSlotMigrationSpec
