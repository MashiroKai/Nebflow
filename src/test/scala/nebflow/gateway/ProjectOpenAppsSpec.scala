package nebflow.gateway

class ProjectOpenAppsSpec extends munit.FunSuite:

  test("only a real registered absolute workspace is accepted") {
    val root = java.nio.file.Files.createTempDirectory("open-project-test")
    val other = java.nio.file.Files.createTempDirectory("open-project-other")
    try
      assertEquals(ProjectOpenApps.registeredPath(root.toString, root.toString), Right(root.toRealPath()))
      assert(ProjectOpenApps.registeredPath(other.toString, root.toString).isLeft)
      assert(ProjectOpenApps.registeredPath("relative", root.toString).isLeft)
      assert(ProjectOpenApps.registeredPath(root.resolve("missing").toString, root.toString).isLeft)
    finally
      java.nio.file.Files.delete(root)
      java.nio.file.Files.delete(other)
  }

  test("discovery never returns a fabricated application") {
    assert(!ProjectOpenApps.detect().exists(_.id == "nonexistent-app"))
  }

  test("validateCustomCommand accepts existing executable or windows script and rejects invalid paths") {
    assert(ProjectOpenApps.validateCustomCommand("").isLeft)
    assert(ProjectOpenApps.validateCustomCommand("relative/editor.exe").isLeft)
    assert(ProjectOpenApps.validateCustomCommand("C:\\nonexistent\\editor-99999.exe").isLeft)

    val dir = java.nio.file.Files.createTempDirectory("custom-editor-test")
    val os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT)
    val ext = if os.contains("windows") then ".cmd" else ".sh"
    val script = dir.resolve(s"my-editor$ext")
    try
      java.nio.file.Files.writeString(script, "echo ok\n")
      if !os.contains("windows") then
        script.toFile.setExecutable(true)
      val res = ProjectOpenApps.validateCustomCommand(script.toString)
      assert(res.isRight, s"Expected Right for $script, got $res")
      assertEquals(res.map(_.id), Right("custom"))
      assertEquals(res.map(_.label), Right(s"my-editor$ext"))

      val nonExec = dir.resolve("readme.txt")
      java.nio.file.Files.writeString(nonExec, "not an exe")
      if os.contains("windows") then
        assert(ProjectOpenApps.validateCustomCommand(nonExec.toString).isLeft)
      assert(ProjectOpenApps.validateCustomCommand(dir.toString).isLeft)
    finally
      java.nio.file.Files.deleteIfExists(script)
      java.nio.file.Files.deleteIfExists(dir.resolve("readme.txt"))
      java.nio.file.Files.deleteIfExists(dir)
  }
end ProjectOpenAppsSpec
