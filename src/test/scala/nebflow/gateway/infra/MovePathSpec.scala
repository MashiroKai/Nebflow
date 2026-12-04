package nebflow.gateway.infra

import munit.FunSuite
import nebflow.gateway.*

import java.nio.file.Files as JFiles

class MovePathSpec extends FunSuite:

  private def withTempRoot(f: os.Path => Unit): Unit =
    val tmp = os.Path(JFiles.createTempDirectory("nb-move-path").toString)
    try f(tmp)
    finally os.remove.all(tmp)

  // ---------- success paths ----------

  test("movePathSafely moves a file across directories and reports relative new path") {
    withTempRoot { root =>
      os.makeDir.all(root / "sub")
      os.write(root / "a.txt", "hello")
      assertEquals(FsOps.movePathSafely("a.txt", "sub", root), Right("sub/a.txt"))
      assert(!os.exists(root / "a.txt"))
      assertEquals(os.read(root / "sub" / "a.txt"), "hello")
    }
  }

  test("movePathSafely moves a file into a nested target directory") {
    withTempRoot { root =>
      os.makeDir.all(root / "d1" / "d2")
      os.write(root / "notes.md", "x")
      assertEquals(FsOps.movePathSafely("notes.md", "d1/d2", root), Right("d1/d2/notes.md"))
      assert(os.exists(root / "d1" / "d2" / "notes.md"))
    }
  }

  test("movePathSafely moves a whole directory preserving its contents") {
    withTempRoot { root =>
      os.makeDir.all(root / "src" / "utils")
      os.write(root / "src" / "utils" / "helper.scala", "code")
      os.write(root / "src" / "README.md", "r")
      os.makeDir.all(root / "archive")
      assertEquals(FsOps.movePathSafely("src", "archive", root), Right("archive/src"))
      assert(!os.exists(root / "src"))
      assert(os.exists(root / "archive" / "src" / "utils" / "helper.scala"))
      assertEquals(os.read(root / "archive" / "src" / "README.md"), "r")
    }
  }

  // ---------- guard 1: both paths must stay inside the project root ----------

  test("movePathSafely rejects ../ traversal of the source path") {
    withTempRoot { root =>
      val outside = root / os.up / "nb-move-outside-marker.txt"
      os.write.over(outside, "keep me")
      try
        assertEquals(
          FsOps.movePathSafely("../nb-move-outside-marker.txt", ".", root),
          Left("path outside project root")
        )
        // traversal rejection must keep the outside file intact
        assert(os.exists(outside))
      finally os.remove(outside)
    }
  }

  test("movePathSafely rejects ../ traversal of the target directory") {
    withTempRoot { root =>
      os.write(root / "a.txt", "x")
      assertEquals(
        FsOps.movePathSafely("a.txt", "../nb-move-outside-dir", root),
        Left("target directory outside project root")
      )
      assert(os.exists(root / "a.txt"))
    }
  }

  test("movePathSafely rejects symlinks resolving outside the project root") {
    withTempRoot { root =>
      nebflow.SymlinkProbe.assumeSymlinks()
      val outsideDir = os.Path(JFiles.createTempDirectory("nb-move-outside").toString)
      try
        os.makeDir.all(root / "dest")
        val link = root / "link"
        os.symlink(link, outsideDir)
        assertEquals(FsOps.movePathSafely("link", "dest", root), Left("path outside project root"))
        assert(os.exists(outsideDir))
      finally os.remove.all(outsideDir)
    }
  }

  // ---------- guard 5: cannot move the project root itself ----------

  test("movePathSafely refuses to move the project root itself") {
    withTempRoot { root =>
      assertEquals(FsOps.movePathSafely(".", "sub", root), Left("cannot move project root"))
      assertEquals(FsOps.movePathSafely("", "sub", root), Left("cannot move project root"))
      assert(os.exists(root))
    }
  }

  // ---------- guard 2: target must exist and be a directory ----------

  test("movePathSafely rejects a missing target directory") {
    withTempRoot { root =>
      os.write(root / "a.txt", "x")
      assertEquals(FsOps.movePathSafely("a.txt", "no-such-dir", root), Left("target directory not found"))
      assert(os.exists(root / "a.txt"))
    }
  }

  test("movePathSafely rejects a target that is a file, not a directory") {
    withTempRoot { root =>
      os.write(root / "a.txt", "x")
      os.write(root / "plain-file", "not a dir")
      assertEquals(FsOps.movePathSafely("a.txt", "plain-file", root), Left("target directory not found"))
      assert(os.exists(root / "a.txt"))
    }
  }

  // ---------- guard 3: no cycles (target inside source) ----------

  test("movePathSafely rejects moving a directory into itself") {
    withTempRoot { root =>
      os.makeDir.all(root / "sub")
      assertEquals(FsOps.movePathSafely("sub", "sub", root), Left("cannot move path into itself"))
      assert(os.exists(root / "sub"))
    }
  }

  test("movePathSafely rejects moving a directory into its own subtree") {
    withTempRoot { root =>
      os.makeDir.all(root / "sub" / "inner")
      assertEquals(
        FsOps.movePathSafely("sub", "sub/inner", root),
        Left("cannot move path into itself")
      )
      assert(os.exists(root / "sub" / "inner"))
    }
  }

  // ---------- guard 4: destination must not already exist ----------

  test("movePathSafely never overwrites an existing destination") {
    withTempRoot { root =>
      os.makeDir.all(root / "dest")
      os.write(root / "a.txt", "moving")
      os.write(root / "dest" / "a.txt", "existing")
      assertEquals(FsOps.movePathSafely("a.txt", "dest", root), Left("destination already exists"))
      // original untouched, destination untouched
      assertEquals(os.read(root / "a.txt"), "moving")
      assertEquals(os.read(root / "dest" / "a.txt"), "existing")
    }
  }

  test("movePathSafely rejects moving a path onto itself (same parent)") {
    withTempRoot { root =>
      os.write(root / "a.txt", "x")
      assertEquals(FsOps.movePathSafely("a.txt", ".", root), Left("destination already exists"))
      assert(os.exists(root / "a.txt"))
    }
  }

  // ---------- source existence ----------

  test("movePathSafely reports a missing source") {
    withTempRoot { root =>
      os.makeDir.all(root / "dest")
      assertEquals(FsOps.movePathSafely("vanished.txt", "dest", root), Left("source path not found"))
    }
  }

  // ---------- sibling prefix boundary (C:\proj vs C:\project2) ----------

  test("resolveGuardedForDelete and movePathSafely reject sibling directory sharing root prefix (#4020)") {
    val parent = os.Path(java.nio.file.Files.createTempDirectory("nb-prefix-guard"))
    try
      val root = parent / "proj"
      val sibling = parent / "project2"
      os.makeDir.all(root / "dest")
      os.makeDir.all(sibling)
      os.write(sibling / "secret.txt", "keep")
      assertEquals(FsOps.resolveGuardedForDelete("../project2/secret.txt", root), Left("path outside project root"))
      assertEquals(FsOps.movePathSafely("../project2/secret.txt", "dest", root), Left("path outside project root"))
      assertEquals(FsOps.movePathSafely("dest", "../project2", root), Left("target directory outside project root"))
      assert(os.exists(sibling / "secret.txt"))
    finally os.remove.all(parent)
  }

  // ---------- cross-volume non-empty dir fallback + rollback ----------

  test("moveWithCrossVolumeFallback: DirectoryNotEmptyException falls back to copy-then-delete (#4020)") {
    withTempRoot { root =>
      val src = root / "srcDir"
      val dst = root / "dstDir"
      os.makeDir.all(src / "sub")
      os.write(src / "sub" / "file.txt", "payload")
      FsOps.moveWithCrossVolumeFallback(
        src,
        dst,
        moveFn = (_, _) => throw new java.nio.file.DirectoryNotEmptyException(src.toString)
      )
      assert(!os.exists(src), "source must be removed after copy")
      assertEquals(os.read(dst / "sub" / "file.txt"), "payload")
    }
  }

  test("moveWithCrossVolumeFallback: rolls back partial destination on copy or delete failure (#4020)") {
    withTempRoot { root =>
      val src = root / "srcDir"
      val dst = root / "dstDir"
      os.makeDir.all(src)
      os.write(src / "a.txt", "data")

      // Case 1: copy creates partial dst then fails -> dst must be rolled back
      intercept[java.io.IOException] {
        FsOps.moveWithCrossVolumeFallback(
          src,
          dst,
          moveFn = (_, _) => throw new java.nio.file.DirectoryNotEmptyException(src.toString),
          copyFn = (_, d) => {
            os.makeDir.all(d)
            os.write(d / "partial.txt", "half")
            throw new java.io.IOException("disk full")
          }
        )
      }
      assert(!os.exists(dst), "partial destination must be rolled back on copy failure")
      assert(os.exists(src / "a.txt"), "source must remain intact on copy failure")

      // Case 2: copy succeeds, delete fails -> dst must be rolled back
      intercept[java.io.IOException] {
        FsOps.moveWithCrossVolumeFallback(
          src,
          dst,
          moveFn = (_, _) => throw new java.nio.file.DirectoryNotEmptyException(src.toString),
          deleteFn = _ => throw new java.io.IOException("locked")
        )
      }
      assert(!os.exists(dst), "copied destination must be rolled back when source deletion fails")
      assert(os.exists(src / "a.txt"), "source must remain intact when deletion fails")
    }
  }

end MovePathSpec
