package nebflow.core.plugin

import munit.FunSuite
import nebflow.core.tools.ToolRegistry

import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

class PopulatedGrantReadonlySpec extends FunSuite:

  test("CLI list and snapshot reads preserve populated session grants"):
    val grant =
      SessionPluginGrants.Grant("populated-session", "example", "sha256:fixture", Set("tool:a", "permission:b"), "1.0")
    val expected = SessionPluginGrants.Snapshot(7L, Set(grant))
    val ctor = classOf[SessionPluginGrants].getDeclaredConstructors.find(_.getParameterCount == 1).get
    ctor.setAccessible(true)
    val state = ctor.newInstance(Map("populated-session" -> expected)).asInstanceOf[SessionPluginGrants]
    val root = java.nio.file.Files.createTempDirectory("grant-readonly-")
    try
      val before = state.snapshot("populated-session")
      assertEquals(before, expected)
      val process = new ProcessBuilder("python3", "tools/stand-plugins", "--data-root", root.toString, "list", "--json")
        .redirectErrorStream(true)
        .start()
      val source = scala.io.Source.fromInputStream(process.getInputStream)
      val output =
        try source.mkString
        finally source.close()
      assertEquals(process.waitFor(), 0, output)
      val after = state.snapshot("populated-session")
      assertEquals(after.version, expected.version)
      assertEquals(after.grants, expected.grants)
      assertEquals(after.grants.head.sessionId, grant.sessionId)
      assertEquals(after.grants.head.pluginId, grant.pluginId)
      assertEquals(after.grants.head.digest, grant.digest)
      assertEquals(after.grants.head.pluginVersion, grant.pluginVersion)
      assertEquals(after.grants.head.capabilities, grant.capabilities)
      assertEquals(state.snapshot("populated-session"), expected)
    finally os.remove.all(os.Path(root))

class SessionPluginGrantsSpec extends FunSuite:

  private def grant(session: String = "s1", digest: String = "sha256:one") =
    SessionPluginGrants.Grant(session, "plugin", digest, Set("tool:a", "permission:b"), "1.0")

  // Test-only fixture loader: bypasses the private constructor, never a production write API.
  private def loaded(initial: Map[String, SessionPluginGrants.Snapshot]): SessionPluginGrants =
    val ctor = classOf[SessionPluginGrants].getDeclaredConstructors.find(_.getParameterCount == 1).get
    ctor.setAccessible(true)
    ctor.newInstance(initial).asInstanceOf[SessionPluginGrants]

  test("loaded records preserve session isolation, version and contents"):
    val g = grant()
    val state = loaded(Map("s1" -> SessionPluginGrants.Snapshot(7L, Set(g))))
    assertEquals(state.snapshot("s1"), SessionPluginGrants.Snapshot(7L, Set(g)))
    assertEquals(state.snapshot("s2").grants, Set.empty[SessionPluginGrants.Grant])
    assertEquals(state.snapshot("s1").grants.head.capabilities, Set("tool:a", "permission:b"))
    assertEquals(state.snapshot("s1").grants.head.pluginVersion, "1.0")

  test("closing a loaded session removes grants"):
    val state = loaded(Map("s1" -> SessionPluginGrants.Snapshot(1L, Set(grant()))))
    state.close("s1")
    assertEquals(state.snapshot("s1").grants, Set.empty[SessionPluginGrants.Grant])

  test("settlement is closed even for a forged decision and never writes"):
    val state = new SessionPluginGrants
    val ctor = classOf[PluginGrantSettlement.Decision].getDeclaredConstructors.head
    ctor.setAccessible(true)
    val forged = ctor.newInstance().asInstanceOf[PluginGrantSettlement.Decision]
    val entry = classOf[SessionPluginGrants].getDeclaredMethods.find(_.getName == "settlePluginGrant").get
    entry.setAccessible(true)
    val result = entry.invoke(state, "untrusted", forged).asInstanceOf[Either[String, SessionPluginGrants.Snapshot]]
    assert(result.isLeft)
    assertEquals(state.snapshot("s1"), SessionPluginGrants.Snapshot(0L, Set.empty))

  test("grant store mutation callsites stay within allowlist"):
    val root = Paths.get("src/main/scala")
    val stream = Files.walk(root)
    try
      val forbidden = stream
        .iterator()
        .asScala
        .filter(p => Files.isRegularFile(p) && p.toString.endsWith(".scala"))
        .flatMap { p =>
          val text = Files.readString(p)
          val isStore = p.endsWith(Paths.get("nebflow/core/plugin/SessionPluginGrants.scala"))
          val grantCall = "\\bsettlePluginGrant\\b".r.findFirstIn(text).nonEmpty
          val reflection = (text.contains("getDeclaredConstructor") || text.contains("setAccessible(")) &&
            text.contains("SessionPluginGrants")
          Option.when((!isStore && grantCall) || reflection)(p.toString)
        }
        .toList
      assertEquals(forbidden, Nil)
    finally stream.close()

  test("no model tool writes approvals"):
    assert(!ToolRegistry.registeredToolNames.contains("approve_plugin_mount"))
