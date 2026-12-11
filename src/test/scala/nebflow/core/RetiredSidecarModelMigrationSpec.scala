package nebflow.core

import io.circe.Json
import munit.FunSuite

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

/**
 * 退役 sidecar 模型字段迁移（会话模型三类收敛批，2026-12-11 拍板）。
 *
 * 钉住四条用户可感知的契约：
 *   ① 只剥离四个退役槽 `agent.json` 里的模型字段（`model` / `modelChain` /
 *      `preferredModel` / `fallbackModels`），其余字段与同目录 `system.md` 一字不动；
 *   ② 动手前把原始字节逐字备份进 `<dataRoot>/migrations/retired-sidecar-models/...`，
 *      并写 `manifest.json`（含 sha256 / sizeBytes / rollbackNote）；
 *   ③ 幂等：二次运行 `auditDir = None`、全部 `already-clean`、审计备份不变；
 *   ④ `restoreFromAudit` 逐字节回滚原文件；文件缺席 ⇒ `skipped-missing` 且不炸面。
 */
class RetiredSidecarModelMigrationSpec extends FunSuite:

  private val RootRel = "migrations/retired-sidecar-models"
  private val SystemMd = "# project-dispatcher system prompt\n\nretired sidecar — do not touch me\n"

  private val ModelFieldNames = Set("model", "modelChain", "preferredModel", "fallbackModels")
  private val LegacyModelStrings = List("legacy/model", "legacy/modelChain", "legacy/preferredModel", "legacy/fallback")

  /** Legacy `agent.json` carrying every model field plus fields that must survive. */
  private def legacyAgentJson(role: String): String =
    s"""{
       |  "name": "$role",
       |  "description": "$role sidecar (retired model slot)",
       |  "skills": ["plan", "review"],
       |  "enabled": true,
       |  "model": { "preferred": "legacy/model", "fallbacks": ["legacy/fallback"] },
       |  "modelChain": { "preferred": "legacy/modelChain" },
       |  "preferredModel": "legacy/preferredModel",
       |  "fallbackModels": ["legacy/fallback"]
       |}""".stripMargin

  private def seedSidecars(root: os.Path): Map[String, Array[Byte]] =
    RetiredSidecarModelMigration.RetiredRoles.map { role =>
      val body = legacyAgentJson(role).getBytes(UTF_8)
      os.write.over(root / "agents" / role / "agent.json", body, createFolders = true)
      role -> body
    }.toMap

  private def parseJson(p: os.Path): Json =
    io.circe.parser.parse(os.read(p)).toOption.getOrElse(fail(s"unreadable json at $p"))

  private def sha256Hex(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString

  private def auditDirsUnder(root: os.Path): List[os.Path] =
    val base = root / os.RelPath(RootRel)
    if !os.exists(base) then Nil else os.list(base).filter(os.isDir).toList

  test("migrate strips model fields from all four retired sidecars, keeps the rest, and audits the original bytes") {
    val root = os.temp.dir(prefix = "nb-retired-sidecar-")
    val originals = seedSidecars(root)
    val systemMd = root / "agents" / "project-dispatcher" / "system.md"
    os.write.over(systemMd, SystemMd.getBytes(UTF_8), createFolders = true)
    val systemMdBytes = os.read.bytes(systemMd)

    val report = RetiredSidecarModelMigration.migrate(root)

    // Every retired slot is reported, all of them migrated (they all carried model fields).
    assertEquals(report.entries.map(_.role).sorted, RetiredSidecarModelMigration.RetiredRoles.sorted)
    assertEquals(report.entries.map(_.status).toSet, Set("migrated"))
    report.entries.foreach { e =>
      assertEquals(e.strippedFields.sorted, ModelFieldNames.toList.sorted, s"${e.role} stripped fields")
      assertEquals(e.originalPath, s"agents/${e.role}/agent.json")
      assert(e.backupPath.nonEmpty, s"${e.role} backup path recorded")
      assertEquals(e.sizeBytes, originals(e.role).length.toLong)
      assertEquals(e.sha256, Some(sha256Hex(originals(e.role))))
    }

    val auditDir = os.Path(report.auditDir.getOrElse(fail("audit directory must be created when files migrate")))
    assert(os.exists(auditDir) && os.isDir(auditDir), s"audit dir exists: $auditDir")
    assertEquals(auditDirsUnder(root), List(auditDir))

    // (a) model fields gone, everything else byte-for-byte semantics preserved.
    RetiredSidecarModelMigration.RetiredRoles.foreach { role =>
      val file = root / "agents" / role / "agent.json"
      val json = parseJson(file)
      val obj = json.asObject.getOrElse(fail(s"$role agent.json must stay a JSON object"))
      ModelFieldNames.foreach(f => assert(!obj.contains(f), s"$role: '$f' must be stripped"))
      assertEquals(obj("name").flatMap(_.asString), Some(role))
      assertEquals(obj("description").flatMap(_.asString), Some(s"$role sidecar (retired model slot)"))
      assertEquals(obj("skills").flatMap(_.asArray).map(_.flatMap(_.asString)), Some(Vector("plan", "review")))
      assertEquals(obj("enabled").flatMap(_.asBoolean), Some(true))
      val raw = os.read(file)
      assert(!raw.contains("\"modelChain\""), s"$role: raw text still carries modelChain")
      assert(!raw.contains("\"preferredModel\""), s"$role: raw text still carries preferredModel")
      assert(!raw.contains("\"fallbackModels\""), s"$role: raw text still carries fallbackModels")
      LegacyModelStrings.foreach(s => assert(!raw.contains(s), s"$role: model value '$s' must be gone"))
    }

    // (b) Only agent.json is touched — the sibling system.md is untouched.
    assertEquals(os.read.bytes(systemMd).toList, systemMdBytes.toList)

    // (c) Verbatim backups + manifest in the audit directory.
    RetiredSidecarModelMigration.RetiredRoles.foreach { role =>
      val backup = auditDir / role / "agent.json"
      assert(os.exists(backup), s"$role backup exists at $backup")
      assertEquals(
        os.read.bytes(backup).toList,
        originals(role).toList,
        s"$role backup must be the exact pre-migration bytes"
      )
    }
    val manifestPath = auditDir / "manifest.json"
    assert(os.exists(manifestPath), "manifest.json exists")
    val manifest = parseJson(manifestPath)
    val cursor = manifest.hcursor
    assertEquals(cursor.downField("dataRoot").as[String].toOption, Some(root.toString))
    assert(cursor.downField("migratedAt").as[String].toOption.exists(_.nonEmpty), "migratedAt recorded")
    assert(cursor.downField("epochMs").as[Long].toOption.exists(_ > 0L), "epochMs recorded")
    assert(
      cursor.downField("rollbackNote").as[String].toOption.exists(n => n.contains("restoreFromAudit")),
      "rollback note names the recovery entry point"
    )
    val manifestEntries = cursor.downField("entries").as[List[Json]].getOrElse(fail("manifest entries"))
    assertEquals(manifestEntries.size, 4)
    RetiredSidecarModelMigration.RetiredRoles.foreach { role =>
      val e = manifestEntries
        .find(_.hcursor.downField("role").as[String].toOption.contains(role))
        .getOrElse(fail(s"manifest entry for $role"))
      assertEquals(e.hcursor.downField("status").as[String].toOption, Some("migrated"))
      assertEquals(e.hcursor.downField("sha256").as[String].toOption, Some(sha256Hex(originals(role))))
      assertEquals(e.hcursor.downField("sizeBytes").as[Long].toOption, Some(originals(role).length.toLong))
    }
  }

  test("re-running migrate is idempotent: auditDir = None, every entry already-clean, audit backup untouched") {
    val root = os.temp.dir(prefix = "nb-retired-sidecar-idem-")
    val originals = seedSidecars(root)
    val first = RetiredSidecarModelMigration.migrate(root)
    val auditDir = os.Path(first.auditDir.getOrElse(fail("first run must create an audit dir")))
    val backupsBefore = RetiredSidecarModelMigration.RetiredRoles.map { role =>
      role -> os.read.bytes(auditDir / role / "agent.json").toList
    }.toMap
    val manifestBefore = os.read(auditDir / "manifest.json")

    val second = RetiredSidecarModelMigration.migrate(root)

    assertEquals(second.auditDir, None, "no second audit directory")
    assertEquals(second.entries.map(_.role).sorted, RetiredSidecarModelMigration.RetiredRoles.sorted)
    assertEquals(second.entries.map(_.status).toSet, Set("already-clean"))
    second.entries.foreach { e =>
      assertEquals(e.backupPath, None)
      assertEquals(e.strippedFields, Nil)
    }
    // Nothing new was written: still exactly one audit dir, backups and manifest untouched.
    assertEquals(auditDirsUnder(root), List(auditDir))
    RetiredSidecarModelMigration.RetiredRoles.foreach { role =>
      assertEquals(os.read.bytes(auditDir / role / "agent.json").toList, backupsBefore(role), s"$role audit backup")
    }
    assertEquals(os.read(auditDir / "manifest.json"), manifestBefore, "manifest untouched by the second run")
    // The stripped files stay stripped.
    RetiredSidecarModelMigration.RetiredRoles.foreach { role =>
      val obj = parseJson(root / "agents" / role / "agent.json").asObject.getOrElse(fail("object"))
      ModelFieldNames.foreach(f => assert(!obj.contains(f), s"$role: '$f' still absent"))
    }
    // Sanity: the originals really did carry model fields (i.e. the idempotency run is not vacuous).
    RetiredSidecarModelMigration.RetiredRoles.foreach { role =>
      val original = new String(originals(role), UTF_8)
      assert(original.contains("\"model\""), s"$role fixture carried model fields")
    }
  }

  test("restoreFromAudit restores the exact original bytes of all four files") {
    val root = os.temp.dir(prefix = "nb-retired-sidecar-restore-")
    val originals = seedSidecars(root)
    val systemMd = root / "agents" / "project-dispatcher" / "system.md"
    os.write.over(systemMd, SystemMd.getBytes(UTF_8), createFolders = true)
    val systemMdBytes = os.read.bytes(systemMd)
    val report = RetiredSidecarModelMigration.migrate(root)
    val auditDir = os.Path(report.auditDir.getOrElse(fail("audit dir")))

    // Post-migration the model fields are gone…
    RetiredSidecarModelMigration.RetiredRoles.foreach { role =>
      val obj = parseJson(root / "agents" / role / "agent.json").asObject.getOrElse(fail("object"))
      ModelFieldNames.foreach(f => assert(!obj.contains(f)))
    }

    val restored = RetiredSidecarModelMigration.restoreFromAudit(auditDir)

    assertEquals(restored, RetiredSidecarModelMigration.RetiredRoles.size, "all four sidecars restored")
    RetiredSidecarModelMigration.RetiredRoles.foreach { role =>
      assertEquals(
        os.read.bytes(root / "agents" / role / "agent.json").toList,
        originals(role).toList,
        s"$role must be restored byte-for-byte"
      )
    }
    assertEquals(os.read.bytes(systemMd).toList, systemMdBytes.toList, "system.md still untouched")
  }

  test("missing agent.json files are skipped, never migrated, and never create an audit dir") {
    val root = os.temp.dir(prefix = "nb-retired-sidecar-missing-")
    val only = "node"
    val body = legacyAgentJson(only).getBytes(UTF_8)
    os.write.over(root / "agents" / only / "agent.json", body, createFolders = true)

    val report = RetiredSidecarModelMigration.migrate(root)

    val byRole = report.entries.map(e => e.role -> e).toMap
    assertEquals(byRole(only).status, "migrated")
    (RetiredSidecarModelMigration.RetiredRoles.filterNot(_ == only)).foreach { role =>
      assertEquals(byRole(role).status, "skipped-missing", s"$role has no agent.json")
      assertEquals(byRole(role).backupPath, None)
      assertEquals(byRole(role).strippedFields, Nil)
      assertEquals(byRole(role).sizeBytes, 0L)
    }
    val auditDir = os.Path(report.auditDir.getOrElse(fail("the one present slot still needs an audit dir")))
    val manifestEntries =
      parseJson(auditDir / "manifest.json").hcursor.downField("entries").as[List[Json]].getOrElse(Nil)
    assertEquals(
      manifestEntries.flatMap(_.hcursor.downField("status").as[String].toOption).sorted,
      List("migrated", "skipped-missing", "skipped-missing", "skipped-missing")
    )
    // The absent slots were not conjured into existence.
    (RetiredSidecarModelMigration.RetiredRoles.filterNot(_ == only)).foreach { role =>
      assert(!os.exists(root / "agents" / role / "agent.json"), s"$role agent.json must stay absent")
    }

    // A data root with no retired sidecar at all: all-skipped, no audit dir, no writes.
    val empty = os.temp.dir(prefix = "nb-retired-sidecar-empty-")
    val emptyReport = RetiredSidecarModelMigration.migrate(empty)
    assertEquals(emptyReport.auditDir, None)
    assertEquals(emptyReport.entries.map(_.role).sorted, RetiredSidecarModelMigration.RetiredRoles.sorted)
    assertEquals(emptyReport.entries.map(_.status).toSet, Set("skipped-missing"))
    assert(!os.exists(empty / os.RelPath(RootRel)), "no audit tree when nothing was migrated")
  }

end RetiredSidecarModelMigrationSpec
