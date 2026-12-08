package nebflow.core.project

import cats.effect.unsafe.implicits.global
import io.circe.JsonObject
import io.circe.syntax.*
import munit.FunSuite
import nebflow.core.delegate.DelegateRegistry
import nebflow.core.tools.{GitVizHandoffTool, ToolContext}
import nebflow.shared.PathUtil

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

class SpecRegressionGateSpec extends FunSuite:

  private val previousDataRoot = PathUtil.dataRoot
  private var tmpRoot: os.Path = os.pwd

  override def beforeEach(context: BeforeEach): Unit =
    tmpRoot = os.temp.dir(prefix = "spec-gate-slice1-")
    PathUtil.setDataRoot(tmpRoot / "data")

  override def afterEach(context: AfterEach): Unit =
    PathUtil.setDataRoot(previousDataRoot)
    os.remove.all(tmpRoot)

  private def git(dir: Path, args: String*): String =
    val proc = new ProcessBuilder(("git" +: "-C" +: dir.toString +: args)*).redirectErrorStream(true).start()
    val out = new String(proc.getInputStream.readAllBytes(), StandardCharsets.UTF_8).trim
    assertEquals(proc.waitFor(), 0, s"git ${args.mkString(" ")} failed: $out")
    out

  private def initRepo(name: String, policyJson: String): (Path, Path, String, String) =
    val repo = (tmpRoot / name).toNIO
    Files.createDirectories(repo)
    git(repo, "init", "-b", "main")
    git(repo, "config", "user.email", "spec@stand.local")
    git(repo, "config", "user.name", "Stand Spec")
    Files.writeString(repo.resolve("README.md"), "init\n", StandardCharsets.UTF_8)
    Files.createDirectories(repo.resolve("src/test/scala"))
    Files.writeString(repo.resolve("src/test/scala/SampleSpec.scala"), "test(\"a\") { assert(true) }\n", StandardCharsets.UTF_8)
    Files.createDirectories(repo.resolve(".nebflow"))
    Files.writeString(repo.resolve(".nebflow/branch-policy.json"), policyJson, StandardCharsets.UTF_8)
    git(repo, "add", ".")
    git(repo, "commit", "-m", "init")
    git(repo, "branch", "feat/base")
    val baseSha = git(repo, "rev-parse", "refs/heads/feat/base^{commit}")

    val wtDir = repo.resolve(".stand/worktrees/wt-1")
    Files.createDirectories(wtDir.getParent)
    git(repo, "worktree", "add", "-b", "feat/task-1", wtDir.toString, "feat/base")
    Files.writeString(wtDir.resolve("feature.txt"), "work\n", StandardCharsets.UTF_8)
    git(wtDir, "add", "feature.txt")
    git(wtDir, "commit", "-m", "feat work")
    val sourceSha = git(repo, "rev-parse", "refs/heads/feat/task-1^{commit}")

    val regDir = repo.resolve(".stand/registry")
    Files.createDirectories(regDir)
    Files.writeString(
      regDir.resolve("wt-1.json"),
      s"""{"wt":"wt-1","branch":"feat/task-1","task_id":"t-1","base_ref":"feat/base","state":"active"}""",
      StandardCharsets.UTF_8
    )
    (repo, wtDir, baseSha, sourceSha)

  test("GIT-HANDOFF-01: GitVizHandoffTool routes panel request through AskHandoffPort without advancing refs") {
    val policy = """{"version":1,"integrationLine":"feat/base","mergeOnComplete":true,"protectedTargets":["main","release*"],"acceptCheck":"echo ok"}"""
    val (repo, _, baseSha, _) = initRepo("repo-handoff", policy)
    val ctx = ToolContext(
      projectRoot = repo.toString,
      sessionId = Some("ask-gv-0123abcd"),
      agentDef = None,
      wsSend = None
    )
    val input = JsonObject(
      "branches" -> List("feat/task-1").asJson,
      "target" -> "feat/base".asJson,
      "intent" -> "merge".asJson,
      "reason" -> "test handoff".asJson
    )
    val res = GitVizHandoffTool.call(input, ctx).unsafeRunSync()
    assert(res.isLeft) // no live AskGatewayServices binding in unit test; critically must not mutate any git ref
    assertEquals(git(repo, "rev-parse", "refs/heads/feat/base^{commit}"), baseSha)
  }

  test("SPEC-GATE-01: strict evaluator halts on baseline red incident without silent exemption and passes only when all-green") {
    val reqs = List(
      SpecRegressionGate.ConstraintAssertion("GIT-HANDOFF-01", "openspec/changes/spec-gate-slice1/specs/change-acceptance/spec.md", "SpecRegressionGateSpec"),
      SpecRegressionGate.ConstraintAssertion("SPEC-GATE-01", "openspec/changes/spec-gate-slice1/specs/change-acceptance/spec.md", "SpecRegressionGateSpec")
    )
    val baselineRed = List(
      SpecRegressionGate.GateEvidence("GIT-HANDOFF-01", "failed", Some("err-1"), Some(2)),
      SpecRegressionGate.GateEvidence("SPEC-GATE-01", "passed", None, Some(2))
    )
    val candSameRed = baselineRed
    val incident = SpecRegressionGate.evaluateStrict(reqs, baselineRed, candSameRed)
    assertEquals(incident.passed, false)
    assertEquals(incident.reasonCode, "BASELINE_RED_INCIDENT")
    assertEquals(incident.baselineRedFailures, List("GIT-HANDOFF-01"))

    val allGreen = List(
      SpecRegressionGate.GateEvidence("GIT-HANDOFF-01", "passed", None, Some(2)),
      SpecRegressionGate.GateEvidence("SPEC-GATE-01", "passed", None, Some(2))
    )
    val ok = SpecRegressionGate.evaluateStrict(reqs, allGreen, allGreen)
    assertEquals(ok.passed, true)
    assertEquals(ok.reasonCode, "STRICT_GATE_PASSED")
  }

  test("SPEC-GATE-02: spec weakening guard blocks deleted, skipped, or weakened-assertion tests") {
    val reqs = List(
      SpecRegressionGate.ConstraintAssertion("C-1", "openspec/specs/quality-gates/spec.md", "SampleSpec", minAssertions = 3)
    )
    val baseOk = List(SpecRegressionGate.GateEvidence("C-1", "passed", None, Some(3)))

    // 1) Skipped
    val skipped = SpecRegressionGate.evaluateStrict(reqs, baseOk, List(SpecRegressionGate.GateEvidence("C-1", "skipped", None, Some(3))))
    assertEquals(skipped.reasonCode, "SPEC_WEAKENED")

    // 2) Missing
    val missing = SpecRegressionGate.evaluateStrict(reqs, baseOk, Nil)
    assertEquals(missing.reasonCode, "SPEC_WEAKENED")

    // 3) Weakened assertion count under same ID
    val weakened = SpecRegressionGate.evaluateStrict(reqs, baseOk, List(SpecRegressionGate.GateEvidence("C-1", "passed", None, Some(1))))
    assertEquals(weakened.reasonCode, "SPEC_WEAKENED")
    assertEquals(weakened.weakenedAssertions, List("C-1"))

    // 4) Git-level deleted test file blocked by DeliveryMergeCoordinator.accept
    val policy = """{"version":1,"integrationLine":"feat/base","mergeOnComplete":true,"protectedTargets":["main","release*"],"acceptCheck":"echo gate-ok"}"""
    val (repo, wtDir, baseSha, _) = initRepo("repo-weaken-del", policy)
    Files.delete(wtDir.resolve("src/test/scala/SampleSpec.scala"))
    git(wtDir, "add", "-A")
    git(wtDir, "commit", "-m", "delete test")
    val shaDel = git(repo, "rev-parse", "refs/heads/feat/task-1^{commit}")
    val ev = DeliveryMergeCoordinator.DeliveryAccepted("t-1", "wt-1", "stand", shaDel, "feat/task-1", "feat/base", "engine-auto", 1)
    val res = DeliveryMergeCoordinator.accept(repo, ev)
    assertEquals(res.status, "spec_weakened", s"detail=${res.detail}")
    assertEquals(git(repo, "rev-parse", "refs/heads/feat/base^{commit}"), baseSha)
  }

  test("SPEC-GATE-03: conflict mapper attaches OpenSpec excerpts and target SHA, and escalates two-way spec edits") {
    val policy = """{"version":1,"integrationLine":"feat/base","mergeOnComplete":true,"protectedTargets":["main","release*"],"acceptCheck":"echo gate-ok"}"""
    val (repo, wtDir, _, _) = initRepo("repo-conflict-map", policy)
    val specRel = "openspec/changes/demo-change/specs/demo/spec.md"
    val traceRel = "openspec/changes/demo-change/trace.json"
    Files.createDirectories(repo.resolve("openspec/changes/demo-change/specs/demo"))
    Files.writeString(
      repo.resolve(specRel),
      "## Requirements\n\n### Requirement: [DEMO-01] Demo req\n\n#### Scenario: [DEMO-01-SCN] Demo scenario\n- WHEN x THEN y\n",
      StandardCharsets.UTF_8
    )
    Files.writeString(
      repo.resolve(traceRel),
      """{"version":1,"change":"demo-change","mappings":[{"requirement":"DEMO-01","scenario":"DEMO-01-SCN","implementation":["README.md"],"tests":[{"path":"src/test/scala/SampleSpec.scala","name":"a"}]}]}""",
      StandardCharsets.UTF_8
    )
    git(repo, "add", "openspec")
    git(repo, "commit", "-m", "add demo openspec")
    git(repo, "branch", "-f", "feat/base", "HEAD")

    // Source side edits README.md and spec.md
    git(wtDir, "merge", "--no-edit", "feat/base")
    Files.writeString(wtDir.resolve("README.md"), "source-edit\n", StandardCharsets.UTF_8)
    Files.writeString(wtDir.resolve(specRel), "## Requirements\n\n### Requirement: [DEMO-01] Source edit\n", StandardCharsets.UTF_8)
    git(wtDir, "add", ".")
    git(wtDir, "commit", "-m", "source changes")

    // Target side also edits README.md and spec.md
    val baseWt = repo.resolve(".stand/worktrees/base-edit")
    git(repo, "worktree", "add", baseWt.toString, "feat/base")
    Files.writeString(baseWt.resolve("README.md"), "base-edit\n", StandardCharsets.UTF_8)
    Files.writeString(baseWt.resolve(specRel), "## Requirements\n\n### Requirement: [DEMO-01] Base edit\n", StandardCharsets.UTF_8)
    git(baseWt, "add", ".")
    git(baseWt, "commit", "-m", "base changes")
    git(repo, "worktree", "remove", baseWt.toString)
    val latestBaseSha = git(repo, "rev-parse", "refs/heads/feat/base^{commit}")

    val pkg = SpecConflictMapper.mapConflicts(repo, List("README.md", specRel), "feat/base", latestBaseSha, "feat/task-1")
    assertEquals(pkg.targetBaseSha, latestBaseSha)
    assert(pkg.mappings.exists(_.changeName == "demo-change"))
    assert(pkg.mappings.exists(_.scenarioExcerpt.contains("DEMO-01")))
    assertEquals(pkg.specTwoWayConflict, true)
    assertEquals(pkg.escalationRequired, true)
    assertEquals(pkg.escalationAction, Some("spec_change_workflow"))
  }

  test("SPEC-GATE-04: DeliveryMergeCoordinator rejects missing or manifest-only acceptCheck and routes both entrypoints through unified gate") {
    val manifestOnlyPolicy = """{"version":1,"integrationLine":"feat/base","mergeOnComplete":true,"protectedTargets":["main","release*"],"acceptCheck":"python scripts/check-delivery.py --manifest-only"}"""
    val (repo, wtDir, baseSha, sourceSha) = initRepo("repo-manifest-only", manifestOnlyPolicy)
    val ev = DeliveryMergeCoordinator.DeliveryAccepted("t-1", "wt-1", "stand", sourceSha, "feat/task-1", "feat/base", "engine-auto", 1)
    val directRes = DeliveryMergeCoordinator.accept(repo, ev)
    assertEquals(directRes.status, "gate_not_configured")
    assertEquals(git(repo, "rev-parse", "refs/heads/feat/base^{commit}"), baseSha)

    val rec = DelegateRegistry.Record(
      id = "del-1",
      executor = "builtin",
      cwd = wtDir.toString,
      project = Some("stand"),
      taskId = Some("t-1"),
      parentSessionId = "main",
      title = "test",
      createdAt = 1L,
      branch = Some("feat/task-1"),
      worktree = Some(wtDir.toString),
      baseBranch = Some("feat/base"),
      projectWorkspace = Some(repo.toString)
    )
    val autoRes = DeliveryMergeCoordinator.tryAutoAcceptOnDelegateCompleted(rec)
    assert(autoRes.exists(_.status == "gate_not_configured"), s"got $autoRes")
    assertEquals(git(repo, "rev-parse", "refs/heads/feat/base^{commit}"), baseSha)
  }
