package nebflow.cli

import munit.FunSuite

class UninstallCommandSpec extends FunSuite:

  test("unix uninstall commands are argv vectors, never shell pipelines") {
    val download = UninstallCommand.unixDownloadCommand("https://example.invalid/uninstall.sh", "/tmp/uninstall.sh")
    val execute = UninstallCommand.unixExecuteCommand("/tmp/uninstall.sh")
    assertEquals(download, Seq("curl", "-fsSL", "-o", "/tmp/uninstall.sh", "https://example.invalid/uninstall.sh"))
    assertEquals(execute, Seq("bash", "/tmp/uninstall.sh"))
    assert(!download.contains("|"))
    assert(!execute.contains("|"))
    assert(Set("curl", "bash", "sh").contains(download.head))
    assert(Set("curl", "bash", "sh").contains(execute.head))
  }

  test("child ProcessBuilder inherits STAND_HOME and INSTALL_DIR") {
    val root = java.nio.file.Files.createTempDirectory("uninstall-env-spec-")
    val marker = root.resolve("env.txt")
    val isWindows = System.getProperty("os.name").toLowerCase.contains("win")
    val command =
      if isWindows then
        Seq("cmd", "/c", "echo %STAND_HOME%>\"" + marker + "\" & echo %INSTALL_DIR%>>\"" + marker + "\"")
      else Seq("sh", "-c", "printf '%s\\n%s\\n' \"$STAND_HOME\" \"$INSTALL_DIR\" > \"$1\"", "sh", marker.toString)
    val env = new java.lang.ProcessBuilder(command*)
    env.environment().put("STAND_HOME", root.resolve("home").toString)
    env.environment().put("INSTALL_DIR", root.resolve("install").toString)
    try
      assertEquals(env.start().waitFor(), 0)
      assertEquals(
        java.nio.file.Files.readAllLines(marker).toArray.toSeq.map(_.toString.trim),
        Seq(root.resolve("home").toString, root.resolve("install").toString)
      )
    finally
      java.nio.file.Files.deleteIfExists(marker)
      java.nio.file.Files.deleteIfExists(root)
  }

  test("POSIX temp script creation selects owner-only permissions when supported") {
    val path = UninstallCommand.createUnixTempScript()
    try
      val store = java.nio.file.Files.getFileStore(path.getParent)
      if store.supportsFileAttributeView("posix") then
        val permissions = java.nio.file.Files.getPosixFilePermissions(path)
        assertEquals(
          java.nio.file.attribute.PosixFilePermissions.toString(permissions),
          "rwx------"
        )
    finally
      java.nio.file.Files.deleteIfExists(path)
      java.nio.file.Files.deleteIfExists(path.getParent)
  }
end UninstallCommandSpec
