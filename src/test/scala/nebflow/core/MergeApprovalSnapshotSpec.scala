package nebflow.core

class MergeApprovalSnapshotSpec extends munit.FunSuite:

  test("approval rechecks target and selected sources and rejects stale refs"):
    val dir = os.temp.dir(prefix = "merge-approval-")
    try
      def git(args: String*): Unit =
        val result = new ProcessBuilder((Seq("git", "-C", dir.toString) ++ args)*).inheritIO().start().waitFor()
        assertEquals(result, 0)
      git("init", "-q")
      git("config", "user.name", "Test")
      git("config", "user.email", "test@example.invalid")
      os.write(dir / "file", "one")
      git("add", "file")
      git("commit", "-qm", "first")
      git("branch", "target")
      git("branch", "source")
      val snapshot = MergeApprovalSnapshot.prepare(dir, "refs/heads/target", List("refs/heads/source")).toOption.get
      assertEquals(MergeApprovalSnapshot.validate(dir, snapshot, List("refs/heads/source")), Right(()))
      assertEquals(MergeApprovalSnapshot.validate(dir, snapshot, Nil), Left("MERGE_SELECTION_INVALID"))
      assertEquals(
        MergeApprovalSnapshot.validate(dir, snapshot, List("refs/heads/other")),
        Left("MERGE_SELECTION_INVALID")
      )
      os.write.over(dir / "file", "two")
      git("add", "file")
      git("commit", "-qm", "second")
      git("branch", "-f", "source", "HEAD")
      assertEquals(
        MergeApprovalSnapshot.validate(dir, snapshot, List("refs/heads/source")),
        Left("MERGE_SNAPSHOT_STALE")
      )
      assert(MergeApprovalSnapshot.prepare(dir, "refs/heads/target", List("refs/heads/missing")).isLeft)
      assert(MergeApprovalSnapshot.prepare(dir, "--bad", List("refs/heads/source")).isLeft)
    finally nebflow.testsupport.SpecCleanup.removeTree(dir)
end MergeApprovalSnapshotSpec
