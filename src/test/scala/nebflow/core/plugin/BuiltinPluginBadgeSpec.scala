package nebflow.core.plugin

import cats.effect.unsafe.implicits.global
import munit.FunSuite
import nebflow.shared.PathUtil

import java.nio.file.Files

class BuiltinPluginBadgeSpec extends FunSuite:

  private var prevRoot: os.Path = os.Path("/tmp")
  private var home: os.Path = os.Path("/tmp")

  override def beforeAll(): Unit =
    prevRoot = PathUtil.dataRoot
    home = os.Path(Files.createTempDirectory("nb-builtin-badge-spec"))
    PathUtil.setDataRoot(home)

  override def afterAll(): Unit =
    PathUtil.setDataRoot(prevRoot)
    os.remove.all(home)

  private def writeMinimalPlugin(name: String, version: String = "1.0.0"): os.Path =
    val dir = home / "plugins" / name
    val skillDir = dir / "skills" / "core"
    os.makeDir.all(skillDir)
    os.write.over(
      dir / "plugin.json",
      s"""{"$$schema":"https://agent-plugins.org/schemas/1.0.0/plugin.schema.json","name":"$name","version":"$version","description":"test $name","author":{"name":"Test"}}"""
    )
    os.write.over(dir / "Plugin.md", s"# $name\n\nMinimal plugin guide.\n")
    os.write.over(skillDir / "SKILL.md", s"---\nname: core\ndescription: core skill\n---\n\nBody.\n")
    dir

  test("isBuiltin identifies seed/plugins packages and official/seed ledger entries without hardcoding"):
    // 1. Seed tree packages (even without plugin-sources ledger)
    assert(PluginRegistry.isBuiltin("visual-report"), "seed package visual-report is builtin")
    assert(PluginRegistry.isBuiltin("design-spec"), "optional seed package design-spec is builtin")

    // 2. Non-seed package with via=seed / kind=official ledger
    PluginSourceLedger.recordInstall(
      name = "stand-dev",
      kind = PluginSourceLedger.Kind.Official,
      url = None,
      pin = None,
      version = "1.5.3",
      digest = "a" * 64,
      via = PluginSourceLedger.Via.Seed
    )
    assert(PluginRegistry.isBuiltin("stand-dev"), "official/seed ledger package is builtin")

    // 3. Self-developed local package (via=local, kind=local) and unknown package
    PluginSourceLedger.recordInstall(
      name = "kai-research",
      kind = PluginSourceLedger.Kind.Local,
      url = None,
      pin = None,
      version = "1.0.0",
      digest = "b" * 64,
      via = PluginSourceLedger.Via.Local
    )
    assert(!PluginRegistry.isBuiltin("kai-research"), "local package is NOT builtin")
    assert(!PluginRegistry.isBuiltin("unknown-third-party"), "unknown package is NOT builtin")

  test("approvalManifest and availableEntries expose mechanistic builtin boolean"):
    writeMinimalPlugin("visual-report", "2.0.3")
    writeMinimalPlugin("kai-research", "1.3.5")
    PluginSourceLedger.recordInstall(
      name = "kai-research",
      kind = PluginSourceLedger.Kind.Local,
      url = None,
      pin = None,
      version = "1.3.5",
      digest = "c" * 64,
      via = PluginSourceLedger.Via.Local
    )

    PluginRegistry.invalidateCache()
    val defs = PluginRegistry.scan().unsafeRunSync()
    val vr = defs.find(_.name == "visual-report").getOrElse(fail("visual-report scanned"))
    val kr = defs.find(_.name == "kai-research").getOrElse(fail("kai-research scanned"))

    val vrManifest = PluginRegistry.approvalManifest(vr)
    val krManifest = PluginRegistry.approvalManifest(kr)
    assertEquals(vrManifest.hcursor.downField("builtin").as[Boolean], Right(true))
    assertEquals(krManifest.hcursor.downField("builtin").as[Boolean], Right(false))

    val avail = SessionPluginMounts.availableEntries(List(vr, kr), Set.empty, Set.empty, sessionKnown = false)
    val vrAvail = avail.find(_.hcursor.downField("name").as[String] == Right("visual-report")).get
    val krAvail = avail.find(_.hcursor.downField("name").as[String] == Right("kai-research")).get
    assertEquals(vrAvail.hcursor.downField("builtin").as[Boolean], Right(true))
    assertEquals(krAvail.hcursor.downField("builtin").as[Boolean], Right(false))

end BuiltinPluginBadgeSpec
