package nebflow.core.project

import ChangeAcceptanceEngine.*
import ChangeQueueModels.*
import munit.FunSuite

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.Comparator

class ChangeAcceptanceEngineSpec extends FunSuite:

  private def runGit(dir: Path, args: String*): String =
    val proc = new ProcessBuilder(("git" +: "-C" +: dir.toString +: args.toList)*).redirectErrorStream(true).start()
    val out = new String(proc.getInputStream.readAllBytes(), StandardCharsets.UTF_8).trim
    val code = proc.waitFor()
    assertEquals(code, 0, s"git ${args.mkString(" ")} failed in $dir: $out")
    out

  private def initBareAndWorkingRepo(): (Path, Path, String) =
    val root = Files.createTempDirectory("stand-cq-spec-")
    val bare = root.resolve("bare.git")
    val seed = root.resolve("seed")
    Files.createDirectories(bare)
    Files.createDirectories(seed)
    runGit(bare, "init", "--bare")
    runGit(bare, "config", "user.name", "Stand Test")
    runGit(bare, "config", "user.email", "stand@test.local")
    runGit(seed, "init")
    runGit(seed, "config", "user.name", "Stand Test")
    runGit(seed, "config", "user.email", "stand@test.local")
    Files.writeString(seed.resolve("README.md"), "base\n", StandardCharsets.UTF_8)
    runGit(seed, "add", "README.md")
    runGit(seed, "commit", "-m", "initial commit")
    runGit(seed, "branch", "-M", "feat/base")
    runGit(seed, "remote", "add", "origin", bare.toString)
    runGit(seed, "push", "origin", "feat/base")
    val baseSha = runGit(bare, "rev-parse", "refs/heads/feat/base")
    (root, bare, baseSha)

  private def deleteRecursive(p: Path): Unit =
    if Files.exists(p) then
      val stream = Files.walk(p)
      try
        stream.sorted(Comparator.reverseOrder()).forEach { path =>
          scala.util.Try {
            path.toFile.setWritable(true)
            Files.deleteIfExists(path)
          }
          ()
        }
      finally stream.close()

  test("GIT-HANDOFF-01 & SI-02/SI-03: idempotent submit, conflict rejection, and TaskBinding reuse without mutating ref") {
    val (root, bare, baseSha) = initBareAndWorkingRepo()
    try
      val store = new ChangeQueueStore(bare)
      val b1 = bindTask(store, "task-1", "stand", "dev-A", "ws-1", Some("wt-1"), Some("feat/t1"), Some(baseSha), "active", "agent-1")
      assert(b1.isRight)
      val b2 = bindTask(store, "task-1", "stand", "dev-A", "ws-1", None, None, None, "active", "agent-1")
      assert(b2.isRight)
      val crossDev = bindTask(store, "task-1", "stand", "dev-B", "ws-1", None, None, None, "active", "agent-1")
      assert(crossDev.isLeft)

      val req = SubmitInput(
        repoId = "stand",
        project = "stand",
        taskId = "task-1",
        worktreeId = "wt-1",
        originDevice = "dev-A",
        workspaceId = "ws-1",
        targetRef = "feat/base",
        sourceBranch = "feat/t1",
        sourceSha = baseSha,
        specId = "GIT-HANDOFF-01",
        constraints = List(ConstraintAssertion("GIT-HANDOFF-01", "GIT-HANDOFF-01-A", "spec:GIT-HANDOFF-01")),
        idempotencyKey = "idem-1"
      )
      val ack1 = submitChange(bare, req)
      assert(ack1.isRight)
      assertEquals(ack1.toOption.get.idempotentReplay, false)
      assertEquals(ack1.toOption.get.change.status, ChangeStatus.Queued)

      // Replay with same key & payload returns same changeId
      val ack2 = submitChange(bare, req)
      assert(ack2.isRight)
      assertEquals(ack2.toOption.get.idempotentReplay, true)
      assertEquals(ack2.toOption.get.change.changeId, ack1.toOption.get.change.changeId)

      // Same key with different payload fails
      val conflict = submitChange(bare, req.copy(sourceSha = "deadbeef"))
      assert(conflict.left.exists(_.contains("IDEMPOTENCY_CONFLICT")))

      // Target ref remains untouched
      assertEquals(runGit(bare, "rev-parse", "refs/heads/feat/base"), baseSha)
    finally deleteRecursive(root)
  }

  test("Scenario 1 (F09): primary checkout holding feat/base blocks live landing and preserves WIP; shadowOnly succeeds") {
    val (root, _, baseSha) = initBareAndWorkingRepo()
    try
      val seed = root.resolve("seed") // seed has feat/base checked out!
      Files.writeString(seed.resolve("wip.txt"), "uncommitted wip\n", StandardCharsets.UTF_8)

      val wtDir = seed.resolve(".stand/worktrees/wt-occ")
      runGit(seed, "worktree", "add", "-b", "feat/occ", wtDir.toString, baseSha)
      Files.writeString(wtDir.resolve("feature.txt"), "change\n", StandardCharsets.UTF_8)
      runGit(wtDir, "add", "feature.txt")
      runGit(wtDir, "commit", "-m", "feat commit")
      val srcSha = runGit(wtDir, "rev-parse", "HEAD")

      val ack = submitChange(
        seed,
        SubmitInput(
          "stand", "stand", "task-occ", "wt-occ", "local", seed.toString,
          "feat/base", "feat/occ", srcSha, "GIT-HANDOFF-01",
          List(ConstraintAssertion("GIT-HANDOFF-01", "A1", "test:A1")), "idem-occ"
        )
      ).toOption.get

      val q = acquireRound(seed, "stand", "refs/heads/feat/base", 60000L, 1000L).toOption.get

      // Shadow-only succeeds without touching feat/base
      val shadowRes = landCandidate(
        seed, ack.change.changeId, q.activeRound.get, srcSha, baseSha, 1, "jdk23", "strict", "engine",
        isProtectedTarget = false, shadowOnly = true, nowMs = 1500L
      )
      assertEquals(shadowRes.status, "shadow_ready")

      // Live landing is blocked because seed holds feat/base checked out
      val blockedRes = landCandidate(
        seed, ack.change.changeId, q.activeRound.get, srcSha, baseSha, 1, "jdk23", "strict", "engine",
        isProtectedTarget = false, shadowOnly = false, nowMs = 1500L
      )
      assertEquals(blockedRes.status, "blocked")
      assertEquals(blockedRes.reasonCode, "TARGET_CHECKED_OUT")
      assertEquals(runGit(seed, "rev-parse", "refs/heads/feat/base"), baseSha)
      assertEquals(Files.readString(seed.resolve("wip.txt"), StandardCharsets.UTF_8), "uncommitted wip\n")
    finally deleteRecursive(root)
  }

  test("Scenario 2 (F04): target drift and post-approval revision invalidate candidate M and approval") {
    val (root, bare, baseSha) = initBareAndWorkingRepo()
    try
      val wtDir = root.resolve("wt-drift")
      runGit(bare, "worktree", "add", "-b", "feat/drift", wtDir.toString, baseSha)
      Files.writeString(wtDir.resolve("d.txt"), "v1\n", StandardCharsets.UTF_8)
      runGit(wtDir, "add", "d.txt")
      runGit(wtDir, "commit", "-m", "v1")
      val srcSha = runGit(wtDir, "rev-parse", "HEAD")

      val ack = submitChange(
        bare,
        SubmitInput(
          "stand", "stand", "task-d", "wt-drift", "local", bare.toString,
          "refs/heads/feat/base", "feat/drift", srcSha, "GIT-HANDOFF-01",
          List(ConstraintAssertion("GIT-HANDOFF-01", "A1", "test:A1")), "idem-d1"
        )
      ).toOption.get
      val q = acquireRound(bare, "stand", "refs/heads/feat/base", 60000L, 1000L).toOption.get
      assert(approveCandidate(bare, ack.change.changeId, srcSha, 1, "author").isRight)

      // External drift moves feat/base in bare repo
      val otherWt = root.resolve("wt-other")
      runGit(bare, "worktree", "add", "--detach", otherWt.toString, baseSha)
      Files.writeString(otherWt.resolve("ext.txt"), "ext\n", StandardCharsets.UTF_8)
      runGit(otherWt, "add", "ext.txt")
      runGit(otherWt, "commit", "-m", "external move")
      val movedSha = runGit(otherWt, "rev-parse", "HEAD")
      runGit(bare, "update-ref", "refs/heads/feat/base", movedSha, baseSha)

      val drifted = landCandidate(
        bare, ack.change.changeId, q.activeRound.get, srcSha, baseSha, 1, "jdk23", "strict", "author",
        isProtectedTarget = true, nowMs = 1500L
      )
      assertEquals(drifted.status, "needs_revision")
      assertEquals(drifted.reasonCode, "TARGET_DRIFT")
      assertEquals(runGit(bare, "rev-parse", "refs/heads/feat/base"), movedSha)

      // Revising change clears prior approval
      val revised = reviseChange(bare, ack.change.changeId, "feat/drift", srcSha, "GIT-HANDOFF-01", List(ConstraintAssertion("GIT-HANDOFF-01", "A1", "test:A1")), "idem-d2", "local")
      assert(revised.isRight)
      assertEquals(revised.toOption.get.approvedCandidateSha, None)
      assertEquals(revised.toOption.get.currentRevision, 2)
    finally deleteRecursive(root)
  }

  test("Scenario 3 (F02/F03): stale round lease and late worker result are rejected without mutating ref") {
    val (root, bare, baseSha) = initBareAndWorkingRepo()
    try
      val wtDir = root.resolve("wt-stale")
      runGit(bare, "worktree", "add", "-b", "feat/stale", wtDir.toString, baseSha)
      Files.writeString(wtDir.resolve("s.txt"), "s\n", StandardCharsets.UTF_8)
      runGit(wtDir, "add", "s.txt")
      runGit(wtDir, "commit", "-m", "s")
      val srcSha = runGit(wtDir, "rev-parse", "HEAD")

      val ack = submitChange(
        bare,
        SubmitInput(
          "stand", "stand", "task-s", "wt-stale", "local", bare.toString,
          "refs/heads/feat/base", "feat/stale", srcSha, "GIT-HANDOFF-01",
          List(ConstraintAssertion("GIT-HANDOFF-01", "A1", "test:A1")), "idem-s"
        )
      ).toOption.get

      val r1 = acquireRound(bare, "stand", "refs/heads/feat/base", 1000L, 1000L).toOption.get
      assertEquals(r1.activeRound, Some(1L))

      // Round 1 lease expired at 2000L; Round 2 acquired at 2500L
      val r2 = acquireRound(bare, "stand", "refs/heads/feat/base", 5000L, 2500L).toOption.get
      assertEquals(r2.activeRound, Some(2L))

      // Late worker from Round 1 tries to land -> rejected
      val staleRes = landCandidate(
        bare, ack.change.changeId, 1L, srcSha, baseSha, 1, "jdk23", "strict", "engine",
        isProtectedTarget = false, nowMs = 2600L
      )
      assertEquals(staleRes.status, "stale_rejected")
      assertEquals(staleRes.reasonCode, "STALE_ROUND")
      assertEquals(runGit(bare, "rev-parse", "refs/heads/feat/base"), baseSha)
    finally deleteRecursive(root)
  }

  test("Scenario 4 (F07/F08): crash after update-ref recovers missing receipt via LandIntent and OS lock blocks concurrent writer") {
    val (root, bare, baseSha) = initBareAndWorkingRepo()
    try
      val wtDir = root.resolve("wt-crash")
      runGit(bare, "worktree", "add", "-b", "feat/crash", wtDir.toString, baseSha)
      Files.writeString(wtDir.resolve("c.txt"), "c\n", StandardCharsets.UTF_8)
      runGit(wtDir, "add", "c.txt")
      runGit(wtDir, "commit", "-m", "c")
      val srcSha = runGit(wtDir, "rev-parse", "HEAD")

      val ack = submitChange(
        bare,
        SubmitInput(
          "stand", "stand", "task-c", "wt-crash", "local", bare.toString,
          "refs/heads/feat/base", "feat/crash", srcSha, "GIT-HANDOFF-01",
          List(ConstraintAssertion("GIT-HANDOFF-01", "A1", "test:A1")), "idem-c"
        )
      ).toOption.get
      val r1 = acquireRound(bare, "stand", "refs/heads/feat/base", 60000L, 1000L).toOption.get

      // OS-level lock test: holding lock blocks concurrent acquisition
      val store = new ChangeQueueStore(bare)
      val nestedLock = store.withTargetWriterLock(queueKeyFor("stand", "refs/heads/feat/base")) {
        store.withTargetWriterLock(queueKeyFor("stand", "refs/heads/feat/base")) { Right("ok") }
      }
      assertEquals(nestedLock, Left("WRITER_LOCK_HELD"))

      // Simulate crash right after update-ref
      val crashed = landCandidate(
        bare, ack.change.changeId, r1.activeRound.get, srcSha, baseSha, 1, "jdk23", "strict", "engine",
        isProtectedTarget = false, nowMs = 1500L, simulateCrashAfterUpdateRef = true
      )
      assertEquals(crashed.status, "crash_simulated")
      assertEquals(runGit(bare, "rev-parse", "refs/heads/feat/base"), srcSha)
      assertEquals(store.listReceipts().size, 0)

      // Reconcile pending intents on restart
      val reconciled = reconcilePendingIntents(bare)
      assertEquals(reconciled.size, 1)
      assertEquals(reconciled.head.status, LandIntentStatus.Reconciled)
      assertEquals(store.listReceipts().size, 1)
      assertEquals(store.getChange(ack.change.changeId).map(_.status), Some(ChangeStatus.Landed))
    finally deleteRecursive(root)
  }

  test("Scenario 5 (F06): spec weakening guard blocks missing/skipped tests and validates no-new-red vs strict") {
    val reqs = List(
      ConstraintAssertion("SPEC-1", "A1", "test:A1"),
      ConstraintAssertion("SPEC-1", "A2", "test:A2")
    )
    val base = List(
      GateEvidence("A1", "failed", Some("AssertionError: line 10")),
      GateEvidence("A2", "passed")
    )

    // Removed assertion -> SPEC_WEAKENED
    val removed = evaluateConstraints("no-new-red", reqs, base, List(GateEvidence("A2", "passed")))
    assertEquals(removed.passed, false)
    assertEquals(removed.reasonCode, "SPEC_WEAKENED")

    // Skipped assertion -> SPEC_WEAKENED
    val skipped = evaluateConstraints("no-new-red", reqs, base, List(GateEvidence("A1", "skipped"), GateEvidence("A2", "passed")))
    assertEquals(skipped.passed, false)
    assertEquals(skipped.reasonCode, "SPEC_WEAKENED")

    // Same failure signature in no-new-red -> passes
    val sameRed = evaluateConstraints(
      "no-new-red",
      reqs,
      base,
      List(GateEvidence("A1", "failed", Some("AssertionError: line 10")), GateEvidence("A2", "passed"))
    )
    assertEquals(sameRed.passed, true)
    assertEquals(sameRed.reasonCode, "NO_NEW_RED_PASSED")

    // Different failure signature or strict mode -> NEW_FAILURE
    val diffSig = evaluateConstraints(
      "no-new-red",
      reqs,
      base,
      List(GateEvidence("A1", "failed", Some("NullPointerException")), GateEvidence("A2", "passed"))
    )
    assertEquals(diffSig.passed, false)
    assertEquals(diffSig.reasonCode, "NEW_FAILURE")

    // Strict mode halts on baseline red incident without silent exemption
    val strictIncident = evaluateConstraints(
      "strict",
      reqs,
      base,
      List(GateEvidence("A1", "failed", Some("AssertionError: line 10")), GateEvidence("A2", "passed"))
    )
    assertEquals(strictIncident.passed, false)
    assertEquals(strictIncident.reasonCode, "BASELINE_RED_INCIDENT")

    // Strict mode with clean baseline and failing candidate -> STRICT_GATE_FAILED
    val cleanBase = List(GateEvidence("A1", "passed"), GateEvidence("A2", "passed"))
    val strictCandFail = evaluateConstraints(
      "strict",
      reqs,
      cleanBase,
      List(GateEvidence("A1", "failed", Some("AssertionError: line 10")), GateEvidence("A2", "passed"))
    )
    assertEquals(strictCandFail.passed, false)
    assertEquals(strictCandFail.reasonCode, "STRICT_GATE_FAILED")
  }

  test("Scenario 6 (SI-08/F10): orthogonal CleanupJob retries idempotently and rejects path reuse") {
    val (root, bare, baseSha) = initBareAndWorkingRepo()
    try
      val wtDir = bare.resolve(".stand/worktrees/wt-clean")
      Files.createDirectories(wtDir.getParent)
      runGit(bare, "worktree", "add", "-b", "feat/clean", wtDir.toString, baseSha)
      Files.writeString(wtDir.resolve("cl.txt"), "cl\n", StandardCharsets.UTF_8)
      runGit(wtDir, "add", "cl.txt")
      runGit(wtDir, "commit", "-m", "clean")
      val srcSha = runGit(wtDir, "rev-parse", "HEAD")

      val ack = submitChange(
        bare,
        SubmitInput(
          "stand", "stand", "task-cl", "wt-clean", "local", bare.toString,
          "refs/heads/feat/base", "feat/clean", srcSha, "GIT-HANDOFF-01",
          List(ConstraintAssertion("GIT-HANDOFF-01", "A1", "test:A1")), "idem-cl"
        )
      ).toOption.get
      val r1 = acquireRound(bare, "stand", "refs/heads/feat/base", 60000L, 1000L).toOption.get
      val landed = landCandidate(
        bare, ack.change.changeId, r1.activeRound.get, srcSha, baseSha, 1, "jdk23", "strict", "engine",
        isProtectedTarget = false, nowMs = 1500L
      )
      assertEquals(landed.status, "landed")
      val job = landed.cleanupJob.get

      // Path reuse guard: if path now points to a different commit/branch, refuse deletion
      val store = new ChangeQueueStore(bare)
      val wrongJob = job.copy(jobId = "cleanup-reused", expectedSourceSha = "0000000000000000000000000000000000000000")
      store.saveCleanupJob(wrongJob)
      val refused = executeCleanup(bare, wrongJob.jobId).toOption.get
      assertEquals(refused.status, CleanupStatus.RejectedPathReuse)
      assertEquals(refused.reasonCode, "REJECTED_PATH_REUSE")
      assert(Files.isDirectory(wtDir))

      // Normal cleanup succeeds
      val cleaned = executeCleanup(bare, job.jobId).toOption.get
      assertEquals(cleaned.status, CleanupStatus.BranchDeleted)
      assertEquals(cleaned.worktreeRemoved, true)
      assertEquals(cleaned.branchDeleted, true)
      assert(!Files.exists(wtDir))
    finally deleteRecursive(root)
  }

  test("Scenario 7 (F11) & F13: per-worktree cache isolation and auto-land kill-switch") {
    val root = Files.createTempDirectory("stand-cache-iso-")
    try
      val cacheA = isolatedCacheDir(root, "wt-a")
      val cacheB = isolatedCacheDir(root, "wt-b")
      Files.createDirectories(cacheA)
      Files.createDirectories(cacheB)
      Files.writeString(cacheA.resolve("artifact.bin"), "A", StandardCharsets.UTF_8)
      Files.writeString(cacheB.resolve("artifact.bin"), "B", StandardCharsets.UTF_8)

      deleteRecursive(cacheA)
      assert(!Files.exists(cacheA))
      assertEquals(Files.readString(cacheB.resolve("artifact.bin"), StandardCharsets.UTF_8), "B")

      val killSwitch = landCandidate(
        root, "chg-none", 1L, "abc", "def", 1, "jdk23", "strict", "engine",
        isProtectedTarget = false, autoLandEnabled = false
      )
      assertEquals(killSwitch.status, "blocked")
      assertEquals(killSwitch.reasonCode, "AUTO_LAND_DISABLED")
    finally deleteRecursive(root)
  }

  test("Scenario 8 (P4): statusOf projects allowedActions, disabledActions(bypass_gate), and attempt/constraint details") {
    val root = Files.createTempDirectory("stand-status-proj-")
    try
      val ack = submitChange(
        root,
        SubmitInput(
          repoId = "stand",
          project = "stand",
          taskId = "task-p4-1",
          worktreeId = "wt-p4-1",
          originDevice = "local",
          workspaceId = root.toString,
          targetRef = "feat/base",
          sourceBranch = "task/p4-ui",
          sourceSha = "11223344",
          specId = "GIT-HANDOFF-01",
          constraints = List(ConstraintAssertion("GIT-HANDOFF-01", "GIT-HANDOFF-01-a", "tests/git-handoff.spec.ts:48")),
          idempotencyKey = "k-p4-1",
          note = Some("Git 面板只读边界与移交门禁")
        )
      ).toOption.get

      val store = new ChangeQueueStore(root)
      val blocked = ack.change.copy(status = ChangeStatus.Blocked, reasonCode = "NEW_FAILURE", detail = "GIT-HANDOFF-01 failed")
      store.saveChange(blocked)
      store.saveAttempt(
        Attempt(
          attemptId = "att-p4-1",
          changeId = ack.change.changeId,
          revision = 1,
          roundNumber = 7L,
          sourceSha = "11223344",
          targetBaseSha = "a4f91c2",
          candidateSha = Some("deadbeef"),
          policyVersion = 2,
          toolchainEnv = "jdk21",
          gateMode = "no-new-red",
          outcome = "failed",
          reasonCode = "NEW_FAILURE",
          newFailures = List("GIT-HANDOFF-01-a"),
          recordedAt = "2026-12-08T18:00:00Z"
        )
      )

      val resp = statusOf(root, ack.change.changeId).get
      assertEquals(resp.title, "Git 面板只读边界与移交门禁")
      assertEquals(resp.specId, "GIT-HANDOFF-01")
      assertEquals(resp.baseSha, Some("a4f91c2"))
      assertEquals(resp.candidateSha, Some("deadbeef"))
      assertEquals(resp.newFailures, List("GIT-HANDOFF-01-a"))
      assertEquals(resp.roundNumber, Some(7L))
      assertEquals(resp.policyVersion, Some(2))
      assertEquals(resp.constraints.map(_.assertionId), List("GIT-HANDOFF-01-a"))
      assert(!resp.allowedActions.contains("bypass_gate"))
      assertEquals(resp.allowedActions, List("revise", "retry", "cancel"))
      assert(resp.disabledActions.get("bypass_gate").exists(_.nonEmpty))
    finally deleteRecursive(root)
  }
