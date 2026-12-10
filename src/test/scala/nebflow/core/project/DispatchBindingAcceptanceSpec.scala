package nebflow.core.project

import cats.effect.unsafe.implicits.global
import munit.FunSuite
import nebflow.cli.CliRouter
import nebflow.core.delegate.{DelegateRegistry, SessionResumption}
import nebflow.core.project.ChangeQueueModels.*
import nebflow.core.sandbox.{FileSandbox, SandboxPolicy}
import nebflow.core.tools.{DelegateTool, ToolContext, ToolPathUtil}
import nebflow.shared.project.ProjectBinding

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

class DispatchBindingAcceptanceSpec extends FunSuite:

  private def unwrap[A, B](e: Either[A, B]): B =
    e.fold(err => fail(s"Unexpected Left($err)"), identity)

  private def git(dir: Path, args: String*): String =
    val proc = new ProcessBuilder(("git" +: "-C" +: dir.toString +: args)*).redirectErrorStream(true).start()
    val out = new String(proc.getInputStream.readAllBytes(), StandardCharsets.UTF_8).trim
    assertEquals(proc.waitFor(), 0, s"git ${args.mkString(" ")} failed: $out")
    out

  private def initRepo(name: String): (Path, String, String) =
    val repo = Files.createTempDirectory(name)
    git(repo, "init")
    git(repo, "config", "user.email", "test@stand.local")
    git(repo, "config", "user.name", "Stand Test")
    Files.writeString(repo.resolve("README.md"), "base\n", StandardCharsets.UTF_8)
    Files.createDirectories(repo.resolve(".nebflow"))
    Files.writeString(
      repo.resolve(".nebflow/branch-policy.json"),
      """{"version":1,"integrationLine":"feat/base","mergeOnComplete":true,"protectedTargets":["main","release*"],"acceptCheck":"echo ok"}""",
      StandardCharsets.UTF_8
    )
    git(repo, "add", ".")
    git(repo, "commit", "-m", "initial")
    git(repo, "branch", "-M", "main")
    git(repo, "checkout", "-b", "feat/base")
    val featBaseSha = git(repo, "rev-parse", "HEAD")
    // Move primary checkout HEAD to main and add an extra commit so HEAD != feat/base tip
    git(repo, "checkout", "main")
    Files.writeString(repo.resolve("main-only.txt"), "primary head\n", StandardCharsets.UTF_8)
    git(repo, "add", "main-only.txt")
    git(repo, "commit", "-m", "main ahead of feat/base")
    val mainHeadSha = git(repo, "rev-parse", "HEAD")
    assert(featBaseSha != mainHeadSha)
    (repo, featBaseSha, mainHeadSha)

  test("1. ensureWorkspace creates managed worktree from feat/base tip (never HEAD) and writes full TaskBinding once") {
    val (repo, featBaseSha, mainHeadSha) = initRepo("ensure-ws")
    val res = DelegateTool
      .ensureWorkspaceForDispatch(
        workspace = repo.toString,
        project = Some("stand"),
        taskId = Some("101"),
        delegateId = "delegate-kernel-aa112233",
        originDevice = "local",
        owner = "stand"
      )
      .unsafeRunSync()

    val ensured = unwrap(res).getOrElse(fail("Expected EnsuredWorkspace for git repo"))
    assertEquals(ensured.targetLine, "feat/base")
    assertEquals(ensured.baseSha, featBaseSha)
    assert(ensured.baseSha != mainHeadSha, "baseSha must come from feat/base tip, not primary HEAD")
    assertEquals(ensured.sourceBranch, "delegate/delegate-kernel-aa112233")
    assert(Files.isDirectory(Path.of(ensured.worktreePath)))
    assertEquals(git(Path.of(ensured.worktreePath), "rev-parse", "HEAD"), featBaseSha)

    val b = ensured.binding
    assert(b.bindingId.nonEmpty)
    assertEquals(b.taskId, "101")
    assertEquals(b.delegate, "delegate:delegate-kernel-aa112233")
    assertEquals(b.originDevice, "local")
    assert(b.repoId.nonEmpty)
    assertEquals(b.worktreeId, ensured.worktreeId)
    assertEquals(b.path, ensured.worktreePath)
    assertEquals(b.sourceBranch, "delegate/delegate-kernel-aa112233")
    assertEquals(b.baseSha, Some(featBaseSha))
    assertEquals(b.targetLine, "feat/base")
    assertEquals(b.policyRevision, 1)
    assertEquals(b.owner, "stand")
    assertEquals(b.state, "active")

    // Reusing .stand/registry/<wt>.json without a 4th store
    val regFile = repo.resolve(s".stand/registry/${ensured.worktreeId}.json")
    assert(Files.isRegularFile(regFile))
  }

  test("2 & 3. File tools + Mail(delegate:<id>) resolve to bound managed worktree") {
    val (repo, _, _) = initRepo("tool-and-mail-bind")
    val ensured = unwrap(
      ChangeAcceptanceEngine.ensureWorkspace(repo, taskId = "202", delegateId = "delegate-kernel-bb223344", originDevice = "local", owner = "stand")
    )

    val sandbox = SandboxPolicy.forRoot(os.Path(Path.of(ensured.worktreePath).toRealPath()), nebflow.core.sandbox.SandboxConfig())
    val resolvedRel = ToolPathUtil.resolveAgainstToolRoot(sandbox, "src/Foo.scala")
    assertEquals(resolvedRel.toOption.map(_.normalize), Some(Path.of(ensured.worktreePath).toRealPath().resolve("src/Foo.scala").normalize))

    val ctx = ToolContext(
      projectRoot = ensured.worktreePath,
      sandbox = sandbox,
      projectBinding = Some(unwrap(ProjectBinding.local("stand", "DESKTOP", repo.toString)))
    )
    assert(FileSandbox.checkRead(ctx, Path.of(ensured.worktreePath).resolve("README.md").toString).isRight)

    val rec = DelegateRegistry.Record(
      id = "delegate-kernel-bb223344",
      executor = "builtin",
      cwd = repo.toString, // even if cwd was stale, TaskBinding takes precedence
      project = Some("stand"),
      taskId = Some("202"),
      parentSessionId = "root-1",
      title = "test mail",
      createdAt = 1L,
      branch = Some(ensured.sourceBranch),
      worktree = Some(ensured.worktreePath),
      baseBranch = Some(ensured.targetLine),
      baseSha = Some(ensured.baseSha),
      projectWorkspace = Some(repo.toString)
    )
    assertEquals(SessionResumption.resolveBoundWorkspace(rec), ensured.worktreePath)
  }

  test("4 & 5. DelegateTerminal completion enqueues into ChangeAcceptanceEngine without mutating ref; CleanupJob deletes worktree & branch and releases binding") {
    val (repo, featBaseSha, _) = initRepo("enqueue-and-cleanup")
    val ensured = unwrap(
      ChangeAcceptanceEngine.ensureWorkspace(repo, taskId = "303", delegateId = "delegate-kernel-cc334455", originDevice = "local", owner = "stand")
    )
    val wtPath = Path.of(ensured.worktreePath)
    Files.writeString(wtPath.resolve("feature.txt"), "hello\n", StandardCharsets.UTF_8)
    git(wtPath, "add", "feature.txt")
    git(wtPath, "commit", "-m", "feat 303")
    val sourceSha = git(wtPath, "rev-parse", "HEAD")

    val rec = DelegateRegistry.Record(
      id = "delegate-kernel-cc334455",
      executor = "builtin",
      cwd = wtPath.toString,
      project = Some("stand"),
      taskId = Some("303"),
      parentSessionId = "root-1",
      title = "feat 303",
      createdAt = 1L,
      branch = Some(ensured.sourceBranch),
      worktree = Some(wtPath.toString),
      baseBranch = Some(ensured.targetLine),
      baseSha = Some(ensured.baseSha),
      projectWorkspace = Some(repo.toString)
    )

    val ack = unwrap(ChangeAcceptanceEngine.submitOnDelegateCompleted(rec).get)
    assertEquals(ack.change.status, ChangeStatus.Queued)
    assertEquals(git(repo, "rev-parse", "refs/heads/feat/base"), featBaseSha, "submitOnDelegateCompleted must not advance feat/base")

    // Acquire round, create candidate, land, and execute CleanupJob
    val q = unwrap(ChangeAcceptanceEngine.acquireRound(repo, ensured.repoId, "refs/heads/feat/base", 60000L))
    val landRes = ChangeAcceptanceEngine.landCandidate(
      workspace = repo,
      changeId = ack.change.changeId,
      expectedRound = q.activeRound.get,
      candidateSha = sourceSha,
      expectedBaseSha = featBaseSha,
      policyVersion = 1,
      toolchainEnv = "test",
      gateMode = "strict",
      acceptedBy = "engine-auto",
      isProtectedTarget = false
    )
    assertEquals(landRes.status, "landed")
    val job = landRes.cleanupJob.get
    val cleaned = unwrap(ChangeAcceptanceEngine.executeCleanup(repo, job.jobId))
    assertEquals(cleaned.status, CleanupStatus.BranchDeleted)
    assert(!Files.exists(wtPath))
    val branchProc = new ProcessBuilder("git", "-C", repo.toString, "rev-parse", "--verify", s"refs/heads/${ensured.sourceBranch}").start()
    assert(branchProc.waitFor() != 0, "source branch must be deleted by CleanupJob")

    val releasedBinding = new ChangeQueueStore(repo).getBinding("303").get
    assertEquals(releasedBinding.state, "released")
  }

  test("6. stand change submit CLI enqueues change without touching feat/base") {
    val (repo, featBaseSha, _) = initRepo("cli-change-submit")
    val ensured = unwrap(
      ChangeAcceptanceEngine.ensureWorkspace(repo, taskId = "404", delegateId = "delegate-kernel-dd445566", originDevice = "local", owner = "stand")
    )
    val wtPath = Path.of(ensured.worktreePath)
    Files.writeString(wtPath.resolve("cli.txt"), "cli\n", StandardCharsets.UTF_8)
    git(wtPath, "add", "cli.txt")
    git(wtPath, "commit", "-m", "cli commit")

    val code = CliRouter
      .run(
        List(
          "change",
          "submit",
          "--task",
          "404",
          "--spec",
          "CAE-SCN-101",
          "--spec-op",
          "reference",
          "--workspace",
          wtPath.toString,
          "--json"
        )
      )
      .unsafeRunSync()
    assertEquals(code.code, 0)
    assertEquals(git(repo, "rev-parse", "refs/heads/feat/base"), featBaseSha)

    val changes = new ChangeQueueStore(repo).listChanges().filter(_.taskId == "404")
    assertEquals(changes.size, 1)
    assertEquals(changes.head.revisions.head.submittedBy, "delegate:delegate-kernel-dd445566")
    assertEquals(changes.head.revisions.head.specRefs, List(SpecRef("CAE-SCN-101", SpecRefOp.Reference)))
  }

  test("7. specRefs gate blocks undeclared spec-bound test touches and retirements without OpenSpec ref") {
    val (repo, _, _) = initRepo("spec-refs-gate")
    val regJson =
      """{
        |  "version": 1,
        |  "constraints": [
        |    {
        |      "id": "SPEC-AUTH-01",
        |      "testSelectors": [{"path": "src/test/scala/AuthSpec.scala", "name": "auth works"}],
        |      "verifiable": true,
        |      "required": true,
        |      "retiredBySpec": null
        |    }
        |  ]
        |}""".stripMargin
    Files.createDirectories(repo.resolve("openspec"))
    Files.writeString(repo.resolve("openspec/constraint-registry.json"), regJson, StandardCharsets.UTF_8)
    Files.createDirectories(repo.resolve("src/test/scala"))
    Files.writeString(repo.resolve("src/test/scala/AuthSpec.scala"), "class AuthSpec\n", StandardCharsets.UTF_8)
    git(repo, "checkout", "feat/base")
    git(repo, "add", ".")
    git(repo, "commit", "-m", "add constraint registry and AuthSpec")
    val baseSha = git(repo, "rev-parse", "HEAD")

    git(repo, "checkout", "-b", "delegate/spec-touch", baseSha)
    Files.writeString(repo.resolve("src/test/scala/AuthSpec.scala"), "class AuthSpec { /* touched */ }\n", StandardCharsets.UTF_8)
    git(repo, "add", "src/test/scala/AuthSpec.scala")
    git(repo, "commit", "-m", "touch AuthSpec")
    val candSha = git(repo, "rev-parse", "HEAD")

    val undeclared = SpecRegressionGate.validateSpecRefs(repo, baseSha, candSha, Nil)
    assert(undeclared.isDefined)
    assertEquals(undeclared.get.reasonCode, "UNDECLARED_SPEC_TOUCH")
    assert(undeclared.get.weakenedAssertions.contains("SPEC-AUTH-01"))

    val retireNoRef = SpecRegressionGate.validateSpecRefs(
      repo,
      baseSha,
      candSha,
      List(SpecRef("SPEC-AUTH-01", SpecRefOp.Retire, retiredByOpenSpec = None))
    )
    assert(retireNoRef.isDefined)
    assertEquals(retireNoRef.get.reasonCode, "RETIRE_MISSING_OPENSPEC_REF")

    val declared = SpecRegressionGate.validateSpecRefs(
      repo,
      baseSha,
      candSha,
      List(SpecRef("SPEC-AUTH-01", SpecRefOp.Replace, retiredByOpenSpec = None))
    )
    assertEquals(declared, None)
  }

  test("8 & 9. Hard acceptance queries: queryByTaskId and queryBySpecId reverse index") {
    val (repo, featBaseSha, _) = initRepo("hard-queries")
    val ensured = unwrap(
      ChangeAcceptanceEngine.ensureWorkspace(repo, taskId = "505", delegateId = "delegate-kernel-ee556677", originDevice = "local", owner = "stand")
    )
    val wtPath = Path.of(ensured.worktreePath)
    Files.writeString(wtPath.resolve("q.txt"), "query\n", StandardCharsets.UTF_8)
    git(wtPath, "add", "q.txt")
    git(wtPath, "commit", "-m", "q commit")
    val sourceSha = git(wtPath, "rev-parse", "HEAD")

    val submitAck = unwrap(
      ChangeAcceptanceEngine.submitChange(
        repo,
        ChangeAcceptanceEngine.SubmitInput(
          repoId = ensured.repoId,
          project = "stand",
          taskId = "505",
          worktreeId = ensured.worktreeId,
          originDevice = "local",
          workspaceId = ensured.worktreeId,
          targetRef = "refs/heads/feat/base",
          sourceBranch = ensured.sourceBranch,
          sourceSha = sourceSha,
          specId = "GIT-HANDOFF-01",
          constraints = Nil,
          idempotencyKey = "q-505-1",
          specRefs = List(SpecRef("GIT-HANDOFF-01", SpecRefOp.Add)),
          submittedBy = "delegate:delegate-kernel-ee556677"
        )
      )
    )

    // Hard query 1: given taskId -> worktree / branch / baseSha / targetLine / delegate
    val taskQ = ChangeAcceptanceEngine.queryByTaskId(repo, "505").get
    assertEquals(taskQ.worktreePath, ensured.worktreePath)
    assertEquals(taskQ.sourceBranch, "delegate/delegate-kernel-ee556677")
    assertEquals(taskQ.baseSha, featBaseSha)
    assertEquals(taskQ.targetLine, "feat/base")
    assertEquals(taskQ.delegate, "delegate:delegate-kernel-ee556677")
    assertEquals(taskQ.changeId, Some(submitAck.change.changeId))

    // Before landing: reverse index shows landed=false
    val beforeLand = ChangeAcceptanceEngine.queryBySpecId(repo, "GIT-HANDOFF-01")
    assertEquals(beforeLand.size, 1)
    assertEquals(beforeLand.head.submittedBy, "delegate:delegate-kernel-ee556677")
    assertEquals(beforeLand.head.landed, false)

    // Land it and verify reverse index shows round + landed=true + receiptId
    val q = unwrap(ChangeAcceptanceEngine.acquireRound(repo, ensured.repoId, "refs/heads/feat/base", 60000L))
    val landRes = ChangeAcceptanceEngine.landCandidate(
      workspace = repo,
      changeId = submitAck.change.changeId,
      expectedRound = q.activeRound.get,
      candidateSha = sourceSha,
      expectedBaseSha = featBaseSha,
      policyVersion = 1,
      toolchainEnv = "test",
      gateMode = "strict",
      acceptedBy = "engine-auto",
      isProtectedTarget = false
    )
    assertEquals(landRes.status, "landed")

    val afterLand = ChangeAcceptanceEngine.queryBySpecId(repo, "GIT-HANDOFF-01")
    assertEquals(afterLand.size, 1)
    assertEquals(afterLand.head.submittedBy, "delegate:delegate-kernel-ee556677")
    assertEquals(afterLand.head.changeId, submitAck.change.changeId)
    assertEquals(afterLand.head.revision, 1)
    assertEquals(afterLand.head.roundNumber, q.activeRound)
    assertEquals(afterLand.head.landed, true)
    assert(afterLand.head.receiptId.isDefined)
  }

end DispatchBindingAcceptanceSpec
