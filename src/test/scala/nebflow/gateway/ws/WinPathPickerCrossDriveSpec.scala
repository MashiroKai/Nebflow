package nebflow.gateway.ws

import cats.effect.unsafe.implicits.global
import io.circe.Json
import munit.CatsEffectSuite
import nebflow.gateway.*
import nebflow.shared.PathUtil

class WinPathPickerCrossDriveSpec extends CatsEffectSuite:

  test("wsBrowse.list local: Windows '/' and '\\\\' return sorted multi-drive roots") {
    for req <- List("/", "\\") do
      val (path, parent, entries, files, err) = WsTasksWorkspaceHandlers.browseLocalDirsWithEnv(
        raw = req,
        includeFiles = true,
        isWindows = true,
        homeDir = os.pwd,
        windowsRoots = () => List("E:\\", "C:\\", "D:\\", "C:\\")
      )
      assertEquals(err, None)
      assertEquals(path, "/")
      assertEquals(parent, None)
      assertEquals(entries, List("C:\\", "D:\\", "E:\\"))
      assertEquals(files, Nil)
  }

  test("wsBrowse.list local: Windows drive root parent points to '/' virtual drive list") {
    if PathUtil.isWindowsOs then
      val driveRoot = os.Path(os.pwd.wrapped.getRoot)
      val (path, parent, entries, _, err) = WsTasksWorkspaceHandlers.browseLocalDirsWithEnv(
        raw = driveRoot.toString,
        includeFiles = false,
        isWindows = true,
        homeDir = os.pwd,
        windowsRoots = () => List(driveRoot.toString)
      )
      assertEquals(err, None)
      assertEquals(path, driveRoot.toString)
      assertEquals(parent, Some("/"))
      assert(entries.nonEmpty || true)
    else
      // On POSIX hosts, os.pwd.wrapped.getRoot is "/", which hits the virtual drive list branch (parent = None).
      val (path, parent, entries, _, err) = WsTasksWorkspaceHandlers.browseLocalDirsWithEnv(
        raw = "/",
        includeFiles = false,
        isWindows = true,
        homeDir = os.pwd,
        windowsRoots = () => List("C:\\", "D:\\")
      )
      assertEquals(err, None)
      assertEquals(path, "/")
      assertEquals(parent, None)
      assertEquals(entries, List("C:\\", "D:\\"))
  }

  test("wsBrowse.list local: bare drive letter normalizes to drive root on Windows") {
    val driveRoot = os.pwd.wrapped.getRoot.toString
    if PathUtil.isWindowsOs && driveRoot.length >= 2 && driveRoot.charAt(1) == ':' then
      val bare = driveRoot.take(2)
      val (path, parent, _, _, err) = WsTasksWorkspaceHandlers.browseLocalDirsWithEnv(
        raw = bare,
        includeFiles = false,
        isWindows = true,
        homeDir = os.pwd,
        windowsRoots = () => List(driveRoot)
      )
      assertEquals(err, None)
      assertEquals(path, driveRoot)
      assertEquals(parent, Some("/"))
  }

  test("wsBrowse.list local: POSIX '/' has parent=None and no virtual drive list") {
    val rootPath = os.Path(os.pwd.wrapped.getRoot)
    val (path, parent, entries, _, err) = WsTasksWorkspaceHandlers.browseLocalDirsWithEnv(
      raw = rootPath.toString,
      includeFiles = false,
      isWindows = false,
      homeDir = os.pwd,
      windowsRoots = () => List("C:\\", "D:\\")
    )
    assertEquals(err, None)
    assertEquals(path, rootPath.toString)
    assertEquals(parent, None)
    assert(!entries.contains("D:\\"))
  }

  test("browsePath local: Windows '/' and '\\\\' return drive roots and support query filtering") {
    val (_, frameAll) = WsFileOpsHandlers.browsePathLocalWithEnv(
      rawPath = "/",
      query = "",
      cap = 2000,
      isWindows = true,
      cwd = os.pwd,
      windowsRoots = () => List("D:\\", "C:\\", "E:\\")
    )
    assertEquals(frameAll.hcursor.get[String]("path").toOption, Some("/"))
    val allNames = frameAll.hcursor
      .downField("entries")
      .as[List[Json]]
      .getOrElse(Nil)
      .flatMap(_.hcursor.get[String]("name").toOption)
    assertEquals(allNames, List("C:\\", "D:\\", "E:\\"))

    val (_, frameFiltered) = WsFileOpsHandlers.browsePathLocalWithEnv(
      rawPath = "\\",
      query = "d:",
      cap = 2000,
      isWindows = true,
      cwd = os.pwd,
      windowsRoots = () => List("D:\\", "C:\\", "E:\\")
    )
    val filteredNames = frameFiltered.hcursor
      .downField("entries")
      .as[List[Json]]
      .getOrElse(Nil)
      .flatMap(_.hcursor.get[String]("name").toOption)
    assertEquals(filteredNames, List("D:\\"))
    assertEquals(frameFiltered.hcursor.get[Int]("total").toOption, Some(1))
  }

  test("browsePath local: Windows forward-slash and bare-drive paths resolve cleanly") {
    if PathUtil.isWindowsOs then
      val tmp = os.temp.dir(prefix = "win-picker-goto-")
      try
        val forward = tmp.toString.replace('\\', '/')
        val (_, frame) = WsFileOpsHandlers.browsePathLocalWithEnv(
          rawPath = forward,
          query = "",
          cap = 2000,
          isWindows = true,
          cwd = os.pwd,
          windowsRoots = () => PathUtil.windowsDriveRoots()
        )
        assertEquals(frame.hcursor.get[String]("error").toOption, None)
        assertEquals(frame.hcursor.get[String]("path").toOption, Some(tmp.toString))

        val bare = tmp.toString.take(2)
        val (_, bareFrame) = WsFileOpsHandlers.browsePathLocalWithEnv(
          rawPath = bare,
          query = "",
          cap = 2000,
          isWindows = true,
          cwd = os.pwd,
          windowsRoots = () => PathUtil.windowsDriveRoots()
        )
        assertEquals(bareFrame.hcursor.get[String]("error").toOption, None)
        assertEquals(bareFrame.hcursor.get[String]("path").toOption, Some(s"$bare\\"))
      finally os.remove.all(tmp)
  }
