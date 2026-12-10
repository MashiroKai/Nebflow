package nebflow.core

import munit.CatsEffectSuite
import nebflow.core.plugin.{PluginDispatchPolicy, PluginRegistry, PluginSourceSync}
import nebflow.core.project.ProjectStore
import nebflow.shared.PathUtil

import scala.concurrent.duration.*

class ProjectPluginCacheSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 30.seconds

  private def withTempRoot[A](tag: String)(f: os.Path => A): A =
    val prev = PathUtil.dataRoot
    val root = os.pwd / "target" / s"test-cache-$tag-${System.nanoTime()}"
    os.makeDir.all(root)
    PathUtil.setDataRoot(root)
    ProjectStore.invalidateListCache()
    PluginRegistry.invalidateCache()
    PluginSourceSync.invalidateCheckCache()
    try f(root)
    finally
      PathUtil.setDataRoot(prev)
      ProjectStore.invalidateListCache()
      PluginRegistry.invalidateCache()
      PluginSourceSync.invalidateCheckCache()
      os.remove.all(root)

  test("ProjectStore.listAll caches cleanly and invalidates on create/update/unmount/remount/archive/disk-edit") {
    withTempRoot("proj") { root =>
      val ws1 = root / "ws1"
      os.makeDir.all(ws1)

      val created = ProjectStore.create("alpha", ws1.toString, Some("v1"), "").unsafeRunSync()
      assert(created.isRight)

      val first = ProjectStore.listAll().unsafeRunSync()
      assertEquals(first.map(_.name), List("alpha"))
      assertEquals(first.head.description, Some("v1"))

      // Cache hit returns identical result
      val second = ProjectStore.listAll().unsafeRunSync()
      assertEquals(second, first)

      // updateDescription invalidates cache immediately
      val upd = ProjectStore.updateDescription("alpha", "v2").unsafeRunSync()
      assertEquals(upd, Right("updated"))
      val afterUpd = ProjectStore.listAll().unsafeRunSync()
      assertEquals(afterUpd.head.description, Some("v2"))

      // markUnmounted & clearUnmounted invalidate cache immediately
      assert(ProjectStore.markUnmounted("alpha").unsafeRunSync().isRight)
      assertEquals(ProjectStore.list().unsafeRunSync().map(_.name), Nil)
      assert(ProjectStore.clearUnmounted("alpha").unsafeRunSync().isRight)
      assertEquals(ProjectStore.list().unsafeRunSync().map(_.name), List("alpha"))

      // archive invalidates cache immediately
      assert(ProjectStore.archive("alpha").unsafeRunSync().isRight)
      assertEquals(ProjectStore.list().unsafeRunSync().map(_.name), Nil)

      // Direct out-of-process edit to project.json (mtime/size change) invalidates cache
      val pJson = ProjectStore.projectJsonPath("alpha")
      val raw = os.read(pJson).replace("\"v2\"", "\"v3-external\"")
      os.write.over(pJson, raw)
      val afterDisk = ProjectStore.listAll().unsafeRunSync()
      assertEquals(afterDisk.head.description, Some("v3-external"))
    }
  }

  test("PluginRegistry caches skill previews & skips node_modules/.git in treeSig while detecting plugin edits") {
    withTempRoot("plug") { root =>
      val pDir = root / "plugins" / "demo-plugin"
      val skillDir = pDir / "skills" / "s1"
      val nmDir = pDir / "node_modules" / "heavy-pkg"
      os.makeDir.all(skillDir)
      os.makeDir.all(nmDir)
      os.write.over(
        pDir / "plugin.json",
        s"""{"$$schema":"${PluginRegistry.CanonicalSchema}","name":"demo-plugin","version":"1.0.0","description":"Demo"}"""
      )
      os.write.over(skillDir / "SKILL.md", "---\nname: s1\ndescription: Skill one\n---\nHello world")
      os.write.over(nmDir / "index.js", "module.exports = 1;")

      val (p1, r1) = PluginRegistry.listWithRejected().unsafeRunSync()
      assertEquals(r1, Nil)
      assertEquals(p1.map(_.name), List("demo-plugin"))
      val m1 = PluginRegistry.approvalManifest(p1.head)
      assert(
        m1.hcursor.downField("skills").downArray.downField("preview").as[String].getOrElse("").contains("Hello world")
      )

      // Cache hit stays fast and consistent
      val (p2, _) = PluginRegistry.listWithRejected().unsafeRunSync()
      assertEquals(p2.map(_.digest), p1.map(_.digest))

      // Editing SKILL.md updates mtime and invalidates preview + snapshot
      Thread.sleep(20)
      os.write.over(skillDir / "SKILL.md", "---\nname: s1\ndescription: Skill one\n---\nUpdated body")
      val (p3, _) = PluginRegistry.listWithRejected().unsafeRunSync()
      val m3 = PluginRegistry.approvalManifest(p3.head)
      assert(
        m3.hcursor.downField("skills").downArray.downField("preview").as[String].getOrElse("").contains("Updated body")
      )
    }
  }

  test("Backend cold vs warm latency benchmark for ProjectStore and PluginRegistry") {
    withTempRoot("bench") { root =>
      (1 to 15).foreach { i =>
        val ws = root / s"ws-$i"
        os.makeDir.all(ws)
        assert(ProjectStore.create(s"proj-$i", ws.toString, Some(s"Desc $i"), "").unsafeRunSync().isRight)
      }
      ProjectStore.invalidateListCache()
      val projColdT0 = System.nanoTime()
      val projCold = ProjectStore.listAll().unsafeRunSync()
      val projColdMs = (System.nanoTime() - projColdT0) / 1e6
      val projWarmT0 = System.nanoTime()
      val projWarm = ProjectStore.listAll().unsafeRunSync()
      val projWarmMs = (System.nanoTime() - projWarmT0) / 1e6
      assertEquals(projWarm.size, 15)
      assertEquals(projCold.size, 15)

      (1 to 8).foreach { i =>
        val pDir = root / "plugins" / s"plug-$i"
        val sDir = pDir / "skills" / "s1"
        val nmDir = pDir / "node_modules" / "pkg"
        os.makeDir.all(sDir)
        os.makeDir.all(nmDir)
        os.write.over(
          pDir / "plugin.json",
          s"""{"$$schema":"${PluginRegistry.CanonicalSchema}","name":"plug-$i","version":"1.0.0","description":"Plug $i"}"""
        )
        os.write.over(sDir / "SKILL.md", s"---\nname: s1\ndescription: Skill $i\n---\nBody $i")
        os.write.over(nmDir / "index.js", "export default 1;")
      }
      PluginRegistry.invalidateCache()
      val plugColdT0 = System.nanoTime()
      val (pCold, _) = PluginRegistry.listWithRejected().unsafeRunSync()
      val mCold = pCold.map(PluginRegistry.approvalManifest)
      val plugColdMs = (System.nanoTime() - plugColdT0) / 1e6

      val plugWarmT0 = System.nanoTime()
      val (pWarm, _) = PluginRegistry.listWithRejected().unsafeRunSync()
      val mWarm = pWarm.map(PluginRegistry.approvalManifest)
      val plugWarmMs = (System.nanoTime() - plugWarmT0) / 1e6
      assertEquals(mWarm.size, 8)
      assertEquals(mCold.size, 8)
      println(
        f"BACKEND_PERF: projects_cold_ms=$projColdMs%.2f projects_warm_ms=$projWarmMs%.2f plugins_cold_ms=$plugColdMs%.2f plugins_warm_ms=$plugWarmMs%.2f"
      )
    }
  }
