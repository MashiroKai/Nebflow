package nebflow.core

import munit.FunSuite

import java.nio.charset.StandardCharsets
import java.time.Instant

class LauncherRefreshSpec extends FunSuite:

  test("reconcileInstallDir refreshes stale stand.cmd and stand.ps1 with backups and is idempotent") {
    val dir = os.temp.dir(prefix = "stand-launcher-refresh-")
    try
      val cmdPath = dir / "stand.cmd"
      val ps1Path = dir / "stand.ps1"
      val staleCmd = "@echo off\r\njava -jar stand.jar %*\r\n"
      val stalePs1 = "& java -jar stand.jar @args\r\n"
      os.write.over(cmdPath, staleCmd)
      os.write.over(ps1Path, stalePs1)

      val t1 = Instant.parse("2026-12-02T09:00:00Z")
      val r1 = LauncherRefresh.reconcileInstallDir(dir, t1)
      assert(r1.isRight, s"unexpected error: $r1")
      val s1 = r1.toOption.get

      s1.cmd match
        case LauncherRefresh.FileOutcome.Updated(bak) =>
          assert(os.exists(bak))
          assertEquals(os.read(bak), staleCmd)
        case other => fail(s"expected Updated for stand.cmd, got $other")

      s1.ps1 match
        case LauncherRefresh.FileOutcome.Updated(bak) =>
          assert(os.exists(bak))
          assertEquals(os.read(bak), stalePs1)
        case other => fail(s"expected Updated for stand.ps1, got $other")

      assertEquals(s1.sh, LauncherRefresh.FileOutcome.Created)
      val shPath = dir / "stand"
      assert(os.isFile(shPath))
      val shBytes = os.read.bytes(shPath)
      assert(!shBytes.startsWith(Array(0xef.toByte, 0xbb.toByte, 0xbf.toByte)), "stand shim must have no BOM")
      val shText = new String(shBytes, StandardCharsets.UTF_8)
      assert(shText.startsWith("#!/usr/bin/env sh\n"), "stand shim must start with POSIX shebang + LF")
      assert(!shText.contains("\r\n"), "stand shim must use LF-only line endings")

      val newCmd = os.read(cmdPath)
      assert(newCmd.contains("chcp 65001"))
      assert(newCmd.contains("-Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8"))
      assert(newCmd.contains("\r\n"))

      val newPs1Bytes = os.read.bytes(ps1Path)
      assert(
        newPs1Bytes.startsWith(Array(0xef.toByte, 0xbb.toByte, 0xbf.toByte)),
        "stand.ps1 must carry UTF-8 BOM for PowerShell 5.1"
      )
      val newPs1 = new String(newPs1Bytes, 3, newPs1Bytes.length - 3, StandardCharsets.UTF_8)
      assert(newPs1.contains("[Console]::OutputEncoding = [System.Text.Encoding]::UTF8"))
      assert(newPs1.contains("\"-Dstdout.encoding=UTF-8\" \"-Dstderr.encoding=UTF-8\""))

      // Second run must be a no-op (no duplicate backups)
      val t2 = Instant.parse("2026-12-02T09:01:00Z")
      val r2 = LauncherRefresh.reconcileInstallDir(dir, t2)
      assertEquals(
        r2,
        Right(
          LauncherRefresh.RefreshSummary(
            LauncherRefresh.FileOutcome.Unchanged,
            LauncherRefresh.FileOutcome.Unchanged,
            LauncherRefresh.FileOutcome.Unchanged
          )
        )
      )
    finally os.remove.all(dir)
  }

  test("reconcileInstallDir backs up and updates stale stand bash shim") {
    val dir = os.temp.dir(prefix = "stand-launcher-sh-stale-")
    try
      val shPath = dir / "stand"
      val staleSh = "#!/bin/sh\necho old\n"
      os.write.over(shPath, staleSh)

      val t1 = Instant.parse("2026-12-10T03:00:00Z")
      val r1 = LauncherRefresh.reconcileInstallDir(dir, t1)
      assert(r1.isRight, s"unexpected error: $r1")
      val s1 = r1.toOption.get
      assertEquals(s1.cmd, LauncherRefresh.FileOutcome.Absent)
      assertEquals(s1.ps1, LauncherRefresh.FileOutcome.Absent)
      s1.sh match
        case LauncherRefresh.FileOutcome.Updated(bak) =>
          assert(os.exists(bak))
          assertEquals(os.read(bak), staleSh)
        case other => fail(s"expected Updated for stand, got $other")
    finally os.remove.all(dir)
  }

  test("reconcileInstallDir leaves directories without launcher scripts untouched") {
    val dir = os.temp.dir(prefix = "stand-launcher-empty-")
    try
      val res = LauncherRefresh.reconcileInstallDir(dir)
      assertEquals(
        res,
        Right(
          LauncherRefresh.RefreshSummary(
            LauncherRefresh.FileOutcome.Absent,
            LauncherRefresh.FileOutcome.Absent,
            LauncherRefresh.FileOutcome.Absent
          )
        )
      )
      assertEquals(os.list(dir).toList, Nil)
    finally os.remove.all(dir)
  }
end LauncherRefreshSpec
