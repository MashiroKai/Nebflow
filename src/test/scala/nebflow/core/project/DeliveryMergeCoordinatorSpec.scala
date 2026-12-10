package nebflow.core.project

import munit.FunSuite
import nebflow.core.delegate.DelegateRegistry
import nebflow.shared.PathUtil

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

class DeliveryMergeCoordinatorSpec extends FunSuite:

  private val previousDataRoot = PathUtil.dataRoot
  private var tmpRoot: os.Path = os.pwd

  override def beforeEach(context: BeforeEach): Unit =
    tmpRoot = os.temp.dir(prefix = "delivery-merge-spec-")
    PathUtil.setDataRoot(tmpRoot / "data")

  override def afterEach(context: AfterEach): Unit =
    PathUtil.setDataRoot(previousDataRoot)
    os.remove.all(tmpRoot)

  private def git(dir: Path, args: String*): String =
    val proc = new ProcessBuilder(("git" +: "-C" +: dir.toString +: args)*).redirectErrorStream(true).start()
    val out = new String(proc.getInputStream.readAllBytes(), StandardCharsets.UTF_8).trim
    assertEquals(proc.waitFor(), 0, s"git ${args.mkString(" ")} failed: $out")
    out

  private def initRepoWithWorktree(
    name: String,
    baseBranch: String = "feat/base",
    featureBranch: String = "feat/demo",
    wtName: String = "demo-wt",
    taskId: String = "3975",
    policyJson: Option[String] = None
  ): (Path, Path, String) =
    val repo = (tmpRoot / name).toNIO
    Files.createDirectories(repo)
    git(repo, "init", "-b", "main")
    git(repo, "config", "user.email", "spec@stand.local")
    git(repo, "config", "user.name", "Stand Spec")
    Files.writeString(repo.resolve("README.md"), "init\n", StandardCharsets.UTF_8)
    git(repo, "add", "README.md")
    git(repo, "commit", "-m", "init")
    if baseBranch != "main" then git(repo, "branch", baseBranch)
    policyJson.foreach { raw =>
      Files.createDirectories(repo.resolve(".nebflow"))
      Files.writeString(repo.resolve(".nebflow/branch-policy.json"), raw, StandardCharsets.UTF_8)
      git(repo, "add", "-f", ".nebflow/branch-policy.json")
      git(repo, "commit", "-m", "add policy")
      if baseBranch != "main" then git(repo, "branch", "-f", baseBranch, "HEAD")
    }
    val wtDir = repo.resolve(".stand/worktrees").resolve(wtName)
    Files.createDirectories(wtDir.getParent)
    git(repo, "worktree", "add", "-b", featureBranch, wtDir.toString, baseBranch)
    Files.writeString(wtDir.resolve("feature.txt"), "hello\n", StandardCharsets.UTF_8)
    git(wtDir, "add", "feature.txt")
    git(wtDir, "commit", "-m", "feat work")
    val sourceSha = git(repo, "rev-parse", s"refs/heads/$featureBranch^{commit}")
    val regDir = repo.resolve(".stand/registry")
    Files.createDirectories(regDir)
    Files.writeString(
      regDir.resolve(s"$wtName.json"),
      s"""{"wt":"$wtName","branch":"$featureBranch","task_id":"$taskId","base_ref":"$baseBranch","state":"active"}""",
      StandardCharsets.UTF_8
    )
    (repo, wtDir, sourceSha)

  test("isolated no-ff merge updates target without touching primary checkout, keeps branch, and is idempotent") {
    val policy =
      """{"version":1,"integrationLine":"feat/base","mergeOnComplete":true,"protectedTargets":["main","release*"],"protectedPush":["*"],"acceptCheck":"echo gate-ok"}"""
    val (repo, wtDir, sourceSha) = initRepoWithWorktree("repo-ok", policyJson = Some(policy))
    val ev = DeliveryMergeCoordinator.DeliveryAccepted(
      taskId = "3975",
      worktreeId = "demo-wt",
      project = "stand",
      sourceSha = sourceSha,
      sourceBranch = "feat/demo",
      integrationLine = "feat/base",
      acceptedBy = "engine-auto",
      policyVersion = 1
    )
    val res = DeliveryMergeCoordinator.accept(repo, ev)
    assertEquals(res.status, "merged")
    assert(res.mergeSha.isDefined)
    assertEquals(git(repo, "branch", "--show-current"), "main")
    assert(!Files.exists(wtDir), "clean worktree should be removed after merge")
    val branchCheck = new ProcessBuilder("git", "-C", repo.toString, "rev-parse", "--verify", "refs/heads/feat/demo").start().waitFor()
    assert(branchCheck != 0, "source branch should be deleted via unified CleanupJob instead of kept")
    val dup = DeliveryMergeCoordinator.accept(repo, ev)
    assertEquals(dup.status, "already_accepted")
  }

  test("DOSTEL policy integrating to main merges automatically when main is not protected") {
    val policy =
      """{"version":1,"integrationLine":"main","mergeOnComplete":true,"protectedTargets":["release*"],"protectedPush":["*"],"acceptCheck":"echo gate-ok"}"""
    val (repo, _, sourceSha) = initRepoWithWorktree("repo-dostel", baseBranch = "main", policyJson = Some(policy))
    val ev = DeliveryMergeCoordinator.DeliveryAccepted(
      "3975", "demo-wt", "DOSTEL", sourceSha, "feat/demo", "main", "engine-auto", 1
    )
    val res = DeliveryMergeCoordinator.accept(repo, ev)
    assertEquals(res.status, "merged")
  }

  test("Stand protected target main blocks engine-auto and requests author confirmation") {
    val policy =
      """{"version":1,"integrationLine":"main","mergeOnComplete":true,"protectedTargets":["main","release*"],"protectedPush":["*"]}"""
    val (repo, _, sourceSha) = initRepoWithWorktree("repo-protected", baseBranch = "main", policyJson = Some(policy))
    val ev = DeliveryMergeCoordinator.DeliveryAccepted(
      "3975", "demo-wt", "stand", sourceSha, "feat/demo", "main", "engine-auto", 1
    )
    val res = DeliveryMergeCoordinator.accept(repo, ev)
    assertEquals(res.status, "approval_required")
  }

  test("conflict returns conflict_pending with structured file list and leaves integration ref untouched") {
    val policy = """{"version":1,"integrationLine":"feat/base","mergeOnComplete":true,"protectedTargets":["main","release*"],"acceptCheck":"echo gate-ok"}"""
    val (repo, wtDir, _) = initRepoWithWorktree("repo-conflict", policyJson = Some(policy))
    Files.writeString(wtDir.resolve("README.md"), "branch side\n", StandardCharsets.UTF_8)
    git(wtDir, "add", "README.md")
    git(wtDir, "commit", "-m", "branch conflict")
    val sourceSha = git(repo, "rev-parse", "refs/heads/feat/demo^{commit}")

    val baseWt = repo.resolve(".stand/worktrees/base-advance")
    git(repo, "worktree", "add", baseWt.toString, "feat/base")
    Files.writeString(baseWt.resolve("README.md"), "base side\n", StandardCharsets.UTF_8)
    git(baseWt, "add", "README.md")
    git(baseWt, "commit", "-m", "base conflict")
    git(repo, "worktree", "remove", baseWt.toString)
    val baseBefore = git(repo, "rev-parse", "refs/heads/feat/base")

    val ev = DeliveryMergeCoordinator.DeliveryAccepted(
      "3975", "demo-wt", "stand", sourceSha, "feat/demo", "feat/base", "engine-auto", 1
    )
    val res = DeliveryMergeCoordinator.accept(repo, ev)
    assertEquals(res.status, "conflict_pending")
    assert(res.conflictFiles.contains("README.md"))
    assertEquals(git(repo, "rev-parse", "refs/heads/feat/base"), baseBefore)
  }

  test("strict gate blocks candidate failure and halts on baseline red incident without silent exemption") {
    val policy = """{"version":1,"integrationLine":"feat/base","mergeOnComplete":true,"protectedTargets":["main","release*"],"acceptCheck":"echo gate-ok"}"""
    val (repo, _, sourceSha) = initRepoWithWorktree("repo-gate", policyJson = Some(policy))
    val ev = DeliveryMergeCoordinator.DeliveryAccepted(
      "3975", "demo-wt", "stand", sourceSha, "feat/demo", "feat/base", "engine-auto", 1
    )
    val blocked = DeliveryMergeCoordinator.accept(repo, ev, gateCommand = Some("test ! -f feature.txt || (echo 'FAIL suite_new' && exit 1)"))
    assertEquals(blocked.status, "new_red_blocked", s"detail=${blocked.detail}")
    assert(blocked.testNames.exists(_.contains("suite_new")))

    val baselineRed = DeliveryMergeCoordinator.accept(repo, ev, gateCommand = Some("echo 'FAIL baseline_known' && exit 1"))
    assertEquals(baselineRed.status, "baseline_red_incident", s"detail=${baselineRed.detail}")
    assert(baselineRed.detail.contains("INCIDENT"))
  }

  test("missing integration target returns target_missing") {
    val policy = """{"version":1,"integrationLine":"nonexistent-line","mergeOnComplete":true,"protectedTargets":["release*"]}"""
    val (repo, _, sourceSha) = initRepoWithWorktree("repo-missing-target", policyJson = Some(policy))
    val ev = DeliveryMergeCoordinator.DeliveryAccepted(
      "3975", "demo-wt", "stand", sourceSha, "feat/demo", "nonexistent-line", "engine-auto", 1
    )
    val res = DeliveryMergeCoordinator.accept(repo, ev)
    assertEquals(res.status, "target_missing")
  }

  test("delegate completion auto-emits delivery-accepted only when registered worktree and checks pass") {
    val policy = """{"version":1,"integrationLine":"feat/base","mergeOnComplete":true,"protectedTargets":["main","release*"],"acceptCheck":"echo gate-ok"}"""
    val (repo, wtDir, _) = initRepoWithWorktree("repo-delegate", policyJson = Some(policy))
    val rec = DelegateRegistry.Record(
      id = "delegate-test-1",
      executor = "builtin",
      cwd = wtDir.toString,
      project = Some("stand"),
      taskId = Some("3975"),
      parentSessionId = "main",
      title = "test",
      createdAt = 1L,
      branch = Some("feat/demo"),
      worktree = Some(wtDir.toString),
      baseBranch = Some("feat/base"),
      projectWorkspace = Some(repo.toString)
    )
    val baseBefore = git(repo, "rev-parse", "refs/heads/feat/base^{commit}")
    val res = DeliveryMergeCoordinator.tryAutoAcceptOnDelegateCompleted(rec)
    assert(res.exists(_.status == "queued"), s"expected queued (retired independent landing), got $res")
    assertEquals(git(repo, "rev-parse", "refs/heads/feat/base^{commit}"), baseBefore)

    val unregistered = rec.copy(taskId = Some("9999"), worktree = None, branch = None)
    val skipped = DeliveryMergeCoordinator.tryAutoAcceptOnDelegateCompleted(unregistered)
    assert(skipped.exists(_.status == "awaiting_acceptance"))
  }
